import {Buffer} from "node:buffer";
import {setTimeout as sleep} from "node:timers/promises";
import {inflateSync} from "node:zlib";

const requestTimeout = 15_000;
const worldTimeout = 45_000;
const previewTimeout = 12_000;
const previewSize = 640;
const instanceError = /instance replaced|instance rejected|instance_mismatch|selection changed|lacks (?:protected instance identity|the protected endpoint)/i;

export const probeRequestOptions = {timeout: requestTimeout};

function failure(code, message) {
    return Object.assign(new Error(`${code}: ${message}`), {code});
}

function textResult(result) {
    return result.content?.find(item => item.type === "text")?.text;
}

function jsonResult(result) {
    return JSON.parse(textResult(result));
}

function isReady(player, world) {
    const coordinates = typeof player?.pos === "string" ? player.pos.trim().split(/\s+/) : [];
    return !player?.error && !world?.error
        && typeof player?.name === "string" && player.name.trim().length > 0
        && coordinates.length === 3 && coordinates.every(value => value !== "" && Number.isFinite(Number(value)))
        && typeof world?.world_name === "string" && world.world_name.trim().length > 0
        && Number.isSafeInteger(world.game_time) && world.game_time >= 0;
}

export function probeEnvironment() {
    if (process.env.PHOTON_MCP_PORT) return {PHOTON_MCP_PORT: process.env.PHOTON_MCP_PORT};
    if (process.env.MC_MCP_PORT) return {MC_MCP_PORT: process.env.MC_MCP_PORT};
    return {};
}

export function createProbe(client) {
    let binding;
    let terminalError;

    function stop(message) {
        terminalError = failure("INSTANCE_CHANGED", message);
        throw terminalError;
    }

    async function call(name, args = {}, deadline = Date.now() + requestTimeout) {
        if (terminalError) throw terminalError;
        const remaining = deadline - Date.now();
        if (remaining <= 0) throw failure("PROBE_IO_TIMEOUT", name);
        let result;
        try {
            const tool = name.startsWith("effect_") ? name : name === "get_minecraft_status" ? "photon_status" : "photon_" + name;
            result = await client.callTool({name: tool, arguments: args}, undefined, {
                timeout: Math.min(remaining, requestTimeout),
            });
        } catch (error) {
            if (error?.code === -32001) throw failure("PROBE_IO_TIMEOUT", name);
            throw error;
        }
        const message = result.structuredContent?.error?.message ?? textResult(result);
        if (result.isError && typeof message === "string" && instanceError.test(message)) stop(message);
        return result;
    }

    async function status(deadline) {
        const result = await call("get_minecraft_status", {}, deadline);
        if (result.isError) throw new Error(textResult(result));
        const value = jsonResult(result);
        if (value.candidate || instanceError.test(value.issue ?? "")) stop(value.issue ?? "Replacement instance detected.");
        if (binding && (value.instanceId !== binding.instanceId || value.pid !== binding.pid || value.port !== binding.port)) {
            stop("The probe connection no longer identifies its originally selected game.");
        }
        if (value.connected) {
            if (!value.instanceId || !Number.isSafeInteger(value.pid) || !Number.isInteger(value.port)) {
                stop("The bridge did not report a protected game instance.");
            }
            binding ??= value;
        }
        return value.connected;
    }

    async function waitForWorld() {
        const deadline = Date.now() + worldTimeout;
        while (Date.now() < deadline) {
            try {
                if (await status(deadline)) {
                    const player = await call("get_player_info", {}, deadline);
                    const world = await call("get_world_info", {}, deadline);
                    if (!player.isError && !world.isError && isReady(jsonResult(player), jsonResult(world))) return;
                }
            } catch (error) {
                if (error?.code !== "PROBE_IO_TIMEOUT") throw error;
            }
            await sleep(Math.max(0, Math.min(350, deadline - Date.now())));
        }
        throw failure("WORLD_READY_TIMEOUT", "Player and world did not become ready on the selected connection.");
    }

    async function effect(name, args) {
        if (name === "effect_open" || name === "effect_create") await waitForWorld();
        return call(name, args);
    }

    async function firstPreview(projectId, {requireVisible = false} = {}) {
        const deadline = Date.now() + previewTimeout;
        const attempts = requireVisible ? 4 : 1;
        for (let attempt = 1; attempt <= attempts; attempt++) {
            if (Date.now() >= deadline) break;
            let result;
            try {
                result = await call("screenshot", {region: "scene", projectId, maxSize: previewSize}, deadline);
            } catch (error) {
                if (error?.code !== "PROBE_IO_TIMEOUT") throw error;
                break;
            }
            if (result.isError) {
                const message = textResult(result);
                if (!/timed out|timeout/i.test(message ?? "")) throw new Error(message);
            } else {
                const metadata = jsonResult(result);
                const visible = decodePreview(metadata);
                if (!requireVisible || visible) return {width: metadata.width, height: metadata.height};
            }
            if (attempt < attempts) await sleep(Math.max(0, Math.min(300, deadline - Date.now())));
        }
        throw failure("PREVIEW_READY_TIMEOUT", "No usable preview frame arrived on the selected connection.");
    }

    return {call, effect, firstPreview, waitForWorld, get invalidated() { return terminalError; }};
}

