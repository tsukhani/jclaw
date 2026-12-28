package agents;

import models.Agent;
import models.AgentSkillConfig;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.cache.Cache;
import play.cache.CacheConfig;
import play.cache.Caches;
import services.AgentService;
import services.EventLogger;
import services.SkillSecrets;
import services.SkillVaultConverter;
import services.Tx;
import services.WorkspaceFiles;
import utils.OwnFolders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Scans global skills/ and workspace/{agent}/skills/ directories,
 * filters by per-agent permissions, and provides skill metadata for system prompt injection.
 */
public class SkillLoader {

    /**
     * Metadata describing a discovered skill on disk.
     *
     * @param name          skill name (from the {@code name:} frontmatter key or
     *                      the SKILL.md directory name).
     * @param description   short prose description (from {@code description:}).
     * @param location      absolute path to the SKILL.md file on disk.
     * @param tools         JClaw tool names this skill consumes (exec, filesystem,
     *                      browser, …). See {@code commands} below for the
     *                      shell-allowlist counterpart.
     * @param toolsDeclared true when the frontmatter declares its tools ({@code jclaw-tools}, or
     *                      the earlier layout's {@code tools:}), even as none. false means the skill predates the
     *                      declaration system and callers should fall back to heuristics.
     * @param version       semver string from the frontmatter's {@code version}, or {@code "0.0.0"}
     *                      if it declares none.
     * @param commands      shell-allowlist contributions declared by this skill — typically the
     *                      basenames of executables bundled under the skill's {@code tools/}
     *                      directory. Distinct from {@code tools}: {@code tools} names the
     *                      JClaw tools the skill consumes (exec, filesystem, browser...),
     *                      while {@code commands} names shell binaries the skill provides.
     *                      Blessed at promotion time and snapshotted per-agent at install time;
     *                      feeds the ShellExecTool allowlist union. Empty/null when the skill
     *                      declares no executables.
     * @param author        name of the agent that authored the skill, from the frontmatter's
     *                      {@code author}. Empty string when the skill predates the field
     *                      (caller should render no attribution rather than guessing).
     * @param icon           icon identifier from the frontmatter's {@code jclaw-icon} (rendered
     *                      next to the skill in the UI). Empty string when unset.
     * @param mcpServers    JCLAW-281: MCP server dependencies declared in the frontmatter's
     *                      {@code jclaw-mcp-servers}. A skill that uses Jira via
     *                      the {@code jira-confluence} MCP server declares
     *                      {@code jclaw-mcp-servers: jira-confluence} once instead of listing
     *                      every Jira action by name in {@code tools}. Empty when the skill
     *                      predates the field or doesn't need any MCP server.
     */
    public record SkillInfo(String name, String description, Path location,
                            List<String> tools, boolean toolsDeclared, String version,
                            List<String> commands, String author, String icon,
                            List<String> mcpServers) {
        public SkillInfo(String name, String description, Path location) {
            this(name, description, location, List.of(), false, DEFAULT_SKILL_VERSION, List.of(), "", "", List.of());
        }

        /** Backwards-compatible 6-arg constructor predating the {@code commands}/{@code author}/{@code icon}/{@code mcpServers} fields. */
        public SkillInfo(String name, String description, Path location,
                         List<String> tools, boolean toolsDeclared, String version) {
            this(name, description, location, tools, toolsDeclared, version, List.of(), "", "", List.of());
        }
    }

    /** Emoji substituted in user-visible skill listings when a SKILL.md declares no icon. */
    public static final String DEFAULT_SKILL_ICON = "🎯";

    /** Per-skill markdown manifest filename — the metadata + instructions file at the root of each skill directory. */
    private static final String SKILL_MD_FILENAME = "SKILL.md";
    /** Default semver returned for a skill that declares no version. */
    private static final String DEFAULT_SKILL_VERSION = "0.0.0";
    /** Shared value for the skills cache name, the EventLogger category, the workspace/global subdirectory name, and the config-property default. */
    private static final String SKILLS = "skills";
    /** YAML key (also used as the {@code <tools>} XML wrapper) listing JClaw tools a skill consumes. */
    private static final String KEY_TOOLS = "tools";
    /** YAML key holding the skill's human-readable description. */
    private static final String KEY_DESCRIPTION = "description";
    /** YAML key holding the skill's semver version. */
    private static final String KEY_VERSION = "version";
    /** YAML key listing shell binaries the skill provides. */
    private static final String KEY_COMMANDS = "commands";
    /** YAML key naming the skill's author. */
    private static final String KEY_AUTHOR = "author";
    /** YAML key holding the skill's display emoji. */
    private static final String KEY_ICON = "icon";
    /** YAML key (JCLAW-281) listing MCP server dependencies the skill needs. */
    private static final String KEY_MCP_SERVERS = "mcp_servers";

    /** Compare two semver strings. Delegates to {@link SkillVersionManager}. */
    public static int compareVersions(String a, String b) {
        return SkillVersionManager.compareVersions(a, b);
    }

    /** Parse "X.Y.Z" into int[3]. Delegates to {@link SkillVersionManager}. */
    public static int[] parseVersion(String v) {
        return SkillVersionManager.parseVersion(v);
    }

    /** Bump the patch component. Delegates to {@link SkillVersionManager}. */
    public static String bumpPatch(String v) {
        return SkillVersionManager.bumpPatch(v);
    }

    /**
     * A skill installed, switched on and with its tools that the agent is not offered, because a required secret or
     * setting it declares has no value it can be given (JF-348, JF-357): its folder and those names, never a value.
     */
    public record WithheldSkill(SkillInfo skill, String folder, List<Need> needs) {}

    /** A name a withheld skill needs; {@code holder} is the agent's other skill that holds it, or null when none does. */
    public record Need(String name, SkillSecrets.@Nullable Holder holder) {}

    /** What one scan offers an agent and what it withholds for a missing value, read together. */
    public record Scan(List<SkillInfo> offered, List<WithheldSkill> withheld) {}

    /**
     * One agent's scan: the skills it is offered, those withheld for a missing value, and the folders of those
     * installed, switched on and with their tools, whether or not their own secrets are complete. {@code generation}
     * is {@link #clearCache}'s count when the scan began.
     */
    private record Loaded(List<SkillInfo> offered, List<WithheldSkill> withheld, Set<String> enabledFolders,
                          long generation) {}

