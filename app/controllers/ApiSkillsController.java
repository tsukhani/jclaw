package controllers;

import agents.SkillLoader;
import agents.ToolRegistry;
import com.google.gson.Gson;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import llm.TokenUsageEstimator;
import models.Agent;
import models.AgentSkillConfig;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.data.Upload;
import play.mvc.Controller;
import play.mvc.With;
import services.AgentService;
import services.EventLogger;
import services.KeptSkillFiles;
import services.RegistrySkillImporter;
import services.SkillBinaryScanner;
import services.SkillExporter;
import services.SkillPromotionService;
import services.SkillRemoval;
import services.SkillSecrets;
import services.SkillSettings;
import services.SkillVaultConverter;
import services.Tx;
import services.WorkspaceFiles;
import services.catalog.CatalogPage;
import services.catalog.CatalogQuery;
import services.catalog.CatalogRegistry;
import services.secrets.SecretGrants;
import utils.ApiErrorTemplates;
import utils.ApiResponses;
import utils.BuiltInSkills;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static controllers.AgentAccess.Level.OPEN;
import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

@With(AuthCheck.class)
public class ApiSkillsController extends Controller {

    private static final Gson gson = GSON;

    // Filesystem layout — skills live under {workspace}/skills/{folder}/SKILL.md.
    private static final String SKILL_MD = "SKILL.md";
    private static final String SKILLS_DIR = "skills";

    /**
     * OS, VCS and build droppings a skill directory accumulates without its author
     * ever declaring them. Global skills live under the repo's own {@code skills/},
     * so these are literally gitignored there; matched per path segment, so naming a
     * directory excludes its whole subtree.
     */
    private static final Set<String> IGNORED_PATH_SEGMENTS = Set.of(
            ".DS_Store", "Thumbs.db", "desktop.ini",
            ".git", "node_modules", "__pycache__", ".venv", ".pytest_cache", ".ruff_cache");

    // Canonical tool name used both as an alias target and a body-text heuristic.
    private static final String TOOL_FILESYSTEM = "filesystem";


    // JSON request/response payload keys.
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_NEW_NAME = "newName";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_SKILL_NAME = "skillName";
    private static final String KEY_CATALOG = "catalog";
    private static final String CREDENTIALS_DIR = "credentials";
    /** The validator's problems on a 422 from {@code export}. */
    private static final String KEY_PROBLEMS = "problems";
    private static final String KEY_PROVIDER = "provider";
    private static final String KEY_OWNER = "owner";

    /** {@code oldFormat}: the library skill is not yet in the vault format (JF-410). */
    public record SkillView(String name, String description, boolean isGlobal, String location,
                            List<String> tools, List<String> commands, String author, String icon,
                            String version, String folderName, boolean oldFormat) {}

    public record SkillDetailView(String name, String description, boolean isGlobal, String location,
                                  List<String> tools, List<String> commands, String author, String icon,
                                  String version, String folderName, boolean oldFormat, String content) {}

    /**
     * One of an agent's skills. {@code needsValues}, the required secrets and settings it declares that the agent
     * cannot be given (JF-348); for each of those another skill of the agent holds, that skill, in
     * {@code heldBySwitchedOff} when its switch is off and in {@code heldByNotOffered} when it is on but not offered,
     * or in {@code filledBySignIn} when it holds the name as a renewed secret its sign-in has not filled yet (JF-374);
     * {@code withheld}, whether the agent is not offered this skill for those values alone (JF-327).
     */
    public record AgentSkillView(String name, String description, boolean isGlobal, String location,
                                 List<String> tools, List<String> commands, String author, String icon,
                                 String version, String folderName, boolean enabled, List<String> needsValues,
                                 Map<String, String> heldBySwitchedOff, Map<String, String> heldByNotOffered,
                                 Map<String, SignInHolder> filledBySignIn, boolean withheld) {}

    /**
     * The skill whose sign-in fills a name another skill needs (JF-374), and its {@code state}: {@code offered} when
     * the sign-in has not run yet, {@code switchedOff}, or {@code notOffered} when a tool it needs is off or it is
     * withheld for a value of its own.
     */
    public record SignInHolder(String skill, String state) {

        static Map<String, SignInHolder> of(Map<String, SkillSecrets.Holder> holders) {
            var out = new LinkedHashMap<String, SignInHolder>();
            SkillSecrets.Holder.signIn(holders).forEach((name, held) -> out.put(name, new SignInHolder(held.skill(),
                    held.state())));
            return out;
        }
    }

    public record SkillToolRef(String name, String description) {}

    public record SkillFileEntry(String path, String name, long size, boolean isText, @Nullable Integer chars,
                                 @Nullable Integer estimatedTokens) {}

    public record SkillFilesResponse(List<SkillFileEntry> files, List<SkillToolRef> tools,
                                     List<String> commands, String author) {}

    public record SkillFileContentResponse(String path, String content) {}

    public record SkillStatusResponse(String status) {}

    public record SkillToggleRequest(boolean enabled) {}

    /** {@code stops}: on a switch-off, the agent's switched-on skills that stop because they need a value this one holds (JF-356). */
    public record SkillToggleResponse(String name, boolean enabled, String status, List<SkillRemovalStop> stops) {}

    /**
     * A value an agent's skill holds (JF-356): {@code movesTo}, the skill a delete moves it to, absent when the delete
     * removes it; {@code usedBy}, every other skill of the agent that declares it.
     */
    public record SkillRemovalValue(String name, @Nullable String movesTo, List<String> usedBy) {}

    /** A switched-on skill that stops when the skill is switched off, and the names it needs from it. */
    public record SkillRemovalStop(String skill, List<String> names) {}

    /**
     * What deleting an agent's skill removes and moves, and what switching it off stops (JF-356). {@code credentialFiles}:
     * the files with content in the skill's own credentials/ folder. {@code asks}: the delete needs {@code plan}, which
     * names this exact outcome, and is refused when anything changed since it was shown.
     */
    public record SkillRemovalPreview(List<SkillRemovalValue> secrets, List<SkillRemovalValue> settings, boolean savedState,
                                      List<String> credentialFiles, int keptFiles, boolean asks, String plan,
                                      List<SkillRemovalStop> stopsIfSwitchedOff) {}

    public record SkillCopyResponse(String name, String status, boolean replaced) {}

    /**
     * What updating an agent's copy from the registry would take (JF-352): {@code needs}, the required secrets and
     * settings the new version declares that the agent cannot be given; {@code heldBySwitchedOff}, for each of those
     * another skill of the agent holds, that skill, which is switched off; {@code filledBySignIn}, for each another
     * skill's sign-in fills, that skill (JF-374); {@code keeps}, the old copy's files JClaw moves out of the skill
     * before replacing it.
     */
    public record SkillUpdatePreview(List<String> needs, Map<String, String> heldBySwitchedOff,
                                     Map<String, SignInHolder> filledBySignIn, List<String> keeps) {}

