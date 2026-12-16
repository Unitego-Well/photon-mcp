package org.unitego.photonmcp;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.unitego.photonmcp.PhotonMcp.*;

/** Schedule GPU readback on the client; crop and encode on the requesting HTTP worker. */
final class PreviewCapture {
    private final Projects projects;
    private final ConcurrentLinkedQueue<Request> queue = new ConcurrentLinkedQueue<>();
    private volatile long frame;

    PreviewCapture(Projects projects) { this.projects = projects; }

    JsonObject request(JsonObject params, boolean save) throws Exception {
        var future = new CompletableFuture<Frame>();
        var request = new Request(params, frame + 2, future);
        queue.add(request);
        Frame captured;
        try {
            captured = future.get(12, TimeUnit.SECONDS);
        } finally {
            queue.remove(request);
            future.cancel(false);
        }
        var bounds = captured.bounds();
        var image = new BufferedImage(bounds.width(), bounds.height(), BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, bounds.width(), bounds.height(), captured.argb(),
                bounds.y() * captured.width() + bounds.x(), captured.width());
        int limit = params.has("maxSize") ? params.get("maxSize").getAsInt() : 4096;
        require(limit > 0 && limit <= 4096, "INVALID_SIZE", "Use maxSize in 1..4096.");
        double ratio = Math.min(1, (double) limit / Math.max(bounds.width(), bounds.height()));
        if (ratio < 1) {
            var scaled = new BufferedImage(Math.max(1, (int) (bounds.width() * ratio)),
                    Math.max(1, (int) (bounds.height() * ratio)), BufferedImage.TYPE_INT_ARGB);
            var graphics = scaled.createGraphics();
            try {
                graphics.drawImage(image, 0, 0, scaled.getWidth(), scaled.getHeight(), null);
            } finally {
                graphics.dispose();
            }
            image = scaled;
        }
        var stream = new ByteArrayOutputStream();
        require(ImageIO.write(image, "png", stream), "ENCODER", "Cannot encode PNG.");
        var result = new JsonObject();
        result.addProperty("width", image.getWidth());
        result.addProperty("height", image.getHeight());
        result.addProperty("sourceWidth", captured.width());
        result.addProperty("sourceHeight", captured.height());
        result.addProperty("captureSource", "game_window");
        result.add("capture", JSON.toJsonTree(bounds));
        result.add("region", params.get("region"));
        if (params.has("projectId")) result.add("projectId", params.get("projectId"));
        if (save) {
            String name = params.has("path") ? text(params, "path") : "captures/" + UUID.randomUUID() + ".png";
            Workspace.writePng(name, stream.toByteArray(), false);
            result.addProperty("file", name);
            result.addProperty("size", stream.size());
        } else {
            result.addProperty("original", "data:image/png;base64," + Base64.getEncoder().encodeToString(stream.toByteArray()));
        }
        return result;
    }

    void render() {
        frame++;
        var request = queue.peek();
        if (request == null || request.frame() > frame || !queue.remove(request) || request.result().isDone()) return;
        try {
            var target = Minecraft.getInstance().getMainRenderTarget();
            var bounds = bounds(request.params(), target.width, target.height);
            Screenshot.takeScreenshot(target, image -> {
                try (image) {
                    if (!request.result().isDone()) {
                        request.result().complete(new Frame(bounds, image.getWidth(), image.getHeight(), image.getPixels()));
                    }
                } catch (RuntimeException error) {
                    request.result().completeExceptionally(error);
                }
            });
        } catch (RuntimeException error) {
            request.result().completeExceptionally(error);
        }
    }

    private Bounds bounds(JsonObject params, int width, int height) {
        String region = params.has("region") ? text(params, "region") : "game";
        if (region.equals("game")) return new Bounds(0, 0, width, height);
        var view = projects.get(params).view();
        var rect = view.getAsJsonObject("captureRegions").get(region);
        require(view.get("active").getAsBoolean() && rect != null && rect.isJsonObject(), "VIEW_CHANGED", "Inactive scene.");
        var data = rect.getAsJsonObject();
        double scale = view.get("guiScale").getAsDouble();
        require(scale == params.get("guiScale").getAsDouble(), "VIEW_CHANGED", "GUI scale changed.");
        for (String axis : new String[]{"X", "Y", "Width", "Height"}) {
            // LDLib uses floats. Compare their JSON decimals with the bounds returned by the bridge.
            double current = Double.parseDouble(data.get(axis.toLowerCase(java.util.Locale.ROOT)).getAsString());
            require(current == params.get("crop" + axis).getAsDouble(),
                    "VIEW_CHANGED", "Layout changed after the preview was requested.");
        }
        double left = data.get("x").getAsDouble();
        double top = data.get("y").getAsDouble();
        int x = Math.max(0, (int) Math.floor(left * scale));
        int y = Math.max(0, (int) Math.floor(top * scale));
        int right = Math.min(width, (int) Math.ceil((left + data.get("width").getAsDouble()) * scale));
        int bottom = Math.min(height, (int) Math.ceil((top + data.get("height").getAsDouble()) * scale));
        require(right > x && bottom > y, "VIEW_CHANGED", "Invalid scene dimensions.");
        return new Bounds(x, y, right - x, bottom - y);
    }

    private record Bounds(int x, int y, int width, int height) {}
    private record Request(JsonObject params, long frame, CompletableFuture<Frame> result) {}
    private record Frame(Bounds bounds, int width, int height, int[] argb) {}
}
