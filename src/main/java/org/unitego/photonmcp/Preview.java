package org.unitego.photonmcp;

import com.google.gson.JsonObject;
import com.lowdragmc.lowdraglib2.gui.ui.UIElement;
import com.lowdragmc.photon.gui.editor.FXEditor;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.unitego.photonmcp.PhotonMcp.*;

final class Preview {
    private Preview() {}

    static Map<String, Object> state(FXEditor editor) {
        var clock = editor.sceneView.particleManager;
        var sections = editor.runtime.sections();
        var state = new LinkedHashMap<String, Object>();
        state.put("playing", clock.isPlaying());
        state.put("time", clock.getTime());
        state.put("sections", sections.names());
        state.put("section", sections.current());
        state.put("pass", sections.pass());
        state.put("released", sections.isReleased());
        return state;
    }

    static void control(FXEditor editor, JsonObject request) {
        var view = editor.sceneView;
        var clock = view.particleManager;
        var sections = editor.runtime.sections();
        boolean accepted = true;
        switch (text(request, "action")) {
            case "play", "resume" -> clock.play();
            case "pause" -> clock.pause();
            case "stop" -> {
                view.reset();
                view.play();
                clock.pause();
            }
            case "seek" -> {
                double time = number(request, "time", 0, 12000);
                require(Math.rint(time) == time, "INVALID_REQUEST", "Native Photon seeks use whole ticks.");
                clock.pause();
                view.simulateTo((long) time);
                clock.pause();
            }
            case "jump" -> accepted = sections.jumpTo(text(request, "section"));
            case "queue" -> accepted = sections.queue(text(request, "section"));
            case "advance" -> accepted = sections.advance();
            case "release" -> accepted = sections.release();
            default -> throw new Problem("UNSUPPORTED_ACTION", "Read available preview actions from effect_capabilities.");
        }
        require(accepted, "SECTION_REJECTED", "The native timeline rejected this section transition.");
    }

    static float number(JsonObject request, String key, float min, float max) {
        var value = request.get(key);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber(), "INVALID_REQUEST", key);
        float result = value.getAsFloat();
        require(Float.isFinite(result) && result >= min && result <= max, "INVALID_REQUEST", "Out of range: " + key);
        return result;
    }

    static Vector3f vector(JsonObject request, String key) {
        var values = request.getAsJsonArray(key);
        require(values.size() == 3, "INVALID_REQUEST", "Need three components for " + key);
        var vector = new Vector3f(values.get(0).getAsFloat(), values.get(1).getAsFloat(), values.get(2).getAsFloat());
        require(vector.isFinite(), "INVALID_REQUEST", key);
        return vector;
    }

    static void configure(FXEditor editor, JsonObject request) {
        var view = editor.sceneView;
        var scene = view.sceneEditor.scene;
        var center = request.has("center") ? vector(request, "center") : new Vector3f(scene.getCenter());
        float yaw = request.has("yaw") ? number(request, "yaw", -36000, 36000) : scene.getRotationYaw();
        float pitch = request.has("pitch") ? number(request, "pitch", -90, 90) : scene.getRotationPitch();
        float zoom = request.has("zoom") ? number(request, "zoom", 0.001f, 10000) : scene.getZoom();
        float range = request.has("orthoRange") ? number(request, "orthoRange", 0.001f, 10000) : scene.getRange();
        scene.setCenter(center);
        scene.setCameraYawAndPitch(yaw, pitch);
        scene.setZoom(zoom);
        scene.setOrthoRange(range);
        if (request.has("orthographic")) scene.useOrtho(request.get("orthographic").getAsBoolean());
        if (request.has("bloomEnabled")) view.setBloomEnabled(request.get("bloomEnabled").getAsBoolean());
        if (request.has("effectsEnabled")) view.setEffectsEnabled(request.get("effectsEnabled").getAsBoolean());
        if (request.has("shapeVisible")) view.setShapeVisible(request.get("shapeVisible").getAsBoolean());
        if (request.has("cullBoxVisible")) view.setCullBoxVisible(request.get("cullBoxVisible").getAsBoolean());
    }

    static JsonObject view(String id, FXEditor editor) {
        var view = editor.sceneView;
        var scene = view.sceneEditor.scene;
        var center = scene.getCenter();
        var data = new JsonObject();
        data.addProperty("projectId", id);
        boolean active = editor.getWindow().getCurrentEditor() == editor;
        data.addProperty("active", active);
        data.addProperty("embedded", true);
        data.addProperty("captureSource", "game_window");
        data.addProperty("guiScale", Minecraft.getInstance().getWindow().getGuiScale());
        var regions = new JsonObject();
        if (active) {
            regions.add("editor", region(editor));
            regions.add("scene", region(scene));
        }
        data.add("captureRegions", regions);
        data.add("center", JSON.toJsonTree(List.of(center.x(), center.y(), center.z())));
        data.addProperty("yaw", scene.getRotationYaw());
        data.addProperty("pitch", scene.getRotationPitch());
        data.addProperty("zoom", scene.getZoom());
        data.addProperty("orthographic", scene.isUseOrtho());
        data.addProperty("orthoRange", scene.getRange());
        data.addProperty("bloomEnabled", view.isBloomEnabled());
        data.addProperty("effectsEnabled", view.isEffectsEnabled());
        data.addProperty("shapeVisible", view.isShapeVisible());
        data.addProperty("cullBoxVisible", view.isCullBoxVisible());
        return data;
    }

    private static JsonObject region(UIElement element) {
        for (var parent = element; parent != null; parent = parent.getParent()) {
            if (!parent.isDisplayed() || !parent.isVisible()) return null;
        }
        float x = element.getPositionX();
        float y = element.getPositionY();
        var start = element.getWorldMouse(x, y);
        var end = element.getWorldMouse(x + element.getSizeWidth(), y + element.getSizeHeight());
        if (end.x <= start.x || end.y <= start.y) return null;
        var bounds = new JsonObject();
        bounds.addProperty("x", start.x);
        bounds.addProperty("y", start.y);
        bounds.addProperty("width", end.x - start.x);
        bounds.addProperty("height", end.y - start.y);
        return bounds;
    }
}
