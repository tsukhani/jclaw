package services;

import agents.SkillLoader;
import org.apache.tika.exception.TikaException;
import org.jspecify.annotations.Nullable;
import org.xml.sax.SAXException;
import services.SkillKeyFinder.Source;
import utils.BuiltInSkills;
import utils.DocumentText;
import utils.TikaHolder;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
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
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Brings a skill into the vault format (JF-410), the one format import, upload and promotion write to the library:
 * SKILL.md at the root declaring every value the skill needs in its {@code secrets} block, code and the files code or
 * the agent uses as they are (data, templates, images, fonts) in {@code tools/}, Markdown in {@code references/}, and
 * no value anywhere (the operator's rule of 2026-12-05). Each value a {@code credentials/} file or another values file
 * holds becomes a declaration and the file is removed, wherever it sits; a key in any other text file is replaced in
 * place by {@code $NAME}; a document such as a PDF becomes Markdown of its text, and a license Markdown of its text
 * unchanged; every other file moves into {@code tools/} or {@code references/}, SKILL.md's paths following it;
 * repository clutter is left out.
 *
 * <p>The converter reads values only to name and classify them. It returns the converted files and a record of what
 * it did, which the Skills page shows and an event carries, so it never holds a value, a masked value or a value's
 * length, and gives a values file whose name is a value as its folder and the redactor's mask; and converting logs
 * nothing. {@link #isOldFormat} logs only the type of a failure it meets.
 */
public final class SkillVaultConverter {

    private SkillVaultConverter() {}

    private static final String EVENT_CATEGORY = "skills";

    private static volatile @Nullable Consumer<String> fileReadHook;

    /**
     * Test-only: call {@code beforeRead} with each file's path, relative to the skill, just before the converter reads
     * it as text, or call nothing again given null, so a test can fail a read as a parser's bug would.
     */
    public static void setFileReadHookForTest(@Nullable Consumer<String> beforeRead) {
        fileReadHook = beforeRead;
    }

    static final String SKILL_MD = "SKILL.md";
    static final String TOOLS = "tools/";
    static final String REFERENCES = "references/";
    static final String CREDENTIALS = "credentials/";
    public static final String SECRET = "secret";
    public static final String SETTING = "setting";
    /** A text file larger than this is not read for keys, as a binary file is not. */
    public static final long MAX_SCANNED_BYTES = 2L * 1024 * 1024;
    /** How much of a file too large to read is looked at to tell text from binary. */
    private static final int SNIFFED_BYTES = 8192;
    private static final int MAX_DECLARED = 32;
    private static final String TEXT_ONLY = "converted to Markdown: its text only, without its layout or images";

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
     * an import's own warning ({@code text}), with the {@code names} a full secrets section left undeclared when it is
     * about them. A conversion lists them in that order of kinds: what breaks a script first, then what was lost, then
     * the rest.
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
            return warning(text, List.of());
        }

        static Check warning(String text, List<String> undeclared) {
            return new Check("warning", null, null, List.copyOf(undeclared), null, null, null, text);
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
         * out clutter, because it keeps a {@code credentials/} folder, a file holding a key, or a file where the
         * format does not put it.
         */
        public boolean oldFormat() {
            return !valueFiles.isEmpty() || !moved.isEmpty();
        }

        /** This record with the clutter an import never fetched ahead of what converting left out. */
        public Conversion withLeftOut(List<LeftOut> notFetched) {
            var all = new ArrayList<>(notFetched);
            for (var l : leftOut) {
                if (all.stream().noneMatch(n -> n.path().equals(l.path()))) all.add(l);
            }
            return new Conversion(declared, valueFiles, moved, List.copyOf(all), checks, declaresValues);
        }

        /** This record with an import's {@code warnings} after its own checks, so a result shows them in one list. */
        public Conversion withWarnings(List<String> warnings) {
            if (warnings.isEmpty()) return this;
            var all = new ArrayList<>(checks);
            for (var w : warnings) all.add(Check.warning(w));
            return new Conversion(declared, valueFiles, moved, leftOut, List.copyOf(all), declaresValues);
        }
    }

    /**
     * A converted file: {@code text} when the conversion rewrote it, otherwise the bytes of {@code source}.
     * {@code license}: a license, notice or copying file, whose text travels unchanged and is never sent to a model.
     */
    public record Output(Path source, @Nullable String text, boolean license) {}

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
            var prefix = String.join("/", Arrays.copyOfRange(parts, 0, i + 1));
            if (i < parts.length - 1) {
                var why = clutterFolder(parts[i], i == 0);
                if (why != null) return new LeftOut(prefix + "/", why);
            } else {
                var why = clutterFile(parts[i], i == 0);
                if (why != null) return new LeftOut(prefix, why);
            }
        }
        return null;
    }

    /** Why a folder named {@code name} is clutter, or null; {@code atRoot} when it sits at the skill's root. */
    private static @Nullable String clutterFolder(String name, boolean atRoot) {
        var why = CLUTTER_DIRS_ANYWHERE.get(name);
        return why == null && atRoot ? CLUTTER_DIRS_AT_ROOT.get(name) : why;
    }

    /** Why a file named {@code name} is clutter, or null; {@code atRoot} when it sits at the skill's root. */
    private static @Nullable String clutterFile(String name, boolean atRoot) {
        var why = CLUTTER_FILES_ANYWHERE.get(name);
        if (why == null && atRoot) why = CLUTTER_FILES_AT_ROOT.get(name);
        if (why != null) return why;
        if (name.endsWith(".pyc")) return "cache files, not part of the skill";
        if (name.endsWith(".swp") || name.endsWith("~")) return "editor settings";
        return null;
    }

    // ------------------------------------------------------------------ classes

    private static final Set<String> SCRIPT_EXTENSIONS = Set.of(".py", ".sh", ".bash", ".zsh", ".js", ".mjs", ".cjs",
            ".ts", ".rb", ".pl", ".php", ".ps1", ".lua", ".exe", ".dll", ".so", ".dylib", ".jar");
    private static final Set<String> MANIFESTS = Set.of("requirements.txt", "pyproject.toml", "uv.lock", "Pipfile",
            "Pipfile.lock", "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "bun.lockb", "Gemfile",
            "Gemfile.lock", "go.mod", "go.sum", "Cargo.toml", "Cargo.lock", "Makefile", "justfile", "Dockerfile",
            "Containerfile", "Procfile");
    private static final Set<String> TOOL_FOLDERS = Set.of("scripts", "script", "bin");
    /** Flattened, each file by its own kind; credentials/ reaches here only with its README, the rest being values. */
    private static final Set<String> REFERENCE_FOLDERS = Set.of("docs", "doc", "reference", "refs", "credentials");
    /** The only names a credentials/ file is not read as values by: the folder's README. */
    private static final Set<String> README_NAMES = Set.of("readme", "readme.md", "readme.txt");
    /** A file of values that shows the form they take, as {@code .env.example} does: its values are examples. */
    private static final Pattern TEMPLATE_NAME = Pattern.compile(
            "(?i)(?:^|[._-])(?:example|sample|template|tmpl|dist)(?:[._-]|$)");
    private static final Set<String> MARKDOWN_EXTENSIONS = Set.of(".md", ".markdown", ".mdx");
    /** Documents whose text is kept as it is, under a Markdown name. */
    private static final Set<String> TEXT_DOCUMENTS = Set.of(".txt", ".rst", ".adoc", ".org");
    /**
     * Documents whose text Tika extracts; a page in tools/, a templates folder or a folder moving to tools/ is used as
     * it is.
     */
    private static final Set<String> RICH_DOCUMENTS = Set.of(".pdf", ".doc", ".docx", ".odt", ".rtf", ".html", ".htm");
    /**
     * Documents a skill keeps only as Markdown wherever they sit, tools/ and a templates folder included: the operator's
     * rule of comment 17427 that a skill folder holds no PDF.
     */
    private static final Set<String> OFFICE_DOCUMENTS = Set.of(".pdf", ".doc", ".docx", ".odt", ".rtf");
    private static final Set<String> TEMPLATE_FOLDERS = Set.of("templates", "template");
    private static final Set<String> TRANSLATION_FOLDERS = Set.of("i18n", "l10n", "locales", "locale", "lang", "langs",
            "languages", "translations", "messages");
    /**
     * The only name of a credential a translation keeps as a page's labels: {@code auth}, the namespace i18next gives
     * a sign-in page ({@code locales/en/auth.json}). A password of plain words in one looks like its labels, so one
     * that labels a credential gets a check line, and a token in a shape the redactor does not know, under a key that
     * is no credential's word, stays unflagged as in any translation. Any other, secrets, credentials, config,
     * settings, password and token among them, goes to the vault in a locale's folder as outside one: a password of
     * plain words, or a token such as GitLab's {@code glpat-}, looks like a label, so only the name tells them apart.
     * A page's name that is no credential's, such as login, signin or account, is labels like any translation.
     */
    private static final Set<String> LABEL_NAMES = Set.of("AUTH");
    private static final Set<String> LANGUAGES = Set.of(Locale.getISOLanguages());
    /** A language subtag, then up to two of a script, a region or a UN M.49 area: fr, en-US, zh-Hant-TW, es-419. */
    private static final Pattern LOCALE = Pattern.compile("([A-Za-z]{2})(?:[-_](?:[A-Za-z]{4}|[A-Za-z]{2}|\\d{3})){0,2}");
    /**
     * Names a file of values or keys goes by: one of these JClaw cannot read as text is dropped with its check line,
     * but for a {@code .key} that is a zip, which is a Keynote presentation, and a text one larger than JClaw reads,
     * which is kept with a check.
     */
    private static final Set<String> KEY_FILE_EXTENSIONS = Set.of(".env", ".json", ".yaml", ".yml", ".properties",
            ".ini", ".toml", ".cfg", ".conf", ".cnf", ".pem", ".p12", ".pfx", ".pkcs12", ".jks", ".keystore", ".bks",
            ".kdbx", ".kdb", ".gpg", ".key", ".der", ".p8", ".pk8", ".ppk");
    /** Files that hold a key and nothing else, so one JClaw reads as text is one whole-file value, whatever its form. */
    private static final Set<String> KEY_ONLY_EXTENSIONS = Set.of(".key", ".der", ".p8", ".pk8", ".ppk");
    /**
     * A PEM bundle, which may end in a private key after its certificates, and the key stores, which nearly always
     * hold one: PKCS #12, Java's and Bouncy Castle's, KeePass's databases and GnuPG's files. One JClaw cannot read is
     * dropped however large, never kept unread.
     */
    private static final Set<String> KEY_STORE_EXTENSIONS = Set.of(".pem", ".p12", ".pfx", ".pkcs12", ".jks",
            ".keystore", ".bks", ".kdbx", ".kdb", ".gpg");
    /** A certificate's names, which are never code either, whatever the file's mode or first bytes. */
    private static final Set<String> CERTIFICATE_EXTENSIONS = Set.of(".crt", ".cer");
    /** Archives and databases, which may hold a key JClaw does not see, since it opens neither. */
    private static final Set<String> ARCHIVES = Set.of(".zip", ".tar", ".tgz", ".gz", ".bz2", ".xz", ".7z", ".rar",
            ".db", ".sqlite", ".sqlite3");
    private static final String ARCHIVE = "it is an archive or a database, which JClaw does not open";
    private static final String UNREADABLE_ENCODING = "JClaw cannot read the encoding of its text";
    /** Extensions that make a name a file of their kind rather than a license's id, as in {@code notice.json}. */
    private static final Set<String> FILE_EXTENSIONS = Set.of("py", "sh", "bash", "zsh", "js", "mjs", "cjs", "ts", "rb",
            "pl", "php", "ps1", "lua", "exe", "dll", "so", "dylib", "jar", "json", "yaml", "yml", "env", "properties",
            "ini", "toml", "cfg", "conf", "csv", "tsv", "xml", "pdf", "doc", "docx", "odt", "rtf", "html", "htm", "txt",
            "md", "markdown", "mdx", "rst", "adoc", "org", "tex", "png", "jpg", "jpeg", "gif", "svg", "zip");
    private static final Pattern LICENSE_NAME = Pattern.compile(
            "(?i)(?:licen[cs]e|notice|copying)(?:[-.]([a-z0-9][a-z0-9.+-]*+))?+");

    /**
     * Whether {@code name} is a license, notice or copying file's: {@code LICENSE}, {@code LICENCE}, {@code NOTICE}
     * or {@code COPYING}, alone or after a license's id ({@code LICENSE-MIT}, {@code COPYING.LESSER},
     * {@code LICENSE.Apache-2.0}), with an optional {@code .txt}, {@code .md} or {@code .rst}. An id holds a capital
     * or a digit and is no file extension, so {@code notice-board.md}, {@code notice.json} and
     * {@code license_check.py} are not one.
     */
    public static boolean isLicense(String name) {
        var base = name;
        var lower = name.toLowerCase(Locale.ROOT);
        for (var ext : List.of(".txt", ".md", ".rst")) {
            if (lower.endsWith(ext) && name.length() > ext.length()) {
                base = name.substring(0, name.length() - ext.length());
                break;
            }
        }
        var m = LICENSE_NAME.matcher(base);
        if (!m.matches()) return false;
        var id = m.group(1);
        if (id == null) return true;
        var last = id.substring(id.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return !FILE_EXTENSIONS.contains(last) && id.chars().anyMatch(c -> Character.isUpperCase(c) || Character.isDigit(c));
    }

    /** Whether {@code name} is a locale's code: a two-letter language the JDK knows, as in en-US or zh-Hant-TW. */
    public static boolean isLocaleCode(String name) {
        var m = LOCALE.matcher(name);
        return m.matches() && LANGUAGES.contains(m.group(1).toLowerCase(Locale.ROOT));
    }

    /** What a file is, which decides where it goes and whether its values are read. */
    private enum Kind { CODE, LICENSE, MARKDOWN, DOCUMENT, AS_IS }

    /** Each library folder's last answer, kept while its files keep their sizes and times. */
    private static final Map<Path, Fingerprinted> OLD_FORMAT_CACHE = new ConcurrentHashMap<>();

    private record Fingerprinted(String fingerprint, boolean oldFormat) {}

    /**
     * Whether the library skill in {@code skillDir} is in the old format, from the converter's own dry run; one the
     * converter fails on counts as old. The answer is kept while the folder's files keep their sizes and times, so
     * listing the library reads each skill once.
     */
    public static boolean isOldFormat(Path skillDir) {
        var folder = skillDir.getFileName();
        // Built-ins never take the mark: no import can replace one, so nothing could clear it.
        if (folder == null || BuiltInSkills.isBuiltIn(folder.toString())) return false;
        String fingerprint;
        boolean old;
        try {
            fingerprint = fingerprint(skillDir);
        } catch (IOException | UncheckedIOException _) {
            // Files.walk throws unchecked when a folder goes while it is walked, as an import's staging folder does.
            return false;
        }
        var cached = OLD_FORMAT_CACHE.get(skillDir);
        if (cached != null && cached.fingerprint().equals(fingerprint)) return cached.oldFormat();
        try {
            old = new Run(skillDir, false).run().conversion().oldFormat();
        } catch (IOException | UncheckedIOException _) {
            return false;
        } catch (RuntimeException e) {
            // One skill the converter fails on must not fail the library's list. It keeps the mark, so promoting a copy
            // is not skipped as converted and the failure shows there; a parser's message can quote the value it
            // failed on, so only the failure's type is logged, once while the folder stays as it is.
            EventLogger.warn(EVENT_CATEGORY, "Could not tell whether the library skill '%s' is in the vault format: %s"
                    .formatted(folder, e.getClass().getSimpleName()));
            old = true;
        }
        // A deleted, renamed or staging folder's answer would otherwise stay for the life of the process.
        OLD_FORMAT_CACHE.keySet().removeIf(p -> !Files.isDirectory(p));
        OLD_FORMAT_CACHE.put(skillDir, new Fingerprinted(fingerprint, old));
        return old;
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
        return new Run(skillDir, true).run();
    }

    /** Every regular file under {@code dir}, as a {@code /}-separated relative path, sorted; a link is not one. */
    static List<String> listFiles(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .sorted().toList();
        }
    }

    /**
     * {@code bytes} as text: UTF-8, or the encoding a byte order mark names, as PowerShell 5 marks the UTF-16 it
     * writes. Null when they are no text in that encoding or hold a NUL.
     */
    static @Nullable String decode(byte[] bytes) {
        Charset charset = StandardCharsets.UTF_8;
        int skip = 0;
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            skip = 3;
        } else if (startsWith(bytes, 0xFF, 0xFE, 0, 0)) {
            charset = Charset.forName("UTF-32LE");
            skip = 4;
        } else if (startsWith(bytes, 0, 0, 0xFE, 0xFF)) {
            charset = Charset.forName("UTF-32BE");
            skip = 4;
        } else if (startsWith(bytes, 0xFF, 0xFE)) {
            charset = StandardCharsets.UTF_16LE;
            skip = 2;
        } else if (startsWith(bytes, 0xFE, 0xFF)) {
            charset = StandardCharsets.UTF_16BE;
            skip = 2;
        }
        String text;
        try {
            text = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString();
        } catch (CharacterCodingException _) {
            return null;
        }
        return text.indexOf('\0') >= 0 ? null : text;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) return false;
        }
        return true;
    }

    /**
     * Whether {@code file} is a program: it starts with a shebang, or with the header of an ELF, Mach-O or Java class
     * file, or of a Windows program, whose {@code MZ} must point at its {@code PE} signature, since a values file can
     * start with those two letters too.
     */
    public static boolean isRunnable(Path file) throws IOException {
        try (var channel = Files.newByteChannel(file)) {
            var head = read(channel, 0, DOS_HEADER_BYTES);
            if (head.length < 2) return false;
            if (head[0] == '#' && head[1] == '!') return true;
            if (head[0] == 'M' && head[1] == 'Z') {
                if (head.length < DOS_HEADER_BYTES) return false;
                long at = ByteBuffer.wrap(head, PE_POINTER_AT, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
                return at >= DOS_HEADER_BYTES && Arrays.equals(read(channel, at, PE_SIGNATURE.length), PE_SIGNATURE);
            }
            return head.length >= 4 && EXECUTABLE_MAGIC.contains(ByteBuffer.wrap(head, 0, 4).getInt());
        }
    }

    private static final int DOS_HEADER_BYTES = 0x40;
    private static final int PE_POINTER_AT = 0x3C;
    private static final byte[] PE_SIGNATURE = {'P', 'E', 0, 0};
    /** ELF, Mach-O thin in either byte order, and a Java class file or a fat Mach-O, which share one. */
    private static final Set<Integer> EXECUTABLE_MAGIC = Set.of(0x7F454C46, 0xFEEDFACE, 0xFEEDFACF, 0xCEFAEDFE,
            0xCFFAEDFE, 0xCAFEBABE);

    /** Up to {@code n} bytes of the file from {@code at}: fewer where it ends first. */
    private static byte[] read(SeekableByteChannel channel, long at, int n) throws IOException {
        channel.position(at);
        var buffer = ByteBuffer.allocate(n);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) <= 0) break;
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    /** A name a file of values or keys goes by, or its backup's, a {@code .env} template's aside. */
    static boolean isKeyFileName(String path) {
        var name = SkillValueFiles.original(path).toLowerCase(Locale.ROOT);
        if (name.equals(".env") || name.startsWith(".env.") && !isTemplate(path)) return true;
        int dot = name.lastIndexOf('.');
        return dot > 0 && KEY_FILE_EXTENSIONS.contains(name.substring(dot));
    }

    private static boolean isTemplate(String path) {
        return TEMPLATE_NAME.matcher(fileName(path)).find();
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /** One conversion's working state. */
    private static final class Run {
        private final Path dir;
        private final String folderName;
        /** Whether documents are read through Tika: the library list asks only whether they would move. */
        private final boolean extract;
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
        /** Kept files JClaw did not read for keys, each with why, named in a check. */
        private final Map<String, String> unread = new LinkedHashMap<>();
        /** Kept files holding a word the redactor masks that JClaw does not take for a key, named in a check. */
        private final List<String> leftWords = new ArrayList<>();
        private final Set<String> credentialsValues = new HashSet<>();
        private final Map<String, Kind> kinds = new HashMap<>();
        /**
         * Files left out for their text: a document JClaw found none in or could not read for its size, and a file
         * named as text whose encoding JClaw cannot read.
         */
        private final Set<String> textless = new HashSet<>();
        /** Documents whose text reached the character cap, which a check names. */
        private final List<String> truncated = new ArrayList<>();
        private final Map<String, String> collisions = new HashMap<>();
        /** Folders that move whole, old {@code folder/} to new, so the relative paths inside them hold. */
        private final Map<String, String> keptFolders = new LinkedHashMap<>();
        /**
         * tools/ or references/ spelled with a capital, as {@code Tools/}, to the format's spelling. The files that land
         * at their own path in the format's folder move with it, so SKILL.md's links to the folder itself follow too.
         */
        private final Map<String, String> recasedFolders = new LinkedHashMap<>();
        /** Each file that moves with a recased folder, to the folder's old spelling. */
        private final Map<String, String> recasedFiles = new HashMap<>();
        /**
         * Folders that move whole into tools/, decided before any file is read, so a document in one is used as it is
         * when it is read: they hold code or a file used as it is, a file of named values aside.
         */
        private final Set<String> toToolsFolders = new HashSet<>();
        /** Files in a folder that moves whole whose own name changes too, as a document's does. */
        private final Set<String> renamed = new HashSet<>();
        private final Book book;

        Run(Path dir, boolean extract) throws IOException {
            this.dir = dir;
            this.extract = extract;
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
            var kept = keptFiles();
            readCredentialsValues(kept);
            chooseToolsFolders(kept);
            var inPlace = keysInPlace(kept);
            var placed = place(kept);
            var replacedNames = replaceKeysInPlace(inPlace, placed);
            var moved = movedRecords(placed);
            var skillMd = skillMdAfter(placed, moved);
            addChecks(placed, replacedNames);
            var files = outputs(kept, placed, skillMd);
            var declared = book.added();
            boolean declaresValues = skillMd != null && declaresRequired(skillMd);
            return new Converted(new Conversion(declared, List.copyOf(valueFiles), List.copyOf(moved), List.copyOf(leftOut),
                    List.copyOf(checks), declaresValues), files);
        }

        /** Every file but repository clutter, which is recorded as left out once for each path it names. */
        private List<String> keptFiles() throws IOException {
            var kept = new ArrayList<String>();
            for (var path : listFiles(dir)) {
                var clutter = leftOutAs(path);
                if (clutter == null) {
                    kept.add(path);
                } else if (leftOutPaths.add(clutter.path())) {
                    leftOut.add(clutter);
                }
            }
            return kept;
        }

        private void readCredentialsValues(List<String> kept) throws IOException {
            for (var path : kept) {
                if (isCredentialsValues(path)) {
                    credentialsValues.add(path);
                    readValuesFile(path);
                }
            }
        }

        private void chooseToolsFolders(List<String> kept) throws IOException {
            for (var path : kept) {
                var folder = movingFolder(path);
                boolean values = credentialsValues.contains(path) || (isNamedValuesFile(path) && !staysAsLabels(path))
                        || isXmlValuesFile(path);
                if (folder == null || values) continue;
                var kind = kind(path);
                if (kind == Kind.CODE || kind == Kind.AS_IS) toToolsFolders.add(folder);
            }
        }

        /** The keys each file outside {@code credentials/} holds in place, by path; values files are read on the way. */
        private Map<String, List<SkillKeyFinder.Found>> keysInPlace(List<String> kept) throws IOException {
            var inPlace = new LinkedHashMap<String, List<SkillKeyFinder.Found>>();
            for (var path : kept) {
                if (credentialsValues.contains(path)) continue;
                if (path.equals(SKILL_MD)) {
                    var text = skillMdWithoutDeclaredValues();
                    if (text == null) continue;
                    var block = declarationBlock(text);
                    var found = SkillKeyFinder.find(text, block, Source.DOCUMENT);
                    if (!found.isEmpty()) inPlace.put(path, found);
                    if (SkillKeyFinder.leavesAWord(text, block, Source.DOCUMENT)) leftWords.add(path);
                } else {
                    scan(path, inPlace);
                }
            }
            return inPlace;
        }

        /** Declare each key found in place and replace it by {@code $NAME}; returns the names by each old path. */
        private Map<String, List<String>> replaceKeysInPlace(Map<String, List<SkillKeyFinder.Found>> inPlace,
                                                             Map<String, String> placed) throws IOException {
            var replacedNames = new LinkedHashMap<String, List<String>>();
            for (var entry : inPlace.entrySet()) {
                var path = entry.getKey();
                var at = placed.getOrDefault(path, path);
                var names = new ArrayList<String>();
                for (var f : entry.getValue()) names.add(book.declareFound(f, "%s (line %d)".formatted(at, f.line())));
                var source = rewritten.containsKey(path) ? rewritten.get(path) : Objects.requireNonNull(text(path));
                var replaced = SkillKeyFinder.replace(source, entry.getValue(), names);
                rewritten.put(path, replaced);
                book.reline(at, replaced);
                var distinct = List.copyOf(new LinkedHashSet<>(names));
                valueFiles.add(new ValueFile(at, "keys-replaced", distinct, null));
                replacedNames.put(path, distinct);
            }
            return replacedNames;
        }

        private void addChecks(Map<String, String> placed, Map<String, List<String>> replacedNames) throws IOException {
            for (var entry : replacedNames.entrySet()) {
                if (kind(entry.getKey()) == Kind.CODE) {
                    checks.add(Check.keysReplaced(placed.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue()));
                }
            }
            scriptChecks(placed);
            for (var entry : unread.entrySet()) {
                checks.add(Check.warning("JClaw did not read %s for keys, since %s: check that it holds none."
                        .formatted(placed.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue())));
            }
            for (var path : truncated) {
                checks.add(Check.warning("%s holds only the first %,d characters of %s's text.".formatted(
                        placed.getOrDefault(path, path), DocumentText.MAX_CHARS, path)));
            }
            for (var path : leftWords) {
                checks.add(Check.warning("%s looks like it holds a value JClaw did not replace: check it."
                        .formatted(placed.getOrDefault(path, path))));
            }
            checks.sort(Comparator.comparingInt(Run::rank));
        }

        /** The converted files by where each lands, with its new text where converting changed it. */
        private Map<String, Output> outputs(List<String> kept, Map<String, String> placed, @Nullable String skillMd)
                throws IOException {
            var files = new LinkedHashMap<String, Output>();
            for (var path : kept) {
                if (removed.containsKey(path) || textless.contains(path)) continue;
                var to = placed.getOrDefault(path, path);
                var text = path.equals(SKILL_MD) ? skillMd : rewritten.get(path);
                var original = path.equals(SKILL_MD) ? text(SKILL_MD) : null;
                files.put(to, new Output(dir.resolve(path), text != null && !text.equals(original) ? text : null,
                        kind(path) == Kind.LICENSE));
            }
            return files;
        }

        /**
         * Read a file outside {@code credentials/} for values: a document's text is extracted first; a values file is
         * declared and removed, unless it is real code, which keeps what it holds; any other key is replaced in place.
         */
        private void scan(String path, Map<String, List<SkillKeyFinder.Found>> inPlace) throws IOException {
            boolean code = keepsWhatItHolds(path);
            String text;
            if (isRichDocument(path)) {
                if (!extract) return;
                text = extracted(path);
                if (text == null) return;
                rewritten.put(path, text);
            } else {
                text = text(path);
            }
            if (text == null) {
                unreadable(path, code);
                return;
            }
            var source = source(path, text);
            var found = SkillKeyFinder.find(text, null, source);
            if (!code && !rewritten.containsKey(path) && isValuesFile(path, text, found, source)) {
                readValuesFile(path);
                return;
            }
            if (!found.isEmpty()) inPlace.put(path, found);
            // A script names its own variables after the redactor's words, as password=password, so only data and
            // documents are named for a value JClaw leaves.
            if (kind(path) != Kind.CODE && (SkillKeyFinder.leavesAWord(text, null, source)
                    || labelsACredential(path, text, source))) {
                leftWords.add(path);
            }
        }

        /**
         * What {@code path}, holding {@code text}, is to the key finder: XML by its name or prolog first, but for a
         * translation, whose element names a field in its own words, as {@code <password>Mot de passe</password>} does.
         */
        private Source source(String path, String text) throws IOException {
            if (SkillValueFiles.isXml(path, text)) return isTranslation(path) ? Source.DATA : Source.XML;
            var kind = kind(path);
            if (kind == Kind.CODE) return Source.CODE;
            if (kind != Kind.AS_IS || SkillValueFiles.isDocument(path)) return Source.DOCUMENT;
            return SkillValueFiles.isSectioned(path, text) ? Source.OPTIONS : Source.DATA;
        }

        /**
         * A file outside {@code credentials/} JClaw cannot read as text is never published unread without a word: a
         * file of named values, a key file, a PEM file or a key store is dropped however large, as is a file whose
         * name says it is text, since its encoding hid whatever it holds; another text larger than JClaw reads, an
         * archive, a database and any other file that is not binary are kept with a check that JClaw did not read
         * them. A picture, a font or a program says nothing.
         */
        private void unreadable(String path, boolean code) throws IOException {
            var file = dir.resolve(path);
            var lower = SkillValueFiles.original(path).toLowerCase(Locale.ROOT);
            boolean keynote = lower.endsWith(".key") && startsWith(head(file, 4), 'P', 'K', 3, 4);
            if (!code && !keynote && (isNamedValuesFile(path) || endsWithAny(lower, KEY_STORE_EXTENSIONS))) {
                readValuesFile(path);
            } else if (tooLargeToRead(path)) {
                unread.put(path, "it is larger than %d MB".formatted(MAX_SCANNED_BYTES / (1024 * 1024)));
            } else if (!code && isKeyFileName(path)) {
                if (keynote) unread.put(path, ARCHIVE);
                else readValuesFile(path);
            } else if (SkillLoader.isTextFile(path) || endsWithAny(lower, TEXT_DOCUMENTS)
                    || endsWithAny(lower, MARKDOWN_EXTENSIONS)) {
                textless.add(path);
                leftOut.add(new LeftOut(path, "a file whose text is in an encoding JClaw cannot read"));
                checks.add(Check.warning(("%s was left out: %s, so it could not check it for keys. Save it as UTF-8"
                        + " to keep it.").formatted(path, UNREADABLE_ENCODING)));
            } else if (endsWithAny(lower, ARCHIVES)) {
                unread.put(path, ARCHIVE);
            } else if (!code && !holdsNul(head(file, SNIFFED_BYTES))) {
                unread.put(path, UNREADABLE_ENCODING);
            }
        }

        // -------------------------------------------------------------- values

        /** Declare every value the file holds and remove it; one that cannot be read is removed with a check line. */
        private void readValuesFile(String path) throws IOException {
            var text = text(path);
            var shown = SkillValueFiles.shown(path);
            if (text == null) {
                var file = dir.resolve(path);
                String why;
                String reason;
                if (Files.size(file) > MAX_SCANNED_BYTES) {
                    why = "too large to read";
                    reason = "JClaw does not read a file this large";
                } else if (holdsNul(Files.readAllBytes(file))) {
                    why = "a binary file, which JClaw cannot read names from";
                    reason = "JClaw cannot read names from a binary file";
                } else {
                    why = "text in an encoding JClaw cannot read";
                    reason = UNREADABLE_ENCODING;
                }
                valueFiles.add(new ValueFile(shown, "removed-undeclared", List.of(), why));
                checks.add(Check.dropped(shown, reason));
                removed.put(path, List.of());
                return;
            }
            var values = SkillValueFiles.read(path, text);
            if (values.isEmpty()) {
                valueFiles.add(new ValueFile(shown, "removed-undeclared", List.of(), "it holds no value"));
                removed.put(path, List.of());
                return;
            }
            var names = new LinkedHashSet<String>();
            boolean allExisting = true;
            boolean unnamed = SkillValueFiles.nameHoldsAValue(path);
            for (var v : values) {
                var origin = SkillValueFiles.origin(path, v.key());
                var name = book.declare(v.name(), v.value(), origin, unnamed && v.key() == null);
                names.add(name);
                allExisting &= book.existing.contains(name);
            }
            valueFiles.add(allExisting
                    ? new ValueFile(shown, "removed-already-declared", List.copyOf(names), null)
                    : new ValueFile(shown, "removed", List.copyOf(names), null));
            removed.put(path, List.copyOf(names));
        }

        /**
         * A {@code credentials/} file read as values: any but the folder's README by its exact name, whatever its
         * extension, so a note holding a password never leaves the folder. A README JClaw cannot read is dropped too.
         */
        private boolean isCredentialsValues(String path) throws IOException {
            if (!under(path, CREDENTIALS)) return false;
            return !README_NAMES.contains(fileName(path).toLowerCase(Locale.ROOT)) || text(path) == null;
        }

        /**
         * A file outside {@code credentials/} that is read into the vault. A file of named values or a key file is,
         * whatever its values look like (comment 17431), unless it is a template whose values are examples; a document
         * never is. Other JSON or YAML is data unless it holds a real value, or is flat and holds a value beside a
         * credential's name, since a spec, a file of endpoints and a page's labels all name keys; another file of
         * {@code NAME=value} lines is one when the redactor masks a value in it; and any other file is one when it
         * holds keys and nothing else, as a PEM file does. In a translation only a real value counts, but one named
         * as values files are is one under any name but auth. An XML file so named is one when it holds a credential.
         */
        private static boolean isValuesFile(String path, String text, List<SkillKeyFinder.Found> found, Source source) {
            if (SkillValueFiles.isDocument(path)) return false;
            boolean template = isTemplate(path);
            if (!template && ((isNamedValuesFile(path) && !isLabels(path, text, found))
                    || isXmlValuesFile(path, text) || text.strip().startsWith(SkillValueFiles.PUTTY_KEY))) {
                return true;
            }
            // A page's labels name a password field in their own words ("Mot de passe"), so in a translations
            // folder only a key's shape makes a flat file one of values.
            boolean labels = template || isTranslation(path);
            if (SkillValueFiles.isStructured(path, text)) {
                return !template && (!found.isEmpty() || !labels && SkillValueFiles.onlyValues(path, text)
                        && SkillKeyFinder.flagsACredential(text, source, List.of()));
            }
            if (SkillValueFiles.onlyValues(path, text)) {
                return !found.isEmpty() || !labels && SkillKeyFinder.flagsAValue(text, source);
            }
            // Removing an option file would lose its flags, so a key replaced in place keeps it; one JClaw cannot
            // replace, as a password of several words is, takes the whole file.
            if (SkillValueFiles.onlyValuesAndFlags(path, text)) {
                return !labels && SkillKeyFinder.flagsACredential(text, source, found);
            }
            return !found.isEmpty() && coversAll(text, found);
        }

        private static boolean isXmlValuesFile(String path, String text) {
            return !isTemplate(path) && SkillValueFiles.isNamedXmlValuesFile(path)
                    && SkillKeyFinder.flagsACredential(text, Source.XML, List.of());
        }

        /** {@link #isXmlValuesFile} for a file not yet read, so its folder's destination agrees with its scan. */
        private boolean isXmlValuesFile(String path) throws IOException {
            if (!SkillValueFiles.isNamedXmlValuesFile(path)) return false;
            var text = text(path);
            return text != null && isXmlValuesFile(path, text);
        }

        /**
         * A page's labels in one language: a file in a translations folder named for a locale ({@code i18n/fr.json},
         * Java's {@code messages_fr.properties}, Symfony's {@code messages.fr.yaml}) or in a locale's own folder
         * ({@code locales/es/common.json}, as i18next lays them out). Any other file there is read as files are
         * anywhere, since such a folder's name ({@code messages}) says nothing of what it holds.
         */
        private static boolean isTranslation(String path) {
            var parts = path.split("/");
            boolean inFolder = false;
            for (int i = 0; i < parts.length - 1; i++) {
                inFolder |= TRANSLATION_FOLDERS.contains(parts[i].toLowerCase(Locale.ROOT));
            }
            if (!inFolder) return false;
            var stem = SkillValueFiles.stem(path);
            if (isLocaleCode(parts[parts.length - 2]) || isLocaleCode(stem)) return true;
            for (int i = 0; i < stem.length(); i++) {
                char c = stem.charAt(i);
                if ((c == '_' || c == '.') && isLocaleCode(stem.substring(i + 1))) return true;
            }
            return false;
        }

        /**
         * Whether {@code path} is a translation of flat labels holding no key's shape under a name
         * {@code LABEL_NAMES} keeps, as i18next's {@code locales/en/auth.json} is: a page's labels, though its name is
         * a credential's word. Only the formats translations come in count, so a {@code .env} or a one-word
         * {@code token.txt} there is still values.
         */
        private static boolean isLabels(String path, String text, List<SkillKeyFinder.Found> found) {
            if (!found.isEmpty() || !isLabelsName(path) || !SkillValueFiles.onlyValues(path, text)) return false;
            return SkillValueFiles.isStructured(path, text) || path.toLowerCase(Locale.ROOT).endsWith(".properties");
        }

        private static boolean isLabelsName(String path) {
            return isTranslation(path) && LABEL_NAMES.contains(SkillValueFiles.name(SkillValueFiles.stem(path)));
        }

        /**
         * Whether a named values file is labels {@link #scan} will keep, read before any file is so its folder's
         * destination agrees: a nested {@code auth.json} goes to the vault, and must not send its folder to tools/.
         */
        private boolean staysAsLabels(String path) throws IOException {
            var text = isLabelsName(path) ? text(path) : null;
            return text != null && isLabels(path, text, SkillKeyFinder.find(text, null, source(path, text)));
        }

        /**
         * Whether a translation holds a value beside a credential's name, as {@code "password": "Mot de passe"} does:
         * it stays, since a label in another language looks like any value, but a check names it.
         */
        private static boolean labelsACredential(String path, String text, Source source) {
            if (!isTranslation(path) || !SkillValueFiles.onlyValues(path, text)) return false;
            return SkillValueFiles.isStructured(path, text) ? SkillKeyFinder.flagsACredential(text, source, List.of())
                    : SkillKeyFinder.flagsAValue(text, source);
        }

        /** A file of named values, or one that holds a key and nothing else, by its name alone or its original's. */
        private static boolean isNamedValuesFile(String path) {
            return !isTemplate(path) && (SkillValueFiles.isNamedValuesFile(path)
                    || endsWithAny(SkillValueFiles.original(path).toLowerCase(Locale.ROOT), KEY_ONLY_EXTENSIONS));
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
            var found = SkillKeyFinder.find(text, null, Source.DOCUMENT).stream()
                    .filter(f -> f.start() < block.end() && f.end() > block.start()).toList();
            if (found.isEmpty()) return text;
            var lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
            var names = new LinkedHashSet<String>();
            int lineStart = 0;
            // The keys are in order and never overlap, so those on a line follow those on the lines above it.
            int first = 0;
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                int start = lineStart;
                int end = lineStart + line.length();
                lineStart = end + 1;
                while (first < found.size() && found.get(first).end() <= start) first++;
                int past = first;
                while (past < found.size() && found.get(past).start() < end) past++;
                var onLine = found.subList(first, past);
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

        // -------------------------------------------------------------- kinds

        private Kind kind(String path) throws IOException {
            var known = kinds.get(path);
            if (known != null) return known;
            var kind = classify(path);
            kinds.put(path, kind);
            return kind;
        }

        /**
         * Code is what {@link #isTool} says. A document is prose in another format than Markdown, or a text file with
         * no extension such as a README, but for one of {@code [section]}s, as an inventory named {@code hosts} is;
         * anything else that is not Markdown or a license is used as it is, and so is any file in a templates folder
         * but a PDF or a word processor's document.
         */
        private Kind classify(String path) throws IOException {
            if (isTool(path)) return Kind.CODE;
            var name = fileName(path);
            if (isLicense(name)) return Kind.LICENSE;
            var lower = name.toLowerCase(Locale.ROOT);
            if (endsWithAny(lower, MARKDOWN_EXTENSIONS)) return Kind.MARKDOWN;
            if (inTemplatesFolder(path) && !endsWithAny(lower, OFFICE_DOCUMENTS)) return Kind.AS_IS;
            if (endsWithAny(lower, TEXT_DOCUMENTS) || endsWithAny(lower, RICH_DOCUMENTS)) return Kind.DOCUMENT;
            if (name.indexOf('.') < 0 && text(path) instanceof String text
                    && !SkillValueFiles.isSectioned(path, text)) {
                return Kind.DOCUMENT;
            }
            return Kind.AS_IS;
        }

        /**
         * A document whose text Tika extracts: a PDF or a word processor's anywhere, and a web page outside tools/ and
         * the folders that move there, where one is used as it is.
         */
        private boolean isRichDocument(String path) throws IOException {
            return kind(path) == Kind.DOCUMENT && endsWithAny(fileName(path).toLowerCase(Locale.ROOT),
                    usedAsIs(path) ? OFFICE_DOCUMENTS : RICH_DOCUMENTS);
        }

        private static boolean endsWithAny(String lower, Set<String> extensions) {
            for (var ext : extensions) {
                if (lower.endsWith(ext)) return true;
            }
            return false;
        }

        private static boolean inTemplatesFolder(String path) {
            var parts = path.split("/");
            for (int i = 0; i < parts.length - 1; i++) {
                if (TEMPLATE_FOLDERS.contains(parts[i].toLowerCase(Locale.ROOT))) return true;
            }
            return false;
        }

        /**
         * A tool: real code, or a file with no extension and the executable bit, as a shell script with no shebang is.
         * A values or key file named by its extension is never one, whatever its mode or first bytes: conformance
         * marks the programs it finds executable, and an older import marked every binary in tools/.
         */
        private boolean isTool(String path) throws IOException {
            if (isRealCode(path)) return true;
            var name = fileName(path);
            return name.indexOf('.') < 0 && Files.isExecutable(dir.resolve(path));
        }

        /** A script, a manifest its scripts install from, or a program by its header or shebang. */
        private boolean isRealCode(String path) throws IOException {
            var name = fileName(path);
            if (MANIFESTS.contains(name)) return true;
            var lower = name.toLowerCase(Locale.ROOT);
            if (isKeyFileName(path) || endsWithAny(lower, CERTIFICATE_EXTENSIONS)) return false;
            return endsWithAny(lower, SCRIPT_EXTENSIONS) || isRunnable(dir.resolve(path));
        }

        /**
         * Whether a file keeps the values it holds, replacing only keys: real code alone does (comment 17431), so a
         * text file the executable bit alone made a tool still goes to the vault when it holds only values.
         */
        private boolean keepsWhatItHolds(String path) throws IOException {
            return kind(path) == Kind.CODE && isRealCode(path);
        }

        /**
         * {@code path} under the name it takes where it lands: a document's as Markdown, but in tools/ only a PDF's or
         * a word processor's, since there a text file or a page is used as it is; and in references/ a license's with
         * {@code .md} for its extension, its text unchanged.
         */
        private String renamed(String path, Kind kind, boolean underReferences) {
            int slash = path.lastIndexOf('/');
            var folder = path.substring(0, slash + 1);
            var name = path.substring(slash + 1);
            if (kind == Kind.DOCUMENT && (underReferences || endsWithAny(name.toLowerCase(Locale.ROOT), OFFICE_DOCUMENTS))) {
                int dot = name.lastIndexOf('.');
                return folder + (dot > 0 ? name.substring(0, dot) : name) + ".md";
            }
            if (kind == Kind.LICENSE && underReferences) {
                var lower = name.toLowerCase(Locale.ROOT);
                for (var ext : List.of(".txt", ".md", ".rst")) {
                    if (lower.endsWith(ext)) return folder + name.substring(0, name.length() - ext.length()) + ".md";
                }
                return folder + name + ".md";
            }
            return path;
        }

        /** Where a file at {@code rest}, below a folder that is flattened or none, lands by its kind. */
        private String destination(String path, String rest) throws IOException {
            var kind = kind(path);
            boolean tools = kind == Kind.CODE || kind == Kind.AS_IS;
            return (tools ? TOOLS : REFERENCES) + renamed(rest, kind, !tools);
        }

        // -------------------------------------------------------------- layout

        /**
         * Where each file that moves goes, by its old path; a file that stays is not in the map. What stays takes its
         * path first, then files in a tools/ spelled with a capital, then files at the root and the code and data
         * directly in references/, then the files in references/ that become Markdown or change the folder's case,
         * then flattened folders and the documents that leave tools/, then the folders that move whole.
         */
        private Map<String, String> place(List<String> kept) throws IOException {
            var groups = groups(kept);
            var takenBy = new HashMap<String, String>();
            for (var path : groups.staying()) takenBy.put(path, path);
            var inPlace = new ArrayList<String>(groups.inReferences());
            for (var entry : groups.folders().entrySet()) {
                if (under(entry.getKey(), REFERENCES) && !toToolsFolders.contains(entry.getKey())) {
                    inPlace.addAll(entry.getValue());
                }
            }
            for (var path : inPlace) {
                if (destinationInReferences(path).equals(path)) takenBy.put(path, path);
            }

            var placed = new LinkedHashMap<String, String>();
            for (var path : groups.recased()) {
                var to = unique(TOOLS + path.substring(TOOLS.length()), takenBy);
                takenBy.put(to, path);
                placed.put(path, to);
            }
            for (var path : groups.roots()) {
                var rest = under(path, REFERENCES) ? path.substring(REFERENCES.length()) : path;
                var to = unique(destination(path, rest), takenBy);
                takenBy.put(to, path);
                placed.put(path, to);
            }
            for (var path : inPlace) {
                var at = destinationInReferences(path);
                if (at.equals(path)) continue;
                var to = unique(at, takenBy);
                takenBy.put(to, path);
                placed.put(path, to);
            }
            for (var path : groups.flattened()) {
                var to = flattenedTo(path, takenBy);
                takenBy.put(to, path);
                placed.put(path, to);
            }
            for (var entry : groups.folders().entrySet()) {
                placeFolder(entry.getKey(), entry.getValue(), takenBy, placed);
            }
            for (var entry : placed.entrySet()) {
                var spelled = recasedFolder(entry.getKey(), entry.getValue());
                if (spelled == null) continue;
                recasedFiles.put(entry.getKey(), spelled);
                recasedFolders.putIfAbsent(spelled, spelled.toLowerCase(Locale.ROOT));
            }
            return placed;
        }

        /**
         * {@link #place}'s files by how each is placed, each in the skill's order: {@code staying} in tools/ as the
         * format spells it, {@code recased} in a tools/ spelled with a capital, {@code roots} placed as a root file is,
         * {@code inReferences} directly in references/, {@code flattened} out of their folders, and the {@code folders}
         * that move whole with their files.
         */
        private record Groups(List<String> staying, List<String> recased, List<String> roots, List<String> inReferences,
                              List<String> flattened, Map<String, List<String>> folders) {}

        private Groups groups(List<String> kept) throws IOException {
            var staying = new ArrayList<String>();
            var recased = new ArrayList<String>();
            var roots = new ArrayList<String>();
            var inReferences = new ArrayList<String>();
            var flattened = new ArrayList<String>();
            var folders = new LinkedHashMap<String, List<String>>();
            for (var path : kept) {
                if (removed.containsKey(path) || textless.contains(path) || path.equals(SKILL_MD)) continue;
                var folder = movingFolder(path);
                if (under(path, TOOLS)) {
                    if (isRichDocument(path)) flattened.add(path);
                    else if (path.startsWith(TOOLS)) staying.add(path);
                    else recased.add(path);
                } else if (folder != null) {
                    folders.computeIfAbsent(folder, _ -> new ArrayList<>()).add(path);
                } else if (top(path) == null) {
                    roots.add(path);
                } else if (under(path, REFERENCES)) {
                    var kind = kind(path);
                    // references/ holds Markdown only: code and data there go to tools/ as a root file would.
                    if (kind == Kind.CODE || kind == Kind.AS_IS) roots.add(path);
                    else inReferences.add(path);
                } else {
                    flattened.add(path);
                }
            }
            return new Groups(staying, recased, roots, inReferences, flattened, folders);
        }

        /**
         * Where a file of a flattened folder, or a document leaving tools/, lands: flat in its role's folder, or under
         * its own folder there when the flat path is taken, which {@link #collisions} records.
         */
        private String flattenedTo(String path, Map<String, String> takenBy) throws IOException {
            var top = Objects.requireNonNull(top(path));
            var flat = destination(path, path.substring(top.length() + 1));
            var blocker = clash(takenBy, flat);
            if (blocker == null) return flat;
            var role = flat.startsWith(TOOLS) ? TOOLS : REFERENCES;
            var to = unique(role + path.substring(0, path.lastIndexOf('/') + 1) + fileName(flat), takenBy);
            collisions.put(path, collision(blocker, takenBy.getOrDefault(blocker, blocker)));
            return to;
        }

        /** Why a file kept its folder: {@code blocker} was already there, or the file {@code by} took its path. */
        private static String collision(String blocker, String by) {
            if (blocker.equals(by)) return blocker + " was already there";
            return by + (by.contains("/") ? "" : " at the root") + " took " + blocker;
        }

        /** Place a folder that moves whole under the first free name, keeping its files' paths inside it. */
        private void placeFolder(String folder, List<String> paths, Map<String, String> takenBy,
                                 Map<String, String> placed) throws IOException {
            boolean tools = toToolsFolders.contains(folder);
            if (under(folder, REFERENCES) && !tools) return;
            var name = folder.substring(under(folder, REFERENCES) ? REFERENCES.length() : 0, folder.length() - 1);
            var base = (tools ? TOOLS : REFERENCES) + name;
            var target = base;
            for (int n = 2; clash(takenBy, target) != null; n++) target = base + "-" + n;
            for (var path : paths) {
                var inner = path.substring(folder.length());
                var as = renamed(inner, kind(path), !tools);
                var to = target + "/" + as;
                if (!as.equals(inner)) {
                    to = unique(to, takenBy);
                    renamed.add(path);
                }
                takenBy.put(to, path);
                placed.put(path, to);
            }
            keptFolders.put(folder, target + "/");
        }

        /**
         * The capitalized spelling of tools/ or references/ that {@code path} sits in, when it lands at its own path in
         * the format's folder; null for any other file, as one that leaves the folder or takes another name.
         */
        private static @Nullable String recasedFolder(String path, String to) {
            for (var folder : List.of(TOOLS, REFERENCES)) {
                if (under(path, folder) && !path.startsWith(folder) && to.equals(folder + path.substring(folder.length()))) {
                    return path.substring(0, folder.length());
                }
            }
            return null;
        }

        /** Every folder that moves whole, old {@code folder/} to new: the format's folders recased and those kept. */
        private Map<String, String> folderMoves() {
            var out = new LinkedHashMap<String, String>(recasedFolders);
            out.putAll(keptFolders);
            return out;
        }

        /**
         * Where a file in references/ that does not leave it ends: its own path, or the Markdown name it takes, under
         * references/ as the format spells it.
         */
        private String destinationInReferences(String path) throws IOException {
            return REFERENCES + renamed(path.substring(REFERENCES.length()), kind(path), true);
        }

        /**
         * The folder {@code path} moves whole with, as {@code data/} or {@code references/examples/}, or null for a file
         * in tools/, at the root, directly in references/, or in a folder whose files are flattened.
         */
        private static @Nullable String movingFolder(String path) {
            var top = top(path);
            var folder = top == null ? null : top.toLowerCase(Locale.ROOT);
            if (folder == null || under(path, TOOLS) || TOOL_FOLDERS.contains(folder) || REFERENCE_FOLDERS.contains(folder)) {
                return null;
            }
            if (!under(path, REFERENCES)) return top + "/";
            var sub = top(path.substring(REFERENCES.length()));
            return sub == null ? null : path.substring(0, REFERENCES.length()) + sub + "/";
        }

        /** Whether {@code path} is used as it is where it lands: it is in tools/, or in a folder that moves whole there. */
        private boolean usedAsIs(String path) {
            var folder = movingFolder(path);
            return under(path, TOOLS) || folder != null && toToolsFolders.contains(folder);
        }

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

        /**
         * Whether {@code path} is under {@code folder} spelled in any case: a skill made on macOS, whose disk ignores
         * case, may spell it {@code Credentials/} or {@code Tools/}.
         */
        private static boolean under(String path, String folder) {
            return path.regionMatches(true, 0, folder, 0, folder.length());
        }

        /** The folder that moves whole with {@code path} in it, or null. */
        private @Nullable String movingFolderOf(String path) {
            for (var folder : keptFolders.keySet()) {
                if (path.startsWith(folder)) return folder;
            }
            return null;
        }

        /** Moves SKILL.md and scripts name one by one: those outside a folder that moves whole, and renamed files. */
        private Map<String, String> fileMoves(Map<String, String> placed) {
            var out = new LinkedHashMap<String, String>();
            for (var entry : placed.entrySet()) {
                if (recasedFiles.containsKey(entry.getKey())) continue;
                if (movingFolderOf(entry.getKey()) == null || renamed.contains(entry.getKey())) {
                    out.put(entry.getKey(), entry.getValue());
                }
            }
            return out;
        }

        private List<Moved> movedRecords(Map<String, String> placed) throws IOException {
            var out = new ArrayList<Moved>();
            var inFolders = new LinkedHashMap<String, Integer>();
            var inRecased = new HashMap<String, Integer>();
            for (var spelled : recasedFiles.values()) inRecased.merge(spelled, 1, Integer::sum);
            for (var entry : placed.entrySet()) {
                var path = entry.getKey();
                var spelled = recasedFiles.get(path);
                if (spelled != null) {
                    // A recased folder takes the place of its first file.
                    var files = inRecased.remove(spelled);
                    if (files != null) out.add(new Moved(spelled, spelled.toLowerCase(Locale.ROOT), files, false, null));
                    continue;
                }
                var folder = movingFolderOf(path);
                if (folder != null) {
                    inFolders.merge(folder, 1, Integer::sum);
                    if (!renamed.contains(path)) continue;
                }
                var notes = new ArrayList<String>();
                var collision = collisions.get(path);
                if (collision != null) notes.add("kept its folder: " + collision);
                if (isRichDocument(path)) notes.add(TEXT_ONLY);
                out.add(new Moved(path, entry.getValue(), 1, false, notes.isEmpty() ? null : String.join("; ", notes)));
            }
            for (var entry : keptFolders.entrySet()) {
                out.add(new Moved(entry.getKey(), entry.getValue(), inFolders.getOrDefault(entry.getKey(), 0), false, null));
            }
            return out;
        }

        // -------------------------------------------------------------- documents

        /**
         * A document's text, as the documents tool reads it but never through OCR, or null when it holds none or is
         * too large to read: it is then left out, with a warning, since a skill keeps a document only as Markdown.
         */
        private @Nullable String extracted(String path) throws IOException {
            var file = dir.resolve(path);
            if (Files.size(file) > DocumentText.MAX_BYTES) {
                leaveOutDocument(path, "a document too large to convert", "%s was left out: it is larger than %d MB, too"
                        + " large for JClaw to read, and a skill keeps a document only as Markdown.", DocumentText.MAX_BYTES);
                return null;
            }
            DocumentText.Extracted extracted;
            try {
                extracted = DocumentText.extract(file, TikaHolder.PARSER, DocumentText.withoutOcr());
            } catch (TikaException | SAXException | IOException _) {
                return noText(path);
            }
            if (extracted.truncated()) truncated.add(path);
            var text = extracted.text().strip();
            return text.isEmpty() ? noText(path) : text + "\n";
        }

        private @Nullable String noText(String path) {
            leaveOutDocument(path, "a document with no text JClaw can read",
                    "%s was left out: JClaw found no text in it, and a skill keeps a document only as Markdown.", 0);
            return null;
        }

        private void leaveOutDocument(String path, String why, String warning, long bytes) {
            textless.add(path);
            leftOut.add(new LeftOut(path, why));
            checks.add(Check.warning(bytes > 0 ? warning.formatted(path, bytes / (1024 * 1024)) : warning.formatted(path)));
        }

        // -------------------------------------------------------------- SKILL.md

        /** SKILL.md as converted: its keys replaced, the paths it names that moved rewritten, and new values declared. */
        private @Nullable String skillMdAfter(Map<String, String> placed, List<Moved> moved) throws IOException {
            var original = text(SKILL_MD);
            if (original == null) return null;
            var text = rewritten.getOrDefault(SKILL_MD, original);
            var named = new HashSet<String>();
            text = SkillMdPaths.rewrite(text, fileMoves(placed), folderMoves(), folderName, named);
            for (var path : removed.keySet()) text = SkillValueFiles.withNameMasked(text, path);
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
                        .formatted(MAX_DECLARED, left.size(), String.join(", ", left)), left));
            }
            // Declaring can add lines above a key SKILL.md held: the first pass finds the line it lands on, and the
            // second writes the block with that line in the key's origin.
            book.reline(SKILL_MD, declare(text, book.added()));
            return declare(text, book.added());
        }

        // -------------------------------------------------------------- checks

        private void scriptChecks(Map<String, String> placed) throws IOException {
            var movedPaths = new ArrayList<Map.Entry<String, String>>(fileMoves(placed).entrySet());
            movedPaths.addAll(folderMoves().entrySet());
            for (var path : listedScripts(placed)) {
                var source = sourceOf(path, placed);
                var text = rewritten.containsKey(source) ? rewritten.get(source) : text(source);
                if (text == null) continue;
                for (var entry : removed.entrySet()) {
                    if (reads(text, entry.getKey())) {
                        checks.add(Check.script(path, SkillValueFiles.shown(entry.getKey()), entry.getValue()));
                    }
                }
                for (var m : movedPaths) {
                    boolean own = m.getKey().equals(source) || m.getKey().endsWith("/") && source.startsWith(m.getKey());
                    if (!own && namesPath(text, m.getKey())) {
                        checks.add(Check.moved(path, m.getKey(), m.getValue()));
                    }
                }
            }
        }

        /** The scripts that land in tools/, by where they land; data and templates there read nothing. */
        private List<String> listedScripts(Map<String, String> placed) throws IOException {
            var out = new ArrayList<String>();
            for (var path : listFiles(dir)) {
                if (removed.containsKey(path) || textless.contains(path)
                        || leftOutPaths.stream().anyMatch(l -> path.equals(l) || path.startsWith(l))) continue;
                var to = placed.getOrDefault(path, path);
                if (to.startsWith(TOOLS) && kind(path) == Kind.CODE) out.add(to);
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

        /**
         * Whether a script names {@code path}, or its file name, as a whole token: a script finds a file beside it,
         * such as {@code tools/.env}, by its name alone. A name with no dot, such as {@code token}, is a word in too
         * much code to count alone.
         */
        private static boolean reads(String text, String path) {
            if (namesPath(text, path)) return true;
            var name = fileName(path);
            return !name.equals(path) && name.indexOf('.') >= 0 && namesPath(text, name);
        }

        /** A path ends at anything but a name's character or a further extension, so {@code .env.example} is not {@code .env}. */
        private static boolean namesPath(String text, String path) {
            if (path.endsWith("/")) {
                var folder = path.substring(0, path.length() - 1);
                return Pattern.compile("(?<![\\w.-])" + Pattern.quote(path) + "|[\"']" + Pattern.quote(folder) + "[\"']")
                        .matcher(text).find();
            }
            return Pattern.compile("(?<![\\w.-])" + Pattern.quote(path) + "(?![\\w-]|\\.\\w)").matcher(text).find();
        }

        // -------------------------------------------------------------- reading

        /** The file's text, as {@link #decode} reads it, or null when it is none or too large to read. */
        private @Nullable String text(String path) throws IOException {
            var hook = fileReadHook;
            if (hook != null) hook.accept(path);
            var file = dir.resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_SCANNED_BYTES) return null;
            return decode(Files.readAllBytes(file));
        }

        private static boolean holdsNul(byte[] bytes) {
            for (var b : bytes) {
                if (b == 0) return true;
            }
            return false;
        }

        /** A file larger than JClaw reads for keys whose start reads as text, so it may hold one unseen. */
        private boolean tooLargeToRead(String path) throws IOException {
            var file = dir.resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) <= MAX_SCANNED_BYTES) return false;
            var start = head(file, SNIFFED_BYTES);
            if (holdsNul(start)) return false;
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


        // -------------------------------------------------------------- declarations

        /**
         * {@code skillMd} with {@code added} declared, the secrets before the settings as the Secrets panel lists them:
         * in its block, before the closing fence, or in a new section.
         */
        private static String declare(String skillMd, List<Declared> added) {
            if (added.isEmpty()) return skillMd;
            var lines = new StringBuilder();
            for (boolean settings : new boolean[] {false, true}) {
                for (var d : added) {
                    if (SETTING.equals(d.kind()) != settings) continue;
                    lines.append(settings ? "setting " : "").append(d.name()).append("=   # ")
                            .append(SkillValueFiles.FROM).append(d.origin()).append('\n');
                }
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
            var sep = "\n\n";
            if (skillMd.endsWith("\n\n")) sep = "";
            else if (skillMd.endsWith("\n")) sep = "\n";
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
        private static final Pattern REFERENCE = Pattern.compile("\\$(\\w++)");
        final Set<String> existing;
        private final Map<String, String> valueOf = new HashMap<>();
        private final Map<String, String> nameOf = new HashMap<>();
        private final LinkedHashMap<String, Declared> added = new LinkedHashMap<>();
        private final Map<String, Integer> nextNumber = new HashMap<>();
        private final Set<String> unnamedNames = new HashSet<>();

        Book(Set<String> existing) {
            this.existing = existing;
        }

        /**
         * Declare a value a values file holds under {@code name}; returns the name it is declared under. An
         * {@code unnamed} value, a whole file whose own name is a value, is named for its shape or else
         * {@link SkillKeyFinder#UNNAMED}, not by its file, so that name shares no declaration but one of the same real
         * value: not one SKILL.md already has, nor a placeholder declared before or after it, even an identical one.
         */
        String declare(String name, String value, String origin, boolean unnamed) {
            var v = value.strip();
            // In a values file a password of plain words is a value too, so a different key found later gets its own name.
            boolean real = SkillKeyFinder.holdsAValue(v) || SkillKeyFinder.holdsAnArmoredKey(v);
            if (taken(name)) {
                var prior = valueOf.get(name);
                boolean shares = (unnamed || unnamedNames.contains(name)) ? v.equals(prior)
                        : prior == null || !real || prior.equals(v);
                if (shares) {
                    if (real) remember(name, v);
                    return name;
                }
                name = numbered(name);
            }
            added.put(name, new Declared(name, SkillValueFiles.isSetting(name, v) ? SETTING : SECRET, origin));
            if (real) remember(name, v);
            if (unnamed) unnamedNames.add(name);
            return name;
        }

        /** Name a key found in place: the name its value has elsewhere, else the one beside it, else its shape's. */
        String declareFound(SkillKeyFinder.Found f, String origin) {
            var v = f.value().strip();
            var known = nameOf.get(v);
            if (known != null) return known;
            var label = f.beside() != null ? f.beside() : f.shape();
            var proposed = SkillValueFiles.valid(label != null ? label : SkillKeyFinder.UNNAMED, "");
            if (taken(proposed)) {
                var prior = valueOf.get(proposed);
                // A whole file named by a value keeps its name to itself, as in declare, even when it held a placeholder.
                if (prior != null ? !prior.equals(v) : unnamedNames.contains(proposed)) proposed = numbered(proposed);
            }
            if (!taken(proposed)) added.put(proposed, new Declared(proposed, SECRET, origin));
            remember(proposed, v);
            return proposed;
        }

        private boolean taken(String name) {
            return existing.contains(name) || added.containsKey(name);
        }

        /**
         * The first of {@code NAME_2}, {@code NAME_3} … not taken, looked for from where the last search for
         * {@code name} ended: a name once taken stays taken until {@link #keepFirst}, and looking from 2 each time
         * took time quadratic in the values under one name (JF-795).
         */
        private String numbered(String name) {
            for (int n = nextNumber.getOrDefault(name, 2); ; n++) {
                var suffix = "_" + n;
                // The name gives way to the number: a NAME_n too long for a name fell back to one name for every n,
                // so a third value never found a free one.
                int keep = Math.min(name.length(), SkillSecrets.NAME_MAX - suffix.length());
                var candidate = SkillValueFiles.valid(name.substring(0, keep) + suffix, "");
                if (!taken(candidate)) {
                    nextNumber.put(name, n);
                    return candidate;
                }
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
            var prefix = path + " (line ";
            var firstLines = firstLines(text);
            for (var entry : added.entrySet()) {
                var d = entry.getValue();
                var line = d.origin().startsWith(prefix) ? firstLines.get(d.name()) : null;
                if (line != null) entry.setValue(new Declared(d.name(), d.kind(), "%s (line %d)".formatted(path, line)));
            }
        }

        /**
         * The line each {@code $NAME} in {@code text} first stands on, found in one pass rather than one per name: a
         * name is capitals, digits and underscores, so {@code $NAME} stands where the word after a {@code $} is it.
         */
        private static Map<String, Integer> firstLines(String text) {
            var lines = text.split("\n", -1);
            var out = new HashMap<String, Integer>();
            IntStream.range(0, lines.length).forEach(i -> REFERENCE.matcher(lines[i]).results()
                    .forEach(r -> out.putIfAbsent(r.group(1), i + 1)));
            return out;
        }

        void keepFirst(int n) {
            var keep = new ArrayList<>(added.keySet()).subList(0, Math.min(n, added.size()));
            added.keySet().retainAll(new HashSet<>(keep));
            nextNumber.clear();
        }
    }
}
