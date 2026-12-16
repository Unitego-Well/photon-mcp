import {z} from "zod";
import {legacy} from "../api/modClient.js";

export interface EffectToolDef {
    name: string;
    description: string;
    inputSchema: z.ZodRawShape;
    readOnly: boolean;
}

const projectId = z.string().min(1).describe("Opaque project ID returned by effect_state or effect_create.");
const path = z.string().min(1).describe("Output path within the project's permitted effect workspace.");
const overwrite = z.boolean().default(false).describe("Allow replacing an existing output file.");
const tick = legacy ? z.number().finite().nonnegative() : z.number().int().min(0).max(12000);

export const EFFECT_RESPONSE_SCHEMA = z.object({
    ok: z.boolean(),
    data: z.record(z.unknown()).nullable(),
    error: z.object({
        code: z.string(),
        message: z.string(),
    }).nullable(),
});

export const EFFECT_TOOLS: EffectToolDef[] = [
    {
        name: "effect_resource_audit",
        description: legacy
            ? "Read only explicitly declared permitted files/packs and report source versions, hashes, recursive reference candidates, missing/ambiguous dependencies, and cycles. Sources are ordered, first source wins. No undeclared development directory fallback, package mounting, writing, or runtime acceptance is performed. Unknown and builtin references remain unverified."
            : "Return SHA-256 and byte sizes for up to 64 declared Photon workspace files, 32 MiB in total.",
        inputSchema: {
            sources: z.array(z.object({path: z.string().min(1), logicalPath: z.string().min(1)})).min(1).max(64),
            roots: z.array(z.string().min(1)).min(1).optional(),
        },
        readOnly: true,
    },
    {
        name: "effect_animation_state",
        description: legacy
            ? "Read named libraries, parameter/binding/marker summaries, complete library and project-test SNBT, runtime generation, playback handle IDs, clocks, and parameters. Does not switch the edited animation or change the project."
            : "Read the native timeline SNBT, duration, controllerId, runtimeId and playback state.",
        inputSchema: {projectId, controllerId: z.string().uuid().optional()},
        readOnly: true,
    },
    {
        name: "effect_animation_edit",
        description: legacy
            ? "Edit one named controller and its project-test references through the shared authoring API. Read animationOperations from effect_capabilities. edit_list inserts, patches, removes, or moves parameters, bindings, markers, tracks, and nested track/clip lists using a definition UUID and a revision-scoped path. Commit the complete batch as one undo step, or dryRun without changing data/history. Existing handles retain their definition snapshots; later plays use the new library. Requires control mode."
            : "Edit the paused native timeline using replace_timeline or insert_time. Use controllerId and revision from effect_animation_state. dryRun performs a codec round trip.",
        inputSchema: {
            projectId,
            controllerId: z.string().uuid(),
            expectedRevision: z.string().min(1),
            operations: z.array(z.record(z.unknown())).min(1).max(256),
            dryRun: z.boolean().default(false),
        },
        readOnly: false,
    },
    {
        name: "effect_animation_control",
        description: legacy
            ? "Control named playback, the project-test cursor, or independent authoring previews without editing definitions/history. Read expectedRuntimeId and handleId from effect_animation_state. Authoring play requires animationId, definitionTarget, and expectedRevision; returns createdHandleId and leaves other tests running. Authoring seek/stop require that handleId. Non-play named actions require handleId; restarting an existing project test requires its current handleId. Seek moves authored curves only and does not resimulate particle/world history. Requires control mode."
            : "Play, pause, resume, stop or seek the native project timeline. Supply controllerId and expectedRuntimeId from effect_animation_state.",
        inputSchema: {
            projectId,
            controllerId: z.string().uuid(),
            expectedRuntimeId: z.string().uuid(),
            target: legacy ? z.enum(["named", "project_test", "authoring"]).default("named") : z.literal("project_test").default("project_test"),
            animationId: z.string().uuid().optional(),
            definitionTarget: z.enum(["named", "project_test"]).optional(),
            expectedRevision: z.string().optional(),
            action: legacy ? z.enum(["play", "pause", "resume", "stop", "seek", "parameters", "duration", "trigger", "signal"])
                    : z.enum(["play", "pause", "resume", "stop", "seek"]),
            handleId: z.string().uuid().optional(),
            name: z.string().optional(),
            duration: z.number().finite().optional(),
            restart: z.boolean().optional(),
            inputs: z.record(z.array(z.number().finite())).optional(),
            time: tick.optional(),
            channel: z.string().optional(),
            dataSnbt: z.string().optional(),
        },
        readOnly: false,
    },
    {
        name: "effect_capabilities",
        description: legacy
            ? "Describe effect project kinds, editable operations, field types, units, ranges, enums, file formats, and permitted workspace. Read this before creating or editing an effect."
            : "Read supported emitter types, operations, format limits and control state before authoring.",
        inputSchema: {},
        readOnly: true,
    },
    {
        name: "effect_state",
        description: legacy
            ? "Read the current effect project, stable project/object IDs, revision, configuration, animation tracks, preview state, and history. Without projectId, list all open effect projects. Before editing a particle FX project, pause its preview, then read this state: native FX playback changes persisted parameters and therefore revisions. Model projects do not have this restriction."
            : "List MCP-owned editor tabs. Supply projectId to inspect emitter IDs, native SNBT, revision, preview and history.",
        inputSchema: {projectId: projectId.optional()},
        readOnly: true,
    },
    {
        name: "effect_create",
        description: legacy
            ? "Create and open an editable particle FX or model effect project. Returns projectId and revision. Enter a Minecraft world before creating a project; the native editor requires world registries. Requires Minecraft MCP control mode."
            : "Open a native FX project in a new embedded Photon editor tab. Requires a world and photon_enter_control_mode.",
        inputSchema: {
            kind: legacy ? z.enum(["fx", "model"]) : z.literal("fx").default("fx"),
            name: z.string().min(1).optional().describe("Optional project display name."),
        },
        readOnly: false,
    },
    {
        name: "effect_edit_batch",
        description: legacy
            ? "Validate structured effect operations against the specified project revision, then commit them as one undoable edit. dryRun validates without committing. Read operation schemas from effect_capabilities. For particle FX projects, call effect_preview with action=pause, then effect_state, then submit that revision; playing FX timelines change persisted parameters and invalidate earlier revisions. Model projects do not require pausing. The edit preserves the preview pause state. Requires control mode."
            : "Apply a batch to a paused FX project at expectedRevision. Validate with dryRun first. Read operation names and fields from effect_capabilities.",
        inputSchema: {
            projectId,
            expectedRevision: z.string().min(1).describe("Exact revision from the latest effect_state or mutation response."),
            operations: z.array(z.record(z.unknown())).min(1).max(256).describe("Ordered operation objects described by effect_capabilities; nested configuration values are preserved."),
            dryRun: z.boolean().default(false).describe("Validate the entire batch without changing the project."),
        },
        readOnly: false,
    },
    {
        name: "effect_preview",
        description: legacy
            ? "Control the project's native preview clock. Seek requires a time in ticks. Use the existing screenshot tool to inspect the rendered result. Requires control mode."
            : "Play, pause, stop, seek by whole ticks or change the current section. Inspect with photon_screenshot.",
        inputSchema: {
            projectId,
            action: z.enum(["play", "pause", "stop", "seek", "jump", "queue", "advance", "release"]),
            section: z.string().min(1).optional().describe("Target section for jump or queue. Read sectionState after advancing simulation."),
            time: tick.optional(),
        },
        readOnly: false,
    },
    {
        name: "effect_save",
        description: legacy
            ? "Save an editable effect project to its permitted workspace and return the actual output path. Existing files require overwrite=true. Requires control mode."
            : "Save a .fxproj under the Photon workspace. Existing outputs require overwrite=true.",
        inputSchema: {projectId, path, overwrite},
        readOnly: false,
    },
    {
        name: "effect_export",
        description: legacy
            ? "Export an effect definition or resource pack through the project's native exporter and return the actual output path. Existing files require overwrite=true. Requires control mode."
            : "Export an .fx definition or an .fxpack archive under the Photon workspace. Use a lower-case resource name for packs.",
        inputSchema: {
            projectId,
            path,
            kind: legacy ? z.enum(["definition", "pack", "obj", "json"]) : z.enum(["definition", "pack"]),
            flipV: z.boolean().optional(),
            overwrite,
        },
        readOnly: false,
    },
    {
        name: "effect_history",
        description: legacy
            ? "Undo or redo one native effect edit and return the resulting project revision and state. Requires control mode."
            : "Undo or redo one MCP edit while the native editor matches the last committed state.",
        inputSchema: {
            projectId,
            action: z.enum(["undo", "redo"]),
        },
        readOnly: false,
    },
    {
        name: "effect_open",
        description: legacy
            ? "Open an existing .fxproj or .mfxproj from the permitted effect workspace in a new editor tab. Preserve every existing project and return the new projectId and revision. Requires a world and control mode."
            : "Load a .fxproj into a new embedded Photon editor tab. Requires a world and control mode.",
        inputSchema: {path},
        readOnly: false,
    },
    {
        name: "effect_close",
        description: "Close only the specified effect project and its editor tab, release its preview runtime, and immediately invalidate its project ID. Requires the latest revision; dirty projects require explicit discardUnsaved=true. Other projects and windows remain open. Requires control mode.",
        inputSchema: {
            projectId,
            expectedRevision: z.string().min(1),
            discardUnsaved: z.boolean().default(false),
        },
        readOnly: false,
    },
    {
        name: "effect_resources",
        description: legacy
            ? "List native resource categories, provider entries, workspace files, and resource limits. Optionally restrict to a project, category, or workspace directory. Native resource paths returned here can be passed to effect_resource_read or used as a copy source."
            : "List workspace files, optionally by file extension and directory, and query resource limits.",
        inputSchema: {
            projectId: projectId.optional(),
            category: z.string().min(1).optional(),
            directory: z.string().min(1).optional(),
        },
        readOnly: true,
    },
    {
        name: "effect_resource_read",
        description: legacy
            ? "Read a native resource or a permitted workspace resource file with its actual NBT/SNBT representation. Use a category and resource path from effect_resources. Does not change the project or files."
            : "Read an .nbt, .snbt, .fx or .fxproj file as a compound SNBT value.",
        inputSchema: {
            projectId: projectId.optional(),
            category: z.string().min(1),
            path: z.string().min(1).describe("Native resource path or file path within the permitted effect workspace."),
        },
        readOnly: true,
    },
    {
        name: "effect_resource_write",
        description: legacy
            ? "Validate and write a native resource to the permitted effect workspace. Supply exactly one of source (a native resource path) or snbt (the complete native resource value). Existing files require overwrite=true. File writes are outside FX undo history. Requires control mode."
            : "Write a compound to .nbt or .snbt under the Photon workspace. Specify one of source or snbt.",
        inputSchema: {
            projectId: projectId.optional(),
            category: z.string().min(1),
            path,
            source: z.string().min(1).optional(),
            snbt: z.string().min(1).optional(),
            overwrite,
        },
        readOnly: false,
    },
    {
        name: "effect_texture_import",
        description: "Import a base64 PNG into assets/<namespace>/textures/...png and register the native texture without a global reload. Read size limits from effect_resources. Existing files require overwrite=true. File writes are outside FX undo history. Requires control mode.",
        inputSchema: {
            path,
            base64: z.string().min(1).describe("Raw PNG bytes encoded as base64, without a data URL prefix."),
            overwrite,
        },
        readOnly: false,
    },
    {
        name: "effect_view_state",
        description: "Read the project preview camera, display settings, capture source, and visible editor and scene regions in their owning window.",
        inputSchema: {projectId},
        readOnly: true,
    },
    {
        name: "effect_view",
        description: legacy
            ? "Set the specified project's native preview camera and display options, then return its view state. Settings do not create FX undo steps or edit the asset. Read supported fields from effect_view_state. Requires control mode."
            : "Select this project tab in the game, update its preview camera and display options, and return the view.",
        inputSchema: {
            projectId,
            center: z.tuple([z.number().finite(), z.number().finite(), z.number().finite()]).optional(),
            zoom: z.number().finite().positive().optional(),
            yaw: z.number().finite().optional().describe("Camera yaw in degrees."),
            pitch: z.number().finite().optional().describe("Camera pitch in degrees."),
            orthographic: z.boolean().optional(),
            orthoRange: z.number().finite().positive().optional(),
            bloomEnabled: z.boolean().optional(),
            effectsEnabled: z.boolean().optional(),
            shapeVisible: z.boolean().optional(),
            cullBoxVisible: z.boolean().optional(),
        },
        readOnly: false,
    },
];
