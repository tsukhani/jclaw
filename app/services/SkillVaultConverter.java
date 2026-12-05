package services;

import org.jspecify.annotations.Nullable;
import utils.BuiltInSkills;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Brings a skill into the vault format (JF-410), the one format import, upload and promotion write to the library:
 * SKILL.md at the root declaring every value the skill needs in its {@code secrets} block, scripts and binaries in
 * {@code tools/}, documents and data in {@code references/}, and no value anywhere. Each value a {@code credentials/}
 * file or another values file holds becomes a declaration and the file is removed; a key in any other text file is
 * replaced in place by {@code $NAME}; every other file moves into {@code tools/} or {@code references/}, SKILL.md's
 * paths following it; repository clutter is left out.
 *
 * <p>The converter reads values only to name and classify them. It returns the converted files and a record of what
 * it did, which the Skills page shows and an event carries, so it never holds a value, a masked value or a value's
 * length; and it logs nothing.
 */
public final class SkillVaultConverter {

    private SkillVaultConverter() {}

    static final String SKILL_MD = "SKILL.md";
    static final String TOOLS = "tools/";
    static final String REFERENCES = "references/";
    static final String CREDENTIALS = "credentials/";
    public static final String SECRET = "secret";
    public static final String SETTING = "setting";
    /** A text file larger than this is not read for keys, as a binary file is not. */
    private static final long MAX_SCANNED_BYTES = 2L * 1024 * 1024;
    /** How much of a file too large to read is looked at to tell text from binary. */
    private static final int SNIFFED_BYTES = 8192;
    private static final int MAX_DECLARED = 32;
    private static final String WHOLE_FILE = "the whole file";

    /** A value the conversion declared: its name, its kind ({@value #SECRET} or {@value #SETTING}) and where it was. */
    public record Declared(String name, String kind, String origin) {}

    /**
     * A file, or a folder that kept its name ({@code files} counts its files), and where it moved. {@code linkUpdated}
     * when SKILL.md named the old path and now names the new one; {@code note} says why a file kept its folder.
     */
    public record Moved(String from, String to, int files, boolean linkUpdated, @Nullable String note) {}

    /** A path left out of the skill as repository clutter, and what it is. */
    public record LeftOut(String path, String why) {}

    /**
     * A file that held a value, and what became of it: {@code removed} with its values declared,
     * {@code removed-already-declared} when SKILL.md declared them all before, {@code removed-undeclared} when nothing
     * could be declared from it ({@code why} says why), {@code keys-replaced} with each key now {@code $NAME}, or
     * {@code values-removed}, SKILL.md with the keys its secrets block held cut from the declarations it names.
     */
    public record ValueFile(String path, String outcome, List<String> names, @Nullable String why) {}

    /**
     * Something to act on, shown outside a result's details: {@code script}, a tools/ file that still reads a file the
     * conversion removed ({@code reads}) and the {@code names} it should read instead; {@code moved}, one that still
     * names a path that moved to {@code movedTo}; {@code keys-replaced}, a script whose keys are now {@code $NAME}
     * text; {@code dropped}, a file removed with nothing declared ({@code reason}); {@code warning}, the converter's or
     * an import's own warning ({@code text}). A conversion lists them in that order of kinds: what breaks a script
     * first, then what was lost, then the rest.
     */
    public record Check(String kind, @Nullable String script, @Nullable String reads, List<String> names,
                        @Nullable String movedTo, @Nullable String file, @Nullable String reason, @Nullable String text) {

        public static Check script(String script, String reads, List<String> names) {
            return new Check("script", script, reads, List.copyOf(names), null, null, null, null);
        }

        public static Check moved(String script, String reads, String movedTo) {
            return new Check("moved", script, reads, List.of(), movedTo, null, null, null);
        }

        public static Check keysReplaced(String script, List<String> names) {
            return new Check("keys-replaced", script, null, List.copyOf(names), null, null, null, null);
        }

        public static Check dropped(String file, String reason) {
            return new Check("dropped", null, null, List.of(), null, file, reason, null);
        }

        public static Check warning(String text) {
            return new Check("warning", null, null, List.of(), null, null, null, text);
        }
    }

    /**
     * What converting did. {@code declaresValues}: the converted SKILL.md declares a required value, new or not, so an
     * agent that adds the skill shows Needs values until it is set.
     */
    public record Conversion(List<Declared> declared, List<ValueFile> valueFiles, List<Moved> moved,
                             List<LeftOut> leftOut, List<Check> checks, boolean declaresValues) {

        /** Whether converting changed anything, clutter left out included. */
        public boolean changed() {
            return !declared.isEmpty() || !valueFiles.isEmpty() || !moved.isEmpty() || !leftOut.isEmpty();
        }

        /**
         * Whether the skill is in the old format, which the Skills page marks: converting it would do more than leave
         * out clutter, because it keeps a {@code credentials/} folder, a file holding a key, or a file outside SKILL.md,
         * tools/ and references/.
         */
        public boolean oldFormat() {
            return !valueFiles.isEmpty() || !moved.isEmpty();
        }

        /** This record with an import's {@code warnings} after its own checks, so a result shows them in one list. */
        public Conversion withWarnings(List<String> warnings) {
            if (warnings.isEmpty()) return this;
            var all = new ArrayList<>(checks);
            for (var w : warnings) all.add(Check.warning(w));
            return new Conversion(declared, valueFiles, moved, leftOut, List.copyOf(all), declaresValues);
        }
    }