    /** A file kept from a skill's old copy: its path there, its size and when it was kept, never its content. */
    public record KeptFileView(String id, String path, long size, String keptAt) {}

    public record KeptFilesResponse(List<KeptFileView> kept) {}

    public record KeptFileDeletedResponse(boolean deleted) {}

    public record SkillPromoteRequest(Long agentId, String skillName) {}

    public record SkillImportRequest(String source, String skillId, String provider, String owner) {}

    /**
     * An import's or upload's result (JF-410): {@code conversion}, what converting the skill to the vault format did,
     * with {@code warnings} among its checks; {@code version}, the version now in the library, and
     * {@code replacedVersion}, the one it replaced, null for a skill new to the library; {@code heldByAgents}, an agent
     * holds a copy of a skill of this name. For {@code exists}, {@code replacedVersion} is the library's version and
     * {@code replacesOldFormat} says whether that copy is in the old format.
     */
    public record SkillImportResponse(String status, @Nullable String skillName, @Nullable String message,
                                      List<String> warnings, SkillVaultConverter.@Nullable Conversion conversion,
                                      @Nullable String version, @Nullable String replacedVersion, boolean heldByAgents,
                                      boolean replacesOldFormat) {

        static SkillImportResponse of(String status, RegistrySkillImporter.ImportResult r) {
            return new SkillImportResponse(status, r.skillName(), r.ok() ? null : r.message(), r.warnings(),
                    r.conversion(), r.version(), r.replacedVersion(), r.heldByAgents(), r.replacesOldFormat());
        }
    }

    public record CatalogRefreshResponse(String catalog, String type, boolean refreshed) {}

    public record SkillPromoteResponse(String status, String skillName) {}

    public record SkillRenameRequest(String newName) {}

    public record SkillRenameResponse(String oldName, String newName, String status) {}

    /** GET /api/skills — List all global skills. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = SkillView.class))))
    @Operation(summary = "List all skills in the global registry")
    @AgentAccess(OPEN)
    public static void list() {
        var result = new ArrayList<HashMap<String, Object>>();
        var globalDir = SkillLoader.globalSkillsPath();
        if (Files.isDirectory(globalDir)) {
            try (var dirs = Files.list(globalDir)) {
                dirs.filter(Files::isDirectory).forEach(dir -> {
                    var skillFile = dir.resolve(SKILL_MD);
                    if (Files.exists(skillFile)) {
                        var info = SkillLoader.parseSkillFile(skillFile);
                        if (info != null) result.add(librarySkillToMap(info, dir));
                    }
                });
            } catch (IOException _) {
                // ignore
            }
        }
        renderJSON(gson.toJson(result));
    }

    /**
     * GET /api/skills/{name}/conversion — what converting the library skill to the vault format would do (JF-410):
     * the viewer's Old format card names each value it would declare and each file it would move. Names and paths
     * only, never a value.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillVaultConverter.Conversion.class)))
    @Operation(summary = "What converting a library skill to the vault format would change")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the viewer's Old format card; no agent acts on a conversion")
    public static void conversion(String name) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        if (!Files.isRegularFile(dir.resolve(SKILL_MD))) notFound();
        SkillVaultConverter.Conversion conversion;
        try {
            conversion = SkillVaultConverter.convert(dir).conversion();
        } catch (IOException | UncheckedIOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to read skill: " + e.getMessage());
            throw ApiResponses.unreachable();
        } catch (RuntimeException e) {
            // Play's own handler would log the message unmasked, and a parser's message can quote the value it failed
            // on, so only the failure's type is logged and answered.
            var failure = e.getClass().getSimpleName();
            EventLogger.error("skills", "Could not convert the library skill '%s' to the vault format: %s"
                    .formatted(name, failure));
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Could not convert the skill to the vault format: " + failure);
            throw ApiResponses.unreachable();
        }
        renderJSON(gson.toJson(conversion));
    }

    /** GET /api/skills/catalogs — List the configured catalogs for the selector. */
    @Operation(summary = "List the configured skill catalogs (static dumps + dynamic registries)")
    @AgentAccess(OPEN)
    public static void catalogs() {
        var list = CatalogRegistry.all().stream()
                .map(c -> Map.of("id", c.id(), "displayName", c.displayName(),
                        "type", c.type().name().toLowerCase()))
                .toList();
        renderJSON(gson.toJson(list));
    }