    /**
     * An agent's scan is kept for the folder it read, so none outlives JClaw's answer on the workspace: {@code workspace} is
     * null, and {@code refusal} says why, where JClaw refuses it.
     */
    private record ScanKey(String agentName, @Nullable Path workspace, @Nullable String refusal) {
        static ScanKey of(String agentName) {
            try {
                return new ScanKey(agentName, WorkspaceFiles.workspacePath(agentName), null);
            } catch (WorkspaceFiles.WorkspaceRefusedException e) {
                return new ScanKey(agentName, null, e.getMessage());
            }
        }
    }

    private static final Cache<ScanKey, Loaded> skillCache = Caches.named(
            SKILLS,
            CacheConfig.newBuilder()
                    .expireAfterWrite(Duration.ofSeconds(30))
                    .maximumSize(100)
                    .build());

    private static final int MAX_SKILLS = 150;
    private static final int MAX_SKILLS_CHARS = 30_000;

    private static final AtomicLong GENERATION = new AtomicLong();
    private static final int STALE_RETRIES = 3;
    private static final ScopedValue<Runnable> AFTER_SCAN_READ_FOR_TEST = ScopedValue.newInstance();

    /**
     * Every read after this rescans. A count rather than an eviction: an eviction misses a scan already running, which
     * then stores what it read before, and can block until that scan ends.
     */
    public static void clearCache() {
        GENERATION.incrementAndGet();
    }

    /** How many times {@link #clearCache} has run, so a cache kept beside this one can tell it was cleared. */
    public static long generation() {
        return GENERATION.get();
    }

    /**
     * Run {@code body} with {@code afterRead} run by each scan it starts, once the scan has read the config and before
     * its result is stored, so a test can change and clear what a running scan read.
     */
    public static <T> T callWithScanHookForTest(Runnable afterRead, Supplier<T> body) {
        return ScopedValue.where(AFTER_SCAN_READ_FOR_TEST, afterRead).call(body::get);
    }

    /**
     * Remove AgentSkillConfig records that reference skills no longer on disk.
     * Called at startup to sync DB with the actual skills/ directory.
     */
    public static void syncSkillConfigs() {
        var existingSkills = new HashSet<String>();
        collectSkillNamesUnder(globalSkillsPath(), existingSkills);
        collectWorkspaceSkillNames(AgentService.workspaceRoot(), existingSkills);
        removeOrphanedSkillConfigs(existingSkills);
    }

    /**
     * Add the {@code name()} of every {@code SKILL.md}-bearing immediate
     * subdirectory under {@code dir} to {@code out}. No-op when {@code dir}
     * isn't a directory.
     */
    private static void collectSkillNamesUnder(Path dir, HashSet<String> out) {
        if (!Files.isDirectory(dir)) return;
        try (var dirs = Files.list(dir)) {
            dirs.filter(Files::isDirectory).forEach(d -> {
                var skillFile = d.resolve(SKILL_MD_FILENAME);
                if (Files.exists(skillFile)) {
                    var info = parseSkillFile(skillFile);
                    if (info != null) out.add(info.name());
                }
            });
        } catch (IOException e) {
            EventLogger.warn(SKILLS, "Failed to scan skills directory %s: %s"
                    .formatted(dir, e.getMessage()));
        }
    }

    /**
     * Walk {@code workspaceRoot}'s agent directories and collect skill
     * names from each agent's {@code skills/} subdirectory.
     */
    private static void collectWorkspaceSkillNames(Path workspaceRoot, HashSet<String> out) {
        if (!Files.isDirectory(workspaceRoot)) return;
        try (var agents = Files.list(workspaceRoot)) {
            agents.filter(Files::isDirectory).forEach(agentDir ->
                    collectSkillNamesUnder(agentDir.resolve(SKILLS), out));
        } catch (IOException e) {
            EventLogger.warn(SKILLS, "Failed to scan workspace root %s: %s"
                    .formatted(workspaceRoot, e.getMessage()));
        }
    }

    /** Delete every {@link AgentSkillConfig} whose skill no longer exists on disk. */
    private static void removeOrphanedSkillConfigs(HashSet<String> existingSkills) {
        Tx.run(() -> {
            List<AgentSkillConfig> allConfigs = AgentSkillConfig.findAll();
            int removed = 0;
            for (var config : allConfigs) {
                if (!existingSkills.contains(config.skillName)) {
                    config.delete();
                    removed++;
                }
            }
            if (removed > 0) {
                EventLogger.info(SKILLS, "Removed %d orphaned skill config(s) for deleted skills".formatted(removed));
            }
        });
    }

    public static List<SkillInfo> loadSkills(String agentName) {
        return loaded(agentName).offered();
    }

    /**
     * The folders of the agent's skills that are installed, switched on and have their tools, whether or not their
     * own secrets are complete. A command is given only the secrets these hold (JF-326), so only these can provide
     * a secret another skill declares (JF-348).
     */
    public static Set<String> enabledSkillFolders(String agentName) {
        return loaded(agentName).enabledFolders();
    }

    /**
     * The agent's skills that are switched on and have their tools but are not offered, because a value they need is
     * not set (JF-327), in the order {@link #loadSkills} lists skills. A subagent's are judged by its owner's
     * secrets and switches, where the values live.
     */
    public static List<WithheldSkill> withheldSkills(String agentName) {
        return loaded(agentName).withheld();
    }

    /** {@link #loadSkills} and {@link #withheldSkills} from one scan, so a clear between two reads cannot split them. */
    public static Scan scan(String agentName) {
        var loaded = loaded(agentName);
        return new Scan(loaded.offered(), loaded.withheld());
    }

