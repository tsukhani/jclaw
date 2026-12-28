package agents;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Skill version lifecycle management: semver comparison, patch bumping,
 * content diffing, frontmatter splitting, and directory hashing.
 *
 * <p>Extracted from {@link SkillLoader} to separate the version/diff concerns
 * from skill loading and caching.
 */
public final class SkillVersionManager {

    private SkillVersionManager() {}

    /** Semver returned when a SKILL.md has no parseable {@code version:} frontmatter entry. */
    private static final String DEFAULT_VERSION = "0.0.0";
    /** Initial version stamped onto a fresh SKILL.md whose frontmatter omits {@code version:}.
     *  Public so the promotion path ({@code SkillConformanceService}) stamps the same value
     *  the write path does, rather than carrying a second copy of the literal. */
    public static final String INITIAL_VERSION = "1.0.0";

    private static final Pattern FRONTMATTER_PATTERN = SkillFrontmatter.FENCED;
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^version:.*$");

    // --- Semver comparison ---

    /** Compare two semver strings ("1.2.3" vs "1.10.0"). Returns negative/0/positive like Comparable. */
    public static int compareVersions(String a, String b) {
        var pa = parseVersion(a);
        var pb = parseVersion(b);
        for (int i = 0; i < 3; i++) {
            int cmp = Integer.compare(pa[i], pb[i]);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    /** Parse "X.Y.Z" into int[3]. Missing or malformed components default to 0. */
    public static int[] parseVersion(String v) {
        var out = new int[]{0, 0, 0};
        if (v == null) return out;
        var parts = v.strip().split("\\.");
        IntStream.range(0, Math.min(3, parts.length)).forEach(i -> {
            try { out[i] = Integer.parseInt(parts[i].replaceAll("\\D.*", "")); }
            catch (NumberFormatException _) {}
        });
        return out;
    }

    /** Bump the patch component of a semver string. "1.2.3" → "1.2.4". */
    public static String bumpPatch(String v) {
        var p = parseVersion(v);
        return "%d.%d.%d".formatted(p[0], p[1], p[2] + 1);
    }

    // --- Frontmatter splitting ---

    public record FrontmatterSplit(@Nullable String frontmatter, @Nullable String body) {}

    public static FrontmatterSplit splitFrontmatter(@Nullable String content) {
        if (content == null) return new FrontmatterSplit(null, null);
        var matcher = FRONTMATTER_PATTERN.matcher(content);
        if (matcher.find() && matcher.start() == 0) {
            var end = matcher.end();
            if (end < content.length() && content.charAt(end) == '\n') end++;
            return new FrontmatterSplit(content.substring(0, end), content.substring(end));
        }
        return new FrontmatterSplit(null, content);
    }

    // --- Directory hashing ---

    /**
     * Compute a deterministic SHA-256 hash over every regular file in a skill directory.
     * Files are visited in sorted relative-path order; each file contributes its relative
     * path bytes plus a separator plus its content bytes.
     */
    public static String hashSkillDirectory(Path skillDir) throws IOException {
        if (!Files.isDirectory(skillDir)) return "";
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
        try (var walk = Files.walk(skillDir)) {
            var files = walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> skillDir.relativize(p).toString()))
                    .toList();
            for (var file : files) {
                var rel = skillDir.relativize(file).toString();
                digest.update(rel.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Files.readAllBytes(file));
                digest.update((byte) 0);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // --- SKILL.md finalization ---

    /**
     * Deterministically finalize a SKILL.md write inside a skill directory:
     * auto-bump patch on material change, preserve on no-op, inject version
     * if missing. See {@link SkillLoader#finalizeSkillMdWrite} for full contract.
     */
    public static String finalizeSkillMdWrite(Path targetPath, @Nullable String newContent) {
        try {
            return finalizeSkillMd(Files.exists(targetPath) ? Files.readString(targetPath) : null, newContent);
        } catch (IOException _) {
            return newContent == null ? "" : newContent;
        }
    }

    /** {@link #finalizeSkillMdWrite} over a file that holds {@code oldContent}, or over none where that is null. */
    public static String finalizeSkillMd(@Nullable String oldContent, @Nullable String newContent) {
        if (newContent == null) newContent = "";
        var llmVersion = extractExplicitVersion(newContent);
        if (oldContent == null) {
            return ensureVersionInFrontmatter(newContent, resolveVersion(llmVersion, INITIAL_VERSION));
        }
        var oldVersion = parseFrontmatterStringForVersion(oldContent)[0];
        var autoVersion = contentDiffersIgnoringVersion(oldContent, newContent)
                ? bumpPatch(oldVersion)
                : oldVersion;
        return ensureVersionInFrontmatter(newContent, resolveVersion(llmVersion, autoVersion));
    }

    /**
     * Return the version the LLM wrote in the new content's frontmatter, or {@code null}
     * if it declares none.
     */
    static @Nullable String extractExplicitVersion(@Nullable String content) {
        if (content == null) return null;
        var matcher = FRONTMATTER_PATTERN.matcher(content);
        if (!matcher.find() || matcher.start() != 0) return null;
        return declaredVersion(matcher.group(1));
    }

    /** The version a frontmatter declares: under {@code metadata} in the spec layout, at the top level in the earlier one. */
    private static @Nullable String declaredVersion(String frontmatter) {
        var parsed = SkillFrontmatter.parse(frontmatter);
        return parsed != null ? parsed.version() : SkillLoader.extractYamlValue(frontmatter, "version");
    }

    /**
     * Choose between an LLM-supplied version and the automatic target. The LLM wins
     * only when it writes a value that is a strict upgrade over the automatic target.
     */
    static String resolveVersion(@Nullable String llmVersion, String autoVersion) {
        if (llmVersion == null || llmVersion.isBlank()) return autoVersion;
        return compareVersions(llmVersion, autoVersion) > 0 ? llmVersion : autoVersion;
    }

    static String[] parseFrontmatterStringForVersion(@Nullable String content) {
        if (content == null) return new String[]{DEFAULT_VERSION};
        var matcher = FRONTMATTER_PATTERN.matcher(content);
        if (matcher.find() && matcher.start() == 0) {
            var version = declaredVersion(matcher.group(1));
            return new String[]{version != null ? version : DEFAULT_VERSION};
        }
        return new String[]{DEFAULT_VERSION};
    }

    /**
     * True if the two SKILL.md strings differ in any way other than their version. A YAML
     * frontmatter is compared in the spec layout, so a rewrite that only moves keys under
     * {@code metadata} is not a material change.
     */
    public static boolean contentDiffersIgnoringVersion(String a, String b) {
        return !withoutVersion(a).equals(withoutVersion(b));
    }

    private static String withoutVersion(@Nullable String content) {
        if (content == null) return "";
        var matcher = FRONTMATTER_PATTERN.matcher(content);
        var parsed = matcher.find() && matcher.start() == 0 ? SkillFrontmatter.parse(matcher.group(1)) : null;
        var normalized = parsed != null
                ? parsed.setVersion(null).render() + content.substring(matcher.end())
                : VERSION_LINE.matcher(content).replaceAll("");
        return normalized.replaceAll("\\n\\n+", "\n\n");
    }

    /**
     * Ensure the frontmatter of {@code content} declares the given version, inserting or
     * overwriting as needed. A YAML frontmatter is rewritten in the spec layout, with the
     * version under {@code metadata}; one that is not YAML gets a top-level line, as before.
     */
    static String ensureVersionInFrontmatter(String content, String targetVersion) {
        if (content == null) content = "";
        var matcher = FRONTMATTER_PATTERN.matcher(content);
        if (!matcher.find() || matcher.start() != 0) {
            var v = targetVersion != null ? targetVersion : INITIAL_VERSION;
            return SkillFrontmatter.empty().setVersion(v).render() + "\n" + content;
        }
        var parsed = SkillFrontmatter.parse(matcher.group(1));
        if (parsed != null) {
            if (targetVersion != null || parsed.version() == null) {
                parsed.setVersion(targetVersion != null ? targetVersion : INITIAL_VERSION);
            }
            var end = matcher.end();
            if (end < content.length() && content.charAt(end) == '\n') end++;
            return parsed.render() + content.substring(end);
        }
        var frontmatter = matcher.group(1);
        var before = content.substring(0, matcher.start(1));
        var after = content.substring(matcher.end(1));
        var hasVersion = VERSION_LINE.matcher(frontmatter).find();
        String newFrontmatter;
        if (hasVersion) {
            if (targetVersion != null) {
                newFrontmatter = VERSION_LINE.matcher(frontmatter).replaceFirst("version: " + targetVersion);
            } else {
                newFrontmatter = frontmatter;
            }
        } else {
            var v = targetVersion != null ? targetVersion : INITIAL_VERSION;
            // Always append. Inserting after the `description:` line landed the version
            // inside a block scalar (`description: >-`), splitting the header from its
            // indented body and corrupting the description — see skills/bento-slides.
            newFrontmatter = frontmatter.stripTrailing() + "\nversion: " + v;
        }
        return before + newFrontmatter + after;
    }
}