    /** A converted file: {@code text} when the conversion rewrote it, otherwise the bytes of {@code source}. */
    public record Output(Path source, @Nullable String text) {}

    /** The converted skill, by path, and the record of what converting did. */
    public record Converted(Conversion conversion, Map<String, Output> files) {}

    // ------------------------------------------------------------------ clutter

    private static final Map<String, String> CLUTTER_DIRS_ANYWHERE = Map.ofEntries(
            Map.entry(".git", "version control files, not part of the skill"),
            Map.entry(".vscode", "editor settings"),
            Map.entry(".idea", "editor settings"),
            Map.entry(".devcontainer", "editor settings"),
            Map.entry("__MACOSX", "macOS archive files"),
            Map.entry("__pycache__", "cache files, not part of the skill"),
            Map.entry(".pytest_cache", "cache files, not part of the skill"),
            Map.entry(".mypy_cache", "cache files, not part of the skill"),
            Map.entry(".ruff_cache", "cache files, not part of the skill"));
    private static final Map<String, String> CLUTTER_DIRS_AT_ROOT = Map.of(
            ".github", "repository files, not part of the skill",
            ".gitlab", "repository files, not part of the skill",
            ".circleci", "repository files, not part of the skill");
    private static final Map<String, String> CLUTTER_FILES_ANYWHERE = Map.of(
            ".DS_Store", "macOS folder settings",
            "Thumbs.db", "Windows folder settings",
            "desktop.ini", "Windows folder settings",
            ".gitignore", "version control files, not part of the skill",
            ".gitattributes", "version control files, not part of the skill",
            ".gitmodules", "version control files, not part of the skill",
            ".editorconfig", "editor settings");
    private static final Map<String, String> CLUTTER_FILES_AT_ROOT = Map.of(
            ".gitlab-ci.yml", "repository files, not part of the skill",
            ".travis.yml", "repository files, not part of the skill",
            "azure-pipelines.yml", "repository files, not part of the skill",
            "Jenkinsfile", "repository files, not part of the skill",
            ".pre-commit-config.yaml", "repository files, not part of the skill");

