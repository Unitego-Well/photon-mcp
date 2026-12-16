import assert from "node:assert/strict";
import {randomUUID} from "node:crypto";

// Isolate every run and close only the project IDs returned by our own create/open calls.
export async function checkNative(probe) {
    await probe.waitForWorld();
    const owned = new Set();
    const directory = "examples/" + randomUUID();
    async function effect(name, args = {}) {
        const reply = await probe.effect(name, args);
        const body = reply.structuredContent;
        if (!body?.ok) throw new Error(name + ": " + JSON.stringify(body?.error ?? reply.content));
        if (name === "effect_create" || name === "effect_open") owned.add(body.data.projectId);
        return body.data;
    }
    async function expectError(name, args, code) {
        const result = await probe.effect(name, args);
        assert.equal(result.isError, true);
        assert.equal(result.structuredContent.error.code, code);
    }
    const capabilities = await effect("effect_capabilities");
    assert.equal(capabilities.backend, "photon");
    if (!capabilities.control) throw new Error("Call photon_enter_control_mode before the authoring probe.");
    try {
        const current = await effect("effect_create", {kind: "fx", name: "Photon MCP sample"});
        const projectId = current.projectId;
        const batch = {projectId, expectedRevision: current.revision,
            operations: [{op: "add_emitter", type: "particle_emitter", name: "Sample"}]};
        const dry = await effect("effect_edit_batch", {...batch, dryRun: true});
        assert.equal(dry.revision, current.revision);
        assert.equal(dry.objects.length, 0);
        const edited = await effect("effect_edit_batch", batch);
        assert.equal(edited.objects.length, 1);
        await expectError("effect_edit_batch", batch, "STALE_REVISION");
        const undone = await effect("effect_history", {projectId, action: "undo"});
        assert.equal(undone.objects.length, 0);
        const redone = await effect("effect_history", {projectId, action: "redo"});
        assert.deepEqual(edited.objects, redone.objects);
        const view = await effect("effect_view", {projectId, yaw: 35, pitch: 22, zoom: 8});
        assert.equal(view.yaw, 35);
        const animation = await effect("effect_animation_state", {projectId});
        const timeline = {projectId, controllerId: animation.controllerId, expectedRevision: animation.revision};
        await effect("effect_animation_edit", {...timeline, dryRun: true,
            operations: [{op: "replace_timeline", snbt: animation.timelineSnbt}]});
        const seek = await effect("effect_animation_control", {...timeline, expectedRuntimeId: animation.runtimeId,
            target: "project_test", action: "seek", time: 32});
        assert.equal(seek.preview.time, 32);
        await effect("effect_preview", {projectId, action: "pause"});
        await probe.firstPreview(projectId, {requireVisible: true});
        const path = directory + "/sample.fxproj";
        await effect("effect_save", {projectId, path});
        await expectError("effect_save", {projectId, path}, "FILE_EXISTS");
        await expectError("effect_save", {projectId, path: "../sample.fxproj"}, "INVALID_PATH");
        await effect("effect_export", {projectId, path: directory + "/sample.fx", kind: "definition"});
        await effect("effect_export", {projectId, path: directory + "/sample.fxpack", kind: "pack"});
        const reopened = await effect("effect_open", {path});
        assert.deepEqual(reopened.objects, edited.objects);
        const resource = {path: directory + "/value.nbt", category: "nbt"};
        const written = await effect("effect_resource_write", {...resource, snbt: "{x:1,y:[2,3]}"});
        assert.equal((await effect("effect_resource_read", resource)).snbt, written.snbt);
        const files = await effect("effect_resources", {directory});
        assert.equal(files.files.length, 4);
        const audit = await effect("effect_resource_audit", {sources: files.files.map(path => ({path, logicalPath: path}))});
        assert.equal(audit.sources.length, 4);
        return {ok: true, backend: "photon", directory, objectId: edited.objects[0].objectId, files: audit.sources};
    } finally {
        if (!probe.invalidated) {
            for (const projectId of [...owned].reverse()) {
                const current = await effect("effect_state", {projectId});
                await effect("effect_close", {projectId, expectedRevision: current.revision, discardUnsaved: true});
            }
        }
    }
}
