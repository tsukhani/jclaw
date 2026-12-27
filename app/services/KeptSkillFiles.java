package services;

import models.Agent;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.AppClock;
import utils.OwnFolders;
import utils.WorkspacePathGuard;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.ScopedValue.CallableOp;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The files an update of an agent's skill takes out of the old copy before the registry's copy replaces it (JF-352):
 * what the operator put there, which the registry never ships. They live in
 * {@code <root>/<workspace owner's id>/<skill>/<UTC time>/}, by default beneath {@code data/}, never in a workspace,
 * and {@link utils.SandboxHiddenRoots} hides the root from every sandbox and the Main Agent's fence wherever it is. No
 * method hands a kept file's content to anything but the Secrets panel's import, which stores it.
 */
public final class KeptSkillFiles {

    public static final String ROOT_PROPERTY = "jclaw.skills.keptPath";
    private static final String DEFAULT_ROOT = "data/skill-kept";
    private static final String LOG_CATEGORY = "skill";
    private static final String CREDENTIALS_DIR = "credentials";
    private static final String EXAMPLE_SUFFIX = ".example";
    private static final DateTimeFormatter FOLDER_TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss.SSS'Z'");
    /** A folder per update, named for its UTC time; a second update in the same millisecond takes a suffix. */
    private static final Pattern FOLDER = Pattern.compile("(\\d{8}T\\d{6}\\.\\d{3}Z)(?:-\\d{1,4})?");
    /** Four bytes for each character the store takes, so an import never reads a large file into memory. */
    public static final long MAX_IMPORT_BYTES = 4L * SkillSecrets.MAX_VALUE_CHARS;
    /** {@code [export] name=rest}; {@link #reading} says which names make it an assignment, spaces around {@code =} or not. */
    private static final Pattern ASSIGNMENT = Pattern.compile("\\s*(?:export\\s+)?([A-Za-z_]\\w*)\\s*=(.*)");
    /** In an unquoted value, a {@code #} that starts a word starts a comment. */
    private static final Pattern COMMENT = Pattern.compile("\\s#");
    private static final String DQ_ESCAPED = "\"\\$`";
    private static final char BYTE_ORDER_MARK = (char) 0xFEFF;

    private static final ScopedValue<Consumer<String>> BEFORE_OPEN_FOR_TEST = ScopedValue.newInstance();
    public static final String FILE_CHANGED = "Did not keep %s of skill %s's old copy: it stopped being a regular file while it was read";
    public static final String PATH_CHANGED =
            "Did not keep %s of skill %s's old copy: a folder on its path stopped being a real folder while it was read";
    private static final String FOLDER_CHANGED = "Did not read %s of skill %s's old copy: it stopped being a real folder while it was read";
    private static final String FOLDER_IS_A_FILE =
            "Did not carry %s of skill %s's old copy into the new one: the new version ships a file at %s";

    /** One kept file as the panel lists it: never its content. {@code id} names it to the routes. */
    public record Kept(String id, String path, long size, Instant keptAt) {}

    private KeptSkillFiles() {}

    /** The folder the kept files are in, where {@link OwnFolders} found it. */
    public static Path root() {
        return OwnFolders.at(rootAsNamed());
    }

    /** Relative paths resolve against the application root, so a subprocess and the server agree whatever their cwd. */
    public static Path rootAsNamed() {
        var configured = Play.configuration.getProperty(ROOT_PROPERTY, DEFAULT_ROOT);
        var path = Path.of(configured.isBlank() ? DEFAULT_ROOT : configured.strip());
        return (path.isAbsolute() ? path : Play.applicationPath.toPath().resolve(path)).normalize();
    }

    /**
     * The files of {@code oldCopy} an update keeps, as slash-separated paths in order: each regular file under its
     * {@code credentials/} folder, and each file {@code X} beside an {@code X.example} in either copy, unless {@code newVersion} ships
     * the same bytes at that path. A link is never kept or followed, the old copy's own folder included: the agent
     * can write its copy while this reads it, so every folder is opened through the handle of the one above it.
     */
    public static List<String> select(Path oldCopy, Path newVersion) throws IOException {
        var out = new TreeSet<String>();
        try (var copy = openOldCopy(oldCopy)) {
            if (copy != null) collect(copy, Path.of(""), newVersion, String.valueOf(oldCopy.getFileName()), out);
        }
        return List.copyOf(out);
    }

    /** {@code newVersion} null picks every regular file, as {@link #carryEveryFile} needs. */
    private static void collect(SecureDirectoryStream<Path> dir, Path relativeDir, @Nullable Path newVersion, String skill,
                                TreeSet<String> out) throws IOException {
        var names = new ArrayList<Path>();
        for (var entry : dir) names.add(entry.getFileName());
        for (var name : names) {
            var relative = relativeDir.resolve(name.toString());
            var attributes = attributes(dir, name);
            if (attributes == null) continue;
            if (attributes.isDirectory()) {
                try (var folder = openFolder(dir, name, FOLDER_CHANGED.formatted(slashed(relative), skill))) {
                    if (folder != null) collect(folder, relative, newVersion, skill, out);
                }
                continue;
            }
            if (!attributes.isRegularFile()) continue;
            if (newVersion == null) {
                out.add(slashed(relative));
                continue;
            }
            var shipped = newVersion.resolve(relative.toString());
            if (!underCredentials(relative) && !besideItsExample(dir, name, shipped)) continue;
            if (Files.isRegularFile(shipped, LinkOption.NOFOLLOW_LINKS) && Files.size(shipped) == attributes.size()) {
                try (var in = openFile(dir, name, FILE_CHANGED.formatted(slashed(relative), skill))) {
                    if (in == null || sameBytes(shipped, in)) continue;
                }
            }
            out.add(slashed(relative));
        }
    }

    // Any letter case, as the routes that mask a skill's credentials judge the folder.
    private static boolean underCredentials(Path relative) {
        return relative.getNameCount() > 1 && relative.getName(0).toString().equalsIgnoreCase(CREDENTIALS_DIR);
    }

    /** {@code shipped} is where the new version would put the file {@code name} in {@code dir}, whose example may ship only there. */
    private static boolean besideItsExample(SecureDirectoryStream<Path> dir, Path name, Path shipped) {
        var example = name + EXAMPLE_SUFFIX;
        var attributes = attributes(dir, Path.of(example));
        return (attributes != null && attributes.isRegularFile())
                || Files.isRegularFile(shipped.resolveSibling(example), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean sameBytes(Path shipped, InputStream old) throws IOException {
        try (var library = Files.newInputStream(shipped, LinkOption.NOFOLLOW_LINKS)) {
            var a = new byte[8192];
            var b = new byte[8192];
            while (true) {
                int n = library.readNBytes(a, 0, a.length);
                int m = old.readNBytes(b, 0, b.length);
                if (n != m || !Arrays.equals(a, 0, n, b, 0, m)) return false;
                if (n < a.length) return true;
            }
        }
    }

    /**
     * {@code oldCopy} opened as a folder handle, never through a link at it; null when it is no longer a real folder.
     * The folders above it are the workspace's, which JClaw made. A platform that cannot open a folder relative to a
     * handle refuses, so the caller refuses the update rather than read the copy through paths an agent can redirect.
     * The parent is opened by path with no type read first, so a FIFO swapped in at it after the {@code isDirectory}
     * check resolved through it holds that open, the same residual race {@link #openFolder} records.
     */
    private static @Nullable SecureDirectoryStream<Path> openOldCopy(Path oldCopy) throws IOException {
        var name = oldCopy.getFileName();
        var parent = oldCopy.toAbsolutePath().getParent();
        if (name == null || parent == null || !Files.isDirectory(oldCopy, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var above = Files.newDirectoryStream(parent)) {
            if (!(above instanceof SecureDirectoryStream<Path> secure)) {
                throw new IOException("Cannot read skill %s's old copy without following links on this platform, so its files cannot be kept"
                        .formatted(name));
            }
            return openFolder(secure, name, "Kept nothing of skill %s's old copy: its folder stopped being a real folder while it was read"
                    .formatted(name));
        }
    }

    /**
     * The folder {@code name} in {@code dir}, opened without following a link, and only once {@code dir} reads it as a
     * folder: an open of a FIFO waits for a writer in native code, where no cancel reaches. Null, logging
     * {@code skipped}, when it stopped being a real folder since it was listed. Any other failure is thrown, as an
     * unreadable folder refuses the update. The JDK exposes no {@code O_DIRECTORY} or {@code O_NONBLOCK} for this open,
     * so a FIFO swapped in during the few microseconds between that read and the open still holds it.
     */
    private static @Nullable SecureDirectoryStream<Path> openFolder(SecureDirectoryStream<Path> dir, Path name, String skipped)
            throws IOException {
        var before = attributes(dir, name);
        if (before == null || !before.isDirectory()) {
            EventLogger.warn(LOG_CATEGORY, skipped);
            return null;
        }
        try {
            return dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            var now = attributes(dir, name);
            if (now != null && now.isDirectory()) throw e;
            EventLogger.warn(LOG_CATEGORY, skipped);
            return null;
        }
    }

    /** The regular file {@code name} in {@code dir}, opened without following a link; null, logging {@code skipped}, when it stopped being one. */
    private static @Nullable InputStream openFile(SecureDirectoryStream<Path> dir, Path name, String skipped) throws IOException {
        try {
            return Channels.newInputStream(dir.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)));
        } catch (IOException e) {
            var now = attributes(dir, name);
            if (now != null && now.isRegularFile()) throw e;
            EventLogger.warn(LOG_CATEGORY, skipped);
            return null;
        }
    }

    /** What {@code name} in {@code dir} is, never through a link, POSIX attributes where the platform has them; null when unreadable. */
    private static @Nullable BasicFileAttributes attributes(SecureDirectoryStream<Path> dir, Path name) {
        try {
            var posix = dir.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (posix != null) return posix.readAttributes();
            return dir.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        } catch (IOException _) {
            return null;
        }
    }

    private static String slashed(Path relative) {
        return relative.toString().replace(File.separatorChar, '/');
    }

    /**
     * Copy what {@link #select} picks out of {@code oldCopy} into a new folder of {@code owner}'s kept files for
     * {@code skill}, before the old copy is replaced. Returns that folder, or null when nothing is kept. A failure
     * removes what it copied, so the caller can refuse the update with the old copy untouched.
     */
    public static @Nullable Path copyOut(Agent owner, String skill, Path oldCopy, Path newVersion) throws IOException {
        var selected = select(oldCopy, newVersion);
        if (selected.isEmpty()) return null;
        var folder = newFolder(skillDir(owner, skill));
        List<String> copied;
        try {
            copied = copySelected(oldCopy, selected, folder, false, Set.of());
        } catch (IOException | RuntimeException e) {
            discard(folder);
            throw e;
        }
        if (copied.isEmpty()) {
            discard(folder);
            return null;
        }
        EventLogger.info(LOG_CATEGORY, owner.name, null, "Kept %d file(s) of skill %s's old copy before the update: %s"
                .formatted(copied.size(), skill, String.join(", ", copied)));
        return folder;
    }

    /**
     * Copy what {@link #select} picks out of {@code oldCopy} into the new copy being staged at {@code staging}, so a skill
     * that reads its credentials files keeps running after an update (JF-405). A path the new version ships keeps the
     * library's file, except under {@code credentials/}, where the operator's replaces it (JF-412), and each file keeps
     * its permissions. Returns the paths carried over.
     */
    public static List<String> carryOver(Path oldCopy, Path newVersion, Path staging) throws IOException {
        var selected = select(oldCopy, newVersion);
        return selected.isEmpty() ? List.of() : copySelected(oldCopy, selected, staging, true, Set.of());
    }

    /**
     * Copy every regular file of {@code oldCopy} into the new copy being staged at {@code staging}, by the rules of
     * {@link #carryOver}: a path the new version ships keeps the library's file, bar a credentials file, and no link is
     * followed or kept. For an old copy without its {@code SKILL.md}, whose other files may be anyone's (JF-917). A file
     * whose folder the new version ships as a file stays out with a warning, unless {@link #select} picks it: that
     * one fails the copy, as it fails an update.
     */
    public static List<String> carryEveryFile(Path oldCopy, Path newVersion, Path staging) throws IOException {
        var every = new TreeSet<String>();
        try (var copy = openOldCopy(oldCopy)) {
            if (copy != null) collect(copy, Path.of(""), null, String.valueOf(oldCopy.getFileName()), every);
        }
        if (every.isEmpty()) return List.of();
        var mayStayOut = new TreeSet<>(every);
        mayStayOut.removeAll(select(oldCopy, newVersion));
        return copySelected(oldCopy, List.copyOf(every), staging, true, mayStayOut);
    }

    /**
     * Copy each of {@code paths} from {@code oldCopy} to the same path under {@code target}, never through a link, and
     * return the paths copied. Each file is opened through folder handles from the old copy down, so a folder the agent
     * swaps for a link while this runs redirects nothing; a path that stopped being a file or a folder is skipped and
     * logged. {@code intoNewCopy} skips a path that already exists there, bar a regular file under
     * {@code credentials/}, and keeps each file's permissions, since the file stays where a skill reads it. A path in
     * {@code mayStayOut} with a file where one of its folders goes is skipped and logged, where any other fails the copy.
     */
    private static List<String> copySelected(Path oldCopy, List<String> paths, Path target, boolean intoNewCopy,
                                             Set<String> mayStayOut) throws IOException {
        var copied = new ArrayList<String>();
        var realTarget = target.toRealPath();
        var skill = String.valueOf(oldCopy.getFileName());
        try (var copy = openOldCopy(oldCopy)) {
            if (copy == null) return copied;
            for (var path : paths) {
                var to = target.resolve(path);
                // Promotion blanks every value under credentials/, so the library's file there is only a placeholder.
                boolean replace = intoNewCopy && Files.exists(to, LinkOption.NOFOLLOW_LINKS);
                if (replace && !(underCredentials(Path.of(path)) && Files.isRegularFile(to, LinkOption.NOFOLLOW_LINKS))) continue;
                var notAFolder = mayStayOut.contains(path) ? firstNonFolderAbove(to, target) : null;
                if (notAFolder != null) {
                    EventLogger.warn(LOG_CATEGORY, FOLDER_IS_A_FILE.formatted(path, skill, slashed(target.relativize(notAFolder))));
                    continue;
                }
                var destination = new Destination(to, realTarget, replace, intoNewCopy);
                if (copyFile(copy, List.of(path.split("/")), path, skill, destination)) copied.add(path);
            }
        }
        return copied;
    }

    /** The nearest folder on {@code to}'s path below {@code target} that is there as something else, which would fail its copy. */
    private static @Nullable Path firstNonFolderAbove(Path to, Path target) {
        for (var folder = to.getParent(); folder != null && !folder.equals(target); folder = folder.getParent()) {
            if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                return folder;
            }
        }
        return null;
    }

    /** Where {@link #copyFile} writes a kept file, whether it replaces the file there, and whether it keeps the mode bits. */
    private record Destination(Path to, Path realTarget, boolean replace, boolean keepPermissions) {}

    /** Copy the file at {@code segments} below {@code dir} to its destination, one folder handle at a time. */
    private static boolean copyFile(SecureDirectoryStream<Path> dir, List<String> segments, String path, String skill,
                                    Destination destination) throws IOException {
        var name = Path.of(segments.getFirst());
        if (segments.size() > 1) {
            try (var folder = openFolder(dir, name, PATH_CHANGED.formatted(path, skill))) {
                return folder != null && copyFile(folder, segments.subList(1, segments.size()), path, skill, destination);
            }
        }
        var attributes = attributes(dir, name);
        if (attributes == null || !attributes.isRegularFile()) {
            EventLogger.warn(LOG_CATEGORY, FILE_CHANGED.formatted(path, skill));
            return false;
        }
        if (BEFORE_OPEN_FOR_TEST.isBound()) BEFORE_OPEN_FOR_TEST.get().accept(path);
        var to = destination.to();
        try (var in = openFile(dir, name, FILE_CHANGED.formatted(path, skill))) {
            if (in == null) return false;
            var folder = to.getParent();
            if (folder == null) return false;
            Files.createDirectories(folder);
            // No agent can write either target (JF-406), so this only stops a link out of it however one got there.
            if (!folder.toRealPath().startsWith(destination.realTarget())) return false;
            if (destination.replace()) Files.delete(to);
            Files.copy(in, to);
        }
        if (destination.keepPermissions() && attributes instanceof PosixFileAttributes posix) {
            Files.setPosixFilePermissions(to, posix.permissions());
        }
        return true;
    }

    /**
     * Run {@code body} with {@code beforeOpen} called with each kept path just before its file is opened, once every
     * check on it has passed, so a test can swap the copy's files for links where a race would.
     */
    public static <T, X extends Throwable> T callWithOpenHookForTest(Consumer<String> beforeOpen, CallableOp<T, X> body) throws X {
        return ScopedValue.where(BEFORE_OPEN_FOR_TEST, beforeOpen).call(body);
    }

    private static Path newFolder(Path skillDir) throws IOException {
        Files.createDirectories(skillDir);
        var stamp = FOLDER_TIME.format(LocalDateTime.ofInstant(AppClock.now(), ZoneOffset.UTC));
        for (int n = 1; ; n++) {
            var folder = skillDir.resolve(n == 1 ? stamp : stamp + "-" + n);
            try {
                Files.createDirectory(folder);
            } catch (FileAlreadyExistsException e) {
                if (n == 9_999) throw e;
                continue;
            }
            // A kept file is often a credential: only the account JClaw runs as reads it.
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
            }
            return folder;
        }
    }

    /** Remove a folder {@link #copyOut} made, as when the swap it was made for failed. */
    public static void discard(Path folder) {
        try {
            AtomicDirSwap.deleteRecursive(folder);
            pruneEmpty(folder.getParent());
        } catch (IOException | UncheckedIOException e) {
            EventLogger.warn(LOG_CATEGORY, "Could not remove kept files at " + folder + ": " + e.getMessage());
        }
    }

    /** {@code owner}'s kept files for {@code skill}, newest update first; empty when the name is no skill name. */
    public static List<Kept> list(Agent owner, String skill) throws IOException {
        if (!WorkspacePathGuard.isOneSegment(skill)) return List.of();
        var dir = skillDir(owner, skill);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> folders;
        try (var entries = Files.list(dir)) {
            folders = entries.filter(p -> FOLDER.matcher(p.getFileName().toString()).matches())
                    .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        var out = new ArrayList<Kept>();
        for (var folder : folders) {
            var name = folder.getFileName().toString();
            var m = FOLDER.matcher(name);
            if (!m.matches()) continue;
            var keptAt = LocalDateTime.parse(m.group(1), FOLDER_TIME).toInstant(ZoneOffset.UTC);
            var files = new ArrayList<Kept>();
            try (var walk = Files.walk(folder)) {
                for (var file : (Iterable<Path>) walk::iterator) {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                    var path = slashed(folder.relativize(file));
                    files.add(new Kept(encode(name + "/" + path), path, Files.size(file), keptAt));
                }
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
            files.sort(Comparator.comparing(Kept::path));
            out.addAll(files);
        }
        return out;
    }

    /** Whether {@code id} has the shape of a kept file's id: it names a file in an update's folder, never a path out. */
    public static boolean isId(String id) {
        return decode(id) != null;
    }

    /** The kept file {@code id} names among {@code owner}'s for {@code skill}, or null when it names none. */
    public static @Nullable Path find(Agent owner, String skill, String id) {
        var relative = decode(id);
        if (relative == null || !WorkspacePathGuard.isOneSegment(skill)) return null;
        try {
            var file = skillDir(owner, skill).resolve(relative);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            var realRoot = root().toRealPath();
            return file.toRealPath().startsWith(realRoot) ? file : null;
        } catch (IOException _) {
            return null;
        }
    }

    /** The path a kept file had in the skill's old copy, for the operator's messages. */
    public static String pathOf(Path file) {
        var relative = root().relativize(file);
        return relative.getNameCount() > 3 ? slashed(relative.subpath(3, relative.getNameCount())) : slashed(relative);
    }

    /**
     * Store secret {@code name} of {@code skill} from kept {@code file}, as {@link #reading} reads it, and delete the
     * file once that commits if each name it assigns that the skill in {@code skillDir} declares then has a value.
     * {@code setCapture} and {@code capture} change its capture rule as {@link SkillSecrets#put} does (JF-374), and
     * {@code jar} stores a cookie jar from the file, as a paste (JF-376).
     */
    public static SkillSecrets.Listing importSecret(Agent owner, String skill, Path skillDir, Path file, String name,
                                                    List<String> hosts, boolean setCapture,
                                                    SkillSecrets.@Nullable Capture capture, @Nullable Boolean jar)
            throws IOException {
        var text = text(file);
        var keyed = keyedReading(skillDir, text, name, pathOf(file));
        var reading = keyed != null ? keyed : reading(text, name, pathOf(file));
        var saved = SkillSecrets.put(owner, skill, name, reading.value(), hosts, setCapture, capture, jar);
        if (keyed != null) {
            afterKeyedImport(owner, skill, skillDir, file, text, "secret " + name);
        } else {
            afterImport(owner, skill, skillDir, file, reading.whole() ? null : text, name, "secret " + name);
        }
        return saved;
    }

    /** As {@link #importSecret}, for setting {@code name}, which only a {@code NAME=value} line gives. */
    public static SkillSettings.Listing importSetting(Agent owner, String skill, Path skillDir, Path file, String name)
            throws IOException {
        var text = text(file);
        var keyed = keyedReading(skillDir, text, name, pathOf(file));
        var reading = keyed != null ? keyed : reading(text, name, pathOf(file));
        // A whole file is most often a key, which a setting would show in clear and hand to every command.
        if (reading.whole()) throw new SkillSecrets.Refused("A setting takes its value from a NAME=value line.");
        var saved = SkillSettings.put(owner, skill, name, reading.value());
        if (keyed != null) {
            afterKeyedImport(owner, skill, skillDir, file, text, "setting " + name);
        } else {
            afterImport(owner, skill, skillDir, file, text, name, "setting " + name);
        }
        return saved;
    }

    /**
     * The names the skill in {@code skillDir} declares as coming from the file at {@code path}, by the description
     * the vault converter wrote, each with its key, or null for the whole file.
     */
    private static Map<String, @Nullable String> fromOrigin(Path skillDir, String path) {
        var out = new LinkedHashMap<String, @Nullable String>();
        for (var d : SkillSecrets.declared(skillDir)) addOrigin(out, d.name(), d.description(), path);
        for (var d : SkillSecrets.declaredSettings(skillDir)) addOrigin(out, d.name(), d.description(), path);
        return out;
    }

    /**
     * {@code "From credentials/config.json (stripe_api_key)"}: the description the vault converter writes for a value
     * it declared from a file (JF-410), naming the file and the key, or the whole file.
     */
    private static void addOrigin(Map<String, @Nullable String> out, String name, String description, String path) {
        var origin = SkillValueFiles.originIn(description, path);
        if (origin != null) out.put(name, origin.key());
    }

    /**
     * What a kept file gives {@code name} when the skill declares the name as coming from that file, as a converted
     * skill's declarations do (JF-410): the value of the key its description names, a nested one as its JSON, or the
     * whole file. Null when the declaration
     * names no such file or the file no longer holds the key, so the file is read as {@link #reading} reads it.
     */
    private static @Nullable Reading keyedReading(Path skillDir, String text, String name, String path) {
        var origins = fromOrigin(skillDir, path);
        if (!origins.containsKey(name)) return null;
        var key = origins.get(name);
        if (key == null) return new Reading(text.strip(), true);
        return SkillValueFiles.read(path, text).stream().filter(v -> key.equals(v.key())).findFirst()
                .map(v -> new Reading(v.value(), false)).orElse(null);
    }

    /**
     * As {@link #afterImport}, for a file whose values the skill declares by key: deleted once each name declared from
     * it has a value, and the skill's own copy with it when every key it holds is one of those.
     */
    private static void afterKeyedImport(Agent owner, String skill, Path skillDir, Path file, String text, String storedAs) {
        var origins = fromOrigin(skillDir, pathOf(file));
        var provided = SkillSecrets.provided(owner);
        var waiting = origins.keySet().stream().filter(n -> provided.holder(n) == null).toList();
        if (!waiting.isEmpty()) {
            EventLogger.info(LOG_CATEGORY, owner.name, null, "Kept file %s of skill %s stored as %s and kept for %s"
                    .formatted(pathOf(file), skill, storedAs, String.join(", ", waiting)));
            return;
        }
        boolean onlyDeclared = true;
        for (var v : SkillValueFiles.read(pathOf(file), text)) onlyDeclared &= origins.containsValue(v.key());
        deleteAfterCommit(owner, skill, file, "Kept file %s of skill %s stored as %s and deleted"
                .formatted(pathOf(file), skill, storedAs), onlyDeclared ? skillDir : null);
    }

    /** What a kept file's text gives one name; {@code whole} when the text has no assignment and is the value. */
    public record Reading(String value, boolean whole) {}

    /**
     * What {@code text}, the content of the kept file at {@code path}, gives {@code name}. A plain assignment is a line
     * {@code NAME=value}, {@code export} before it allowed, whose name the store takes or is {@code name} in any letter
     * case; the last for {@code name} gives the value, a quoted one up to its closing quote, an unquoted one up to a
     * {@code " #"} comment, trimmed. A value only a shell could read is refused: a quote not closed on its line, or a
     * {@code $} outside single quotes. Text with no assignment is one value, trimmed.
     */
    public static Reading reading(String text, String name, String path) {
        String found = null;
        boolean assigns = false;
        for (var line : text.split("\\R")) {
            var m = ASSIGNMENT.matcher(line);
            if (!m.matches()) continue;
            if (m.group(1).equalsIgnoreCase(name)) {
                found = m.group(2);
                assigns = true;
            } else if (SkillSecrets.NAME.matcher(m.group(1)).matches()) {
                assigns = true;
            }
        }
        if (!assigns) return new Reading(text.strip(), true);
        if (found == null) throw new SkillSecrets.Refused("The kept file %s has no line %s=….".formatted(path, name));
        return new Reading(plainValue(found, path, name), false);
    }

    private static String plainValue(String raw, String path, String name) {
        var trimmed = raw.strip();
        if (!trimmed.isEmpty() && (trimmed.charAt(0) == '"' || trimmed.charAt(0) == '\'')) {
            char quote = trimmed.charAt(0);
            var out = new StringBuilder();
            for (int i = 1; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c == quote) return out.toString();
                if (quote == '"' && c == '\\' && i + 1 < trimmed.length() && DQ_ESCAPED.indexOf(trimmed.charAt(i + 1)) >= 0) {
                    c = trimmed.charAt(++i);
                } else if (quote == '"' && c == '$') {
                    throw needsAShell(path, name);
                }
                out.append(c);
            }
            throw new SkillSecrets.Refused(("The kept file %s gives %s a quoted value with no closing quote on its line,"
                    + " which JClaw does not read: type the value instead.").formatted(path, name));
        }
        var comment = COMMENT.matcher(raw);
        var value = (comment.find() ? raw.substring(0, comment.start()) : raw).strip();
        var out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length() && value.charAt(i + 1) == '$') {
                c = value.charAt(++i);
            } else if (c == '$') {
                throw needsAShell(path, name);
            }
            out.append(c);
        }
        return out.toString();
    }

    private static SkillSecrets.Refused needsAShell(String path, String name) {
        return new SkillSecrets.Refused(("The kept file %s gives %s a value with $ outside single quotes, which only a"
                + " shell would expand: type the value instead.").formatted(path, name));
    }

    private static String text(Path file) throws IOException {
        if (Files.size(file) > MAX_IMPORT_BYTES) {
            throw new SkillSecrets.Refused("The kept file %s is larger than any value JClaw stores.".formatted(pathOf(file)));
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Files.readAllBytes(file)))
                    .toString();
        } catch (CharacterCodingException _) {
            throw new SkillSecrets.Refused("The kept file %s is not text.".formatted(pathOf(file)));
        }
        // An editor's byte-order mark would otherwise lead the stored value.
        return !text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK ? text.substring(1) : text;
    }

    /**
     * Delete the imported {@code file} once the store commits, unless {@code text}, its assignments (null for a file
     * that was one value), names a value the skill declares that the agent still lacks: a rolled-back write, or a value
     * still waiting, keeps it. {@code name} is what a file of one value was stored as.
     */
    private static void afterImport(Agent owner, String skill, Path skillDir, Path file, @Nullable String text,
                                    String name, String storedAs) {
        var declared = declaredByUpperCase(skillDir);
        var waiting = text == null ? List.<String>of() : waiting(owner, declared, text);
        if (waiting.isEmpty()) {
            var holdsOnlyDeclared = text == null ? declared.containsKey(name.toUpperCase(Locale.ROOT)) : onlyDeclared(text, declared);
            deleteAfterCommit(owner, skill, file, "Kept file %s of skill %s stored as %s and deleted"
                    .formatted(pathOf(file), skill, storedAs), holdsOnlyDeclared ? skillDir : null);
            return;
        }
        EventLogger.info(LOG_CATEGORY, owner.name, null, "Kept file %s of skill %s stored as %s and kept for %s"
                .formatted(pathOf(file), skill, storedAs, String.join(", ", waiting)));
    }

    /**
     * After a value of {@code skill} is stored, typed or imported: delete, once that commits, each of its kept files
     * whose assignments name a value the skill declares and none the agent still lacks. {@code imported}, the file the
     * value came from if any, is left to the import.
     */
    public static void deleteUsedUp(Agent owner, String skill, Path skillDir, @Nullable Path imported) {
        List<Kept> kept;
        try {
            kept = list(owner, skill);
        } catch (IOException | UncheckedIOException e) {
            EventLogger.warn(LOG_CATEGORY, owner.name, null,
                    "Could not list the kept files of skill %s: %s".formatted(skill, e.getMessage()));
            return;
        }
        var declared = kept.isEmpty() ? Map.<String, String>of() : declaredByUpperCase(skillDir);
        if (declared.isEmpty()) return;
        for (var k : kept) {
            var file = find(owner, skill, k.id());
            if (file == null || file.equals(imported)) continue;
            String text;
            try {
                text = text(file);
            } catch (IOException | SkillSecrets.Refused _) {
                continue;
            }
            var keyed = fromOrigin(skillDir, pathOf(file)).keySet();
            if (!keyed.isEmpty()) {
                var provided = SkillSecrets.provided(owner);
                if (keyed.stream().allMatch(n -> provided.holder(n) != null)) {
                    deleteAfterCommit(owner, skill, file, "Kept file %s of skill %s deleted: each name declared from it"
                            .formatted(pathOf(file), skill) + " has a value", null);
                }
                continue;
            }
            if (!declaredIn(text, declared).isEmpty() && waiting(owner, declared, text).isEmpty()) {
                deleteAfterCommit(owner, skill, file, "Kept file %s of skill %s deleted: each name in it the skill"
                        .formatted(pathOf(file), skill) + " declares has a value", onlyDeclared(text, declared) ? skillDir : null);
            }
        }
    }

    /** The names the skill in {@code skillDir} declares, secrets and settings, by their upper-case spelling. */
    private static Map<String, String> declaredByUpperCase(Path skillDir) {
        return Stream.concat(SkillSecrets.declared(skillDir).stream().map(SkillSecrets.Declared::name),
                        SkillSecrets.declaredSettings(skillDir).stream().map(SkillSecrets.DeclaredSetting::name))
                .collect(Collectors.toMap(name -> name.toUpperCase(Locale.ROOT), Function.identity(),
                        (_, last) -> last, HashMap::new));
    }

    /** The declared names {@code text} assigns, in any letter case, each once and in order. */
    private static List<String> declaredIn(String text, Map<String, String> declared) {
        var out = new LinkedHashSet<String>();
        for (var line : text.split("\\R")) {
            var m = ASSIGNMENT.matcher(line);
            if (!m.matches()) continue;
            var name = declared.get(m.group(1).toUpperCase(Locale.ROOT));
            if (name != null) out.add(name);
        }
        return List.copyOf(out);
    }

    /**
     * The declared names {@code text} assigns that the agent holds no value for, in order: a renewed secret saved with
     * its capture rule alone has none until the proxy or the operator stores one (JF-374).
     */
    private static List<String> waiting(Agent owner, Map<String, String> declared, String text) {
        var assigned = declaredIn(text, declared);
        if (assigned.isEmpty()) return List.of();
        var provided = SkillSecrets.provided(owner);
        return assigned.stream().filter(name -> provided.holder(name) == null).toList();
    }

    /**
     * Whether each line of {@code text} is blank, a comment or an assignment of a name the skill declares: only then
     * does the skill's own copy hold nothing a script might still read once every value in it is stored.
     */
    private static boolean onlyDeclared(String text, Map<String, String> declared) {
        for (var line : text.split("\\R")) {
            var trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            var m = ASSIGNMENT.matcher(line);
            if (!m.matches() || !declared.containsKey(m.group(1).toUpperCase(Locale.ROOT))) return false;
        }
        return true;
    }

    /**
     * Delete kept {@code file} once the store commits. With {@code skillDir}, first delete the skill's own copy of it,
     * which an update put back (JF-405), so a value moved into the store leaves no plain copy in the skill: only while
     * that copy is a regular file inside the skill holding the kept bytes, since the agent may have changed it.
     */
    private static void deleteAfterCommit(Agent owner, String skill, Path file, String done, @Nullable Path skillDir) {
        var agent = owner.name;
        var path = pathOf(file);
        Tx.afterCommit(() -> {
            if (skillDir != null) deleteSkillCopy(agent, skill, skillDir, file);
            try {
                Files.deleteIfExists(file);
                pruneEmpty(file.getParent());
                EventLogger.info(LOG_CATEGORY, agent, null, done);
            } catch (IOException e) {
                EventLogger.warn(LOG_CATEGORY, agent, null,
                        "Kept file %s of skill %s could not be deleted: %s".formatted(path, skill, e.getMessage()));
            }
        });
    }

    private static void deleteSkillCopy(String agent, String skill, Path skillDir, Path kept) {
        var path = pathOf(kept);
        var copy = skillDir.resolve(path);
        try {
            if (!Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS) || !copy.toRealPath().startsWith(skillDir.toRealPath())
                    || Files.mismatch(copy, kept) != -1L) {
                return;
            }
            Files.delete(copy);
            EventLogger.info(LOG_CATEGORY, agent, null,
                    "Skill %s's own copy of %s deleted: each name in it has a value".formatted(skill, path));
        } catch (IOException e) {
            EventLogger.warn(LOG_CATEGORY, agent, null,
                    "Skill %s's own copy of %s could not be deleted: %s".formatted(skill, path, e.getMessage()));
        }
    }

    /** Delete one kept file; false when there was none. */
    public static boolean delete(Agent owner, String skill, String id) throws IOException {
        var file = find(owner, skill, id);
        if (file == null) return false;
        var path = pathOf(file);
        Files.delete(file);
        pruneEmpty(file.getParent());
        EventLogger.info(LOG_CATEGORY, owner.name, null, "Kept file %s of skill %s deleted".formatted(path, skill));
        return true;
    }

    /** Delete every kept file of a skill the operator removes from the agent, as its secrets go with it. */
    public static void deleteForSkill(Agent owner, String skill) throws IOException {
        if (!WorkspacePathGuard.isOneSegment(skill)) return;
        var dir = skillDir(owner, skill);
        AtomicDirSwap.deleteRecursive(dir);
        pruneEmpty(dir.getParent());
    }

    /** Delete every kept file of a deleted agent. */
    public static void deleteForAgent(long agentId) throws IOException {
        AtomicDirSwap.deleteRecursive(root().resolve(String.valueOf(agentId)));
    }

    private static Path skillDir(Agent owner, String skill) throws IOException {
        if (!WorkspacePathGuard.isOneSegment(skill)) throw new IOException("'" + skill + "' is not a skill name");
        return root().resolve(String.valueOf(owner.id)).resolve(skill);
    }

    /** Remove {@code dir} and each parent above it that is left empty, up to the root itself. */
    private static void pruneEmpty(@Nullable Path dir) throws IOException {
        var root = root();
        for (var p = dir; p != null && p.startsWith(root) && !p.equals(root); p = p.getParent()) {
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var entries = Files.list(p)) {
                if (entries.findAny().isPresent()) return;
            }
            Files.delete(p);
        }
    }

    private static String encode(String relative) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(relative.getBytes(StandardCharsets.UTF_8));
    }

    /** The {@code <folder>/<path>} an id encodes, or null when it is not one: no empty, dot or dot-dot segment. */
    private static @Nullable String decode(String id) {
        if (id.isEmpty() || id.length() > 4096) return null;
        String relative;
        try {
            relative = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(id)))
                    .toString();
        } catch (IllegalArgumentException | CharacterCodingException _) {
            return null;
        }
        var segments = relative.split("/", -1);
        if (segments.length < 2 || !FOLDER.matcher(segments[0]).matches()) return null;
        for (var segment : segments) {
            if (!WorkspacePathGuard.isOneSegment(segment)) return null;
        }
        return relative;
    }
}