    /**
     * What {@code path}, relative to a skill's root, is when it is repository clutter the skill is converted without:
     * the left-out path, a folder ending in {@code /}, and why. Null for a file that is part of the skill. A license is
     * never clutter, since an outside skill's license may require its notice to travel with it.
     */
    static @Nullable LeftOut leftOutAs(String path) {
        var parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            var part = parts[i];
            var prefix = String.join("/", Arrays.copyOfRange(parts, 0, i + 1));
            if (i < parts.length - 1) {
                var why = CLUTTER_DIRS_ANYWHERE.get(part);
                if (why == null && i == 0) why = CLUTTER_DIRS_AT_ROOT.get(part);
                if (why != null) return new LeftOut(prefix + "/", why);
            } else {
                var why = CLUTTER_FILES_ANYWHERE.get(part);
                if (why == null && i == 0) why = CLUTTER_FILES_AT_ROOT.get(part);
                if (why == null && (part.endsWith(".pyc") || part.endsWith(".swp") || part.endsWith("~"))) {
                    why = part.endsWith(".pyc") ? "cache files, not part of the skill" : "editor settings";
                }
                if (why != null) return new LeftOut(prefix, why);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ classes

    private static final Set<String> SCRIPT_EXTENSIONS = Set.of(".py", ".sh", ".bash", ".zsh", ".js", ".mjs", ".cjs",
            ".ts", ".rb", ".pl", ".php", ".ps1", ".lua", ".exe", ".dll", ".so", ".dylib", ".jar");
    private static final Set<String> MANIFESTS = Set.of("requirements.txt", "pyproject.toml", "uv.lock", "Pipfile",
            "Pipfile.lock", "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "bun.lockb", "Gemfile",
            "Gemfile.lock", "go.mod", "go.sum", "Cargo.toml", "Cargo.lock", "Makefile", "justfile");
    private static final Set<String> TOOL_FOLDERS = Set.of("scripts", "script", "bin");
    /** Flattened into references/; credentials/ reaches here only with its documents, the rest of it being values. */
    private static final Set<String> REFERENCE_FOLDERS = Set.of("docs", "doc", "reference", "refs", "credentials");
    /** The only names a credentials/ file is a document by, apart from a document's extension. */
    private static final Set<String> README_NAMES = Set.of("readme", "readme.md", "readme.txt");
    /** A file of values that shows the form they take, as {@code .env.example} does: its values are examples. */
    private static final Pattern TEMPLATE_NAME = Pattern.compile(
            "(?i)(?:^|[._-])(?:example|sample|template|tmpl|dist)(?:[._-]|$)");

    /** Each library folder's last answer, kept while its files keep their sizes and times. */
    private static final Map<Path, Fingerprinted> OLD_FORMAT_CACHE = new ConcurrentHashMap<>();

    private record Fingerprinted(String fingerprint, boolean oldFormat) {}

    /**
     * Whether the library skill in {@code skillDir} is in the old format, from the converter's own dry run. The answer
     * is kept while the folder's files keep their sizes and times, so listing the library reads each skill once.
     */
    public static boolean isOldFormat(Path skillDir) {
        var folder = skillDir.getFileName();
        // Built-ins never take the mark: no import can replace one, so nothing could clear it.
        if (folder == null || BuiltInSkills.isBuiltIn(folder.toString())) return false;
        try {
            var fingerprint = fingerprint(skillDir);
            var cached = OLD_FORMAT_CACHE.get(skillDir);
            if (cached != null && cached.fingerprint().equals(fingerprint)) return cached.oldFormat();
            var old = convert(skillDir).conversion().oldFormat();
            // A deleted, renamed or staging folder's answer would otherwise stay for the life of the process.
            OLD_FORMAT_CACHE.keySet().removeIf(p -> !Files.isDirectory(p));
            OLD_FORMAT_CACHE.put(skillDir, new Fingerprinted(fingerprint, old));
            return old;
        } catch (IOException | UncheckedIOException _) {
            // Files.walk throws unchecked when a folder goes while it is walked, as an import's staging folder does.
            return false;
        }
    }

    private static String fingerprint(Path dir) throws IOException {
        var out = new StringBuilder();
        for (var relative : listFiles(dir)) {
            var file = dir.resolve(relative);
            out.append(relative).append(':').append(Files.size(file)).append(':')
                    .append(Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis()).append('\n');
        }
        return out.toString();
    }

    /**
     * Convert the skill in {@code skillDir}, which is only read: the result holds the converted files, each with its
     * new path, and what converting did. A skill already in the format comes back with every file where it was and
     * unchanged, and an empty record.
     */
    public static Converted convert(Path skillDir) throws IOException {
        return new Run(skillDir).run();
    }

    /** Every regular file under {@code dir}, as a {@code /}-separated relative path, sorted; a link is not one. */
    static List<String> listFiles(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .sorted().toList();
        }
    }

    /** One conversion's working state. */
    private static final class Run {
        private final Path dir;
        private final String folderName;
        private final List<LeftOut> leftOut = new ArrayList<>();
        private final Set<String> leftOutPaths = new HashSet<>();
        private final List<ValueFile> valueFiles = new ArrayList<>();
        private final List<Check> checks = new ArrayList<>();
        private final Map<String, String> rewritten = new HashMap<>();
        /**
         * Removed files and the names their values are declared under: a script that still reads one is named with
         * them, since import leaves rewriting scripts to skill-creator.
         */
        private final Map<String, List<String>> removed = new LinkedHashMap<>();
        /** Kept text files too large to read for keys, named in a check. */
        private final List<String> unread = new ArrayList<>();
        private final Set<String> credentialsValues = new HashSet<>();
        private final Book book;

        Run(Path dir) throws IOException {
            this.dir = dir;
            var name = dir.getFileName();
            this.folderName = name == null ? "" : name.toString();
            var skillMd = text(SKILL_MD);
            var existing = new LinkedHashSet<String>();
            if (skillMd != null) {
                for (var d : SkillSecrets.declaredIn(skillMd)) existing.add(d.name());
                for (var d : SkillSecrets.settingsIn(skillMd)) existing.add(d.name());
            }
            this.book = new Book(existing);
        }

        Converted run() throws IOException {
            var kept = new ArrayList<String>();
            for (var path : listFiles(dir)) {
                var clutter = leftOutAs(path);
                if (clutter == null) {
                    kept.add(path);
                } else if (leftOutPaths.add(clutter.path())) {
                    leftOut.add(clutter);
                }
            }

            for (var path : kept) {
                if (isCredentialsValues(path)) {
                    credentialsValues.add(path);
                    readValuesFile(path);
                }
            }
            var inPlace = new LinkedHashMap<String, List<SkillKeyFinder.Found>>();
            for (var path : kept) {
                if (credentialsValues.contains(path)) continue;
                var text = path.equals(SKILL_MD) ? skillMdWithoutDeclaredValues() : text(path);
                if (text == null) {
                    if (!path.equals(SKILL_MD) && tooLargeToRead(path)) unread.add(path);
                    continue;
                }
                var found = SkillKeyFinder.find(text, path.equals(SKILL_MD) ? declarationBlock(text) : null);
                // Code is kept whatever it holds: a module of constants is imported by the scripts beside it.
                boolean code = path.equals(SKILL_MD) || isScript(path) || isTool(path);
                if (!code && isValuesFile(path, text, found)) {
                    readValuesFile(path);
                } else if (!found.isEmpty()) {
                    inPlace.put(path, found);
                }
            }
            var placed = place(kept);
            var replacedNames = new LinkedHashMap<String, List<String>>();
            for (var entry : inPlace.entrySet()) {
                var path = entry.getKey();
                var at = placed.getOrDefault(path, path);
                var names = new ArrayList<String>();
                for (var f : entry.getValue()) names.add(book.declareFound(f, "%s (line %d)".formatted(at, f.line())));
                var source = rewritten.containsKey(path) ? rewritten.get(path) : Files.readString(dir.resolve(path));
                var replaced = SkillKeyFinder.replace(source, entry.getValue(), names);
                rewritten.put(path, replaced);
                book.reline(at, replaced);
                var distinct = List.copyOf(new LinkedHashSet<>(names));
                valueFiles.add(new ValueFile(at, "keys-replaced", distinct, null));
                replacedNames.put(path, distinct);
            }
            var moved = movedRecords(placed);
            var skillMd = skillMdAfter(placed, moved);

            for (var entry : replacedNames.entrySet()) {
                var at = placed.getOrDefault(entry.getKey(), entry.getKey());
                if (isScript(at)) checks.add(Check.keysReplaced(at, entry.getValue()));
            }
            scriptChecks(placed);
            for (var path : unread) {
                checks.add(Check.warning(("JClaw did not read %s for keys, since it is larger than %d MB: check that it"
                        + " holds none.").formatted(placed.getOrDefault(path, path), MAX_SCANNED_BYTES / (1024 * 1024))));
            }
            checks.sort(Comparator.comparingInt(Run::rank));

            var files = new LinkedHashMap<String, Output>();
            for (var path : kept) {
                if (removed.containsKey(path)) continue;
                var to = placed.getOrDefault(path, path);
                var text = path.equals(SKILL_MD) ? skillMd : rewritten.get(path);
                var original = path.equals(SKILL_MD) ? text(SKILL_MD) : null;
                files.put(to, new Output(dir.resolve(path), text != null && !text.equals(original) ? text : null));
            }
            var declared = book.added();
            boolean declaresValues = skillMd != null && declaresRequired(skillMd);
            return new Converted(new Conversion(declared, List.copyOf(valueFiles), List.copyOf(moved), List.copyOf(leftOut),
                    List.copyOf(checks), declaresValues), files);
        }

        // -------------------------------------------------------------- values

        /** Declare every value the file holds and remove it; one that cannot be read is removed with a check line. */
        private void readValuesFile(String path) throws IOException {
            var text = text(path);
            if (text == null) {
                boolean large = Files.size(dir.resolve(path)) > MAX_SCANNED_BYTES;
                valueFiles.add(new ValueFile(path, "removed-undeclared", List.of(),
                        large ? "too large to read" : "a binary file, which JClaw cannot read names from"));
                checks.add(Check.dropped(path, large ? "JClaw does not read a file this large"
                        : "JClaw cannot read names from a binary file"));
                removed.put(path, List.of());
                return;
            }
            var values = SkillValueFiles.read(path, text);
            if (values.isEmpty()) {
                valueFiles.add(new ValueFile(path, "removed-undeclared", List.of(), "it holds no value"));
                removed.put(path, List.of());
                return;
            }
            var names = new ArrayList<String>();
            boolean allExisting = true;
            for (var v : values) {
                var origin = "%s (%s)".formatted(path, v.key() == null ? WHOLE_FILE : v.key());
                var name = book.declare(v.name(), v.value(), origin);
                if (!names.contains(name)) names.add(name);
                allExisting &= book.existing.contains(name);
            }
            valueFiles.add(allExisting
                    ? new ValueFile(path, "removed-already-declared", List.copyOf(names), null)
                    : new ValueFile(path, "removed", List.copyOf(names), null));
            removed.put(path, List.copyOf(names));
        }

        /**
         * A {@code credentials/} file read as values: any but a document, such as the folder's README, that JClaw can
         * read for keys. One it cannot read, a PDF or one too large, is dropped, since no value may reach the library.
         */
        private boolean isCredentialsValues(String path) throws IOException {
            if (!path.startsWith(CREDENTIALS)) return false;
            var name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            boolean document = README_NAMES.contains(name) || SkillValueFiles.isDocument(name);
            return !document || text(path) == null;
        }

        /**
         * A file outside {@code credentials/} that holds values and nothing else, or keys and nothing else, as a PEM
         * file does. A document never is one. In a file of values every value the redactor masks counts, whatever
         * its shape, unless the file is a template whose values are examples.
         */
        private static boolean isValuesFile(String path, String text, List<SkillKeyFinder.Found> found) {
            if (SkillValueFiles.isDocument(path)) return false;
            if (SkillValueFiles.onlyValues(path, text)) {
                return !found.isEmpty() || !isTemplate(path) && SkillKeyFinder.flagsAValue(text);
            }
            return !found.isEmpty() && coversAll(text, found);
        }

        private static boolean isTemplate(String path) {
            return TEMPLATE_NAME.matcher(path.substring(path.lastIndexOf('/') + 1)).find();
        }

        /** A check's place: each script's lines as they were found, then dropped files, then warnings. */
        private static int rank(Check check) {
            return switch (check.kind()) {
                case "dropped" -> 1;
                case "warning" -> 2;
                default -> 0;
            };
        }

        /** Whether the keys found are all the file holds, apart from space, as in a key file such as a PEM. */
        private static boolean coversAll(String text, List<SkillKeyFinder.Found> found) {
            int at = 0;
            for (var f : found) {
                if (!text.substring(at, f.start()).isBlank()) return false;
                at = f.end();
            }
            return text.substring(at).isBlank();
        }

        private static final Pattern DECLARATION_LINE = Pattern.compile(
                "(\\s*(?:(?:setting|renewed)\\s+)?(?:export\\s+)?([A-Za-z_]\\w*)\\s*=)([^#]*?)(\\s*#.*)?");

        /**
         * SKILL.md with each key its declaration block holds cut out, since every agent reads the block: a line's
         * example or description loses the key, and a comment line holding one goes. The names it was cut from are
         * recorded, never the key.
         */
        private @Nullable String skillMdWithoutDeclaredValues() throws IOException {
            var text = text(SKILL_MD);
            if (text == null) return null;
            var block = declarationBlock(text);
            if (block == null) return text;
            var found = SkillKeyFinder.find(text, null).stream()
                    .filter(f -> f.start() < block.end() && f.end() > block.start()).toList();
            if (found.isEmpty()) return text;
            var lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
            var names = new LinkedHashSet<String>();
            int lineStart = 0;
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                int start = lineStart;
                int end = lineStart + line.length();
                lineStart = end + 1;
                var onLine = found.stream().filter(f -> f.start() < end && f.end() > start).toList();
                if (onLine.isEmpty()) continue;
                var m = DECLARATION_LINE.matcher(line);
                if (!m.matches()) {
                    lines.set(i, null);
                    continue;
                }
                names.add(m.group(2));
                int descriptionAt = m.group(4) == null ? line.length() : m.start(4);
                boolean inDescription = onLine.stream().anyMatch(f -> f.end() > start + descriptionAt);
                boolean inExample = onLine.stream().anyMatch(f -> f.start() < start + descriptionAt);
                var example = inExample ? "" : m.group(3);
                var description = m.group(4) == null || inDescription ? "" : m.group(4);
                lines.set(i, m.group(1) + example + description);
            }
            var cut = String.join("\n", lines.stream().filter(Objects::nonNull).toList());
            rewritten.put(SKILL_MD, cut);
            valueFiles.add(new ValueFile(SKILL_MD, "values-removed", List.copyOf(names),
                    "its secrets section held them, where every agent reads them"));
            checks.add(Check.warning(("SKILL.md's secrets section held a value%s, which JClaw removed: add %s in the"
                    + " skill's Secrets panel on the agent that uses it.").formatted(
                    names.isEmpty() ? "" : " for " + String.join(", ", names), names.size() == 1 ? "it" : "each one")));
            return cut;
        }

        /** The span of SKILL.md's declaration block, whose names are declarations and no keys, or null. */
        private static SkillKeyFinder.@Nullable Span declarationBlock(String skillMd) {
            var lifted = SkillSecrets.liftDeclaration(skillMd, "");
            if (lifted == null) return null;
            int start = skillMd.indexOf(lifted.fenced());
            return start < 0 ? null : new SkillKeyFinder.Span(start, start + lifted.fenced().length());
        }

        private static boolean declaresRequired(String skillMd) {
            for (var d : SkillSecrets.declaredIn(skillMd)) {
                if (!d.optional() && !d.renewed()) return true;
            }
            for (var d : SkillSecrets.settingsIn(skillMd)) {
                if (!d.optional()) return true;
            }
            return false;
        }

        // -------------------------------------------------------------- layout

        /** Where each file that moves goes, by its old path; a file that stays is not in the map. */
        private Map<String, String> place(List<String> kept) throws IOException {
            var takenBy = new HashMap<String, String>();
            var toMove = new ArrayList<String>();
            for (var path : kept) {
                if (removed.containsKey(path) || path.equals(SKILL_MD)) continue;
                if (path.startsWith(TOOLS) || path.startsWith(REFERENCES)) {
                    takenBy.put(path, path);
                } else {
                    toMove.add(path);
                }
            }
            var placed = new LinkedHashMap<String, String>();
            for (var path : toMove) {
                if (path.contains("/")) continue;
                var to = unique((isTool(path) ? TOOLS : REFERENCES) + path, takenBy);
                takenBy.put(to, path);
                placed.put(path, to);
            }
            for (var path : toMove) {
                var top = top(path);
                if (top == null || !(TOOL_FOLDERS.contains(top) || REFERENCE_FOLDERS.contains(top))) continue;
                var role = isTool(path) ? TOOLS : REFERENCES;
                var flat = role + path.substring(top.length() + 1);
                var blocker = clash(takenBy, flat);
                var to = blocker == null ? flat : unique(role + path, takenBy);
                if (blocker != null) {
                    var by = takenBy.getOrDefault(blocker, blocker);
                    collisions.put(path, blocker.equals(by) ? blocker + " was already there"
                            : by + (by.contains("/") ? "" : " at the root") + " took " + blocker);
                }
                takenBy.put(to, path);
                placed.put(path, to);
            }
            var folders = new LinkedHashMap<String, List<String>>();
            for (var path : toMove) {
                var top = top(path);
                if (top != null && !TOOL_FOLDERS.contains(top) && !REFERENCE_FOLDERS.contains(top)) {
                    folders.computeIfAbsent(top, _ -> new ArrayList<>()).add(path);
                }
            }
            for (var entry : folders.entrySet()) {
                boolean tools = false;
                for (var path : entry.getValue()) tools |= isTool(path);
                var base = (tools ? TOOLS : REFERENCES) + entry.getKey();
                var target = base;
                for (int n = 2; clash(takenBy, target) != null; n++) target = base + "-" + n;
                for (var path : entry.getValue()) {
                    var to = target + path.substring(entry.getKey().length());
                    takenBy.put(to, path);
                    placed.put(path, to);
                }
                keptFolders.put(entry.getKey() + "/", target + "/");
            }
            return placed;
        }

        private final Map<String, String> collisions = new HashMap<>();
        private final Map<String, String> keptFolders = new LinkedHashMap<>();

        /**
         * The taken path {@code to} cannot coexist with: {@code to} itself, a file where one of its folders would be,
         * or a file under it as a folder. Null when {@code to} is free.
         */
        private static @Nullable String clash(Map<String, String> taken, String to) {
            if (taken.containsKey(to)) return to;
            for (int slash = to.indexOf('/'); slash > 0; slash = to.indexOf('/', slash + 1)) {
                var folder = to.substring(0, slash);
                if (taken.containsKey(folder)) return folder;
            }
            var under = to + "/";
            for (var path : taken.keySet()) {
                if (path.startsWith(under)) return path;
            }
            return null;
        }

        /** {@code path}, or the first of {@code name-2.ext}, {@code name-3.ext} … that clashes with no taken path. */
        private static String unique(String path, Map<String, String> taken) {
            if (clash(taken, path) == null) return path;
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            var stem = dot > slash + 1 ? path.substring(0, dot) : path;
            var ext = dot > slash + 1 ? path.substring(dot) : "";
            for (int n = 2; ; n++) {
                var candidate = stem + "-" + n + ext;
                if (clash(taken, candidate) == null) return candidate;
            }
        }

        private static @Nullable String top(String path) {
            int slash = path.indexOf('/');
            return slash < 0 ? null : path.substring(0, slash);
        }

        /** A tool: a script, a manifest its scripts install from, a file with the executable bit or a binary. */
        private boolean isTool(String path) throws IOException {
            var name = path.substring(path.lastIndexOf('/') + 1);
            if (MANIFESTS.contains(name)) return true;
            var lower = name.toLowerCase(Locale.ROOT);
            for (var ext : SCRIPT_EXTENSIONS) {
                if (lower.endsWith(ext)) return true;
            }
            var file = dir.resolve(path);
            return Files.isExecutable(file) || executableMagic(file);
        }

        private static boolean isScript(String path) {
            var lower = path.toLowerCase(Locale.ROOT);
            for (var ext : SCRIPT_EXTENSIONS) {
                if (lower.endsWith(ext)) return true;
            }
            return path.startsWith(TOOLS);
        }

        private List<Moved> movedRecords(Map<String, String> placed) {
            var out = new ArrayList<Moved>();
            var inFolders = new LinkedHashMap<String, Integer>();
            for (var entry : placed.entrySet()) {
                var path = entry.getKey();
                var top = top(path);
                var folder = top == null ? null : top + "/";
                if (folder != null && keptFolders.containsKey(folder)) {
                    inFolders.merge(folder, 1, Integer::sum);
                    continue;
                }
                var collision = collisions.get(path);
                out.add(new Moved(path, entry.getValue(), 1, false, collision == null ? null : "kept its folder: " + collision));
            }
            for (var entry : keptFolders.entrySet()) {
                out.add(new Moved(entry.getKey(), entry.getValue(), inFolders.getOrDefault(entry.getKey(), 0), false, null));
            }
            return out;
        }

        // -------------------------------------------------------------- SKILL.md

        /** SKILL.md as converted: its keys replaced, the paths it names that moved rewritten, and new values declared. */
        private @Nullable String skillMdAfter(Map<String, String> placed, List<Moved> moved) throws IOException {
            var original = text(SKILL_MD);
            if (original == null) return null;
            var text = rewritten.getOrDefault(SKILL_MD, original);
            var fileMoves = new LinkedHashMap<String, String>();
            for (var entry : placed.entrySet()) {
                var top = top(entry.getKey());
                if (top == null || !keptFolders.containsKey(top + "/")) fileMoves.put(entry.getKey(), entry.getValue());
            }
            var named = new HashSet<String>();
            text = SkillMdPaths.rewrite(text, fileMoves, keptFolders, folderName, named);
            for (int i = 0; i < moved.size(); i++) {
                var m = moved.get(i);
                if (named.contains(m.from())) moved.set(i, new Moved(m.from(), m.to(), m.files(), true, m.note()));
            }
            var added = book.added();
            if (book.existing.size() + added.size() > MAX_DECLARED) {
                int room = Math.max(0, MAX_DECLARED - book.existing.size());
                var left = added.subList(room, added.size()).stream().map(Declared::name).toList();
                book.keepFirst(room);
                checks.add(Check.warning(("SKILL.md's secrets section declares at most %d values, so %d more were not"
                        + " declared: %s. Declare them in another skill the agent has.")
                        .formatted(MAX_DECLARED, left.size(), String.join(", ", left))));
            }
            // Declaring can add lines above a key SKILL.md held, so its line is read from the file as it will be.
            book.reline(SKILL_MD, declare(text, book.added()));
            return declare(text, book.added());
        }

        // -------------------------------------------------------------- checks

        private void scriptChecks(Map<String, String> placed) throws IOException {
            for (var path : listedScripts(placed)) {
                var source = sourceOf(path, placed);
                var text = rewritten.containsKey(source) ? rewritten.get(source) : text(source);
                if (text == null) continue;
                for (var entry : removed.entrySet()) {
                    if (reads(text, entry.getKey(), entry.getKey().startsWith(CREDENTIALS))) {
                        checks.add(Check.script(path, entry.getKey(), entry.getValue()));
                    }
                }
                for (var m : movedPaths(placed)) {
                    boolean own = m.getKey().equals(source) || m.getKey().endsWith("/") && source.startsWith(m.getKey());
                    if (!own && namesPath(text, m.getKey())) {
                        checks.add(Check.moved(path, m.getKey(), m.getValue()));
                    }
                }
            }
        }

        private List<Map.Entry<String, String>> movedPaths(Map<String, String> placed) {
            var out = new ArrayList<Map.Entry<String, String>>();
            for (var entry : placed.entrySet()) {
                var top = top(entry.getKey());
                if (top == null || !keptFolders.containsKey(top + "/")) out.add(entry);
            }
            out.addAll(keptFolders.entrySet());
            return out;
        }

        private List<String> listedScripts(Map<String, String> placed) throws IOException {
            var out = new ArrayList<String>();
            for (var path : listFiles(dir)) {
                if (removed.containsKey(path) || leftOutPaths.stream().anyMatch(l -> path.equals(l) || path.startsWith(l))) continue;
                var to = placed.getOrDefault(path, path);
                if (to.startsWith(TOOLS)) out.add(to);
            }
            out.sort(Comparator.naturalOrder());
            return out;
        }

        private static String sourceOf(String to, Map<String, String> placed) {
            for (var entry : placed.entrySet()) {
                if (entry.getValue().equals(to)) return entry.getKey();
            }
            return to;
        }

        /** Whether a script names {@code path}, or for a credentials file its file name, as a whole token. */
        private static boolean reads(String text, String path, boolean credentials) {
            if (namesPath(text, path)) return true;
            if (!credentials) return false;
            var name = path.substring(path.lastIndexOf('/') + 1);
            return Pattern.compile("(?<![\\w.-])" + Pattern.quote(name) + "(?![\\w-])").matcher(text).find();
        }

        private static boolean namesPath(String text, String path) {
            if (path.endsWith("/")) {
                var folder = path.substring(0, path.length() - 1);
                return Pattern.compile("(?<![\\w.-])" + Pattern.quote(path) + "|[\"']" + Pattern.quote(folder) + "[\"']")
                        .matcher(text).find();
            }
            return Pattern.compile("(?<![\\w.-])" + Pattern.quote(path) + "(?![\\w-])").matcher(text).find();
        }

        // -------------------------------------------------------------- reading

        /** The file's text, or null when it is not UTF-8 text, holds a NUL or is too large to read. */
        private @Nullable String text(String path) throws IOException {
            var file = dir.resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_SCANNED_BYTES) return null;
            var bytes = Files.readAllBytes(file);
            for (var b : bytes) {
                if (b == 0) return null;
            }
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException _) {
                return null;
            }
        }

        /** A file larger than JClaw reads for keys whose start reads as text, so it may hold one unseen. */
        private boolean tooLargeToRead(String path) throws IOException {
            var file = dir.resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) <= MAX_SCANNED_BYTES) return false;
            var start = head(file, SNIFFED_BYTES);
            for (var b : start) {
                if (b == 0) return false;
            }
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            // Not the end of input: a character the cut splits is left undecoded, not read as malformed.
            return !decoder.decode(ByteBuffer.wrap(start), CharBuffer.allocate(start.length), false).isError();
        }

        private static byte[] head(Path file, int n) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                return in.readNBytes(n);
            }
        }

        private static boolean executableMagic(Path file) throws IOException {
            var h = head(file, 4);
            if (h.length < 2) return false;
            if (h[0] == 'M' && h[1] == 'Z') return true;
            if (h.length < 4) return false;
            int word = ((h[0] & 0xFF) << 24) | ((h[1] & 0xFF) << 16) | ((h[2] & 0xFF) << 8) | (h[3] & 0xFF);
            return word == 0x7F454C46 || word == 0xFEEDFACE || word == 0xFEEDFACF || word == 0xCEFAEDFE
                    || word == 0xCFFAEDFE || word == 0xCAFEBABE;
        }

        // -------------------------------------------------------------- declarations

        /** {@code skillMd} with {@code added} declared: in its block, before the closing fence, or in a new section. */
        private static String declare(String skillMd, List<Declared> added) {
            if (added.isEmpty()) return skillMd;
            var lines = new StringBuilder();
            for (var d : added) {
                lines.append(SETTING.equals(d.kind()) ? "setting " : "").append(d.name()).append("=   # From ")
                        .append(d.origin()).append('\n');
            }
            var lifted = SkillSecrets.liftDeclaration(skillMd, "");
            if (lifted != null) {
                var fenced = lifted.fenced();
                int close = fenced.lastIndexOf('\n');
                var body = fenced.substring(0, close + 1);
                var grown = body + lines + fenced.substring(close + 1);
                var replaced = SkillSecrets.liftDeclaration(skillMd, grown);
                return replaced == null ? skillMd : replaced.text();
            }
            var sep = skillMd.endsWith("\n\n") ? "" : skillMd.endsWith("\n") ? "\n" : "\n\n";
            return skillMd + sep + "## Secrets\n\n"
                    + "The operator adds these in this skill's Secrets panel on the agent that uses it. An agent cannot.\n\n"
                    + "```" + SkillSecrets.DECLARATION_BLOCK + "\n" + lines + "```\n";
        }
    }

    /**
     * The values a conversion declares, by name. Values are kept only to give a key found in two files one name, and
     * to number two different values that would share one.
     */
    private static final class Book {
        final Set<String> existing;
        private final Map<String, String> valueOf = new HashMap<>();
        private final Map<String, String> nameOf = new HashMap<>();
        private final LinkedHashMap<String, Declared> added = new LinkedHashMap<>();

        Book(Set<String> existing) {
            this.existing = existing;
        }

        /** Declare a value a values file holds under {@code name}; returns the name it is declared under. */
        String declare(String name, String value, String origin) {
            var v = value.strip();
            boolean real = SkillKeyFinder.isAValue(v);
            if (taken(name)) {
                var prior = valueOf.get(name);
                if (prior == null || !real || prior.equals(v)) {
                    if (real) remember(name, v);
                    return name;
                }
                name = numbered(name);
            }
            added.put(name, new Declared(name, SkillValueFiles.isSetting(name, v) ? SETTING : SECRET, origin));
            if (real) remember(name, v);
            return name;
        }

        /** Name a key found in place: the name its value has elsewhere, else the one beside it, else its shape's. */
        String declareFound(SkillKeyFinder.Found f, String origin) {
            var v = f.value().strip();
            var known = nameOf.get(v);
            if (known != null) return known;
            var proposed = SkillValueFiles.valid(f.beside() != null ? f.beside() : f.shape() != null ? f.shape() : "SECRET", "");
            if (taken(proposed)) {
                var prior = valueOf.get(proposed);
                if (prior != null && !prior.equals(v)) proposed = numbered(proposed);
            }
            if (!taken(proposed)) added.put(proposed, new Declared(proposed, SECRET, origin));
            remember(proposed, v);
            return proposed;
        }

        private boolean taken(String name) {
            return existing.contains(name) || added.containsKey(name);
        }

        private String numbered(String name) {
            for (int n = 2; ; n++) {
                var candidate = SkillValueFiles.valid(name + "_" + n, "");
                if (!taken(candidate)) return candidate;
            }
        }

        private void remember(String name, String value) {
            valueOf.putIfAbsent(name, value);
            nameOf.putIfAbsent(value, name);
        }

        List<Declared> added() {
            return List.copyOf(added.values());
        }

        /**
         * Point each value found in place in {@code path} at the line of {@code text}, the file as converted, where its
         * {@code $NAME} now stands: replacing a key that spans lines, or declaring above it, moves the lines after it.
         */
        void reline(String path, String text) {
            var lines = text.split("\n", -1);
            var prefix = path + " (line ";
            for (var entry : added.entrySet()) {
                var d = entry.getValue();
                if (!d.origin().startsWith(prefix)) continue;
                var reference = Pattern.compile("\\$" + Pattern.quote(d.name()) + "(?!\\w)");
                for (int i = 0; i < lines.length; i++) {
                    if (reference.matcher(lines[i]).find()) {
                        entry.setValue(new Declared(d.name(), d.kind(), "%s (line %d)".formatted(path, i + 1)));
                        break;
                    }
                }
            }
        }

        void keepFirst(int n) {
            var keep = new ArrayList<>(added.keySet()).subList(0, Math.min(n, added.size()));
            added.keySet().retainAll(new HashSet<>(keep));
        }
    }
}
