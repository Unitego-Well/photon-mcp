package org.unitego.photonmcp;

import com.google.gson.JsonObject;
import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.photon.client.gameobject.EmptyFXObject;
import com.lowdragmc.photon.client.gameobject.IFXObject;
import com.lowdragmc.photon.client.gameobject.emitter.beam.BeamEmitter;
import com.lowdragmc.photon.client.gameobject.emitter.particle.ParticleEmitter;
import com.lowdragmc.photon.client.gameobject.emitter.trail.TrailEmitter;
import com.lowdragmc.photon.gui.editor.FXProject;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.unitego.photonmcp.PhotonMcp.*;

final class Project {
    final String id = UUID.randomUUID().toString();
    final Projects.Editor editor;
    final FXProject fx;
    private final String name;
    private final ArrayDeque<CompoundTag> undo = new ArrayDeque<>();
    private final ArrayDeque<CompoundTag> redo = new ArrayDeque<>();
    private String runtimeId = UUID.randomUUID().toString();
    private String saved;
    private String head;
    private int generation;

    Project(String name, Projects.Editor editor, FXProject fx, boolean opened) {
        this.name = name;
        this.editor = editor;
        this.fx = fx;
        head = hash(snapshot(fx));
        if (opened) saved = head;
    }

    private static CompoundTag snapshot(FXProject project) {
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, Platform.getFrozenRegistry());
        project.serialize(output);
        return output.buildResult();
    }

    private static void load(FXProject project, CompoundTag snapshot) {
        project.deserialize(TagValueInput.create(ProblemReporter.DISCARDING, Platform.getFrozenRegistry(), snapshot.copy()));
    }

    private static String hash(CompoundTag tag) {
        return Workspace.hash(tag.toString().getBytes(StandardCharsets.UTF_8));
    }

    boolean dirty() { return !hash(snapshot(fx)).equals(saved); }

    void checkRevision(JsonObject request) {
        require(text(request, "expectedRevision").equals(generation + "-" + hash(snapshot(fx))),
                "STALE_REVISION", "Read effect_state and apply changes to that revision.");
    }

    Map<String, Object> summary() {
        var data = new LinkedHashMap<String, Object>();
        var hash = hash(snapshot(fx));
        data.put("kind", "fx");
        data.put("name", name);
        data.put("projectId", id);
        data.put("revision", generation + "-" + hash);
        data.put("dirty", !hash.equals(saved));
        data.put("active", editor.getWindow().getCurrentEditor() == editor);
        return data;
    }

    Map<String, Object> state() {
        var data = summary();
        var objects = fx.getFx().getFxData().objects().stream().map(object -> Map.of(
                "objectId", object.id().toString(), "type", object.name(), "name", object.getName(),
                "snbt", String.valueOf(object.serializeWrapper()))).toList();
        data.put("objects", objects);
        data.put("history", Map.of("undo", undo.size(), "redo", redo.size()));
        data.put("preview", Preview.state(editor));
        return data;
    }

    Map<String, Object> edit(JsonObject request, boolean animation) throws Exception {
        checkRevision(request);
        if (animation) checkController(request);
        require(!editor.sceneView.particleManager.isPlaying(), "PREVIEW_PLAYING", "Pause the preview before editing.");
        var operations = request.getAsJsonArray("operations");
        require(operations != null && !operations.isEmpty() && operations.size() <= 256, "LIMIT", "Expected 1..256 operations.");
        var before = snapshot(fx);
        var draft = new FXProject();
        load(draft, before);
        require(snapshot(draft).equals(before), "LOSSY_PROJECT", "The project cannot be round-tripped without changes.");
        for (var value : operations) {
            var operation = value.getAsJsonObject();
            if (animation) editTimeline(draft, operation);
            else editObject(draft, operation);
        }
        var after = snapshot(draft);
        var check = new FXProject();
        load(check, after);
        require(snapshot(check).equals(after), "LOSSY_EDIT", "Photon did not preserve the draft when reloading it.");
        boolean dry = request.has("dryRun") && request.get("dryRun").getAsBoolean();
        if (!dry && !before.equals(after)) {
            boolean manual = !head.equals(hash(before));
            apply(before, after);
            if (manual) undo.clear();
            if (undo.size() == 32) undo.removeFirst();
            undo.addLast(before);
            redo.clear();
        }
        var data = state();
        data.put("dryRun", dry);
        data.put("changed", !before.equals(after));
        return data;
    }

    private static void editObject(FXProject project, JsonObject operation) throws Exception {
        var objects = project.getFx().getFxData().objects();
        String op = text(operation, "op");
        if (op.equals("add_emitter")) {
            IFXObject object = switch (text(operation, "type")) {
                case "particle_emitter" -> new ParticleEmitter();
                case "trail_emitter" -> new TrailEmitter();
                case "beam_emitter" -> new BeamEmitter();
                case "empty" -> new EmptyFXObject();
                default -> throw new Problem("INVALID_EMITTER", "Read emitterTypes from effect_capabilities.");
            };
            if (operation.has("name")) object.setName(text(operation, "name"));
            object.transform()._setInternalParentID(new UUID(0, 0));
            objects.add(object);
            return;
        }
        var id = UUID.fromString(text(operation, "objectId"));
        var target = objects.stream().filter(value -> value.id().equals(id)).findFirst()
                .orElseThrow(() -> new Problem("STALE_OBJECT", "Object no longer exists."));
        switch (op) {
            case "remove" -> {
                require(objects.stream().noneMatch(child -> id.equals(child.transform()._getInternalParentID())),
                        "HAS_CHILDREN", "Remove children first.");
                objects.remove(target);
            }
            case "rename" -> target.setName(text(operation, "name"));
            case "transform" -> {
                if (operation.has("position")) target.updatePos(Preview.vector(operation, "position"));
                if (operation.has("rotation")) target.updateRotation(Preview.vector(operation, "rotation"));
                if (operation.has("scale")) target.updateScale(Preview.vector(operation, "scale"));
            }
            case "replace_object" -> {
                var tag = TagParser.parseCompoundFully(text(operation, "snbt"));
                var replacement = IFXObject.deserializeWrapper(tag);
                require(replacement != null && id.equals(replacement.id()) && tag.equals(replacement.serializeWrapper()),
                        "INVALID_OBJECT", "Replacement must retain the ID and round-trip through the Photon codec.");
                require(java.util.Objects.equals(target.transform()._getInternalParentID(), replacement.transform()._getInternalParentID()),
                        "INVALID_PARENT", "Changing parent links by replacing an object is unsupported.");
                objects.set(objects.indexOf(target), replacement);
            }
            default -> throw new Problem("INVALID_OPERATION", op);
        }
    }

    private static void editTimeline(FXProject project, JsonObject operation) throws Exception {
        var timeline = project.getFx().getFxData().timeline();
        var registry = Platform.getFrozenRegistry();
        switch (text(operation, "op")) {
            case "insert_time" -> timeline.insertTime(Preview.number(operation, "atTick", 0, 12000),
                    Preview.number(operation, "deltaTicks", 0, 12000));
            case "replace_timeline" -> {
                var tag = TagParser.parseCompoundFully(text(operation, "snbt"));
                timeline.deserializeNBT(registry, tag);
                require(timeline.serializeNBT(registry).equals(tag), "INVALID_TIMELINE", "Timeline failed the codec round trip.");
            }
            default -> throw new Problem("INVALID_OPERATION", "Read animationOperations from effect_capabilities.");
        }
    }

    private void apply(CompoundTag before, CompoundTag after) {
        try {
            load(fx, after);
            editor.sceneView.particleManager.pause();
            require(snapshot(fx).equals(after), "EDIT_REJECTED", "Editor could not apply the exact draft.");
        } catch (RuntimeException | LinkageError failure) {
            load(fx, before);
            editor.sceneView.particleManager.pause();
            throw failure;
        }
        generation++;
        runtimeId = UUID.randomUUID().toString();
        head = hash(after);
    }

    Object history(JsonObject request) {
        boolean backwards = text(request, "action").equals("undo");
        var source = backwards ? undo : redo;
        var target = backwards ? redo : undo;
        require(!source.isEmpty(), "HISTORY_EMPTY", "No such history entry.");
        var current = snapshot(fx);
        require(head.equals(hash(current)), "CONTEXT_CHANGED", "The editor changed outside this history.");
        apply(current, source.getLast());
        source.removeLast();
        target.addLast(current);
        return state();
    }

    private void checkController(JsonObject request) {
        require(text(request, "controllerId").equals(id), "STALE_CONTROLLER", "Use the project's native timeline controller ID.");
    }

    Object timeline(JsonObject request) {
        if (request.has("controllerId")) checkController(request);
        var data = summary();
        var timeline = fx.getFx().getFxData().timeline();
        data.put("controllerId", id);
        data.put("runtimeId", runtimeId);
        data.put("duration", timeline.getDuration());
        data.put("timelineSnbt", timeline.serializeNBT(Platform.getFrozenRegistry()).toString());
        data.put("preview", Preview.state(editor));
        return data;
    }

    Object controlTimeline(JsonObject request) {
        checkController(request);
        require(runtimeId.equals(text(request, "expectedRuntimeId")), "STALE_RUNTIME", "Read effect_animation_state again.");
        require(text(request, "target").equals("project_test"), "UNSUPPORTED_TARGET", "Use project_test for native Photon timelines.");
        if (request.has("expectedRevision")) checkRevision(request);
        preview(request);
        return timeline(request);
    }

    Object preview(JsonObject request) {
        Preview.control(editor, request);
        return state();
    }

    JsonObject view() { return Preview.view(id, editor); }
    JsonObject configureView(JsonObject request) {
        Preview.configure(editor, request);
        return view();
    }

    Object save(JsonObject request, boolean export) throws Exception {
        var path = Workspace.save(fx, request, export);
        if (!export) saved = hash(snapshot(fx));
        var data = summary();
        data.put("path", path);
        return data;
    }
}
