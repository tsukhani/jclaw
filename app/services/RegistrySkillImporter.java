package services;

import agents.SkillFrontmatter;
import agents.SkillLoader;
import org.jspecify.annotations.Nullable;
import services.scanners.Scanner;
import services.scanners.ScannerRegistry;
import utils.BuiltInSkills;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Imports a skill from the external catalog into JClaw's global registry:
 * <ol>
 *   <li>Fetch the skill's files into a staging dir, routed by source provider:
 *       {@link GithubSkillFetcher} for the static GitHub dump (mastra),
 *       {@link ClawhubSkillFetcher} for the dynamic ClawHub registry;</li>
 *   <li>{@link SkillConformanceService} rewrites it to the skill-creator contract
 *       (tool-name mapping, frontmatter normalization) and REJECTS anything that
 *       still can't conform;</li>
 *   <li>{@link SkillPromotionService#publish} runs the shared malware scan,
 *       conversion to the vault format ({@link SkillVaultConverter}, JF-410),
 *       secret sanitization and atomic write to the global registry — the path
 *       agent-workspace promotion uses.</li>
 * </ol>
 * The fetch is the only provider-specific stage; conform → scan → sanitize →
 * publish is shared. The operator chose direct-to-global, so a successful import
 * is live immediately; the conformance gate + scan + sanitize are the safety
 * stack standing in for the human review that workspace promotion would provide.
 */
public final class RegistrySkillImporter {

    private static final String CATEGORY = "skills";
    /** How many unscanned files a warning names before it counts the rest. */
    private static final int NAMED_FILES = 5;

    private RegistrySkillImporter() {}

    /** EXISTS: an upload would replace a library skill, and waits for the operator to confirm. */
    public enum Outcome { IMPORTED, FAILED, EXISTS }

    /**
     * @param warnings       what the operator should know about a skill that did import, in words
     * @param conversion     what converting it to the vault format did, its warnings among the checks; null unless
     *                       it imported
     * @param version        the version the library now holds, once imported
     * @param replacedVersion the version of the library copy it replaced, or null when it was new to the library; for
     *                       {@link Outcome#EXISTS}, the library's version
     * @param heldByAgents   an agent holds a copy of a skill of this name, so updating to this version also needs
     *                       values set
     * @param replacesOldFormat for {@link Outcome#EXISTS}: the library copy it would replace is in the old format, so
     *                       the confirmation says the upload is converted
     */
    public record ImportResult(Outcome outcome, @Nullable String skillName, @Nullable String message,
                               List<String> warnings, SkillVaultConverter.@Nullable Conversion conversion,
                               @Nullable String version, @Nullable String replacedVersion, boolean heldByAgents,
                               boolean replacesOldFormat) {

        public boolean ok() { return outcome == Outcome.IMPORTED; }

        static ImportResult fail(@Nullable String message) {
            return new ImportResult(Outcome.FAILED, null, message, List.of(), null, null, null, false, false);
        }

        /** This result with the clutter a fetch never downloaded named as left out, ahead of what converting left out. */
        ImportResult withLeftOut(List<SkillVaultConverter.LeftOut> notFetched) {
            if (conversion == null || notFetched.isEmpty()) return this;
            return new ImportResult(outcome, skillName, message, warnings, conversion.withLeftOut(notFetched), version,
                    replacedVersion, heldByAgents, replacesOldFormat);
        }

        /** This result with {@code more} warnings after its own, among the conversion's checks too. */
        ImportResult withWarnings(List<String> more) {
            if (conversion == null || more.isEmpty()) return this;
            var all = new ArrayList<>(warnings);
            all.addAll(more);
            return new ImportResult(outcome, skillName, message, List.copyOf(all), conversion.withWarnings(more), version,
                    replacedVersion, heldByAgents, replacesOldFormat);
        }
    }

    /**
     * Import the catalog skill {@code skillId} into the global registry, fetching
     * its files from the source named by {@code provider}: {@code "clawhub"} uses
     * the ClawHub API (slug = skillId, owner-qualified by {@code owner} since
     * clawhub slugs aren't globally unique); anything else (the GitHub dump)
     * parses {@code source} as {@code owner/repo}. Never throws — failures return
     * {@code ok=false} with a human-readable message.
     */
    public static ImportResult importToGlobal(@Nullable String provider, String source,
                                             String skillId, @Nullable String owner) {
        if (skillId == null || skillId.isBlank()) {
            return ImportResult.fail("missing skill id");
        }

        Path staged;
        try {
            staged = Files.createTempDirectory("jclaw-import-");
        } catch (IOException e) {
            return ImportResult.fail("could not stage import: " + e.getMessage());
        }

        try {
            // Fetch — the only provider-specific stage.
            boolean fetchOk;
            String fetchMsg;
            List<SkillVaultConverter.LeftOut> notFetched = List.of();
            List<String> fetchWarnings = List.of();
            if ("clawhub".equalsIgnoreCase(provider)) {
                var f = ClawhubSkillFetcher.fetch(skillId, owner, staged);   // skillId == clawhub slug
                fetchOk = f.ok();
                fetchMsg = f.message();
            } else {
                var parts = source == null ? new String[0] : source.split("/");
                if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                    return ImportResult.fail("invalid source '%s' (expected owner/repo)".formatted(source));
                }
                var f = GithubSkillFetcher.fetch(parts[0], parts[1], skillId, staged);
                fetchOk = f.ok();
                fetchMsg = f.message();
                notFetched = f.leftOut();
                fetchWarnings = f.notFetched();
            }
            if (!fetchOk) return ImportResult.fail(fetchMsg);

            var result = conformAndPublish(staged, skillId, source, "%s (%s)".formatted(source, provider), null);
            return result.withLeftOut(notFetched).withWarnings(fetchWarnings);
        } finally {
            try {
                SkillPromotionService.deleteRecursive(staged);
            } catch (IOException e) {
                EventLogger.warn(CATEGORY, "Import: temp cleanup failed: " + e.getMessage());
            }
        }
    }

    /**
     * Import an uploaded skill zip: JClaw's export, or a skill built for Claude. It runs the catalog
     * import's checks and conversion, and the result says what converting it changed. Never throws.
     *
     * <p>Replacing a library skill of the same name takes {@code replace}, and an upload that
     * declares a version older than the library's is refused even with it, as promotion refuses
     * one: the version manager would otherwise stamp the older content with a higher number.
     */
    public static ImportResult importZip(Path zip, String fileName, boolean replace) {
        Path staged;
        try {
            staged = Files.createTempDirectory("jclaw-upload-");
        } catch (IOException e) {
            return ImportResult.fail("could not stage import: " + e.getMessage());
        }
        try {
            var root = SkillZip.extract(zip, staged);
            var fallbackName = root.equals(staged.toAbsolutePath().normalize())
                    ? fileName.replaceFirst("(?i)\\.(zip|skill)$", "")
                    : root.getFileName().toString();
            var declared = SkillFrontmatter.of(Files.readString(root.resolve("SKILL.md")));
            var declaredVersion = declared != null ? declared.version() : null;
            return conformAndPublish(root, fallbackName, "uploaded", "an uploaded zip (" + fileName + ")",
                    name -> replaceCheck(name, declaredVersion, replace));
        } catch (IllegalArgumentException e) {
            return ImportResult.fail(e.getMessage());
        } catch (IOException e) {
            return ImportResult.fail("could not read the zip: " + e.getMessage());
        } finally {
            try {
                SkillPromotionService.deleteRecursive(staged);
            } catch (IOException e) {
                EventLogger.warn(CATEGORY, "Import: temp cleanup failed: " + e.getMessage());
            }
        }
    }

    /**
     * Stops an upload that would replace a library skill: refused when it declares an older version,
     * held for confirmation otherwise. Null lets it through.
     */
    private static @Nullable ImportResult replaceCheck(String name, @Nullable String declaredVersion, boolean replace) {
        var libraryDir = SkillLoader.globalSkillsPath().resolve(name);
        var existing = libraryDir.resolve("SKILL.md");
        if (!Files.isRegularFile(existing)) return null;
        var info = SkillLoader.parseSkillFile(existing);
        var libraryVersion = info != null ? info.version() : "0.0.0";
        if (declaredVersion != null) {
            var uploaded = SkillConformanceService.resolveVersion(declaredVersion);
            if (SkillLoader.compareVersions(uploaded, libraryVersion) < 0) {
                return ImportResult.fail("'%s' is in the library at version %s, and this upload is the older %s."
                        .formatted(name, libraryVersion, uploaded));
            }
        }
        if (replace) return null;
        boolean old = SkillVaultConverter.isOldFormat(libraryDir);
        var message = old
                ? ("'%s' is already in the library at version %s, in the old format. Replace it with this upload? JClaw"
                        + " converts the upload to the vault format and tells you what it changed.").formatted(name, libraryVersion)
                : "'%s' is already in the library at version %s. Replace it with this upload?".formatted(name, libraryVersion);
        return new ImportResult(Outcome.EXISTS, name, message, List.of(), null, null, libraryVersion, false, old);
    }

    /**
     * Conform → reserved-name check → {@code beforePublish}, which may stop the import → scan,
     * convert to the vault format, sanitize and publish: the steps every import shares.
     */
    private static ImportResult conformAndPublish(Path staged, String fallbackName, String provenance, String origin,
                                                  @Nullable Function<String, @Nullable ImportResult> beforePublish) {
        var conform = SkillConformanceService.conform(staged, fallbackName, provenance);
        var name = conform.skillName();
        if (!conform.ok() || name == null) return ImportResult.fail(conform.message());

        if (BuiltInSkills.isBuiltIn(name)) {
            return ImportResult.fail("'%s' is a reserved built-in skill and cannot be imported".formatted(name));
        }
        var stop = beforePublish != null ? beforePublish.apply(name) : null;
        if (stop != null) return stop;

        var libraryDir = SkillLoader.globalSkillsPath().resolve(name);
        var replaced = SkillLoader.parseSkillFile(libraryDir.resolve("SKILL.md"));
        var published = SkillPromotionService.publish(staged, name, null);
        return switch (published) {
            case SkillPromotionService.Published.Refused(var refusal) -> ImportResult.fail(switch (refusal) {
                case MALWARE -> "skill failed the malware scan";
                case CONVERSION -> "skill could not be converted to the vault format";
                case WRITE -> "skill could not be written to the registry";
            });
            case SkillPromotionService.Published.Done(var conversion) ->
                    imported(name, origin, libraryDir, replaced, conversion);
        };
    }

    private static ImportResult imported(String name, String origin, Path libraryDir, SkillLoader.@Nullable SkillInfo replaced,
                                         SkillVaultConverter.Conversion conversion) {
        EventLogger.info(CATEGORY, "Imported skill '%s' from %s".formatted(name, origin));
        var unscanned = unscannedWarning(anyScannerEnabled(), binaryFiles(libraryDir));
        var warnings = unscanned != null ? List.of(unscanned) : List.<String>of();
        var now = SkillLoader.parseSkillFile(libraryDir.resolve("SKILL.md"));
        return new ImportResult(Outcome.IMPORTED, name, "imported", warnings, conversion.withWarnings(warnings),
                now != null ? now.version() : null, replaced != null ? replaced.version() : null,
                SkillPromotionService.heldByAnyAgent(name), false);
    }

    private static boolean anyScannerEnabled() {
        return ScannerRegistry.createDefaultScanners().stream().anyMatch(Scanner::isEnabled);
    }

    /** The published skill's binary files, the ones the malware scan reads. */
    private static List<String> binaryFiles(Path skillDir) {
        try {
            return publishedFiles(skillDir).stream().filter(f -> !SkillLoader.isTextFile(f)).toList();
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Import: could not list the published files: " + e.getMessage());
            return List.of();
        }
    }

    /** Every regular file of the published skill, relative and sorted; a symbolic link is not one. */
    private static List<String> publishedFiles(Path skillDir) throws IOException {
        try (var walk = Files.walk(skillDir)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> skillDir.relativize(p).toString().replace(File.separatorChar, '/'))
                    .sorted().toList();
        }
    }

    /** The warning an import carries when no scanner checked its binaries; null when one did, or there were none. */
    public static @Nullable String unscannedWarning(boolean scannerEnabled, List<String> binaryFiles) {
        if (scannerEnabled || binaryFiles.isEmpty()) return null;
        var named = String.join(", ", binaryFiles.subList(0, Math.min(NAMED_FILES, binaryFiles.size())));
        var more = binaryFiles.size() > NAMED_FILES ? " and %d more".formatted(binaryFiles.size() - NAMED_FILES) : "";
        return "No malware scanner is set up, so this skill's binary files were not scanned: %s%s. %s"
                .formatted(named, more, "Set one up in Settings → Malware and Virus Scanners.");
    }
}
