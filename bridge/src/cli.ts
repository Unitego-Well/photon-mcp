import {McpServer} from "@modelcontextprotocol/sdk/server/mcp.js";
import {StdioServerTransport} from "@modelcontextprotocol/sdk/server/stdio.js";
import {z} from "zod";
import {ModClient} from "./api/modClient.js";
import {registerEffectHandlers} from "./mcp/effectHandlers.js";

const server = new McpServer({name: "photon-mcp", version: "1.0.0"});
const client = new ModClient();
registerEffectHandlers(server, client);

function result(value: unknown) {
    return {content: [{type: "text" as const, text: JSON.stringify(value)}]};
}

server.registerTool("photon_status", {
    description: "Check the bound Photon instance. Accept a replacement only with its candidate.instanceId and enter control again.",
    inputSchema: {selectInstanceId: z.string().min(1).optional()},
}, async ({selectInstanceId}) => {
    if (selectInstanceId) await client.selectInstance(selectInstanceId);
    else await client.checkAlive();
    return result(client.getStatus());
});

const commands = {
    ping: "Check Photon transport availability.",
    enter_control_mode: "Enable authoring for this Photon instance.",
    exit_control_mode: "Stop authoring for this Photon instance.",
    get_player_info: "Check whether the Photon client has a player and a position.",
    get_world_info: "Check whether the Photon client has a world and clock.",
};
for (const [command, description] of Object.entries(commands)) {
    server.registerTool("photon_" + command, {description, inputSchema: {}}, async () => {
        const response = await client.sendCommand(command);
        return result(response);
    });
}

const capture = {
    region: z.enum(["game", "editor", "scene"]).default("game"),
    projectId: z.string().min(1).optional().describe("The active project for editor and scene captures."),
    maxSize: z.number().int().positive().max(4096).optional(),
};
server.registerTool("photon_screenshot", {
    description: "Read the Photon game framebuffer, editor or active scene region as a PNG.",
    inputSchema: capture,
}, async params => {
    const response = await client.screenshot(params) as {original?: string; error?: {message: string}};
    const prefix = "data:image/png;base64,";
    if (!response.original?.startsWith(prefix)) throw new Error(response.error?.message ?? "The editor did not return a PNG.");
    return {content: [...result(response).content, {type: "image" as const, mimeType: "image/png", data: response.original.slice(prefix.length)}]};
});
server.registerTool("photon_screenshot_to_file", {
    description: "Save the active preview as a PNG in the Photon workspace.",
    inputSchema: {...capture, path: z.string().min(1).optional()},
}, async params => {
    const response = await client.screenshotToFile(params) as {error?: unknown};
    return {...result(response), isError: Boolean(response.error)};
});

await server.connect(new StdioServerTransport());