function decodePreview({original, width, height}) {
    const invalid = () => failure("INVALID_PREVIEW_PNG", "Expected a decodable screenshot PNG with matching pixel dimensions.");
    const prefix = "data:image/png;base64,";
    if (typeof original !== "string" || !original.startsWith(prefix) || original.length > 4_000_000
        || !Number.isInteger(width) || !Number.isInteger(height)
        || width < 1 || height < 1 || width > previewSize || height > previewSize) throw invalid();
    const png = Buffer.from(original.slice(prefix.length), "base64");
    if (png.length < 45 || png.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a"
        || png.readUInt32BE(8) !== 13 || png.toString("ascii", 12, 16) !== "IHDR"
        || png.readUInt32BE(16) !== width || png.readUInt32BE(20) !== height
        || png[24] !== 8 || png[26] !== 0 || png[27] !== 0 || png[28] !== 0) throw invalid();
    const channels = png[25] === 6 ? 4 : png[25] === 2 ? 3 : 0;
    if (!channels) throw invalid();
    const data = [];
    let ended = false;
    for (let offset = 33; offset + 12 <= png.length;) {
        const length = png.readUInt32BE(offset);
        const end = offset + 12 + length;
        if (end > png.length) throw invalid();
        const type = png.toString("ascii", offset + 4, offset + 8);
        if (type === "IDAT") data.push(png.subarray(offset + 8, end - 4));
        if (type === "IEND") {
            ended = length === 0 && end === png.length;
            break;
        }
        offset = end;
    }
    if (!ended || !data.length) throw invalid();
    const stride = width * channels;
    const expected = height * (stride + 1);
    let pixels;
    try {
        pixels = inflateSync(Buffer.concat(data), {maxOutputLength: expected});
    } catch {
        throw invalid();
    }
    if (pixels.length !== expected) throw invalid();
    let visible = channels === 3;
    for (let row = 0; row < height; row++) {
        const start = row * (stride + 1);
        const filter = pixels[start];
        if (filter > 4) throw invalid();
        for (let column = 0; column < stride; column++) {
            const index = start + 1 + column;
            const left = column >= channels ? pixels[index - channels] : 0;
            const up = row > 0 ? pixels[index - stride - 1] : 0;
            const upperLeft = row > 0 && column >= channels ? pixels[index - stride - 1 - channels] : 0;
            const predictor = filter === 1 ? left : filter === 2 ? up : filter === 3 ? (left + up) >> 1
                : filter === 4 ? paeth(left, up, upperLeft) : 0;
            pixels[index] += predictor;
            if (channels === 4 && column % 4 === 3 && pixels[index] !== 0) visible = true;
        }
    }
    return visible;
}

function paeth(left, up, upperLeft) {
    const estimate = left + up - upperLeft;
    const leftDistance = Math.abs(estimate - left);
    const upDistance = Math.abs(estimate - up);
    const diagonalDistance = Math.abs(estimate - upperLeft);
    if (leftDistance <= upDistance && leftDistance <= diagonalDistance) return left;
    return upDistance <= diagonalDistance ? up : upperLeft;
}