    /**
     * The cached scan, unless it began before the latest {@link #clearCache}, when it may hold what that cleared;
     * after a few clears in a row, a scan of its own, not cached.
     */
    private static Loaded loaded(String agentName) {
        var key = ScanKey.of(agentName);
        var loaded = skillCache.get(key, SkillLoader::loadFromDisk);
        for (int retry = 0; retry < STALE_RETRIES && loaded.generation() != GENERATION.get(); retry++) {
            // Play's Cache has no conditional remove: check first, so a fresh scan another reader stored stays.
            if (skillCache.getIfPresent(key) == loaded) skillCache.invalidate(key);
            loaded = skillCache.get(key, SkillLoader::loadFromDisk);
        }
        return loaded.generation() == GENERATION.get() ? loaded : loadFromDisk(key);
    }

    private static Loaded loadFromDisk(ScanKey key) {
        long began = GENERATION.get();
        var agentName = key.agentName();
        var workspace = key.workspace();
        if (workspace == null) {
            // A turn's prompt reads this, and the agent can answer without its skills.
            EventLogger.warn(SKILLS, agentName, null, "The agent answers without its skills and files: " + key.refusal());
            return new Loaded(List.of(), List.of(), Set.of(), began);
        }
        var enabled = enabledSkillsFromDisk(agentName, workspace);
        var folders = folderNames(enabled);
        var offered = new ArrayList<>(enabled);
        var withheld = withholdSkillsMissingValues(offered, agentName, workspace, folders);
        if (AFTER_SCAN_READ_FOR_TEST.isBound()) AFTER_SCAN_READ_FOR_TEST.get().run();
        return new Loaded(List.copyOf(offered), withheld, folders, began);
    }

    private static Set<String> folderNames(List<SkillInfo> skills) {
        var out = new LinkedHashSet<String>();
        for (var s : skills) {
            var folder = s.location() == null ? null : s.location().getParent();
            if (folder != null && folder.getFileName() != null) out.add(folder.getFileName().toString());
        }
        return Collections.unmodifiableSet(out);
    }

    /**
     * JF-348: a skill whose SKILL.md declares a required secret it cannot be given is not runnable, so the agent
     * is not offered it: this removes each such skill from {@code skills} and returns them. A subagent works in its
     * owner's workspace with its owner's secrets, so the owner's switched-on skills are the ones that provide them.
     */
    private static List<WithheldSkill> withholdSkillsMissingValues(List<SkillInfo> skills, String agentName,
                                                                   Path workspace, Set<String> enabledFolders) {
        return Tx.run(() -> {
            var agent = Agent.findByName(agentName);
            if (agent == null) return List.<WithheldSkill>of();
            var owner = WorkspaceFiles.workspaceOwner(agent);
            var provided = SkillSecrets.provided(owner, () -> owner.name.equals(agent.name)
                    ? enabledFolders
                    : folderNames(enabledSkillsFromDisk(owner.name, workspace)));
            var withheld = new ArrayList<WithheldSkill>();
            skills.removeIf(s -> {
                var w = withheldForMissingValues(s, provided, workspace, agentName);
                if (w != null) withheld.add(w);
                return w != null;
            });
            return List.copyOf(withheld);
        });
    }

    private static @Nullable WithheldSkill withheldForMissingValues(SkillInfo s, SkillSecrets.Provided provided,
                                                                     Path workspace, String agentName) {
        var folder = s.location() == null ? null : workspace.resolve(s.location()).getParent();
        if (folder == null || folder.getFileName() == null) return null;
        var missing = provided.missing(folder);
        if (missing.isEmpty()) return null;
        EventLogger.warn(SKILLS, "Excluding skill '%s' from agent '%s': missing values %s"
                .formatted(s.name(), agentName, missing));
        var holders = provided.holdersOf(missing);
        var needs = missing.stream().map(name -> new Need(name, holders.get(name))).toList();
        return new WithheldSkill(s, folder.getFileName().toString(), needs);
    }

    private static List<SkillInfo> enabledSkillsFromDisk(String agentName, Path workspaceDir) {
        var allSkills = new ArrayList<SkillInfo>();

        // Only scan agent workspace skills — global skills must be explicitly copied to agents
        var agentDir = workspaceDir.resolve(SKILLS);
        scanSkillsDirectory(agentDir, allSkills);

        relativizeSkillLocations(allSkills, workspaceDir);
        applyAgentPermissionFilters(allSkills, agentName);
        if (!"main".equalsIgnoreCase(agentName)) {
            filterOutdatedSkillCreator(allSkills, agentName);
        }

        // Sort by name for deterministic ordering — the skills block is part of the
        // LLM prompt prefix, and filesystem iteration order is not stable.
        return allSkills.stream()
                .sorted(Comparator.comparing(SkillInfo::name))
                .limit(MAX_SKILLS)
                .toList();
    }

    /**
     * Make locations relative to the agent's workspace (readFile tool
     * resolves relative to workspace). Preserves every field on the
     * record — earlier truncated constructors silently defaulted later
     * fields to empty, which is how JCLAW-71's icon field leaked back
     * to "" after parsing.
     */
    private static void relativizeSkillLocations(List<SkillInfo> allSkills, Path workspaceDir) {
        allSkills.replaceAll(s -> {
            if (s.location() != null && s.location().startsWith(workspaceDir)) {
                return new SkillInfo(s.name(), s.description(), workspaceDir.relativize(s.location()),
                        s.tools(), s.toolsDeclared(), s.version(),
                        s.commands(), s.author(), s.icon(), s.mcpServers());
            }
            return s;
        });
    }

    /**
     * Filter by permissions + validate tool requirements (JPA access —
     * may be called from tool execution outside a request thread, so
     * wrap in a Tx).
     */
    private static void applyAgentPermissionFilters(List<SkillInfo> allSkills, String agentName) {
        Tx.run(() -> {
            var agent = Agent.findByName(agentName);
            if (agent == null) return;

            var disabledSkills = AgentSkillConfig.findByAgent(agent).stream()
                    .filter(c -> !c.enabled).map(c -> c.skillName).collect(Collectors.toUnmodifiableSet());
            if (!disabledSkills.isEmpty()) {
                allSkills.removeIf(s -> disabledSkills.contains(s.name()));
            }

            // Defense-in-depth: exclude any skill whose declared tools are not all available to this agent
            // (catches skills authored outside the drag-drop API flow, e.g. by skill-creator writing files
            // directly).
            var disabledTools = ToolRegistry.loadDisabledTools(agent);
            allSkills.removeIf(s -> skillMissingTools(s, disabledTools, agentName));
        });
    }

