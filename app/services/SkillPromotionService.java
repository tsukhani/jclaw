package services;

import agents.SkillLoader;
import agents.ToolCatalog;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.AgentSkillAllowedTool;
import models.AgentSkillConfig;
import models.SkillRegistryTool;
import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import static java.util.stream.Collectors.joining;

/**
 * Domain logic for promoting agent workspace skills to the global registry
 * and copying global skills into agent workspaces.
 *
 * <p>This service owns the multi-step workflows (hash comparison, version
 * checks, malware scanning, conversion to the vault format, LLM sanitization,
 * atomic staging).
 */
public final class SkillPromotionService {

    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    // Canonical file/path constants for the skill folder layout.
    private static final String SKILL_FILE_NAME = "SKILL.md";
    private static final String SKILLS_DIR = "skills";

    private static final String EVENT_CATEGORY_SKILLS = "skills";
    // Notification keys used when publishing promotion failures.
    private static final String NOTIFICATION_PROMOTE_FAILED = "skill.promote_failed";
    private static final String KEY_SKILL_NAME = "skillName";
    private static final String KEY_ERROR = "error";

    private SkillPromotionService() {}

    /**
     * Outcome of tool validation for a skill.
     *
     * @param ok      true when every tool the skill declares is enabled on
     *                the target agent
     * @param message human-readable explanation; null when {@code ok} is
     *                true, otherwise names the missing tool(s)
     */
    public record ToolValidationResult(boolean ok, @Nullable String message) {}

    // --- Copy: global skill → agent workspace ---

    /**
     * Validate that the agent has every tool this skill declares it needs.
     * Always returns a {@link ToolValidationResult}: {@code ok()} is true with a
     * null message on success; false with a message naming the missing tool(s)
     * on failure.
     */
    public static ToolValidationResult validateToolRequirements(Agent agent, String skillName) {
        var globalDir = SkillLoader.globalSkillsPath().resolve(skillName);
        var skillFile = globalDir.resolve(SKILL_FILE_NAME);
        if (!Files.exists(skillFile)) return new ToolValidationResult(true, null);

        var info = SkillLoader.parseSkillFile(skillFile);
        if (info == null || info.tools() == null || info.tools().isEmpty()) {
            return new ToolValidationResult(true, null);
        }

        var validation = ToolCatalog.validateSkillTools(agent, info.tools());
        if (validation.isOk()) return new ToolValidationResult(true, null);

        var parts = new ArrayList<String>();
        if (!validation.disabled().isEmpty()) {
            parts.add("disabled: [" + String.join(", ", validation.disabled()) + "]");
        }
        if (!validation.unknown().isEmpty()) {
            parts.add("unknown: [" + String.join(", ", validation.unknown()) + "]");
        }
        return new ToolValidationResult(false,
                "Cannot add skill '%s' to agent '%s': missing tools — %s. Enable the required tools for this agent and try again."
                        .formatted(skillName, agent.name, String.join("; ", parts)));
    }

    /**
     * Whether copying a skill to the agent's folder {@code targetDir} replaces what is there: any folder at the skill's
     * place, its {@code SKILL.md} deleted or not. A folder left without one would otherwise block every later copy, the
     * seed of main's built-in skills at each boot included (JF-917).
     */
    public static boolean replacesOldCopy(Path targetDir) {
        return Files.isDirectory(targetDir);
    }

