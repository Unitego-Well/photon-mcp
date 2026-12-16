package org.unitego.photonmcp;

import com.google.gson.JsonObject;
import com.lowdragmc.lowdraglib2.editor.ui.EditorWindow;
import com.lowdragmc.photon.gui.editor.FXEditor;
import com.lowdragmc.photon.gui.editor.FXProject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.unitego.photonmcp.PhotonMcp.*;

/** Only tabs created by this adapter belong to this session. */
final class Projects {
    private static final Set<String> READS = Set.of("effect_capabilities", "effect_state", "effect_resources",
            "effect_resource_read", "effect_resource_audit", "effect_view_state", "effect_animation_state");
    private final Map<String, Project> projects = new LinkedHashMap<>();
    private EditorWindow window;
    private Screen screen;
    private boolean control;

    Object dispatch(String command, JsonObject request) throws Exception {
        var mc = Minecraft.getInstance();
        switch (command) {
            case "enter_control_mode", "exit_control_mode" -> {
                control = command.equals("enter_control_mode");
                return Map.of("control_mode", control);
            }
            case "get_player_info" -> {
                if (mc.player == null) return Map.of("error", "No player");
                var pos = mc.player.position();
                return Map.of("name", mc.player.getName().getString(), "pos", pos.x + " " + pos.y + " " + pos.z);
            }
            case "get_world_info" -> {
                if (mc.level == null) return Map.of("error", "No world");
                return Map.of("world_name", mc.level.dimension().identifier().toString(), "game_time", mc.level.getGameTime());
            }
        }
        require(READS.contains(command) || control, "CONTROL_REQUIRED", "Call photon_enter_control_mode first.");
        reconcile();
        Object data = switch (command) {
            case "effect_capabilities" -> capabilities();
            case "effect_create", "effect_open" -> open(command, request);
            case "effect_state" -> request.has("projectId") ? get(request).state()
                    : Map.of("projects", projects.values().stream().map(Project::summary).toList());
            case "effect_resources", "effect_resource_read", "effect_resource_write", "effect_resource_audit", "effect_texture_import" -> {
                if (request.has("projectId")) get(request);
                yield Workspace.resources(command, request);
            }
            case "effect_close" -> close(get(request), request);
            case "effect_edit_batch", "effect_animation_edit" -> get(request).edit(request, command.equals("effect_animation_edit"));
            case "effect_animation_state" -> get(request).timeline(request);
            case "effect_animation_control" -> get(request).controlTimeline(request);
            case "effect_history" -> get(request).history(request);
            case "effect_preview" -> get(request).preview(request);
            case "effect_view_state" -> get(request).view();
            case "effect_view" -> {
                var project = get(request);
                window.showEditor(project.editor);
                yield project.configureView(request);
            }
            case "effect_save", "effect_export" -> get(request).save(request, command.equals("effect_export"));
            default -> throw new Problem("UNKNOWN_COMMAND", "Unknown Photon command.");
        };
        return Map.of("ok", true, "data", data);
    }

    private Map<String, Object> capabilities() {
        var data = new LinkedHashMap<String, Object>();
        data.put("protocolVersion", 1);
        data.put("backend", "photon");
        data.put("control", control);
        data.put("kinds", List.of("fx"));
        data.put("emitterTypes", List.of("particle_emitter", "trail_emitter", "beam_emitter", "empty"));
        data.put("operations", List.of("add_emitter(type,name)", "rename(objectId,name)", "remove(objectId)",
                "transform(objectId,position?,rotation?,scale?) — xyz vectors, radians", "replace_object(objectId,snbt)"));
        data.put("animationOperations", List.of("replace_timeline(snbt)", "insert_time(atTick,deltaTicks)"));
        data.put("animationTarget", "project_test");
        data.put("preview", List.of("play", "pause", "stop", "seek", "jump", "queue", "advance", "release"));
        data.put("exports", List.of("definition", "pack"));
        data.put("workspace", "photon-mcp/");
        data.put("limits", Map.of("projects", 16, "operations", 256, "undo", 32, "seekTicks", 12000));
        return data;
    }

    private void reconcile() {
        if (window == null) return;
        projects.values().removeIf(project -> !window.getEditors().containsKey(project.editor)
                || project.editor.getCurrentProject() != project.fx);
        if (projects.isEmpty()) {
            window = null;
            screen = null;
        }
    }

    private Object open(String command, JsonObject request) throws Exception {
        var mc = Minecraft.getInstance();
        require(mc.level != null && mc.player != null, "WORLD_REQUIRED", "Enter a client world before opening Photon.");
        require(projects.size() < 16, "LIMIT", "Close a project first.");
        require(window == null ? mc.screen == null : mc.screen == screen && !window.isInOsWindow(),
                "SCREEN_BUSY", "Close other screens before opening an embedded Photon editor.");
        boolean opening = command.equals("effect_open");
        String name = opening ? text(request, "path") : request.has("name") ? text(request, "name") : "Untitled";
        require(opening || text(request, "kind").equals("fx"), "UNSUPPORTED_KIND", "The native Photon editor supports fx projects.");
        var fx = opening ? Workspace.open(name) : (FXProject) FXProject.TYPE.newEmptyProject();
        Editor editor;
        if (window == null) {
            window = new EditorWindow(Editor::new);
            editor = (Editor) window.getCurrentEditor();
        } else {
            editor = (Editor) window.createNewEditor(Editor::new);
        }
        try {
            if (screen == null) {
                window.hostAsScreen();
                screen = mc.screen;
            }
            editor.loadProject(fx, null);
            editor.sceneView.particleManager.pause();
            var project = new Project(name, editor, fx, opening);
            var result = project.state();
            projects.put(project.id, project);
            return result;
        } catch (Exception | LinkageError error) {
            window.removeEditor(editor);
            reconcile();
            throw error;
        }
    }

    private Object close(Project project, JsonObject request) {
        project.checkRevision(request);
        require(!project.dirty() || (request.has("discardUnsaved") && request.get("discardUnsaved").getAsBoolean()),
                "UNSAVED_CHANGES", "Save or request discardUnsaved explicitly.");
        project.editor.disposeProject();
        window.removeEditor(project.editor);
        projects.remove(project.id);
        reconcile();
        return Map.of("projectId", project.id, "closed", true);
    }

    Project get(JsonObject request) {
        var project = projects.get(text(request, "projectId"));
        require(project != null && project.editor.getCurrentProject() == project.fx, "STALE_PROJECT", "Read effect_state again.");
        require(Minecraft.getInstance().screen == screen && !window.isInOsWindow() && window.getEditors().containsKey(project.editor),
                "INACTIVE_EDITOR", "The embedded Photon screen is no longer active.");
        return project;
    }

    static final class Editor extends FXEditor {
        void disposeProject() { closeCurrentProject(); }
    }
}