    /**
     * True when the skill declares tool requirements that aren't all
     * available to {@code agentName} — used as the {@code removeIf}
     * predicate by {@link #applyAgentPermissionFilters}.
     */
    private static boolean skillMissingTools(SkillInfo s, Set<String> disabledTools, String agentName) {
        if (s.tools() == null || s.tools().isEmpty()) return false;
        var result = ToolCatalog.validateSkillTools(disabledTools, s.tools());
        if (!result.isOk()) {
            EventLogger.warn(SKILLS, "Excluding skill '%s' from agent '%s': missing tools %s"
                    .formatted(s.name(), agentName, result.missing()));
            return true;
        }
        return false;
    }

    /**
     * Non-main agents may not use an out-of-date skill-creator. If the
     * global skill-creator exists and is newer than this agent's
     * workspace copy, hide the workspace copy from
     * {@code <available_skills>} so the LLM cannot invoke it. The user
     * must explicitly update by dragging skill-creator from the global
     * registry onto the agent card.
     */
    private static void filterOutdatedSkillCreator(List<SkillInfo> allSkills, String agentName) {
        var globalSkillCreatorPath = globalSkillsPath().resolve("skill-creator").resolve(SKILL_MD_FILENAME);
        if (!Files.exists(globalSkillCreatorPath)) return;
        var globalSkillCreator = parseSkillFile(globalSkillCreatorPath);
        if (globalSkillCreator == null) return;
        var globalVersion = globalSkillCreator.version();
        allSkills.removeIf(s -> {
            if (!"skill-creator".equals(s.name())) return false;
            if (compareVersions(s.version(), globalVersion) < 0) {
                EventLogger.warn(SKILLS,
                        "Excluding out-of-date skill-creator for agent '%s': workspace v%s < global v%s (drag skill-creator from global to update)"
                                .formatted(agentName, s.version(), globalVersion));
                return true;
            }
            return false;
        });
    }