    /**
     * Copy a global skill into the agent's workspace: the new copy is built in a folder of its own under
     * {@link WorkspaceFiles#skillStagingRoot}, where no agent's shell can write while JClaw fills it, and renamed into
     * place (JF-406). Assumes tool validation and malware scanning have already passed. Replacing
     * a copy first copies what {@link KeptSkillFiles#select} picks in it to the
     * kept files, and the new copy holds what the registry ships plus those same
     * files where it ships nothing or a credentials/ placeholder (JF-405). An old copy without its {@code SKILL.md} is
     * no update of a copy JClaw made, so the new copy holds every file of it the registry does not ship (JF-917).
     */
    public static void copyToAgentWorkspace(Agent agent, String skillName) throws IOException {
        var globalDir = SkillLoader.globalSkillsPath().resolve(skillName);
        var agentSkillsDir = AgentService.workspacePath(agent.name).resolve(SKILLS_DIR);
        var targetDir = agentSkillsDir.resolve(skillName);
        var replacing = replacesOldCopy(targetDir);
        var carryEveryFile = replacing && !Files.exists(targetDir.resolve(SKILL_FILE_NAME), LinkOption.NOFOLLOW_LINKS);

        AtomicDirSwap.StagingPopulator copyRegistry = staging -> {
            try (var walk = Files.walk(globalDir)) {
                walk.forEach(source -> {
                    var staged = staging.resolve(globalDir.relativize(source));
                    try {
                        if (Files.isDirectory(source)) {
                            Files.createDirectories(staged);
                        } else {
                            Files.createDirectories(staged.getParent());
                            Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING);
                        }
                    } catch (IOException ex) {
                        // Append the cause's message so the log/banner shows the actual
                        // reason (Permission denied, read-only fs, …) rather than just the path.
                        throw new UncheckedIOException(
                                "Failed to copy " + source.toAbsolutePath() + ": " + ex,
                                ex);
                    }
                });
            }
        };
        // A skill that reads its credentials files must still find them after the update (JF-405).
        AtomicDirSwap.StagingPopulator populate = staging -> {
            copyRegistry.populate(staging);
            if (!replacing) return;
            var carried = carryEveryFile
                    ? KeptSkillFiles.carryEveryFile(targetDir, globalDir, staging)
                    : KeptSkillFiles.carryOver(targetDir, globalDir, staging);
            if (!carried.isEmpty()) {
                EventLogger.info(EVENT_CATEGORY_SKILLS, agent.name, null, "Carried %d file(s) of skill %s's old copy into the update: %s"
                        .formatted(carried.size(), skillName, String.join(", ", carried)));
            }
        };
        Files.createDirectories(agentSkillsDir);
        var work = newStagingFolder(skillName);
        try {
            // The swap deletes the old copy, with whatever the operator put in it (JF-352): take that out first.
            var kept = replacing
                    ? KeptSkillFiles.copyOut(WorkspaceFiles.workspaceOwner(agent), skillName, targetDir, globalDir)
                    : null;
            var backupDir = work.resolve("old");
            try {
                AtomicDirSwap.stageAndSwap(targetDir, work.resolve("new"), backupDir, replacing, populate);
            } catch (IOException | RuntimeException e) {
                // A backup still here means the old copy had left its place and could not go back, so what was kept stays.
                if (Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS)) {
                    EventLogger.warn(EVENT_CATEGORY_SKILLS, agent.name, null,
                            "The old copy of skill %s could not be put back after the update failed and is removed%s"
                                    .formatted(skillName, kept == null ? "" : "; the files kept from it stay"));
                } else if (kept != null) {
                    KeptSkillFiles.discard(kept);
                }
                throw e;
            }
        } finally {
            removeStagingFolder(work);
        }
        // Refresh the skill cache now the swap is visible — stageAndSwap is generic,
        // so the orchestrator owns this policy.
        SkillLoader.clearCache();

        // ── Snapshot per-agent allowlist contribution from the registry ──
        // AgentSkillAllowedTool rows for this (agent, skill) are the canonical
        // allowlist source consulted by ShellExecTool at call time. They are
        // sourced from the registry *once* at install — subsequent registry
        // un-promotion does NOT retroactively revoke, and workspace SKILL.md
        // edits do NOT expand the set. Both properties are load-bearing for
        // the threat model. Runs after the swap, so a sync failure leaves the
        // installed skill in place (staging is already gone).
        syncAgentAllowlistFromRegistry(agent, skillName);
    }

    /**
     * A new folder of this copy's own in {@link WorkspaceFiles#skillStagingRoot}, for the new copy and the old one's
     * backup. A staging root that is anything but a plain folder, a link included, refuses the copy.
     */
    private static Path newStagingFolder(String skillName) throws IOException {
        var root = WorkspaceFiles.skillStagingRoot();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(root);
            } catch (FileAlreadyExistsException e) {
                if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw e;
            }
        }
        return Files.createTempDirectory(root, skillName + "-");
    }

    private static void removeStagingFolder(Path work) {
        try {
            AtomicDirSwap.deleteRecursive(work);
        } catch (IOException | UncheckedIOException e) {
            EventLogger.warn(EVENT_CATEGORY_SKILLS, "Could not remove the staging folder " + work + ": " + e.getMessage());
        }
    }

    /**
     * Mirror the registry's blessed command list for {@code skillName} into the
     * per-agent allowlist table. Idempotent: clears any prior rows for this
     * (agent, skill) pair, then inserts one row per registry-declared command.
     * Called at install time (both fresh and re-install).
     */
    public static void syncAgentAllowlistFromRegistry(Agent agent, String skillName) {
        AgentSkillAllowedTool.deleteByAgentAndSkill(agent, skillName);
        var blessed = SkillRegistryTool.findBySkill(skillName);
        for (var src : blessed) {
            var row = new AgentSkillAllowedTool();
            row.agent = agent;
            row.skillName = skillName;
            row.toolName = src.toolName;
            row.save();
        }
        EventLogger.info(EVENT_CATEGORY_SKILLS,
                "Agent '%s' skill '%s' allowlist: %d command(s) snapshotted from registry"
                        .formatted(agent.name, skillName, blessed.size()));
    }

    /**
     * Remove all {@link AgentSkillAllowedTool} rows for {@code (agent, skillName)}.
     * Call from the skill-delete path so an agent removing a skill from its
     * workspace also loses the associated shell-allowlist grants.
     */
    public static void revokeAgentAllowlist(Agent agent, String skillName) {
        AgentSkillAllowedTool.deleteByAgentAndSkill(agent, skillName);
        EventLogger.info(EVENT_CATEGORY_SKILLS,
                "Agent '%s' skill '%s' allowlist revoked".formatted(agent.name, skillName));
    }

    // --- Promote: agent workspace skill → global registry ---

    /**
     * Skill name used as the promotion capability gate. Only agents with this
     * skill installed and enabled may promote workspace skills to the global
     * registry. The bootstrap seed in {@code DefaultConfigJob} ensures the
     * main agent has this skill enabled at first boot so the delegation graph
     * has a root.
     */
    public static final String SKILL_CREATOR_NAME = "skill-creator";

    /**
     * True when {@code agent} may promote: skill-creator must be present in the
     * agent's workspace AND not explicitly disabled via AgentSkillConfig.
     * Absence of an AgentSkillConfig row is treated as "enabled by default,"
     * matching {@link agents.SkillLoader}'s existing semantics. An agent whose
     * workspace JClaw refuses has no skill there.
     */
    public static boolean hasSkillCreatorCapability(Agent agent) {
        if (agent == null || WorkspaceFiles.workspaceRefusal(agent.name) != null) return false;
        var workspaceSkillMd = AgentService.workspacePath(agent.name)
                .resolve(SKILLS_DIR).resolve(SKILL_CREATOR_NAME).resolve(SKILL_FILE_NAME);
        if (!Files.exists(workspaceSkillMd)) return false;
        var cfg = AgentSkillConfig.findByAgentAndSkill(agent, SKILL_CREATOR_NAME);
        return cfg == null || cfg.enabled;
    }

    /**
     * Run the full promotion pipeline in the current thread. This is designed
     * to be called from a virtual thread — the controller returns immediately.
     *
     * <p>The {@code agentId} parameter is the agent that requested this promotion.
     * Promotion is gated on that agent having {@code skill-creator} installed
     * and enabled; requests from agents without it are rejected before any
     * filesystem or network work happens. The agent's name is also attached to
     * failure notifications so operators can tell which agent tried what.
     */
    public static void promoteInBackground(Path skillDir, String skillName, Long agentId) {
        EventLogger.info(EVENT_CATEGORY_SKILLS, "Starting background promotion of '%s'".formatted(skillName));

        var promotedFrom = Tx.run(() -> checkCapabilityGate(skillName, agentId));
        if (promotedFrom == null) return;

        if (skipForGlobalCheck(skillDir, skillName)) return;

        publish(skillDir, skillName, promotedFrom);
    }

    /** As {@link #publish}, for a caller that needs only whether the skill reached the registry. */
    public static boolean publishToGlobal(Path skillDir, @Nullable String skillName) {
        return publish(skillDir, skillName, null) instanceof Published.Done;
    }

    /** The gate that refused a skill {@link #publish} was given. */
    public enum Refusal { MALWARE, CONVERSION, WRITE }

    /** What {@link #publish} did: what converting did once the skill is in the registry, or the gate that refused it. */
    public sealed interface Published {
        record Done(SkillVaultConverter.Conversion conversion) implements Published {}

        record Refused(Refusal refusal) implements Published {}
    }

    /**
     * Shared publish core behind both agent promotion and registry import: malware scan → convert to the vault format
     * ({@link SkillVaultConverter}, JF-410) → LLM-sanitize → atomic write to the global registry. Conversion runs
     * before the sanitizer, so no value a credentials or key file held reaches the sanitizer's model, the registry or
     * a log; an import's conformance pass runs before this and reads SKILL.md as it came. The caller owns any
     * source-specific gating beforehand — promotion's capability + hash-noop checks, or the registry importer's
     * conformance pass. {@code skillDir} is only read. Returns what converting did on a completed write, or the gate
     * that refused (the malware scan, a conversion that failed, a failed write), the refusal already logged and
     * notified. {@code promotedFrom}: the agent whose copy a promotion publishes, for the {@code skill.promoted} event.
     * The sanitizer can take minutes, so this opens a transaction only where it reads or writes the database, and a
     * caller holds none of its own.
     */
    public static Published publish(Path skillDir, @Nullable String skillName, @Nullable String promotedFrom) {
        if (!checkMalwareScan(skillDir, skillName)) return new Published.Refused(Refusal.MALWARE);

        SkillVaultConverter.Converted converted;
        try {
            converted = SkillVaultConverter.convert(skillDir);
        } catch (IOException | UncheckedIOException e) {
            EventLogger.error(EVENT_CATEGORY_SKILLS, "Failed to read skill files: " + e.getMessage());
            NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                    KEY_SKILL_NAME, Objects.toString(skillName),
                    KEY_ERROR, "Could not read the skill's files: " + e.getMessage()));
            return new Published.Refused(Refusal.CONVERSION);
        } catch (RuntimeException e) {
            // A parser's message can quote the value it failed on, so only the failure's type is logged.
            EventLogger.error(EVENT_CATEGORY_SKILLS, "Failed to convert skill files: " + e.getClass().getSimpleName());
            NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                    KEY_SKILL_NAME, Objects.toString(skillName),
                    KEY_ERROR, "Could not convert the skill's files to the vault format."));
            return new Published.Refused(Refusal.CONVERSION);
        }
        var textFiles = new LinkedHashMap<String, String>();
        var copiedFiles = new LinkedHashMap<String, SkillVaultConverter.Output>();
        for (var entry : converted.files().entrySet()) {
            var out = entry.getValue();
            // A license may require its notice to travel unchanged, and its copyright line holds the name and email
            // the sanitizer is told to redact, so it never reaches the sanitizer.
            if (!SkillLoader.isTextFile(entry.getKey(), out.source()) || out.license()) {
                copiedFiles.put(entry.getKey(), out);
                continue;
            }
            try {
                textFiles.put(entry.getKey(), out.text() != null ? out.text() : Files.readString(out.source()));
            } catch (IOException _) {
                // A file named as text that is not UTF-8 is carried as it is, not dropped.
                copiedFiles.put(entry.getKey(), out);
            }
        }

        SkillLoader.FrontmatterSplit originalSplit = stashFrontmatter(textFiles);
        var declared = declarationsToRestore(textFiles);

        var sanitized = sanitizeWithLlm(textFiles);

        restoreDeclaration(declared, sanitized);
        reinjectFrontmatter(originalSplit, sanitized);

        return writeToGlobalRegistry(skillName, sanitized, copiedFiles, converted, promotedFrom)
                ? new Published.Done(converted.conversion()) : new Published.Refused(Refusal.WRITE);
    }

    /**
     * Validate the requesting agent exists and has skill-creator installed.
     * Returns the agent's name when promotion may proceed, null when refused (with
     * the appropriate event-log + notification already emitted).
     */
    private static @Nullable String checkCapabilityGate(String skillName, Long agentId) {
        // Note: Agent.findById() inherits from play.db.jpa.Model and returns JPABase;
        // explicit type is required so downstream callers see the Agent API.
        Agent agent = Agent.findById(agentId);
        if (agent == null) {
            EventLogger.warn(EVENT_CATEGORY_SKILLS, "Promotion of '%s' refused: requesting agent id=%d not found"
                    .formatted(skillName, agentId));
            NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                    KEY_SKILL_NAME, skillName,
                    KEY_ERROR, "Requesting agent not found."
            ));
            return null;
        }
        if (!hasSkillCreatorCapability(agent)) {
            EventLogger.warn(EVENT_CATEGORY_SKILLS,
                    "Promotion of '%s' refused: agent '%s' does not have the skill-creator capability"
                            .formatted(skillName, agent.name));
            NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                    KEY_SKILL_NAME, skillName,
                    KEY_ERROR, "Agent '" + agent.name + "' lacks the skill-creator capability. "
                            + "Install the skill-creator skill in this agent's workspace first."
            ));
            return null;
        }
        return agent.name;
    }

    /** Returns true when promotion should short-circuit (identical or downgrade). */
    private static boolean skipForGlobalCheck(Path skillDir, String skillName) {
        var globalDirCheck = SkillLoader.globalSkillsPath().resolve(skillName);
        if (!Files.isDirectory(globalDirCheck) || !Files.exists(globalDirCheck.resolve(SKILL_FILE_NAME))) {
            return false;
        }
        // Promoting an unchanged copy is one way to convert an old-format library skill, so that one is not skipped.
        return (!SkillVaultConverter.isOldFormat(globalDirCheck) && isIdenticalToGlobal(skillDir, globalDirCheck, skillName))
                || isDowngrade(skillDir, globalDirCheck, skillName);
    }

    /** Returns true when no malware was found; false (with notification emitted) when violations exist. */
    private static boolean checkMalwareScan(Path skillDir, @Nullable String skillName) {
        var violations = SkillBinaryScanner.scan(skillDir);
        if (violations.isEmpty()) return true;
        EventLogger.warn(EVENT_CATEGORY_SKILLS, "Promotion of '%s' refused: malware detected in %d file(s)"
                .formatted(skillName, violations.size()));
        NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                KEY_SKILL_NAME, skillName,
                KEY_ERROR, "Malware detected — " + formatViolations(violations)
                        + ". Remove the flagged file(s) and try again."
        ));
        return false;
    }

    /**
     * Pull SKILL.md frontmatter out of the text payload and replace the entry
     * with the body alone. Returns the original split so {@link #reinjectFrontmatter}
     * can put it back after LLM sanitization. Returns null when SKILL.md is
     * absent (no frontmatter to preserve).
     */
    private static SkillLoader.@Nullable FrontmatterSplit stashFrontmatter(LinkedHashMap<String, String> textFiles) {
        if (!textFiles.containsKey(SKILL_FILE_NAME)) return null;
        var originalSplit = SkillLoader.splitFrontmatter(textFiles.get(SKILL_FILE_NAME));
        if (originalSplit.frontmatter() != null) {
            textFiles.put(SKILL_FILE_NAME, originalSplit.body() != null ? originalSplit.body() : "");
        }
        return originalSplit;
    }

    /**
     * The secrets a SKILL.md declares, read before the sanitizer sees the file (JF-353), for whether each was optional:
     * the sanitizer may rewrite a declaration's line and its description with it. A block that holds anything but
     * declarations gets no such help: what the sanitizer returns for it stands.
     */
    private static SkillSecrets.@Nullable Declarations declarationsToRestore(LinkedHashMap<String, String> textFiles) {
        var body = textFiles.get(SKILL_FILE_NAME);
        if (body == null) return null;
        var block = SkillSecrets.splitDeclaration(body).block();
        if (block == null || SkillSecrets.holdsMoreThanDeclarations(block)) return null;
        var declared = new SkillSecrets.Declarations(SkillSecrets.declaredIn(body), SkillSecrets.settingsIn(body));
        return declared.secrets().isEmpty() && declared.settings().isEmpty() ? null : declared;
    }

    /**
     * Rewrite the sanitized SKILL.md's secrets block in the form the panel reads, from what the sanitizer returned:
     * each declaration it kept by name, with its hosts, description and suggested capture rule, and nothing else.
     * Nothing the sanitizer masked comes back, name, host or rule; only whether the original marked a secret optional,
     * renewed or a cookie jar does. A declaration whose name the sanitizer changed is gone, and a block it dropped
     * stays dropped.
     */
    private static void restoreDeclaration(SkillSecrets.@Nullable Declarations declared,
                                           LinkedHashMap<String, String> sanitized) {
        var body = declared == null ? null : sanitized.get(SKILL_FILE_NAME);
        if (declared == null || body == null) return;
        var reviewed = SkillSecrets.declaredIn(body).stream().collect(Collectors.toMap(SkillSecrets.Declared::name,
                Function.identity(), (_, last) -> last, HashMap::new));
        var rebuilt = new ArrayList<SkillSecrets.Declared>();
        for (var d : declared.secrets()) {
            var kept = reviewed.get(d.name());
            if (kept == null) continue;
            if (d.renewed() && !kept.renewed()) {
                var asRenewed = SkillSecrets.declaredAsRenewed(body, d.name());
                if (asRenewed != null) kept = asRenewed;
            }
            rebuilt.add(new SkillSecrets.Declared(kept.name(), SkillSecrets.keepOptional(kept.description(), d.optional()),
                    kept.exampleHosts(), d.optional(), d.renewed(), d.renewed() ? kept.suggested() : null, null, d.jar()));
        }
        var reviewedSettings = SkillSecrets.settingsIn(body).stream().collect(Collectors.toMap(
                SkillSecrets.DeclaredSetting::name, Function.identity(), (_, last) -> last, HashMap::new));
        var rebuiltSettings = new ArrayList<SkillSecrets.DeclaredSetting>();
        for (var d : declared.settings()) {
            var kept = reviewedSettings.get(d.name());
            if (kept == null) continue;
            rebuiltSettings.add(new SkillSecrets.DeclaredSetting(kept.name(),
                    SkillSecrets.keepOptional(kept.description(), d.optional()), kept.example(), d.optional()));
        }
        if (rebuilt.isEmpty() && rebuiltSettings.isEmpty()) return;
        var lifted = SkillSecrets.liftDeclaration(body, SkillSecrets.declarationBlock(rebuilt, rebuiltSettings));
        if (lifted != null) sanitized.put(SKILL_FILE_NAME, lifted.text());
    }

    private static void reinjectFrontmatter(SkillLoader.@Nullable FrontmatterSplit originalSplit,
                                             LinkedHashMap<String, String> sanitized) {
        if (originalSplit == null || originalSplit.frontmatter() == null
                || !sanitized.containsKey(SKILL_FILE_NAME)) {
            return;
        }
        var sanitizedSplit = SkillLoader.splitFrontmatter(sanitized.get(SKILL_FILE_NAME));
        var sanitizedBody = sanitizedSplit.frontmatter() != null ? sanitizedSplit.body() : sanitized.get(SKILL_FILE_NAME);
        if (sanitizedBody == null) sanitizedBody = "";
        sanitized.put(SKILL_FILE_NAME, originalSplit.frontmatter() + sanitizedBody);
    }

    // --- Internal helpers ---

    // Public for SkillPromotionServiceCoverageTest (default-package test cannot access package-private)
    public static boolean isIdenticalToGlobal(Path skillDir, Path globalDir, String skillName) {
        try {
            var workspaceHash = SkillLoader.hashSkillDirectory(skillDir);
            var globalHash = SkillLoader.hashSkillDirectory(globalDir);
            var wsInfo = SkillLoader.parseSkillFile(skillDir.resolve(SKILL_FILE_NAME));
            var globalInfo = SkillLoader.parseSkillFile(globalDir.resolve(SKILL_FILE_NAME));
            EventLogger.info(EVENT_CATEGORY_SKILLS,
                    "Promote hash-check '%s': workspace[v=%s, hash=%s] global[v=%s, hash=%s] equal=%s"
                            .formatted(skillName,
                                    wsInfo != null ? wsInfo.version() : "?",
                                    workspaceHash.isEmpty() ? "EMPTY" : workspaceHash.substring(0, 12),
                                    globalInfo != null ? globalInfo.version() : "?",
                                    globalHash.isEmpty() ? "EMPTY" : globalHash.substring(0, 12),
                                    workspaceHash.equals(globalHash)));
            if (workspaceHash.equals(globalHash) && !workspaceHash.isEmpty()) {
                EventLogger.info(EVENT_CATEGORY_SKILLS, "Promotion of '%s' skipped: workspace copy is identical to global".formatted(skillName));
                NotificationBus.publishDetached("skill.promote_noop", Map.of(
                        KEY_SKILL_NAME, skillName,
                        "reason", "Workspace copy is identical to the global skill — nothing to promote."
                ));
                return true;
            }
        } catch (IOException e) {
            EventLogger.warn(EVENT_CATEGORY_SKILLS, "Hash check failed for '%s': %s".formatted(skillName, e.getMessage()));
        }
        return false;
    }

    // Public for SkillPromotionServiceCoverageTest (default-package test cannot access package-private)
    public static boolean isDowngrade(Path skillDir, Path globalDir, String skillName) {
        var workspaceInfo = SkillLoader.parseSkillFile(skillDir.resolve(SKILL_FILE_NAME));
        var globalInfo = SkillLoader.parseSkillFile(globalDir.resolve(SKILL_FILE_NAME));
        if (workspaceInfo != null && globalInfo != null) {
            int cmp = SkillLoader.compareVersions(workspaceInfo.version(), globalInfo.version());
            if (cmp < 0) {
                EventLogger.warn(EVENT_CATEGORY_SKILLS, "Promotion of '%s' refused: workspace version %s < global version %s"
                        .formatted(skillName, workspaceInfo.version(), globalInfo.version()));
                NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                        KEY_SKILL_NAME, skillName,
                        KEY_ERROR, "Workspace version " + workspaceInfo.version()
                                + " is older than the global version " + globalInfo.version()
                                + ". Update the agent's copy from the global skill (it will overwrite the workspace copy) before promoting."
                ));
                return true;
            }
        }
        return false;
    }

    private static boolean writeToGlobalRegistry(@Nullable String skillName, LinkedHashMap<String, String> sanitized,
                                                 Map<String, SkillVaultConverter.Output> copiedFiles,
                                                 SkillVaultConverter.Converted converted, @Nullable String promotedFrom) {
        var globalDir = SkillLoader.globalSkillsPath();
        var targetDir = globalDir.resolve(skillName);
        var stagingDir = globalDir.resolve(skillName + ".promoting-" + AppClock.now().toEpochMilli());
        var backupDir = globalDir.resolve(skillName + ".replacing-" + AppClock.now().toEpochMilli());
        var replacingExisting = Files.isDirectory(targetDir);

        // The system-managed version is assigned on this write path — without it
        // an imported skill reads back as 0.0.0.
        stampSkillVersion(sanitized, targetDir);

        try {
            AtomicDirSwap.stageAndSwap(targetDir, stagingDir, backupDir, replacingExisting, staging -> {
                writeSanitizedTextFiles(staging, sanitized, converted.files());
                stageCopiedFiles(staging, copiedFiles);
            });
            SkillLoader.clearCache();

            // Un-promotion (future delete endpoint) must mirror this row rewrite.
            syncRegistryToolRows(skillName, targetDir);

            var action = replacingExisting ? "replaced" : "created";
            EventLogger.info(EVENT_CATEGORY_SKILLS, "Promotion of '%s' completed (%s)".formatted(skillName, action));
            var event = new HashMap<String, Object>();
            event.put(KEY_SKILL_NAME, skillName);
            event.put("folderName", skillName);
            event.put("replaced", replacingExisting);
            event.put("conversion", converted.conversion());
            event.put("heldByAgents", promotedFrom != null || (skillName != null && heldByAnyAgent(skillName)));
            if (promotedFrom != null) event.put("promotedFrom", promotedFrom);
            NotificationBus.publishDetached("skill.promoted", event);
            return true;
        } catch (IOException e) {
            // stageAndSwap already removed the staging dir on failure.
            EventLogger.error(EVENT_CATEGORY_SKILLS, "Failed to write promoted skill: " + e.getMessage());
            NotificationBus.publishDetached(NOTIFICATION_PROMOTE_FAILED, Map.of(
                    KEY_SKILL_NAME, skillName,
                    KEY_ERROR, e.getMessage()
            ));
            return false;
        }
    }

    /**
     * Whether any agent holds a copy of a skill named {@code skillName}: such an agent shows Needs values once it
     * updates to a converted version, so a result names updating too.
     */
    public static boolean heldByAnyAgent(String skillName) {
        List<Agent> agents = Tx.run(() -> Agent.findAll());
        for (var agent : agents) {
            if (WorkspaceFiles.workspaceRefusal(agent.name) != null) continue;
            var copy = AgentService.workspacePath(agent.name).resolve(SKILLS_DIR).resolve(skillName).resolve(SKILL_FILE_NAME);
            if (Files.isRegularFile(copy)) return true;
        }
        return false;
    }

    /**
     * Assign the system-managed {@code version:} to the staged SKILL.md via the
     * shared finalize path ({@link SkillLoader#finalizeSkillMdWrite}): INITIAL
     * 1.0.0 when {@code targetDir} has no prior SKILL.md, an auto patch-bump when
     * a material change replaces an existing one, preserved otherwise. No-op when
     * SKILL.md isn't in the payload.
     */
    // Public for SkillPromotionServiceCoverageTest (default-package test cannot access package-private)
    public static void stampSkillVersion(LinkedHashMap<String, String> sanitized, Path targetDir) {
        var skillMd = sanitized.get(SKILL_FILE_NAME);
        if (skillMd == null) return;
        sanitized.put(SKILL_FILE_NAME,
                SkillLoader.finalizeSkillMdWrite(targetDir.resolve(SKILL_FILE_NAME), skillMd));
    }

    private static void writeSanitizedTextFiles(Path stagingDir, LinkedHashMap<String, String> sanitized,
                                                 Map<String, SkillVaultConverter.Output> files) throws IOException {
        for (var entry : sanitized.entrySet()) {
            var stagedFile = stagingDir.resolve(entry.getKey());
            Files.createDirectories(stagedFile.getParent());
            Files.writeString(stagedFile, entry.getValue());
            var out = files.get(entry.getKey());
            if (out != null) keepMode(stagedFile, out.source());
        }
    }

    /** Write each file the sanitizer did not read: a binary, a license, or text that is not UTF-8. */
    private static void stageCopiedFiles(Path stagingDir, Map<String, SkillVaultConverter.Output> copiedFiles)
            throws IOException {
        for (var entry : copiedFiles.entrySet()) {
            var staged = stagingDir.resolve(entry.getKey());
            Files.createDirectories(staged.getParent());
            var out = entry.getValue();
            if (out.text() != null) {
                Files.writeString(staged, out.text());
                keepMode(staged, out.source());
            } else {
                Files.copy(out.source(), staged, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Written anew, a command, such as a script with no extension, would lose the executable bit it needs to run. */
    private static void keepMode(Path staged, Path source) throws IOException {
        try {
            Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(source));
        } catch (UnsupportedOperationException _) {
            // no POSIX modes on this file system
        }
    }

    /**
     * Refresh {@link SkillRegistryTool} rows for this skill from the on-disk
     * SKILL.md at {@code globalSkillDir}. Clears existing rows for the skill
     * and inserts one row per entry in the frontmatter {@code jclaw-commands} list.
     * Missing or empty {@code jclaw-commands} frontmatter produces zero rows
     * (skill declares no shell-allowlist contribution — the legitimate case
     * for skills that only ship prompt instructions).
     */
    private static void syncRegistryToolRows(@Nullable String skillName, Path globalSkillDir) {
        var skillMd = globalSkillDir.resolve(SKILL_FILE_NAME);
        var info = Files.exists(skillMd) ? SkillLoader.parseSkillFile(skillMd) : null;
        var declared = (info != null && info.commands() != null) ? info.commands() : List.<String>of();

        Tx.run(() -> {
            SkillRegistryTool.deleteBySkill(skillName);
            for (var cmd : declared) {
                if (cmd == null || cmd.isBlank()) continue;
                var row = new SkillRegistryTool();
                row.skillName = skillName;
                row.toolName = cmd.strip();
                row.save();
            }
        });
        EventLogger.info(EVENT_CATEGORY_SKILLS,
                "Registry allowlist for '%s': %d command(s) declared".formatted(skillName, declared.size()));
    }

    /**
     * Atomically swap a staging directory into the target location, backing up
     * any existing target first. Thin delegate to {@link AtomicDirSwap#atomicSwap}
     * (JCLAW-727) — retained here as the stable entry point for existing callers.
     */
    public static void atomicSwap(Path targetDir, Path stagingDir, Path backupDir,
                            boolean replacing) throws IOException {
        AtomicDirSwap.atomicSwap(targetDir, stagingDir, backupDir, replacing);
    }

    /**
     * Recursively delete {@code dir}. Thin delegate to
     * {@link AtomicDirSwap#deleteRecursive} (JCLAW-727) — retained here as the
     * stable entry point for existing callers (controllers, importer, tests).
     */
    public static void deleteRecursive(Path dir) throws IOException {
        AtomicDirSwap.deleteRecursive(dir);
    }

    /**
     * A JSON credentials file with every value masked, for an export or a read of an agent's older copy; a blank
     * placeholder holds nothing to hide and stays blank.
     */
    public static String stripCredentialsJson(@Nullable String content) {
        try {
            var json = JsonParser.parseString(content).getAsJsonObject();
            var stripped = new JsonObject();
            for (var entry : json.entrySet()) {
                var v = entry.getValue();
                boolean blank = v.isJsonPrimitive() && v.getAsJsonPrimitive().isString() && v.getAsString().isEmpty();
                stripped.addProperty(entry.getKey(), blank ? "" : "[CREDENTIAL]");
            }
            return PRETTY_GSON.toJson(stripped);
        } catch (Exception _) {
            return "{}";
        }
    }

    public static String formatViolations(List<SkillBinaryScanner.Violation> violations) {
        return violations.stream()
                .map(SkillBinaryScanner.Violation::describe)
                .collect(joining("; "));
    }

    /**
     * LLM sanitizer pass over the skill's text payload. Thin delegate to
     * {@link SkillSanitizer#sanitize} (JCLAW-727) — retained as the stable,
     * reflectively-invoked entry point; the pipeline batches, prompts, and
     * falls back to originals there.
     */
    static LinkedHashMap<String, String> sanitizeWithLlm(LinkedHashMap<String, String> fileContents) {
        return SkillSanitizer.sanitize(fileContents);
    }
}