    /**
     * GET /api/skills/catalog/search — Browse/search a specific catalog. {@code catalog}
     * selects the source (default = first/static). Static catalogs honor
     * {@code category}/{@code page}/{@code pageSize} (topical facets + paging);
     * dynamic catalogs honor {@code cursor} (live Next/Prev nav).
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = CatalogPage.class)))
    @Operation(summary = "Browse or search a skill catalog")
    @AgentAccess(OPEN)
    public static void catalogSearch(String catalog, String q, String category,
                                     Integer page, Integer pageSize, String cursor, String sort) {
        var c = CatalogRegistry.byId(catalog);
        var query = new CatalogQuery(q, category, page != null ? page : 0,
                pageSize != null ? pageSize : 20, cursor, sort);
        renderJSON(gson.toJson(c.query(query)));
    }

    /**
     * POST /api/skills/catalog/refresh — re-pull a static catalog's dump from its
     * update URL (drops the disk cache; the next browse re-downloads + re-indexes).
     * A dynamic catalog is always live, so it reports {@code refreshed=false}
     * (not applicable).
     */
    @Operation(summary = "Refresh a static dump catalog from its update URL")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "re-pulls the registry catalog the operator installs skills from")
    public static void catalogRefresh() {
        var body = JsonBodyReader.readJsonBody();
        var catalogId = body != null && body.has(KEY_CATALOG) ? body.get(KEY_CATALOG).getAsString() : null;
        var c = CatalogRegistry.byId(catalogId);
        var refreshed = c.refresh();
        renderJSON(gson.toJson(new CatalogRefreshResponse(c.id(),
                c.type().name().toLowerCase(), refreshed)));
    }

    /**
     * POST /api/skills/catalog/import — Import a catalog skill from GitHub into
     * the global registry. The skill is conformed to the skill-creator contract
     * (tool-name mapping + frontmatter normalization), malware-scanned, and
     * secret-sanitized before it is written. Runs synchronously — the conformance
     * + sanitization LLM passes plus the GitHub fetch make this a multi-second call.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = SkillImportRequest.class)))
    @Operation(summary = "Import a catalog skill from GitHub into the global registry")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "installs a third-party skill whose shell allowlist the registry then carries")
    public static void catalogImport() {

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has("source") || !body.has("skillId")) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var source = body.get("source").getAsString();
        var skillId = body.get("skillId").getAsString();
        var provider = body.has(KEY_PROVIDER) && !body.get(KEY_PROVIDER).isJsonNull()
                ? body.get(KEY_PROVIDER).getAsString() : null;
        var owner = body.has(KEY_OWNER) && !body.get(KEY_OWNER).isJsonNull()
                ? body.get(KEY_OWNER).getAsString() : null;

        var result = RegistrySkillImporter.importToGlobal(provider, source, skillId, owner);
        renderJSON(gson.toJson(SkillImportResponse.of(result.ok() ? "imported" : "failed", result)));
    }

    /**
     * POST /api/skills/import — import an uploaded skill zip ({@code file}, multipart): JClaw's own
     * export or a skill built for Claude. It runs the catalog import's checks and converts the skill to
     * the vault format, and the result says what converting changed. One that would replace a library
     * skill answers {@code exists} until it is sent again with {@code replace}.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillImportResponse.class)))
    @Operation(summary = "Import an uploaded skill zip into the global registry")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "installs an uploaded skill whose shell allowlist the registry then carries")
    public static void importZip(Upload file, boolean replace) {
        if (file == null || file.asFile() == null || !file.asFile().isFile()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Attach the skill zip as the file field.");
            throw ApiResponses.unreachable();
        }
        var result = RegistrySkillImporter.importZip(file.asFile().toPath(), file.getFileName(), replace);
        var status = switch (result.outcome()) {
            case EXISTS -> "exists";
            case FAILED -> "failed";
            case IMPORTED -> "imported";
        };
        renderJSON(gson.toJson(SkillImportResponse.of(status, result)));
    }

    /** GET /api/skills/{name} — Get a global skill with full content. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillDetailView.class)))
    @Operation(summary = "Get a global skill with its full SKILL.md content")
    @AgentAccess(OPEN)
    public static void get(String name) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        var path = dir.resolve(SKILL_MD);
        if (!Files.exists(path)) notFound();
        try {
            var info = SkillLoader.parseSkillFile(path);
            // Null means the file we just found is unreadable — parseSkillFile
            // swallows that IOException. Without this the NPE from skillToMap
            // pre-empts the clean 500 the catch below exists to render.
            if (info == null) {
                ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to read skill: " + name);
                throw ApiResponses.unreachable();
            }
            var map = librarySkillToMap(info, dir);
            map.put("content", Files.readString(path));
            renderJSON(gson.toJson(map));
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to read skill: " + e.getMessage());
        }
    }

    // Aliases for body-text heuristic detection only — maps informal names to canonical tool names.
    // The canonical tool list itself is derived live from ToolRegistry via ToolCatalog.
    private static final Map<String, String> TOOL_ALIASES = Map.ofEntries(
            Map.entry("shell", "exec"),
            Map.entry("readFile", TOOL_FILESYSTEM),
            Map.entry("writeFile", TOOL_FILESYSTEM),
            Map.entry("listFiles", TOOL_FILESYSTEM)
    );

    /** GET /api/skills/{name}/files — List all files in a skill folder with metadata and detected tool dependencies. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillFilesResponse.class)))
    @Operation(summary = "List files in a global skill folder with metadata and detected tool dependencies")
    @AgentAccess(OPEN)
    public static void listFiles(String name) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        if (!Files.isDirectory(dir)) notFound();
        listSkillFilesFrom(dir);
    }

    /**
     * GET /api/skills/{name}/export — the global skill as a zip in the Agent Skills format Claude
     * accepts, or 422 with the validator's problems when Claude would refuse it.
     */
    @Operation(summary = "Download a global skill as a zip in the Agent Skills format Claude accepts")
    @AgentAccess(value = OPERATOR_ONLY, reason = "packs a skill's files, binaries included, for use outside JClaw")
    public static void export(String name) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        if (!Files.isRegularFile(dir.resolve(SKILL_MD))) notFound();
        SkillExporter.Export export;
        try {
            export = SkillExporter.export(dir);
        } catch (SkillExporter.NotExportable e) {
            ApiResponses.error(422, ApiResponses.NOT_EXPORTABLE, e.getMessage(), KEY_PROBLEMS, e.problems());
            throw ApiResponses.unreachable();
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Could not export the skill: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
        // One chunk, as the workspace zip is written: renderBinary hands its stream to the server, out of a test's sight.
        response.contentType = "application/zip";
        response.setHeader("Content-Disposition", "attachment; filename=\"%s.zip\"".formatted(export.name()));
        response.writeChunk(export.zip());
    }

    /** GET /api/skills/{name}/files/{&lt;path&gt;filePath} — Read a text file from a skill folder. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillFileContentResponse.class)))
    @Operation(summary = "Read a text file from a global skill folder")
    @AgentAccess(OPEN)
    public static void readFile(String name, String filePath) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        readSkillFileFrom(dir, filePath);
    }

    /**
     * Resolve the tools a skill needs. Prefers the explicit {@code jclaw-tools} frontmatter
     * (the authoritative declaration) whenever the skill has one — even if the declared
     * list is empty, which is the correct answer for pure-reasoning skills. Falls back
     * to the body-text heuristic only for legacy skills that predate the declaration.
     */
    private static List<SkillToolRef> resolveSkillTools(Path skillDir, String allContent) {
        var skillFile = skillDir.resolve(SKILL_MD);
        if (Files.exists(skillFile)) {
            var info = SkillLoader.parseSkillFile(skillFile);
            if (info != null && info.toolsDeclared()) {
                var result = new ArrayList<SkillToolRef>();
                for (var name : info.tools()) {
                    var tool = lookupToolByName(name);
                    result.add(new SkillToolRef(
                            name,
                            tool != null && tool.description() != null ? tool.description() : ""
                    ));
                }
                return result;
            }
        }
        // Legacy skill with no declaration — fall back to the body-text heuristic
        return detectTools(allContent);
    }

    private static List<SkillToolRef> detectTools(String content) {
        var detectedTools = new ArrayList<SkillToolRef>();
        var seen = new HashSet<String>();

        scanRegisteredToolNames(content, detectedTools, seen);
        scanToolAliases(content, detectedTools, seen);
        scanImplicitShellUsage(content, detectedTools, seen);

        return detectedTools;
    }

    /** Scan every live tool name from the registry against the body text. */
    private static void scanRegisteredToolNames(String content,
            List<SkillToolRef> detectedTools, Set<String> seen) {
        for (var tool : ToolRegistry.listTools()) {
            if (content.contains(tool.name()) && seen.add(tool.name())) {
                detectedTools.add(new SkillToolRef(tool.name(),
                        tool.description() != null ? tool.description() : ""));
            }
        }
    }

    /** Informal aliases (readFile, shell, writeFile) → map to the canonical tool. */
    private static void scanToolAliases(String content,
            List<SkillToolRef> detectedTools, Set<String> seen) {
        for (var entry : TOOL_ALIASES.entrySet()) {
            if (content.contains(entry.getKey()) && seen.add(entry.getValue())) {
                var canonical = entry.getValue();
                var tool = lookupToolByName(canonical);
                detectedTools.add(new SkillToolRef(canonical,
                        tool != null && tool.description() != null ? tool.description() : ""));
            }
        }
    }

    /** Implicit shell usage — bash/sh code fences. */
    private static void scanImplicitShellUsage(String content,
            List<SkillToolRef> detectedTools, Set<String> seen) {
        if (!seen.add("exec")) return;
        if (!(content.contains("```bash") || content.contains("```sh")
                || content.contains("```shell") || content.contains("run the command")
                || content.contains("execute the command"))) {
            return;
        }
        var tool = lookupToolByName("exec");
        detectedTools.add(new SkillToolRef("exec",
                tool != null && tool.description() != null ? tool.description() : "Shell command execution"));
    }

    private static ToolRegistry.@Nullable Tool lookupToolByName(String name) {
        return ToolRegistry.lookupTool(name);
    }

    private static boolean isTextFile(Path p) {
        return SkillLoader.isTextFile(p.getFileName().toString(), p);
    }

    /** Format a list of scanner violations for user-facing error messages. */
    private static String formatViolations(List<SkillBinaryScanner.Violation> violations) {
        return SkillPromotionService.formatViolations(violations);
    }

    /** DELETE /api/skills/{name} — Delete a global skill. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillStatusResponse.class)))
    @Operation(summary = "Delete a global skill (rejects the built-in skills)")
    @AgentAccess(value = OPERATOR_ONLY, reason = "removes a registry skill every agent installs from")
    public static void delete(String name) {
        var dir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        refuseBuiltIn(dir, "cannot be deleted");
        if (!Files.isDirectory(dir)) notFound();
        deleteSkillDir(dir);
    }

    /** GET /api/agents/{id}/skills — List workspace skills for an agent with enabled status. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = AgentSkillView.class))))
    @Operation(summary = "List an agent's installed skills and their enabled state")
    @AgentAccess(value = OWN_ONLY, reason = "another agent's settings are refused with agent_scope; main reaches every agent's (JF-285)")
    public static void listForAgent(Long id) {
        Agent agent = requireReachableAgent(id);
        renderJSON(gson.toJson(installedSkillsOf(agent)));
    }

    /**
     * GET /api/skills/by-agent — every agent's installed skills in one response, keyed by
     * agent id, each value the shape {@link #listForAgent} returns for one agent.
     *
     * <p>Exists so the skills page can draw its agent rows at full height on first paint;
     * fetched per agent, they expand after paint and shift the list below them.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(type = "object"),
            additionalPropertiesArraySchema = @ArraySchema(schema = @Schema(implementation = AgentSkillView.class))))
    @Operation(summary = "List every agent's installed skills and enabled state, keyed by agent id")
    @AgentAccess(value = OWN_ONLY, reason = "pinned to the caller's own skills; main lists every agent's (JF-285)")
    public static void listByAgent() {
        var byAgent = new LinkedHashMap<String, Object>();
        var scoped = RequestPrincipal.scopedAgentId(null);
        for (var agent : ApiAgentsController.listedAgents()) {
            if (scoped != null && !scoped.equals(agent.id)) continue;
            // An agent whose workspace JClaw refuses has no skill to list; its own page says why, and the others' show.
            var refused = WorkspaceFiles.workspaceRefusal(agent.name) != null;
            byAgent.put(String.valueOf(agent.id), refused ? List.of() : installedSkillsOf(agent));
        }
        renderJSON(gson.toJson(byAgent));
    }

    /** An agent's workspace skills plus their enabled state; absent config reads as enabled. */
    private static List<Map<String, Object>> installedSkillsOf(Agent agent) {
        var agentDir = AgentService.workspacePath(agent.name).resolve(SKILLS_DIR);
        var skills = new ArrayList<SkillLoader.SkillInfo>();
        if (Files.isDirectory(agentDir)) {
            try (var dirs = Files.list(agentDir)) {
                dirs.filter(Files::isDirectory).forEach(dir -> {
                    var skillFile = dir.resolve(SKILL_MD);
                    if (Files.exists(skillFile)) {
                        var info = SkillLoader.parseSkillFile(skillFile);
                        if (info != null) skills.add(info);
                    }
                });
            } catch (IOException _) {
                // An unreadable workspace dir means this agent has no installed
                // skills to report, which is what the empty list already says.
            }
        }

        var configs = AgentSkillConfig.findByAgent(agent);
        var configMap = new HashMap<String, Boolean>();
        for (var c : configs) {
            configMap.put(c.skillName, c.enabled);
        }

        // JF-348: the names (never values) of the required secrets a skill declares and cannot be given; while any
        // is listed the skill is not runnable.
        var owner = WorkspaceFiles.workspaceOwner(agent);
        var provided = SkillSecrets.provided(owner);
        var withheld = SkillLoader.withheldSkills(owner.name).stream().map(SkillLoader.WithheldSkill::folder)
                .collect(Collectors.toUnmodifiableSet());
        return skills.stream().<Map<String, Object>>map(s -> {
            var map = skillToMap(s, false);
            map.put(KEY_ENABLED, configMap.getOrDefault(s.name(), true));
            var folder = s.location() == null ? null : s.location().getParent();
            var missing = folder == null ? List.<String>of() : provided.missing(folder);
            var holders = provided.holdersOf(missing);
            map.put("needsValues", missing);
            map.put("heldBySwitchedOff", SkillSecrets.Holder.switchedOff(holders));
            map.put("heldByNotOffered", SkillSecrets.Holder.notOffered(holders));
            map.put("filledBySignIn", SignInHolder.of(holders));
            map.put("withheld", folder != null && folder.getFileName() != null
                    && withheld.contains(folder.getFileName().toString()));
            return map;
        }).toList();
    }


    /** PUT /api/agents/{id}/skills/{name} — Enable or disable a skill for an agent.
     *  Toggle-only: the skill must already be installed in the agent's workspace
     *  (SKILL.md present under {@code workspace/<agent>/skills/<name>/}). Use
     *  {@code POST .../copy} first to install a global registry skill onto an
     *  agent that doesn't yet have it. */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = SkillToggleRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillToggleResponse.class)))
    @Operation(summary = "Enable or disable an already-installed skill on an agent")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "re-admits a skill's shell-allowlist rows -- privilege escalation")
    public static void updateForAgent(Long id, String name) {

        Agent agent = AgentService.findById(id);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        // The name's spelling only, not resolveSkillName: SkillLoader follows a skill folder that is a link out
        // of the skills folder, so the agent runs that skill and this switch is what turns it off.
        if (!WorkspacePathGuard.isOneSegment(name)) throw notASkillName(name);
        var agentSkillDir = AgentService.workspacePath(agent.name).resolve(SKILLS_DIR).resolve(name);

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has(KEY_ENABLED)) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var enabled = body.get(KEY_ENABLED).getAsBoolean();

        // Guard against the orphan-config failure mode: a caller (LLM,
        // operator, script) calling PUT with enabled=true on a skill that
        // isn't installed in this agent's workspace yet. The endpoint
        // would silently create an AgentSkillConfig row that points at
        // no SKILL.md, SkillLoader wouldn't inject anything, and
        // AgentSkillAllowedTool rows would never be snapshotted — the
        // skill is dead on this agent despite enabled=true in the DB.
        // Only enforce on enable: turning a missing skill off is a no-op
        // we shouldn't reject (lets callers clean up stale configs).
        if (enabled && !Files.exists(agentSkillDir.resolve(SKILL_MD))) {
            ApiResponses.errorWithTemplate(400, ApiResponses.INVALID_REQUEST,
                    ("Skill '%s' is not installed on agent '%s'. "
                    + "Install it first via POST /api/agents/%d/skills/%s/copy "
                    + "(copies the global skill into the agent's workspace, "
                    + "syncs the shell allowlist, and runs a malware scan); "
                    + "then this toggle endpoint can flip it on/off.")
                    .formatted(name, agent.name, id, name),
                    ApiErrorTemplates.skillNotInstalled());
        }

        var stops = enabled ? List.<SkillRemovalStop>of() : stopViews(SkillRemoval.of(agent, name).stopsIfSwitchedOff());
        var config = AgentSkillConfig.findByAgentAndSkill(agent, name);
        if (config == null) {
            config = new AgentSkillConfig();
            config.agent = agent;
            config.skillName = name;
        }
        config.enabled = enabled;
        config.save();
        // The cached scan decides what the agent is offered and what SecretGrants gives a command, so a stale one keeps
        // a switched-off skill's secrets flowing. After the commit: a scan before it would re-cache the old row for 30 s.
        SecretGrants.reconcileAfterCommit(agent);

        renderJSON(gson.toJson(new SkillToggleResponse(name, enabled, "ok", stops)));
    }

    /** POST /api/agents/{id}/skills/{name}/copy — Copy a global skill into the agent's workspace. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillCopyResponse.class)))
    @Operation(summary = "Install (copy) a global skill into an agent's workspace and enable it (use this to add a skill an agent lacks)")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "syncs the skill's shell allowlist onto the agent -- privilege escalation")
    public static void copyToAgent(Long id, String name) {

        Agent agent = AgentService.findById(id);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }

        var globalDir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        if (!Files.isDirectory(globalDir)) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Global skill '%s' not found".formatted(name));
        }

        var toolCheck = SkillPromotionService.validateToolRequirements(agent, name);
        if (!toolCheck.ok()) {
            response.status = 400;
            renderText(toolCheck.message());
        }

        // Malware scan before the copy touches the agent workspace
        var copyViolations = SkillBinaryScanner.scan(globalDir);
        if (!copyViolations.isEmpty()) {
            response.status = 400;
            renderText("Cannot add skill '%s' to agent '%s': malware detected — %s"
                    .formatted(name, agent.name, formatViolations(copyViolations)));
        }

        var agentSkillsDir = AgentService.workspacePath(agent.name).resolve(SKILLS_DIR);
        var targetDir = resolveSkillName(agentSkillsDir, name);
        var replacing = SkillPromotionService.replacesOldCopy(targetDir);

        try {
            SkillPromotionService.copyToAgentWorkspace(agent, name);

            var config = AgentSkillConfig.findByAgentAndSkill(agent, name);
            if (config != null && !config.enabled) {
                config.enabled = true;
                config.save();
                // The copy cleared the cache before this save, so clear it again once the save commits.
                SecretGrants.reconcileAfterCommit(agent);
            }

            renderJSON(gson.toJson(new SkillCopyResponse(name, "ok", replacing)));
        } catch (IOException e) {
            // renderText (not error()) so the frontend's drag-and-drop banner
            // can surface the actual cause — Play's error() returns an HTML
            // error page that the JSON-fetch caller can't parse for messaging.
            response.status = 500;
            renderText("Failed to copy skill: " + e.getMessage());
        }
    }

    /** GET /api/agents/{id}/skills/{name}/update-preview — What a copy from the registry would need and keep. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillUpdatePreview.class)))
    @Operation(summary = "Before an agent's skill is updated from the global registry: the required secrets and settings the new version declares that the agent lacks, and the files of the old copy JClaw keeps outside the skill")
    @AgentAccess(value = OPERATOR_ONLY, reason = "names the files the operator put in an agent's skill, credentials among them")
    public static void updatePreview(Long id, String name) {
        Agent agent = AgentService.findById(id);
        if (agent == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "No agent " + id + ".");
            throw ApiResponses.unreachable();
        }
        var globalDir = resolveSkillName(SkillLoader.globalSkillsPath(), name);
        if (!Files.isDirectory(globalDir)) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Global skill '%s' not found".formatted(name));
        }
        var targetDir = resolveSkillName(AgentService.workspacePath(agent.name).resolve(SKILLS_DIR), name);
        var replacing = SkillPromotionService.replacesOldCopy(targetDir);
        List<String> keeps;
        try {
            keeps = replacing ? KeptSkillFiles.select(targetDir, globalDir) : List.of();
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to read the agent's copy: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
        var provided = SkillSecrets.provided(WorkspaceFiles.workspaceOwner(agent));
        var needs = provided.missing(globalDir);
        var holders = provided.holdersOf(needs);
        renderJSON(gson.toJson(new SkillUpdatePreview(needs, SkillSecrets.Holder.switchedOff(holders),
                SignInHolder.of(holders), keeps)));
    }

    /** GET /api/agents/{id}/skills/{name}/kept — The files kept from the skill's old copies. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = KeptFilesResponse.class)))
    @Operation(summary = "List the files JClaw kept from an agent's skill when an update replaced it: each one's path, size and when it was kept, never its content")
    @AgentAccess(value = OPERATOR_ONLY, reason = "names the files the operator put in an agent's skill, credentials among them")
    public static void listKept(Long id, String name) {
        var owner = requireKeptOwner(id, name);
        var views = new ArrayList<KeptFileView>();
        try {
            for (var kept : KeptSkillFiles.list(owner, name)) {
                views.add(new KeptFileView(kept.id(), kept.path(), kept.size(), kept.keptAt().toString()));
            }
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to list the kept files: " + e.getMessage());
        }
        renderJSON(gson.toJson(new KeptFilesResponse(views)));
    }

    /** DELETE /api/agents/{id}/skills/{name}/kept/{kept} — Delete one kept file. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = KeptFileDeletedResponse.class)))
    @Operation(summary = "Delete a file JClaw kept from an agent's skill when an update replaced it")
    @AgentAccess(value = OPERATOR_ONLY, reason = "deletes a file the operator kept from a skill")
    public static void deleteKept(Long id, String name, String kept) {
        var owner = requireKeptOwner(id, name);
        requireKept(owner, name, kept);
        boolean deleted;
        try {
            deleted = KeptSkillFiles.delete(owner, name, kept);
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to delete the kept file: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
        if (!deleted) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "No kept file '%s' on skill '%s'.".formatted(kept, name));
        }
        renderJSON(gson.toJson(new KeptFileDeletedResponse(true)));
    }

    /** The workspace owner of agent {@code id}, whose kept files a skills route reads; 404 or 400 ends the request. */
    private static Agent requireKeptOwner(Long id, String name) {
        Agent agent = AgentService.findById(id);
        if (agent == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "No agent " + id + ".");
            throw ApiResponses.unreachable();
        }
        if (!WorkspacePathGuard.isOneSegment(name)) throw notASkillName(name);
        return WorkspaceFiles.workspaceOwner(agent);
    }

    /** The kept file {@code id} names on {@code owner}'s {@code skill}: 400 for no kept file's id, 404 for a missing one. */
    static Path requireKept(Agent owner, String skill, String id) {
        if (!KeptSkillFiles.isId(id)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "'%s' is not a kept file's id.".formatted(id));
            throw ApiResponses.unreachable();
        }
        var file = KeptSkillFiles.find(owner, skill, id);
        if (file == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "No kept file '%s' on skill '%s'.".formatted(id, skill));
            throw ApiResponses.unreachable();
        }
        return file;
    }

    /** GET /api/agents/{id}/skills/{name}/files — List files in an agent workspace skill folder. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillFilesResponse.class)))
    @Operation(summary = "List files in an agent workspace skill folder with metadata and detected tool dependencies")
    @AgentAccess(value = OWN_ONLY, reason = "another agent's settings are refused with agent_scope; main reaches every agent's (JF-285)")
    public static void listAgentSkillFiles(Long id, String name) {
        Agent agent = requireReachableAgent(id);
        var dir = resolveSkillName(AgentService.workspacePath(agent.name).resolve(SKILLS_DIR), name);
        if (!Files.isDirectory(dir)) notFound();
        listSkillFilesFrom(dir);
    }

    /** The addressed agent, or the request ends: 404 when it does not exist, 403 when it is another agent (JF-285). */
    private static Agent requireReachableAgent(Long id) {
        Agent agent = AgentService.findById(id);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (!RequestPrincipal.mayReachAgentScopedRow(agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "Agent " + id + " is not the calling agent; only main reaches another agent's settings.");
        }
        return agent;
    }

    /** GET /api/agents/{id}/skills/{name}/files/{filePath} — Read a text file from an agent skill. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillFileContentResponse.class)))
    @Operation(summary = "Read a text file from an agent workspace skill")
    @AgentAccess(value = OWN_ONLY, reason = "another agent's settings are refused with agent_scope; main reaches every agent's (JF-285)")
    public static void readAgentSkillFile(Long id, String name, String filePath) {
        Agent agent = requireReachableAgent(id);
        var dir = resolveSkillName(AgentService.workspacePath(agent.name).resolve(SKILLS_DIR), name);
        readSkillFileFrom(dir, filePath);
    }

    /** GET /api/agents/{id}/skills/{name}/removal — What deleting or switching off an agent's skill would do. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillRemovalPreview.class)))
    @Operation(summary = "Before an agent's skill is deleted or switched off: the secrets and settings it holds and where a delete moves each one, the files in its credentials/ folder, its kept files and saved state, the plan a delete must confirm, and the skills a switch-off would stop")
    @AgentAccess(value = OPERATOR_ONLY, reason = "names the secrets and settings an agent's skills hold")
    public static void removalPreview(Long id, String name) {
        Agent agent = AgentService.findById(id);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        var dir = resolveSkillName(AgentService.workspacePath(agent.name).resolve(SKILLS_DIR), name);
        if (!Files.isDirectory(dir)) notFound();
        renderJSON(gson.toJson(removalView(SkillRemoval.of(agent, name))));
    }

    private static SkillRemovalPreview removalView(SkillRemoval.Impact impact) {
        var secrets = new ArrayList<SkillRemovalValue>();
        var settings = new ArrayList<SkillRemovalValue>();
        for (var v : impact.values()) {
            (v.kind() == SkillRemoval.Kind.SECRET ? secrets : settings).add(new SkillRemovalValue(v.name(), v.movesTo(), v.usedBy()));
        }
        return new SkillRemovalPreview(secrets, settings, impact.savedState(), impact.credentialFiles(), impact.keptFiles(),
                impact.asks(), impact.plan(), stopViews(impact.stopsIfSwitchedOff()));
    }

    private static List<SkillRemovalStop> stopViews(List<SkillRemoval.Stop> stops) {
        return stops.stream().map(stop -> new SkillRemovalStop(stop.skill(), stop.names())).toList();
    }

    /** DELETE /api/agents/{id}/skills/{name}/delete — Delete a skill from an agent's workspace. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillStatusResponse.class)))
    @Operation(summary = "Delete a skill from an agent's workspace and revoke its shell-allowlist grants. A skill that holds secrets, settings, files in its credentials/ folder, kept files or saved state needs ?plan= from its removal preview; each value another skill declares moves to it instead of being deleted")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "deletes any agent's workspace skill and revokes its shell-allowlist grants")
    public static void deleteAgentSkill(Long id, String name, @Nullable String plan) {

        Agent agent = AgentService.findById(id);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        var dir = resolveSkillName(AgentService.workspacePath(agent.name).resolve(SKILLS_DIR), name);
        if (!Files.isDirectory(dir)) notFound();
        var impact = SkillRemoval.of(agent, name);
        // A secret's value cannot be recovered and a move changes another skill, so the operator sees both first.
        if (impact.asks() && !impact.plan().equals(plan)) {
            ApiResponses.errorWithTemplate(409, ApiResponses.CONFLICT, ("Skill '%s' holds secrets, settings, key files or"
                    + " saved state, and what deleting it does was not confirmed or has changed since it was shown: review it"
                    + " again and confirm.").formatted(name), ApiErrorTemplates.skillRemovalUnconfirmed());
        }
        // Revoke the skill's shell-allowlist grants for this agent BEFORE deleting
        // the workspace copy — if the filesystem delete fails halfway we'd rather
        // have a stale directory without grants than the inverse. The revoke is
        // idempotent, so a retry after a transient failure is safe.
        SkillPromotionService.revokeAgentAllowlist(agent, name);
        SkillRemoval.move(agent, name, impact);
        SkillSecrets.deleteForSkill(WorkspaceFiles.workspaceOwner(agent), name);
        SkillSettings.deleteForSkill(WorkspaceFiles.workspaceOwner(agent), name);
        var owner = WorkspaceFiles.workspaceOwner(agent);
        var agentName = agent.name;
        // After the commit, as the secrets' delete: a removal that rolls back keeps the kept files with the secrets.
        Tx.afterCommit(() -> {
            try {
                KeptSkillFiles.deleteForSkill(owner, name);
            } catch (IOException | UncheckedIOException e) {
                EventLogger.warn("skill", agentName, null,
                        "Could not delete the kept files of skill %s: %s".formatted(name, e.getMessage()));
            }
        });
        SecretGrants.reconcileAfterCommit(agent);
        deleteSavedState(AgentService.workspacePath(agent.name), name);
        deleteSkillDir(dir);
    }

    /**
     * POST /api/skills/promote — Promote an agent workspace skill to the global registry.
     * Returns immediately and runs LLM sanitization asynchronously on a virtual thread.
     * The frontend polls the skills list to detect completion.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = SkillPromoteRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillPromoteResponse.class)))
    @Operation(summary = "Promote an agent workspace skill to the global registry (sanitizes asynchronously)")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "lifts an agent-authored skill into the registry every other agent installs from")
    public static void promote() {

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has("agentId") || !body.has(KEY_SKILL_NAME)) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var agentId = body.get("agentId").getAsLong();
        var skillName = body.get(KEY_SKILL_NAME).getAsString();

        Agent agent = AgentService.findById(agentId);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }

        var agentName = agent.name;
        // Route the body-supplied skillName through the same guard every
        // sibling op uses: a path, ../ or absolute name finds no skill (404)
        // here, before any read or the background write. Both the read dir and
        // the global write target below derive from the guard-validated folder
        // name — never the raw body string, which the background job would
        // otherwise resolve against globalSkillsPath() and escape on write.
        var skillDir = WorkspacePathGuard.resolveChild(AgentService.workspacePath(agentName).resolve(SKILLS_DIR), skillName);
        if (skillDir == null || !Files.isDirectory(skillDir) || !Files.exists(skillDir.resolve(SKILL_MD))) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Skill '%s' not found in agent workspace".formatted(skillName));
            throw ApiResponses.unreachable();
        }
        var folderName = skillDir.getFileName().toString();

        // Return immediately — run sanitization in the background. Pass the
        // requesting agent's id so the service can gate promotion on the
        // skill-creator capability (see SkillPromotionService.promoteInBackground).
        var requestingAgentId = agent.id;
        Thread.ofVirtual().name("skill-promote").start(() -> {
            try {
                Tx.run(() -> SkillPromotionService.promoteInBackground(
                        skillDir, folderName, requestingAgentId));
            } catch (Exception e) {
                Logger.error("Background promotion failed for '%s': %s",
                        folderName, e.getMessage());
            }
        });

        renderJSON(gson.toJson(new SkillPromoteResponse("promoting", folderName)));
    }

    /** PUT /api/skills/{name}/rename — Rename a global skill folder. */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = SkillRenameRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SkillRenameResponse.class)))
    @Operation(summary = "Rename a global skill folder (rejects a built-in skill, and a built-in skill's name as the new name)")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "renaming a registry skill re-points every agent that installs it by name")
    public static void rename(String name) {

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has(KEY_NEW_NAME)) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var newName = body.get(KEY_NEW_NAME).getAsString().strip();
        if (newName.isEmpty()) badRequest();

        var globalDir = SkillLoader.globalSkillsPath();
        var sourceDir = resolveSkillName(globalDir, name);
        refuseBuiltIn(sourceDir, "cannot be renamed");
        if (!Files.isDirectory(sourceDir)) notFound();

        var targetDir = resolveSkillName(globalDir, newName);
        refuseBuiltIn(targetDir, "no other skill can take its name");
        if (Files.exists(targetDir)) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "A skill with folder name '%s' already exists".formatted(newName));
        }

        try {
            Files.move(sourceDir, targetDir);
            SkillLoader.clearCache();
            renderJSON(gson.toJson(new SkillRenameResponse(name, newName, "ok")));
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to rename skill: " + e.getMessage());
        }
    }

    // --- Shared helpers for global / agent-workspace skill operations ---

    /** Aggregated file metadata + concatenated text content from a skill dir walk. */
    private record SkillDirWalk(List<Map<String, Object>> files, String allTextContent) {}

    /** Frontmatter fields surfaced alongside the file list. */
    private record SkillMeta(List<String> commands, String author) {
        static SkillMeta empty() { return new SkillMeta(List.of(), ""); }
    }

    /** Walk a skill directory and render files + detected tools as JSON. */
    @SuppressWarnings("java:S2259")
    private static void listSkillFilesFrom(Path dir) {
        try {
            var walked = walkSkillDir(dir);
            var detectedTools = resolveSkillTools(dir, walked.allTextContent());
            var meta = readSkillMeta(dir);

            var result = new HashMap<String, Object>();
            result.put("files", walked.files());
            result.put("tools", detectedTools);
            result.put("commands", meta.commands());
            result.put("author", meta.author());
            renderJSON(gson.toJson(result));
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to list skill files: " + e.getMessage());
        }
    }

    private static SkillDirWalk walkSkillDir(Path dir) throws IOException {
        var allTextContent = new StringBuilder();
        try (var walk = Files.walk(dir)) {
            var files = walk.filter(Files::isRegularFile)
                    .filter(p -> !isIgnoredPath(dir.relativize(p)))
                    .sorted()
                    .map(p -> buildFileEntry(dir, p, allTextContent))
                    .toList();
            return new SkillDirWalk(files, allTextContent.toString());
        }
    }

    private static boolean isIgnoredPath(Path relative) {
        for (var segment : relative) {
            if (IGNORED_PATH_SEGMENTS.contains(segment.toString())) return true;
        }
        return false;
    }

    private static Map<String, Object> buildFileEntry(Path dir, Path p, StringBuilder allTextContent) {
        var rel = dir.relativize(p).toString();
        var map = new HashMap<String, Object>();
        map.put("path", rel);
        map.put("name", p.getFileName().toString());
        try { map.put("size", Files.size(p)); } catch (IOException _) { map.put("size", 0); }
        var text = isTextFile(p);
        map.put("isText", text);
        if (text) {
            try {
                var content = Files.readString(p);
                allTextContent.append(content).append("\n");
                if (countsTowardContext(rel)) {
                    map.put("chars", content.length());
                    map.put("estimatedTokens", TokenUsageEstimator.estimateText(null, content).tokens());
                }
            } catch (IOException _) { /* skip unreadable */ }
        }
        return map;
    }

    /** The files an agent reads into its conversation: SKILL.md and its references, sized on the skill page. */
    private static boolean countsTowardContext(String relativePath) {
        var path = relativePath.replace('\\', '/');
        return SKILL_MD.equals(path) || (path.startsWith("references/") && path.endsWith(".md"));
    }

    /**
     * Shell commands declared in the SKILL.md frontmatter — the set
     * this skill will contribute to an installing agent's allowlist.
     * Surfaced here so the detail page can render a "Commands" pill row.
     */
    private static SkillMeta readSkillMeta(Path dir) {
        var skillMd = dir.resolve(SKILL_MD);
        if (!Files.exists(skillMd)) return SkillMeta.empty();
        var info = SkillLoader.parseSkillFile(skillMd);
        if (info == null) return SkillMeta.empty();
        var commands = info.commands() != null ? info.commands() : List.<String>of();
        var author = info.author() != null ? info.author() : "";
        return new SkillMeta(commands, author);
    }

    /** Read a single file from a skill directory, with path-traversal protection. */
    @SuppressWarnings("java:S2259")
    private static void readSkillFileFrom(Path dir, String filePath) {
        Path target;
        try {
            target = WorkspacePathGuard.acquireContained(dir, filePath);
        } catch (SecurityException _) {
            ApiResponses.error(403, ApiResponses.FORBIDDEN, "Path escapes skill directory");
            return;  // javac definite-assignment: target is unassigned on this catch path
        }
        if (!Files.exists(target)) notFound();

        String content;
        try {
            content = Files.readString(target);
            if (isCredentialFile(dir, target)) content = maskCredential(target, content);
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to read file: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
        renderJSON(gson.toJson(new SkillFileContentResponse(filePath, content)));
    }

    /**
     * True for a file under the skill's {@code credentials/}, by its canonical path, so a symlink or a
     * case variant of the folder (macOS) reaches the same answer. A workspace skill keeps real values
     * there, and both file reads are open to every agent.
     */
    private static boolean isCredentialFile(Path dir, Path canonicalTarget) throws IOException {
        var relative = dir.toRealPath().relativize(canonicalTarget);
        return relative.getNameCount() > 1 && relative.getName(0).toString().equalsIgnoreCase(CREDENTIALS_DIR);
    }

    /** A JSON credential keeps its keys, as promotion and export keep them; anything else shows no content. */
    private static String maskCredential(Path file, String content) {
        return file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")
                ? SkillPromotionService.stripCredentialsJson(content)
                : "[CREDENTIAL]";
    }

    /**
     * Delete what a skill saved for its next run (JF-357), only when both {@code skill-state/} and its folder are real
     * directories inside the workspace. The agent writes its workspace, links included, so either could lead
     * anywhere, and a delete that followed one would remove whatever it points at.
     */
    private static void deleteSavedState(Path workspace, String name) {
        if (!WorkspacePathGuard.isOneSegment(name)) return;
        var root = workspace.resolve(WorkspacePathGuard.SKILL_STATE_DIR);
        var state = root.resolve(name);
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(state) || !Files.isDirectory(state, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path real;
        try {
            real = state.toRealPath();
        } catch (IOException _) {
            return;
        }
        var contained = WorkspacePathGuard.resolveContained(workspace, WorkspacePathGuard.SKILL_STATE_DIR + "/" + name);
        if (!real.equals(contained)) return;
        try {
            SkillPromotionService.deleteRecursive(state);
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to delete the skill's saved state: " + e.getMessage());
        }
    }

    /** Recursively delete a skill directory and clear the loader cache. */
    @SuppressWarnings("java:S2259")
    private static void deleteSkillDir(Path dir) {
        try {
            SkillPromotionService.deleteRecursive(dir);
            SkillLoader.clearCache();
            ApiResponses.ok();
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to delete skill: " + e.getMessage());
        }
    }

    // --- Helpers ---

    /**
     * The folder {@code name} names directly inside {@code root}; any other name ends the request with a 400.
     * {@code .} or a path such as {@code skill/credentials} would address the skills folder itself or the inside
     * of a skill, where {@link #isCredentialFile} and the routes that list, move and delete judge the wrong folder.
     */
    @SuppressWarnings("java:S2259")
    private static Path resolveSkillName(Path root, String name) {
        var resolved = WorkspacePathGuard.resolveChild(root, name);
        if (resolved == null) throw notASkillName(name);
        return resolved;
    }

    /**
     * Ends the request with a 403 when {@code dir}, a library folder from {@link #resolveSkillName}, is a built-in
     * skill's. The folder the name resolves to, not the name: a link to it or a case variant (macOS) is the same skill.
     */
    private static void refuseBuiltIn(Path dir, String refusal) {
        var folder = dir.getFileName().toString();
        if (BuiltInSkills.isBuiltIn(folder)) {
            ApiResponses.error(403, ApiResponses.FORBIDDEN, "The %s skill is a built-in skill and %s.".formatted(folder, refusal));
        }
    }

    /** Ends the request with the 400 a skills route gives a name that is not one folder of its skills folder. */
    private static AssertionError notASkillName(String name) {
        ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                "'%s' is not a skill name: pass the skill's folder name, not a path.".formatted(name));
        return ApiResponses.unreachable();
    }

    /** A library skill's row, with {@code oldFormat} when converting it would change more than clutter. */
    private static HashMap<String, Object> librarySkillToMap(SkillLoader.SkillInfo s, Path dir) {
        var map = skillToMap(s, true);
        map.put("oldFormat", SkillVaultConverter.isOldFormat(dir));
        return map;
    }

    private static HashMap<String, Object> skillToMap(SkillLoader.SkillInfo s, boolean isGlobal) {
        var map = new HashMap<String, Object>();
        map.put("name", s.name());
        map.put(KEY_DESCRIPTION, s.description());
        map.put("isGlobal", isGlobal);
        map.put("location", s.location() != null ? s.location().toString() : "");
        map.put("tools", s.tools() != null ? s.tools() : List.of());
        map.put("commands", s.commands() != null ? s.commands() : List.of());
        map.put("author", s.author() != null ? s.author() : "");
        map.put("icon", s.icon() != null ? s.icon() : "");
        map.put("version", s.version() != null ? s.version() : "0.0.0");
        // Folder name = parent directory name of the SKILL.md file
        if (s.location() != null && s.location().getParent() != null) {
            map.put("folderName", s.location().getParent().getFileName().toString());
        } else {
            map.put("folderName", s.name());
        }
        return map;
    }

}
