package org.unitego.photonmcp;

import com.google.gson.JsonObject;
import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.photon.client.fx.fxpack.FXPackExporter;
import com.lowdragmc.photon.gui.editor.FXProject;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.unitego.photonmcp.PhotonMcp.*;

final class Workspace {
    private static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final Set<String> FILES = Set.of(".fxproj", ".fx", ".fxpack", ".nbt", ".snbt", ".png");
    private static final Set<String> NBT = Set.of(".nbt", ".snbt");
    private Workspace() {}

    static String hash(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Path root() throws IOException {
        var root = Minecraft.getInstance().gameDirectory.toPath().toRealPath().resolve("photon-mcp");
        require(!Files.isSymbolicLink(root), "INVALID_PATH", "Workspace cannot be a link.");
        Files.createDirectories(root);
        require(root.toRealPath().equals(root), "INVALID_PATH", "Workspace is redirected.");
        return root;
    }

    private static Path resolve(String name, Set<String> extensions) throws IOException {
        var root = root();
        require(!name.contains(":") && !name.contains("\\") && !name.startsWith("/") && !name.contains("\u0000"),
                "INVALID_PATH", "Use relative paths and forward slashes.");
        var path = root;
        for (var part : name.split("/", -1)) {
            require(!part.isBlank() && !part.endsWith(".") && !part.endsWith(" "), "INVALID_PATH", "Invalid path component.");
            path = path.resolve(part);
            require(!Files.isSymbolicLink(path) && (!Files.exists(path) || path.toRealPath().startsWith(root)),
                    "INVALID_PATH", "Linked paths are not allowed.");
        }
        require(path.normalize().startsWith(root) && extensions.stream().anyMatch(name::endsWith),
                "INVALID_PATH", "Expected a workspace file ending in " + extensions);
        return path;
    }

    private static Path read(String name, Set<String> extensions) throws IOException {
        var path = resolve(name, extensions);
        require(Files.isRegularFile(path) && Files.size(path) <= MAX_BYTES, "INVALID_FILE", "Expected an existing file up to 16 MiB.");
        return path;
    }

    private static void publish(Path path, boolean overwrite, Writer writer) throws Exception {
        require(overwrite || !Files.exists(path), "FILE_EXISTS", "Supply overwrite=true to replace this file.");
        Files.createDirectories(path.getParent());
        var directory = Files.createTempDirectory(path.getParent(), ".publish-");
        var temp = directory.resolve(path.getFileName());
        try {
            writer.write(temp);
            require(Files.isRegularFile(temp) && Files.size(temp) > 0 && Files.size(temp) <= MAX_BYTES,
                    "INVALID_FILE", "Output missing or larger than 16 MiB.");
            if (overwrite) Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            else Files.move(temp, path);
        } finally {
            Files.deleteIfExists(temp);
            Files.deleteIfExists(directory);
        }
    }

    static FXProject open(String name) throws Exception {
        var path = read(name, Set.of(".fxproj"));
        var data = readNbt(path);
        require(data.getCompoundOrEmpty("data").contains("fx"), "INVALID_FILE", "Expected a Photon project.");
        return (FXProject) FXProject.TYPE.loadProjectFromFile(path.toFile());
    }

    static String save(FXProject project, JsonObject request, boolean export) throws Exception {
        String name = text(request, "path");
        String kind = export ? text(request, "kind") : "project";
        String suffix = switch (kind) {
            case "project" -> ".fxproj";
            case "definition" -> ".fx";
            case "pack" -> ".fxpack";
            default -> throw new Problem("UNSUPPORTED_FORMAT", "Use definition or pack.");
        };
        var path = resolve(name, Set.of(suffix));
        publish(path, overwrite(request), output -> {
            switch (kind) {
                case "project" -> {
                    FXProject.TYPE.saveProjectToFile(project, output.toFile());
                    var reloaded = (FXProject) FXProject.TYPE.loadProjectFromFile(output.toFile());
                    var registry = Platform.getFrozenRegistry();
                    require(project.getFx().serializeNBT(registry).equals(reloaded.getFx().serializeNBT(registry)),
                            "LOSSY_PROJECT", "Project save failed the native codec check.");
                }
                case "definition" -> {
                    var data = project.getFx().serializeNBT(Platform.getFrozenRegistry());
                    data.putInt("version", FXProject.VERSION);
                    NbtIo.writeCompressed(data, output);
                    require(data.equals(readNbt(output)), "INVALID_FILE", "Cannot read back FX definition.");
                }
                case "pack" -> {
                    String file = path.getFileName().toString();
                    String id = file.substring(0, file.length() - suffix.length());
                    require(id.matches("[a-z0-9_.-]+"), "INVALID_PATH", "Use a lower-case resource name for the pack.");
                    if (Files.exists(path)) Files.copy(path, output);
                    FXPackExporter.exportInto(output.toFile(), "photon_mcp", id, project.getFx(), Platform.getFrozenRegistry());
                    try (var zip = new ZipFile(output.toFile())) {
                        require(zip.size() > 0, "INVALID_FILE", "Empty pack.");
                    }
                }
            }
        });
        return name;
    }

    static void writePng(String path, byte[] png, boolean overwrite) throws Exception {
        publish(resolve(path, Set.of(".png")), overwrite, file -> Files.write(file, png));
    }

    static Object resources(String command, JsonObject request) throws Exception {
        return switch (command) {
            case "effect_resources" -> list(request);
            case "effect_resource_read" -> {
                String path = text(request, "path");
                var tag = readNbt(read(path, Set.of(".nbt", ".snbt", ".fx", ".fxproj")));
                yield Map.of("category", text(request, "category"), "path", path, "snbt", tag.toString());
            }
            case "effect_resource_write" -> {
                require(request.has("source") != request.has("snbt"), "INVALID_REQUEST", "Supply exactly one of source or snbt.");
                var tag = request.has("source") ? readNbt(read(text(request, "source"), NBT))
                        : TagParser.parseCompoundFully(text(request, "snbt"));
                String path = text(request, "path");
                publish(resolve(path, NBT), overwrite(request), target -> {
                    if (path.endsWith(".snbt")) Files.writeString(target, tag.toString());
                    else NbtIo.write(tag, target);
                    require(readNbt(target).equals(tag), "INVALID_FILE", "Resource changed during serialization.");
                });
                yield Map.of("category", text(request, "category"), "path", path, "snbt", tag.toString());
            }
            case "effect_resource_audit" -> audit(request);
            case "effect_texture_import" -> texture(request);
            default -> throw new Problem("INVALID_REQUEST", command);
        };
    }

    private static CompoundTag readNbt(Path path) throws Exception {
        var name = path.getFileName().toString();
        if (name.endsWith(".snbt")) return TagParser.parseCompoundFully(Files.readString(path));
        var budget = NbtAccounter.create(MAX_BYTES);
        if (name.endsWith(".fx")) return NbtIo.readCompressed(path, budget);
        try (var stream = new DataInputStream(Files.newInputStream(path))) {
            return NbtIo.read(stream, budget);
        }
    }

    private static Object list(JsonObject request) throws IOException {
        var base = root();
        var dir = request.has("directory") ? resolve(text(request, "directory"), Set.of("")) : base;
        String category = request.has("category") ? text(request, "category") : "";
        try (var files = Files.walk(dir, 12)) {
            var names = files.filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .map(path -> base.relativize(path).toString().replace('\\', '/'))
                    .filter(name -> FILES.stream().anyMatch(name::endsWith))
                    .filter(name -> category.isEmpty() || name.endsWith("." + category))
                    .limit(1025).sorted().toList();
            return Map.of("files", names.subList(0, Math.min(1024, names.size())), "truncated", names.size() > 1024,
                    "categories", List.of("fxproj", "fx", "fxpack", "nbt", "snbt", "png"), "maxBytes", MAX_BYTES);
        }
    }

    private static Object audit(JsonObject request) throws IOException {
        var sources = request.getAsJsonArray("sources");
        require(sources.size() > 0 && sources.size() <= 64, "LIMIT", "Expected 1..64 sources.");
        var rows = new ArrayList<Object>();
        long total = 0;
        for (var value : sources) {
            var source = value.getAsJsonObject();
            var path = read(text(source, "path"), FILES);
            total += Files.size(path);
            require(total <= MAX_BYTES * 2, "LIMIT", "Audit exceeds 32 MiB.");
            rows.add(Map.of("logicalPath", text(source, "logicalPath"), "path", text(source, "path"),
                    "sha256", hash(Files.readAllBytes(path)), "size", Files.size(path)));
        }
        return Map.of("sources", rows, "scope", "workspace-file-hashes");
    }

    private static Object texture(JsonObject request) throws Exception {
        var path = text(request, "path");
        var parts = path.split("/", 3);
        require(parts.length == 3 && parts[0].equals("assets") && parts[2].startsWith("textures/") && path.endsWith(".png"),
                "INVALID_PATH", "Use assets/<namespace>/textures/<file>.png.");
        var id = Identifier.fromNamespaceAndPath(parts[1], parts[2]);
        var bytes = Base64.getDecoder().decode(text(request, "base64"));
        var header = ByteBuffer.wrap(bytes);
        require(bytes.length >= 24 && header.getLong(0) == 0x89504e470d0a1a0aL && header.getInt(12) == 0x49484452
                && header.getInt(16) > 0 && header.getInt(16) <= 4096 && header.getInt(20) > 0 && header.getInt(20) <= 4096,
                "INVALID_TEXTURE", "Expected a PNG up to 4096 by 4096.");
        var image = NativeImage.read(bytes);
        try {
            writePng(path, bytes, overwrite(request));
            var texture = new DynamicTexture(id::toString, image);
            Minecraft.getInstance().getTextureManager().register(id, texture);
        } catch (Exception error) {
            image.close();
            throw error;
        }
        return Map.of("path", path, "texture", id.toString(), "sha256", hash(bytes));
    }

    private static boolean overwrite(JsonObject request) {
        return request.has("overwrite") && request.get("overwrite").getAsBoolean();
    }

    @FunctionalInterface
    private interface Writer { void write(Path file) throws Exception; }
}