    private static void scanSkillsDirectory(Path skillsDir, List<SkillInfo> skills) {
        if (!Files.isDirectory(skillsDir)) return;
        try (var dirs = Files.list(skillsDir)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                var skillFile = dir.resolve(SKILL_MD_FILENAME);
                if (Files.exists(skillFile)) {
                    var info = parseSkillFile(skillFile);
                    if (info != null) {
                        skills.add(info);
                    }
                }
            });
        } catch (IOException e) {
            EventLogger.warn("agent", "Failed to scan skills directory %s: %s"
                    .formatted(skillsDir, e.getMessage()));
        }
    }

    /** The shared skills folder, where {@link OwnFolders} found it. */
    public static Path globalSkillsPath() {
        return OwnFolders.at(globalSkillsPathAsNamed());
    }

    public static Path globalSkillsPathAsNamed() {
        return Path.of(Play.configuration.getProperty("jclaw.skills.path", SKILLS)).normalize();
    }

    /**
     * Format skills as XML for injection into system prompt. {@code withLocation} writes each
     * entry's workspace path, which only the {@code filesystem} tool can open.
     */
    public static String formatSkillsXml(List<SkillInfo> skills, boolean withLocation) {
        if (skills.isEmpty()) return "";

        var sb = new StringBuilder();
        sb.append("<available_skills>\n");

        int totalChars = 0;

        for (var skill : skills) {
            var entry = formatSkillEntry(skill, true, withLocation);
            if (totalChars + entry.length() > MAX_SKILLS_CHARS) {
                sb.setLength(0);
                sb.append("<available_skills>\n");
                totalChars = 0;
                for (var s : skills) {
                    var compactEntry = formatSkillEntry(s, false, withLocation);
                    if (totalChars + compactEntry.length() > MAX_SKILLS_CHARS) break;
                    sb.append(compactEntry);
                    totalChars += compactEntry.length();
                }
                break;
            }
            sb.append(entry);
            totalChars += entry.length();
        }

        sb.append("</available_skills>");
        return sb.toString();
    }

    /** Heading of the block {@link #formatWithheldSkills} writes. */
    public static final String WITHHELD_HEADING = "## Skills Not Offered";
    private static final int MAX_WITHHELD_CHARS = 2_000;
    private static final Pattern UNPRINTABLE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    /**
     * The block naming {@code withheld} for the turn's trailing message (JF-327), or "" when the list is empty: each
     * skill's folder, the names it needs and where each is set, up to {@value #MAX_WITHHELD_CHARS} characters and
     * then how many more. Names only, never a value, a host or a description.
     */
    public static String formatWithheldSkills(List<WithheldSkill> withheld) {
        if (withheld.isEmpty()) return "";
        var line = new StringBuilder("These installed skills are not offered until a value they need is set.");
        int shown = 0;
        for (var w : withheld) {
            var sentences = withheldSentences(w);
            if (line.length() + sentences.length() > MAX_WITHHELD_CHARS) break;
            line.append(sentences);
            shown++;
        }
        if (shown < withheld.size()) line.append(" And %d more.".formatted(withheld.size() - shown));
        // A folder name is whatever the disk allows, so it must not open a section of its own on every later turn.
        return "\n" + WITHHELD_HEADING + "\n" + PromptFenceScrubber.scrubForInjection(line.toString(), "withheld skills")
                + "\n";
    }

    private static String withheldSentences(WithheldSkill w) {
        var folder = printable(w.folder());
        var toAdd = new ArrayList<String>();
        var byHolder = new LinkedHashMap<SkillSecrets.Holder, List<String>>();
        for (var need : w.needs()) {
            var holder = need.holder();
            if (holder == null) toAdd.add(printable(need.name()));
            else byHolder.computeIfAbsent(holder, _ -> new ArrayList<>()).add(printable(need.name()));
        }
        var out = new StringBuilder();
        if (!toAdd.isEmpty()) {
            out.append(" %s needs %s: add %s in the skill's Secrets panel on the Skills page."
                    .formatted(folder, String.join(", ", toAdd), toAdd.size() == 1 ? "it" : "them"));
        }
        // A name is used once on an agent, so a value another skill holds cannot be added again.
        for (var held : byHolder.entrySet()) {
            var skill = printable(held.getKey().skill());
            var names = String.join(", ", held.getValue());
            var them = held.getValue().size() == 1 ? "it" : "them";
            if (held.getKey().filledBySignIn()) {
                if (held.getKey().switchedOff()) {
                    out.append((" %s needs %s, filled by %s's sign-in, and %s is switched off: switch %s on so its"
                            + " sign-in can fill %s.").formatted(folder, names, skill, skill, skill, them));
                } else if (!held.getKey().offered()) {
                    // Not offered for a tool that is off or for a value of its own: either way its sign-in cannot run.
                    out.append((" %s needs %s, filled by %s's sign-in, and %s is not offered right now: once it is,"
                            + " its sign-in can fill %s.").formatted(folder, names, skill, skill, them));
                } else {
                    out.append(" %s needs %s, filled by %s's sign-in, which has not run yet: once it has, %s can use %s."
                            .formatted(folder, names, skill, folder, them));
                }
                continue;
            }
            out.append(held.getKey().switchedOff()
                    ? " %s needs %s, set in %s, which is switched off: switch %s on so %s can use %s."
                            .formatted(folder, names, skill, skill, folder, them)
                    : (" %s needs %s, set in %s, which is not offered right now (a tool it needs is off): switch that"
                            + " tool on so %s can use %s.").formatted(folder, names, skill, folder, them));
        }
        return out.toString();
    }

    private static String printable(String name) {
        return UNPRINTABLE.matcher(name).replaceAll("");
    }

    /** How the turn's tools let the agent open a listed skill's SKILL.md (JF-146). */
    public enum SkillAccess {
        /** The {@code filesystem} tool's readFile, at each entry's {@code <location>}. */
        FILESYSTEM,
        /** The {@code skill_read} tool, by the skill's name. */
        SKILL_READ,
        /** Neither tool: the agent works from the descriptions. */
        NONE;

        /** Read off the same disabled set the Tool Catalog is filtered by. */
        public static SkillAccess of(Set<String> disabledTools) {
            if (!disabledTools.contains("filesystem")) return FILESYSTEM;
            return disabledTools.contains("skill_read") ? NONE : SKILL_READ;
        }

        /** Only readFile takes a path, so only then does an entry carry one. */
        public boolean showsLocation() {
            return this == FILESYSTEM;
        }
    }

    private static final String SKILLS_HEADING = """
            ## Skills (mandatory)
            Before replying: scan <available_skills> <description> entries.
            """;
    private static final String CHOOSING_A_SKILL = """
            - If platform-specific variants exist (e.g., mac vs linux): select the variant matching the current platform from the Environment section.
            - If the request involves multiple skills: select the skill matching the primary action (the first or most important verb), not secondary follow-up actions.
            - Match by intent, not exact wording. A skill applies when the goal falls within the skill's domain, even if the description includes details the request did not mention. Example: a request to "recommend a restaurant" matches a skill described as "restaurants in City X" — the skill's specifics are implementation details, not prerequisites.
            """;
    private static final String SKILL_AUTHORING = """
            - **Skill authoring is always routed through skill-creator.** If you're asked to create, update, modify, edit, rename, refactor, fix, or change a skill (anything under `skills/<name>/`), the applicable skill is `skill-creator` — regardless of whether it's mentioned by name. Read `skill-creator`'s SKILL.md first and follow its workflow. Never edit files under `skills/<name>/` directly via the filesystem tool without going through skill-creator.
            """;
    private static final String LISTING_SKILLS_AND_TOOLS = """
            - **When you're asked what skills you have:** render a markdown table with header `| Skill | Description |`, one row per skill, where the Skill cell is `<icon> **<name>**` (icon from `<available_skills>` `<icon>` element) and the Description cell is the skill's `<description>`.
            - **When you're asked what tools you have:** present them grouped by the `###` category headings in the Tool Catalog (System / Files / Web / Utilities), each category followed by its own `| Tool | Purpose |` markdown table. Do not mention tools that are not in the Tool Catalog — those are internal and should stay hidden from your answer.
            """;
    private static final String CHOOSE_BEFORE_READING = """
            - If multiple could apply: choose the most specific one, then read/follow it.
            """;
    private static final String READ_NONE_UNLESS_ONE_APPLIES = """
            - If none clearly apply: do not read any SKILL.md.
            """;
    private static final String READ_ONE_SKILL = """
            Constraints: never read more than one skill up front; only read after selecting.
            """;

    /** System prompt instructions for skill matching, naming only a tool {@code access} says the turn has. */
    public static String skillMatchingInstructions(SkillAccess access) {
        return switch (access) {
            case FILESYSTEM -> SKILLS_HEADING
                    + "- If exactly one skill clearly applies: read its SKILL.md at <location> with the filesystem tool's readFile action, then follow it.\n"
                    + CHOOSE_BEFORE_READING + CHOOSING_A_SKILL + READ_NONE_UNLESS_ONE_APPLIES
                    + SKILL_AUTHORING + LISTING_SKILLS_AND_TOOLS + READ_ONE_SKILL;
            case SKILL_READ -> SKILLS_HEADING
                    + "- If exactly one skill clearly applies: read its SKILL.md by calling `skill_read` with the skill's <name>, then follow it.\n"
                    + "- `skill_read` returns only SKILL.md. When a skill points to other files, say you cannot open them rather than guess what they hold.\n"
                    + CHOOSE_BEFORE_READING + CHOOSING_A_SKILL + READ_NONE_UNLESS_ONE_APPLIES
                    + LISTING_SKILLS_AND_TOOLS + READ_ONE_SKILL;
            case NONE -> SKILLS_HEADING
                    + "You have no tool that opens a skill's SKILL.md, so work from each skill's <description> alone. When a description does not say enough to do the task, say so rather than guess.\n"
                    + "- If exactly one skill clearly applies: follow its <description>.\n"
                    + "- If multiple could apply: choose the most specific one.\n"
                    + CHOOSING_A_SKILL + LISTING_SKILLS_AND_TOOLS;
        };
    }

    // --- Internal ---

    /**
     * The rest of the first line {@code key} starts, past an opening quote; {@link #extractYamlValue} cuts the closing one.
     * A value on a later line counts only where that line is indented: one that is not is the next key.
     */
    private static Pattern valueLine(String key) {
        return Pattern.compile("^" + key + ":\\s*+(?<![\\r\\n])[\"']?+(.*+)", Pattern.MULTILINE);
    }

    /** Matches a top-level {@code tools:} key in YAML frontmatter (inline or block form). */
    private static final Pattern TOOLS_KEY_PRESENT = Pattern.compile("(?m)^tools:");

    // Pre-compiled YAML extraction patterns — keys come from a closed set
    private static final Pattern NAME_VALUE = valueLine("name");
    private static final Pattern NAME_LIST_OR_MAPPING = Pattern.compile("^name:\\s*+(?:\\[.*]|\\{.*}|-\\h.*)\\h*+$", Pattern.MULTILINE);
    private static final Pattern DESCRIPTION_VALUE = valueLine("description");
    private static final Pattern TOOLS_VALUE = valueLine("tools");
    private static final Pattern VERSION_VALUE = valueLine("version");
    private static final Pattern AUTHOR_VALUE = valueLine("author");
    private static final Pattern ICON_VALUE = valueLine("icon");
    // S5998: possessive `++` prevents catastrophic backtracking on pathological YAML
    // input. Equivalent for any valid frontmatter; just refuses to backtrack.
    private static final Pattern NAME_MULTI = Pattern.compile("^name:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern DESCRIPTION_MULTI = Pattern.compile("^description:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern TOOLS_MULTI = Pattern.compile("^tools:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern VERSION_MULTI = Pattern.compile("^version:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern AUTHOR_MULTI = Pattern.compile("^author:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern ICON_MULTI = Pattern.compile("^icon:\\s*[|>][-+]?\\s*\\n((?: {2}.*\\n?)++)", Pattern.MULTILINE);
    /** A YAML block-scalar indicator (`|`, `>`) with its optional chomping modifier. */
    private static final Pattern BLOCK_SCALAR_HEADER = Pattern.compile("[|>][-+]?");
    private static final Pattern TOOLS_INLINE_LIST = Pattern.compile("^tools:\\s*\\[(.*?)\\]\\s*$", Pattern.MULTILINE);
    private static final Pattern TOOLS_BLOCK_LIST = Pattern.compile("^tools:\\s*\\n((?:\\s*-\\s*.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern COMMANDS_INLINE_LIST = Pattern.compile("^commands:\\s*\\[(.*?)\\]\\s*$", Pattern.MULTILINE);
    private static final Pattern COMMANDS_BLOCK_LIST = Pattern.compile("^commands:\\s*\\n((?:\\s*-\\s*.*\\n?)++)", Pattern.MULTILINE);
    private static final Pattern MCP_SERVERS_INLINE_LIST = Pattern.compile("^mcp_servers:\\s*\\[(.*?)\\]\\s*$", Pattern.MULTILINE);
    private static final Pattern MCP_SERVERS_BLOCK_LIST = Pattern.compile("^mcp_servers:\\s*\\n((?:\\s*-\\s*.*\\n?)++)", Pattern.MULTILINE);

    public static @Nullable SkillInfo parseSkillFile(Path path) {
        try {
            return parseSkillText(Files.readString(path), path);
        } catch (IOException _) {
            return null;
        }
    }

    /** What {@link #parseSkillFile} makes of {@code path} where it holds {@code content}. */
    public static SkillInfo parseSkillText(String content, Path path) {
        var folder = Objects.requireNonNull(path.getParent(), "every caller resolves SKILL.md under a skill directory")
                .getFileName().toString();
        var info = parseSkillContent(content, path, folder);
        return info != null ? info : new SkillInfo(folder, "", path);
    }

    /**
     * Parse a SKILL.md content string without reading from disk. Returns null if its frontmatter declares no name: a
     * {@code name:} that is blank or not a string declares none.
     */
    public static @Nullable SkillInfo parseSkillContent(@Nullable String content, Path locationHint) {
        return parseSkillContent(content, locationHint, null);
    }

    /** As the two-argument form, but a skill that declares no name takes {@code defaultName}; null without frontmatter. */
    private static @Nullable SkillInfo parseSkillContent(@Nullable String content, Path locationHint,
                                                         @Nullable String defaultName) {
        if (content == null) return null;
        var matcher = SkillFrontmatter.FENCED.matcher(content);
        if (!matcher.find()) return null;
        var frontmatter = matcher.group(1);
        var parsed = SkillFrontmatter.parse(frontmatter);
        if (parsed != null) {
            var parsedName = parsed.name() != null ? parsed.name() : defaultName;
            if (parsedName == null) return null;
            var parsedDescription = parsed.description();
            var parsedVersion = parsed.version();
            var parsedAuthor = parsed.author();
            var parsedIcon = parsed.icon();
            return new SkillInfo(parsedName,
                    parsedDescription != null ? parsedDescription : "",
                    locationHint,
                    parsed.tools(),
                    parsed.toolsDeclared(),
                    parsedVersion != null ? parsedVersion : DEFAULT_SKILL_VERSION,
                    parsed.commands(),
                    parsedAuthor != null ? parsedAuthor : "",
                    parsedIcon != null ? parsedIcon : "",
                    parsed.mcpServers());
        }
        // Not YAML (": " in a plain scalar, say): the line reader below still reads the earlier layout.
        var declaredName = lineReaderName(frontmatter);
        var name = declaredName != null ? declaredName : defaultName;
        if (name == null) return null;
        var description = extractYamlValue(frontmatter, KEY_DESCRIPTION);
        var version = extractYamlValue(frontmatter, KEY_VERSION);
        var author = extractYamlValue(frontmatter, KEY_AUTHOR);
        var icon = extractYamlValue(frontmatter, KEY_ICON);
        // JCLAW-281: MCP server dependencies (sibling to tools:). Empty
        // list when the key is absent — extractYamlList returns List.of()
        // for that case, which matches the "no servers needed" intent.
        return new SkillInfo(name,
                description != null ? description : "",
                locationHint,
                extractYamlList(frontmatter, KEY_TOOLS),
                TOOLS_KEY_PRESENT.matcher(frontmatter).find(),
                version != null ? version : DEFAULT_SKILL_VERSION,
                extractYamlList(frontmatter, KEY_COMMANDS),
                author != null ? author : "",
                icon != null ? icon : "",
                extractYamlList(frontmatter, KEY_MCP_SERVERS));
    }

    private static @Nullable String lineReaderName(String frontmatter) {
        if (NAME_LIST_OR_MAPPING.matcher(frontmatter).find()) return null;
        var name = extractYamlValue(frontmatter, "name");
        return name == null || name.isEmpty() ? null : name;
    }

    /**
     * Extract a YAML list value for the given key. Supports both inline form
     * {@code key: [a, b, c]} and block form:
     * <pre>
     * key:
     *   - a
     *   - b
     * </pre>
     */
    public static List<String> extractYamlList(String yaml, String key) {
        // Inline form: key: [a, b, c]. Pre-compiled for the known closed-set
        // keys; only an unrecognized custom key pays the per-call compile.
        var inlinePattern = switch (key) {
            case KEY_TOOLS -> TOOLS_INLINE_LIST;
            case KEY_COMMANDS -> COMMANDS_INLINE_LIST;
            case KEY_MCP_SERVERS -> MCP_SERVERS_INLINE_LIST;
            default -> Pattern.compile("^" + Pattern.quote(key) + ":\\s*\\[(.*?)\\]\\s*$", Pattern.MULTILINE);
        };
        var inlineMatcher = inlinePattern.matcher(yaml);
        if (inlineMatcher.find()) return parseInlineYamlList(inlineMatcher.group(1));

        // Block form: key:\n  - a\n  - b
        var blockPattern = switch (key) {
            case KEY_TOOLS -> TOOLS_BLOCK_LIST;
            case KEY_COMMANDS -> COMMANDS_BLOCK_LIST;
            case KEY_MCP_SERVERS -> MCP_SERVERS_BLOCK_LIST;
            default -> Pattern.compile("^" + Pattern.quote(key) + ":\\s*\\n((?:\\s*-\\s*.*\\n?)+)", Pattern.MULTILINE);
        };
        var blockMatcher = blockPattern.matcher(yaml);
        if (blockMatcher.find()) return parseBlockYamlList(blockMatcher.group(1));

        return List.of();
    }

    /** Parse a YAML inline-list body (the contents inside {@code [...]}). */
    private static List<String> parseInlineYamlList(String body) {
        var items = body.strip();
        if (items.isEmpty()) return List.of();
        var result = new ArrayList<String>();
        for (var part : items.split(",")) {
            var cleaned = part.strip().replaceAll("(^[\"'])|([\"']$)", "");
            if (!cleaned.isEmpty()) result.add(cleaned);
        }
        return result;
    }

    /** Parse a YAML block-list body (one {@code "- item"} per line). */
    private static List<String> parseBlockYamlList(String body) {
        var result = new ArrayList<String>();
        for (var line : body.split("\\n")) {
            var trimmed = line.strip();
            if (!trimmed.startsWith("-")) continue;
            var item = trimmed.substring(1).strip().replaceAll("(^[\"'])|([\"']$)", "");
            if (!item.isEmpty()) result.add(item);
        }
        return result;
    }

    // --- Text classification ---

    /** Extensions treated as human-readable text for skill content classification. */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".md", ".json", ".txt", ".yaml", ".yml", ".xml", ".sh", ".py", ".js",
            ".ts", ".java", ".html", ".css", ".toml", ".ini", ".cfg", ".conf", ".cnf", ".env",
            ".properties", ".rb", ".go", ".rs", ".lua", ".sql"
    );

    /** Suffixes marking a file as a stand-in to be copied, not a type of its own. */
    private static final Set<String> STANDIN_SUFFIXES = Set.of(".example", ".sample", ".template", ".dist");

    /**
     * Extensions the skill page and promotion read as text when the file holds text, which the name-only check leaves
     * to the malware scan. The content check is for .plist, which macOS writes as binary by default and the skill page
     * cannot open.
     */
    private static final Set<String> PAGE_TEXT_EXTENSIONS = Set.of(".php", ".config", ".pom", ".plist");

    /** Suffixes of a backup copy, read through by the skill page and promotion as a stand-in's is. */
    private static final Set<String> BACKUP_SUFFIXES = Set.of(".bak", ".orig");

    /** Extensionless filenames that are conventionally plain text. */
    private static final Set<String> KNOWN_TEXT_FILES = Set.of(
            "readme", "makefile", "dockerfile", "license", "changelog",
            "gemfile", "rakefile", "procfile", "vagrantfile"
    );

    /**
     * True when {@code name} (a filename or relative path) should be treated as text.
     * Used to split skill contents into text files (eligible for LLM sanitization and
     * content editing) and binaries (eligible for malware scanning).
     */
    public static boolean isTextFile(String name) {
        // Locale.ROOT, not the default locale: a Turkish/Azeri JVM lowercases
        // 'I' to dotless 'ı', turning LICENSE/Dockerfile/*.INI into non-matches
        // and misclassifying them as binary.
        var lower = withoutStandIn(name.toLowerCase(Locale.ROOT));
        return TEXT_EXTENSIONS.stream().anyMatch(lower::endsWith)
                || KNOWN_TEXT_FILES.contains(lower.substring(lower.lastIndexOf('/') + 1));
    }

    /**
     * True when {@code name} is text by {@link #isTextFile(String)}, or when {@code file} holds UTF-8 with no NUL in it
     * and {@code name} ends in .php, .config, .pom or .plist or has no extension, as an Ansible inventory named
     * {@code hosts} does. A .bak or .orig suffix is read through, so "config.yml.bak" is text, "hosts.bak" is text by
     * what it holds, and "payload.exe.bak" stays binary. The file list and promotion ask this. The malware scan and
     * conformance go by the name alone, so no file leaves the scan, or stops being a command, by what it holds or by
     * these types.
     */
    public static boolean isTextFile(String name, Path file) {
        if (isTextFile(name)) return true;
        var lower = withoutStandIn(name.toLowerCase(Locale.ROOT));
        var underBackup = withoutBackup(lower);
        if (!underBackup.equals(lower) && isTextFile(underBackup)) return true;
        if (PAGE_TEXT_EXTENSIONS.stream().anyMatch(underBackup::endsWith)) return holdsText(file);
        // No extension: the last dot, if any, is in a folder name or opens the base name, as in .env.
        return underBackup.lastIndexOf('.') <= underBackup.lastIndexOf('/') + 1 && holdsText(file);
    }

    private static boolean holdsText(Path file) {
        try {
            return Files.size(file) <= SkillVaultConverter.MAX_SCANNED_BYTES && Files.readString(file).indexOf('\0') < 0;
        } catch (IOException _) {
            // Files.readString refuses bytes that are not UTF-8 with a MalformedInputException.
            return false;
        }
    }

    /**
     * {@code lower} without a stand-in's suffix: a stand-in carries the type of the name underneath it, so
     * ".env.example" is text while "payload.exe.example" stays binary and keeps its malware scan.
     */
    private static String withoutStandIn(String lower) {
        return STANDIN_SUFFIXES.stream().filter(lower::endsWith).findFirst()
                .map(marker -> lower.substring(0, lower.length() - marker.length()))
                .orElse(lower);
    }

    /** {@code lower} without a backup copy's suffix, so "config.yml.bak" reads as "config.yml". */
    private static String withoutBackup(String lower) {
        return BACKUP_SUFFIXES.stream().filter(lower::endsWith).findFirst()
                .map(marker -> lower.substring(0, lower.length() - marker.length()))
                .orElse(lower);
    }

    /** Delegates to {@link SkillVersionManager}. */
    public static String hashSkillDirectory(Path skillDir) throws IOException {
        return SkillVersionManager.hashSkillDirectory(skillDir);
    }

    /** Delegates to {@link SkillVersionManager}. */
    public static String finalizeSkillMdWrite(Path targetPath, @Nullable String newContent) {
        return SkillVersionManager.finalizeSkillMdWrite(targetPath, newContent);
    }

    /** Delegates to {@link SkillVersionManager}. */
    public static String finalizeSkillMd(@Nullable String oldContent, @Nullable String newContent) {
        return SkillVersionManager.finalizeSkillMd(oldContent, newContent);
    }

    public record FrontmatterSplit(@Nullable String frontmatter, @Nullable String body) {}

    /** Delegates to {@link SkillVersionManager}. */
    public static FrontmatterSplit splitFrontmatter(@Nullable String content) {
        var result = SkillVersionManager.splitFrontmatter(content);
        return new FrontmatterSplit(result.frontmatter(), result.body());
    }

    public static @Nullable String extractYamlValue(String yaml, String key) {
        var valuePattern = switch (key) {
            case "name" -> NAME_VALUE;
            case KEY_DESCRIPTION -> DESCRIPTION_VALUE;
            case KEY_TOOLS -> TOOLS_VALUE;
            case KEY_VERSION -> VERSION_VALUE;
            case KEY_AUTHOR -> AUTHOR_VALUE;
            case KEY_ICON -> ICON_VALUE;
            default -> valueLine(Pattern.quote(key));
        };
        var matcher = valuePattern.matcher(yaml);
        if (matcher.find()) {
            var value = matcher.group(1).strip();
            if (value.endsWith("\"") || value.endsWith("'")) value = value.substring(0, value.length() - 1).strip();
            // A block-scalar header (`key: |`, `key: >-`) matches the scalar pattern and
            // captures the indicator itself, so returning here would yield ">-" as the
            // value and leave every *_MULTI pattern below unreachable.
            if (!value.isEmpty() && !BLOCK_SCALAR_HEADER.matcher(value).matches()) return value;
        }
        var multiPattern = switch (key) {
            case "name" -> NAME_MULTI;
            case KEY_DESCRIPTION -> DESCRIPTION_MULTI;
            case KEY_TOOLS -> TOOLS_MULTI;
            case KEY_VERSION -> VERSION_MULTI;
            case KEY_AUTHOR -> AUTHOR_MULTI;
            case KEY_ICON -> ICON_MULTI;
            default -> Pattern.compile("^" + Pattern.quote(key) + ":\\s*[|>]\\s*\\n((?: {2}.*\\n?)+)", Pattern.MULTILINE);
        };
        var multiMatcher = multiPattern.matcher(yaml);
        if (multiMatcher.find()) {
            return multiMatcher.group(1).replaceAll("(?m)^ {2}", "").strip();
        }
        return null;
    }

    /**
     * Format a single skill as the {@code <skill>…</skill>} block embedded inside
     * {@code <available_skills>}. Package-accessible so {@link SystemPromptAssembler}
     * can measure per-skill char sizes for its introspection breakdown without
     * re-implementing the wire format.
     */
    static String formatSkillEntry(SkillInfo skill, boolean full, boolean withLocation) {
        var sb = new StringBuilder();
        sb.append("  <skill>\n");
        sb.append("    <name>").append(skill.name()).append("</name>\n");
        var icon = skill.icon() == null || skill.icon().isEmpty() ? DEFAULT_SKILL_ICON : skill.icon();
        sb.append("    <icon>").append(icon).append("</icon>\n");
        if (full) {
            sb.append("    <description>").append(skill.description()).append("</description>\n");
        }
        if (withLocation) {
            sb.append("    <location>").append(skill.location() != null ? skill.location() : "").append("</location>\n");
        }
        if (skill.tools() != null && !skill.tools().isEmpty()) {
            sb.append("    <tools>").append(String.join(", ", skill.tools())).append("</tools>\n");
        }
        // JCLAW-281: surface MCP server dependencies as a peer category to
        // tools. A skill that needs Jira declares mcp_servers: [jira-confluence]
        // once; the model uses this to decide whether the skill is reachable
        // given the connected servers, parallel to how it reads <tools> for
        // native tool requirements.
        if (skill.mcpServers() != null && !skill.mcpServers().isEmpty()) {
            sb.append("    <mcp_servers>")
              .append(String.join(", ", skill.mcpServers()))
              .append("</mcp_servers>\n");
        }
        sb.append("  </skill>\n");
        return sb.toString();
    }
}
