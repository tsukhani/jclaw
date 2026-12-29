package tools;

import org.jspecify.annotations.Nullable;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.ProgramLock;
import tools.HarnessSandbox.ProgramLockException;
import tools.HarnessSandbox.SandboxUnavailableException;
import tools.HarnessSandbox.SealedFolder;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The first step of a confined Linux command: inside the sandbox, before the command, it compares the mounts bwrap made
 * with those it was asked for, and starts nothing where they differ (JF-829). bwrap looks up each path it binds by name,
 * several times over, after JClaw read what stands there, and a program already running may have swapped one for a link
 * by then. It goes ahead of every command confined to a folder, and of one behind the Main Agent's fence that binds a
 * folder above a display's cookie or what a {@link ProgramLock} holds (JF-1491).
 *
 * <p>It needs no capability. A second bwrap inside the first, where the kernel would keep the first one's mounts
 * read-only, does: the AppArmor profile Ubuntu 26.04 installs for bwrap denies every one to what bwrap starts, so no
 * command would start there (read from the profile, not run).
 */
public final class LockedMountCheck {

    private LockedMountCheck() {}

    /** The status a command the check does not start ends with, as a shell's for a program it cannot start. */
    public static final int EXIT_STATUS = 126;

    /** What the operator, or the agent, reads where a command does not start. */
    public static final String REFUSAL = "JClaw did not start this command: while its sandbox started, another program"
            + " moved or replaced a file or folder the sandbox protects, or a file system was mounted. Try again.";

    /**
     * Reads a mountinfo ({@code proc_pid_mountinfo(5)}), and prints why and exits 1 where a mount is not what was asked
     * for. Its arguments are those {@link #ahead} gives it. {@code r} is read-only, {@code w} writable, {@code h} an empty
     * folder hiding what is there, on a device the host has nowhere, and {@code o} a {@code /dev} or {@code /proc} of the
     * sandbox's own; {@code !} follows one that puts something else there than the host has, and {@code ?} one bwrap leaves
     * out where nothing stands at its path. The last mount asked for at or above a path says what a mount there must be;
     * one covered by another cannot be reached, and says nothing. One that should be read-only and is not passes where the
     * command cannot reach it: bwrap leaves so a mount it cannot reach, such as another user's.
     *
     * <p>Each mount asked for must stand at its path, uncovered but by one asked for later, and any other only where the
     * host has a mount too. A bind that landed on a folder above an emptied one shows it again whole, where the host's path
     * leads and as read-only as that bind was asked to be: only the empty folder it covers tells.
     *
     * <p>Every mount but an empty folder must lead where the host's own path does. bwrap looks up a bind's source and its
     * destination apart, so a name swapped in between puts a protected folder at another's path, and a second swap takes
     * that path away again: no look at the path itself then tells, while the one line the kernel writes for the mount holds
     * both. It adds {@code //deleted} to a file replaced since, as a harness replaces its settings. NFS and the cgroups do
     * not say what a mount leads to, so there only the device counts, and on NFS the inode of what a path is bound to.
     *
     * <p>The host's own {@code /proc} at that path leads where the host's does too, so there the device tells: a sandbox's
     * is on one the host has nowhere. bwrap puts below it parts of the same file system, and below {@code /dev} a terminal
     * folder of the sandbox's, a few of the host's devices and the terminal it was started from.
     *
     * <p>{@code above} takes its regex as a string: in {@code /[^\/]/} busybox's awk counts the backslash as one more name
     * character left out, and gave a folder with one in its name no folder above it.
     */
    public static final String MOUNTS = """
            function above(p) { sub("/[^/]*$", "", p); return p == "" ? "/" : p }
            function plain(p,  out, byte) {
              while (match(p, /\\\\[0-7][0-7][0-7]/)) {
                byte = substr(p, RSTART + 1, 1) * 64 + substr(p, RSTART + 2, 1) * 8 + substr(p, RSTART + 3, 1)
                out = out substr(p, 1, RSTART - 1) sprintf("%c", byte)
                p = substr(p, RSTART + 4)
              }
              return out p
            }
            function folder(p) { p = plain(p); sub("//deleted$", "", p); return p }
            function quoted(p,  part, parts, i, out) {
              parts = split(p, part, "'")
              for (i = 1; i <= parts; i++) out = out (i > 1 ? "'\\\\''" : "") part[i]
              return "'" out "'"
            }
            function refuse() { system("echo " quoted(ARGV[2]) " >&2"); exit 1 }
            function leads(m,  p, rest) {
              for (p = at[m]; !(p in hostDevice); p = above(p)) if (p == "/") return 0
              if (device[m] != hostDevice[p]) return 0
              if (type[m] ~ /^(nfs|cgroup)/) return 1
              rest = p == "/" ? at[m] : substr(at[m], length(p) + 1)
              if (rest == "/") rest = ""
              return leadsTo[m] == (hostRoot[p] == "/" && rest != "" ? rest : hostRoot[p] rest)
            }
            function ofSandbox(m, by,  name) {
              if (at[m] == by) return !(device[m] in ofHost)
              if (device[m] == device[stands[by]]) return 1
              name = substr(at[m], length(by) + 2)
              if (type[m] == "devpts") return name == "console" || !(device[m] in ofHost)
              return name ~ /^(null|zero|full|random|urandom|tty|console)$/ && leads(m)
            }
            function covered(m,  p) {
              for (p = at[m]; p != "/";) { p = above(p); if ((parent[m], p) in mounted) return 1 }
              return parent[m] != id[m] && parent[m] in byId ? covered(byId[parent[m]]) : 0
            }
            function coveredLater(p, place) {
              while (p != "/") { p = above(p); if (last[p] > place) return 1 }
              return 0
            }
            BEGIN {
              FS = "[ ]"; own = split(ARGV[5], seen, " "); n = split(ARGV[6], word, " "); tables = ARGV[7]
              for (i = 1; i <= tables; i++) {
                lines = split(ARGV[7 + i], line, "\\n")
                for (j = 1; j <= lines; j++) if (split(line[j], f, FS) == 3) {
                  p = plain(f[1]); hostDevice[p] = f[2]; hostRoot[p] = folder(f[3]); ofHost[f[2]] = 1
                }
              }
              for (i = 1; i <= n; i++) {
                p = path[i] = ARGV[7 + tables + i]
                optional[i] = sub(/[?]$/, "", word[i]); other = sub(/!$/, "", word[i]); place = word[i] + 0
                if (place > last[p]) { last[p] = place; kind[p] = substr(word[i], length(word[i])); elsewhere[p] = other }
              }
              ARGV[1] = ARGV[3]; ARGC = 2
            }
            {
              m = ++mounts
              id[m] = $1; parent[m] = $2; device[m] = $3; leadsTo[m] = folder($4); at[m] = plain($5)
              readOnly[m] = $6 ~ /^ro(,|$)/
              byId[$1] = m; mounted[$2, at[m]] = 1
              for (i = 7; i < NF && $i != "-"; i++);
              type[m] = $(i + 1)
            }
            END {
              for (m = 1; m <= mounts; m++) if (!((id[m], at[m]) in mounted) && !covered(m)) { open[m] = 1; stands[at[m]] = m }
              for (i = 1; i <= n; i++) {
                if (path[i] in stands || coveredLater(path[i], word[i] + 0)) continue
                if (!optional[i]) refuse()
                absent = absent " " quoted(path[i])
              }
              if (absent && !system("for p in" absent "; do [ -e \\"$p\\" ] && exit 0; done; exit 1")) refuse()
              for (m = 1; m <= mounts; m++) {
                if (!(m in open)) continue
                place = 0; asked = ""; by = ""
                for (p = at[m];; p = above(p)) {
                  if (last[p] > place) { place = last[p]; asked = kind[p]; by = p }
                  if (p == "/") break
                }
                if (asked == "h") { if (by != at[m] || type[m] != "tmpfs" || (device[m] in ofHost)) refuse() }
                else if (asked == "o") { if (!ofSandbox(m, by)) refuse() }
                else if (!(at[m] in kind) && !(at[m] in hostDevice)) refuse()
                else if (!leads(m) && !(elsewhere[by] && at[m] == by)) refuse()
                if (asked == "r" && !readOnly[m] && !system("[ -e " quoted(at[m]) " ]")) refuse()
              }
              for (i = 1; i <= own; i++) if (path[i] in stands) { stat = stat " " quoted(path[i]); was[++standing] = seen[i] }
              if (!standing) exit 0
              # exec knows a refusal by its first words, so nothing may print ahead of it.
              stat = ARGV[4] " -c %d:%i --" stat " 2>/dev/null"
              for (i = 1; i <= standing; i++) if ((stat | getline found) < 1 || found != was[i]) refuse()
            }
            """;

    /**
     * Runs awk on {@link #MOUNTS}, its first two arguments, and then the command, which follows as many of them as the
     * third says. awk has an environment of its own, with only the system's folders on its {@code PATH}, since a command
     * may write in the others on its own. gawk 5.2 and later keep their variables between runs in the file
     * {@code GAWK_PERSIST_FILE} names, and one an earlier command had filled had the check pass a writable folder as
     * read-only (measured with Debian trixie's gawk 5.2.1). The shell starts in the command's environment, so it runs
     * nothing here but special builtins and a program by its path: bash, {@code /bin/sh} on RHEL, takes any other
     * builtin's name from a function the environment holds.
     */
    private static final String SHELL = """
            /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C "$@" || exit %d
            shift "$3"
            exec "$@"
            """.formatted(EXIT_STATUS);

    /**
     * The {@code place}th mount bwrap is asked for, at {@code path}, which leads to {@code real}: whether it puts something
     * {@code other} there than the host has, whether it is {@code optional}, left out where there is nothing to bind, and
     * whether it only remounts what an earlier one did.
     */
    private record Asked(int place, String path, Path real, char kind, boolean other, boolean optional, boolean remount) {

        /** Whether this mount puts something of another source where {@code earlier} put its own. */
        private boolean replaces(Asked earlier) {
            return place > earlier.place && path.equals(earlier.path) && other && !remount;
        }

        private String word() {
            return place + String.valueOf(kind) + (other && kind != 'h' && kind != 'o' ? "!" : "") + (optional ? "?" : "");
        }
    }

    /**
     * The arguments that go between {@code bwrapArgv}, bwrap's own and no command, and the command. {@code runtimeMounts}
     * are those of its own that empty the host's runtime folders ({@link HarnessSandbox#linuxOwnRuntime}).
     *
     * @throws SandboxUnavailableException where this host has no program for the check to run
     */
    public static List<String> ahead(List<String> bwrapArgv, ProgramLock lock, List<String> runtimeMounts) {
        return ahead(bwrapArgv, lock, runtimeMounts, hostMounts());
    }

    /** {@link #ahead(List, ProgramLock, List)} on a host whose mounts are {@code mountinfo}; public so a test can pin it. */
    public static List<String> ahead(List<String> bwrapArgv, ProgramLock lock, List<String> runtimeMounts, String mountinfo) {
        return ahead(bwrapArgv, lock, runtimeMounts, reached(mountinfo));
    }

    private static List<String> ahead(List<String> bwrapArgv, ProgramLock lock, List<String> runtimeMounts, List<Mount> host) {
        var ofLock = pathsOf(lock);
        var asked = asked(bwrapArgv, ofLock, runtimeMounts);
        // What the lock holds, and on NFS each path bound onto itself, unless a later mount covers it: a display's cookie the
        // lock holds gets /dev/null, and a folder emptied after a mount in it leaves the command nothing there to reach.
        var own = asked.stream().filter(m -> !m.other() && (ofLock.containsKey(m.path()) || onNfs(m.path(), host)))
                .filter(m -> asked.stream().noneMatch(later -> later.replaces(m) || later.place() > m.place()
                        && later.kind() == 'h' && m.real().startsWith(later.path())))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        var ownFirst = Stream.concat(own.stream(), asked.stream().filter(m -> !own.contains(m))).toList();
        var ids = own.stream().map(m -> identity(m, ofLock.containsKey(m.path()))).collect(Collectors.joining(" "));
        var words = ownFirst.stream().map(Asked::word).collect(Collectors.joining(" "));
        var tables = tables(host.stream().map(Mount::line).toList());
        var awk = new ArrayList<>(List.of(REFUSAL, "/proc/self/mountinfo", own.isEmpty() ? "" : program("stat"), ids, words,
                String.valueOf(tables.size())));
        awk.addAll(tables);
        awk.addAll(ownFirst.stream().map(Asked::path).toList());
        var out = new ArrayList<>(List.of("/bin/sh", "-c", SHELL, "jclaw", program("awk"), MOUNTS,
                String.valueOf(awk.size() + 3)));
        out.addAll(awk);
        return List.copyOf(out);
    }

    private static String program(String name) {
        return program(name, List.of("/usr/bin", "/bin"),
                SubprocessEnv.filteredHostEnv().getOrDefault("PATH", ""));
    }

    /**
     * Where {@code name} is: in one of the {@code system}'s folders or, on a host that keeps it in neither, as NixOS (not
     * run there), in the first of {@code pathEnv} where JClaw's user, whom every agent's commands run as, could put
     * nothing else in its place.
     */
    private static String program(String name, List<String> system, String pathEnv) {
        var ofSystem = system.stream().flatMap(folder -> executable(name, folder));
        var onPath = Arrays.stream(pathEnv.split(File.pathSeparator)).filter(folder -> folder.startsWith("/"))
                .flatMap(folder -> executable(name, folder)).filter(LockedMountCheck::keptFromJclawsUser);
        return Stream.concat(ofSystem, onPath).findFirst().map(Path::toString)
                .orElseThrow(() -> new SandboxUnavailableException(("the sandbox needs %s, and this host has none in %s, nor"
                        + " on JClaw's PATH where JClaw's user could not replace it").formatted(name, String.join(" or ", system))));
    }

    private static Stream<Path> executable(String name, String folder) {
        try {
            return Stream.of(HarnessSandbox.onJclawPath(name, folder));
        } catch (SandboxUnavailableException _) {
            return Stream.empty();
        }
    }

    /** Whether JClaw's user can write neither {@code program}, by its name and where a link there leads, nor a folder above. */
    private static boolean keptFromJclawsUser(Path program) {
        return Stream.of(program, SandboxHiddenRoots.canonical(program))
                .flatMap(p -> Stream.iterate(p, Objects::nonNull, Path::getParent))
                .noneMatch(p -> HarnessSandbox.couldWrite(p, HarnessSandbox.uid()));
    }

    /** This process's own mounts; none where it cannot read them, and the check then starts nothing. */
    private static List<Mount> hostMounts() {
        try {
            // A name in it may be of no charset: read as UTF-8, one such mount anywhere had every locked command refused.
            return reached(Files.readString(Path.of("/proc/self/mountinfo"), StandardCharsets.ISO_8859_1));
        } catch (IOException _) {
            return List.of();
        }
    }

    /**
     * The path, the device and the root in its file system of each mount in {@code mountinfo} that a path leads to, as the
     * table writes them; public so a test can pin it. One another mount covers is left out, so the longest path at or
     * above a name says where that name leads.
     */
    public static List<String> hostMounts(String mountinfo) {
        return reached(mountinfo).stream().map(Mount::line).toList();
    }

    private static List<Mount> reached(String mountinfo) {
        // Not lines(): a name may hold a carriage return, which the table does not escape.
        var mounts = Arrays.stream(mountinfo.split("\n")).filter(l -> !l.isEmpty()).map(l -> l.split(" ", 6))
                .map(f -> new Mount(f[0], f[1], f[2], f[3], f[4], f[5].contains(" - nfs"))).toList();
        var ids = mounts.stream().map(Mount::id).collect(Collectors.toUnmodifiableSet());
        var top = mounts.stream().filter(m -> m.at().equals("/") && (!ids.contains(m.parent()) || m.ontoItself())).findFirst();
        if (top.isEmpty()) return List.of();
        var onto = mounts.stream().filter(m -> !m.ontoItself())
                .collect(Collectors.toUnmodifiableMap(m -> m.parent() + " " + m.at(), Function.identity(), (_, later) -> later));
        return mounts.stream().filter(m -> leadsTo(m.at(), top.orElseThrow(), onto) == m).toList();
    }

    /** Whether {@code path} lies on NFS, by the mounts of the host's a path leads to. */
    private static boolean onNfs(String path, List<Mount> host) {
        if (host.stream().noneMatch(Mount::nfs)) return false;
        var written = new String(path.getBytes(FILE_NAMES), StandardCharsets.ISO_8859_1).replace("\\", "\\134")
                .replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012");
        return host.stream().filter(m -> m.at().equals("/") || (written + "/").startsWith(m.at() + "/"))
                .max(Comparator.comparingInt(m -> m.at().length())).filter(Mount::nfs).isPresent();
    }

    /** What Java writes a file's name to the system in, which is no UTF-8 where JClaw starts with no locale. */
    private static final Charset FILE_NAMES = Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"));

    /** Under the 128 KiB Linux allows one argument, with room for a line of two longest paths, each byte four characters. */
    private static final int TABLE_CHARS = 1 << 16;

    /**
     * {@code mounts}, each character a byte, as arguments that hold a line each; public so a test can pin it. In ASCII,
     * any other byte written as the kernel writes a space, since Java writes a character its own charset lacks as
     * {@code ?}, and a JClaw started with no locale has only ASCII; and few, since bwrap takes no more than 9000 arguments.
     */
    public static List<String> tables(List<String> mounts) {
        var out = new ArrayList<String>();
        var table = new StringBuilder();
        for (var mount : mounts) {
            mount.chars().forEach(c -> {
                if (c < ' ' || c > '~') table.append("\\%03o".formatted(c));
                else table.append((char) c);
            });
            table.append('\n');
            if (table.length() > TABLE_CHARS) {
                out.add(table.toString());
                table.setLength(0);
            }
        }
        if (!table.isEmpty()) out.add(table.toString());
        return out;
    }

    /** A line of a mountinfo, its paths as written there. */
    private record Mount(String id, String parent, String device, String root, String at, boolean nfs) {
        private String line() {
            return at + " " + device + " " + root;
        }

        private boolean ontoItself() {
            return id.equals(parent);
        }
    }

    /** The mount {@code path} leads to from {@code top}, of those {@code onto} names by their parent and their path. */
    private static Mount leadsTo(String path, Mount top, Map<String, Mount> onto) {
        var here = top;
        int end = 1;
        while (true) {
            var over = onto.get(here.id() + " " + path.substring(0, end));
            if (over != null) {
                here = over;
            } else if (end == path.length()) {
                return here;
            } else {
                var slash = path.indexOf('/', end + 1);
                end = slash < 0 ? path.length() : slash;
            }
        }
    }

    /**
     * The mounts in {@code bwrapArgv}, each at its real path, by which the table names it, but for one of {@code locked},
     * the lock's paths: those are real already, and one a link leads away from by now must still be missed where it was.
     */
    private static List<Asked> asked(List<String> bwrapArgv, Map<String, Path> locked, List<String> runtimeMounts) {
        var out = new ArrayList<Asked>();
        for (int i = 1; i < bwrapArgv.size(); i++) {
            var flag = bwrapArgv.get(i);
            var kind = switch (flag) {
                case "--ro-bind", "--ro-bind-try", "--remount-ro" -> 'r';
                case "--bind", "--bind-try", "--dev-bind", "--dev-bind-try" -> 'w';
                case "--dev", "--proc" -> 'o';
                case "--tmpfs" -> 'h';
                default -> ' ';
            };
            if (kind == ' ') continue;
            var bind = flag.contains("bind");
            var path = bwrapArgv.get(bind ? i + 2 : i + 1);
            var ofItself = bind && path.equals(bwrapArgv.get(i + 1));
            var ofLock = locked.get(path);
            var real = ofLock != null ? ofLock : SandboxHiddenRoots.canonical(path);
            // A link on the PATH bound over itself below an emptied runtime folder, as fnm's is, stands there by its name.
            // Any other bind was asked for at its real path, so a link there by now was swapped in.
            var other = !ofItself || kind == 'r' && !path.equals(real.toString()) && runtimeMounts.contains(path);
            out.add(new Asked(out.size() + 1, ofItself ? path : real.toString(), real, kind, other, flag.endsWith("-try"),
                    flag.equals("--remount-ro")));
        }
        return out;
    }

    /** The paths {@code lock} may have bwrap mount something at, each by its name. */
    private static Map<String, Path> pathsOf(ProgramLock lock) {
        return Stream.of(lock.pinned().stream(), lock.locked().stream().map(LockedPath::path),
                        lock.sealed().stream().map(SealedFolder::subfolders).flatMap(List::stream))
                .flatMap(Function.identity()).distinct()
                .collect(Collectors.toUnmodifiableMap(Path::toString, Function.identity()));
    }

    /**
     * What tells the path of {@code mount} from what another program puts there, or a word nothing answers to where it is
     * gone, a link or reached through one. The path is canonical, so a link means a swap: the link's own inode, which
     * {@code stat} in the sandbox read again, had the check pass in 5 of 8000 starts with the folder it leads to bound
     * writable, and so did a parent swapped for one while its folder's inode is read (forced, not raced; dev image).
     */
    private static String identity(Asked mount, boolean ofLock) {
        var path = mount.real();
        if (!path.toString().equals(mount.path())) return "gone";
        try {
            var found = Files.readAttributes(path, "unix:dev,ino,fileKey,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
            return !Boolean.TRUE.equals(found.get("isSymbolicLink"))
                    && Objects.equals(found.get("fileKey"), keyThroughNoLink(path))
                    ? asStatPrints((long) Objects.requireNonNull(found.get("dev")), (long) Objects.requireNonNull(found.get("ino")))
                    : "gone";
        } catch (ProgramLockException e) {
            if (ofLock) throw e;
            throw new SandboxUnavailableException(("the sandbox cannot tell what is in a folder on the way to %s, on NFS: JClaw"
                    + " may not list it. Make it readable to JClaw's user (chmod u+r)").formatted(path));
        } catch (IOException | UnsupportedOperationException _) {
            return "gone";
        }
    }

    /** {@code stat}'s {@code %d:%i}, both unsigned: a FUSE or CIFS inode can pass 2^63. Public so a test can pin it. */
    public static String asStatPrints(long device, long inode) {
        return Long.toUnsignedString(device) + ":" + Long.toUnsignedString(inode);
    }

    /**
     * The key of what stands at {@code path}, a canonical one, each name looked up in the folder above it, held open, from
     * the first folder a process of JClaw's user could put a link in. Above that one nothing can, and JClaw may not be
     * allowed to list a folder it can pass through.
     */
    private static @Nullable Object keyThroughNoLink(Path path) throws IOException {
        var at = Objects.requireNonNull(path.getRoot());
        var names = path.iterator();
        while (names.hasNext() && !HarnessSandbox.couldWrite(at, HarnessSandbox.uid())) at = at.resolve(names.next());
        if (!names.hasNext()) return Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        try (var folder = Files.newDirectoryStream(at)) {
            return folder instanceof SecureDirectoryStream<Path> open ? keyIn(open, at, names) : null;
        } catch (AccessDeniedException _) {
            throw unlistable(at);
        }
    }

    private static @Nullable Object keyIn(SecureDirectoryStream<Path> folder, Path at, Iterator<Path> names)
            throws IOException {
        var name = names.next();
        var found = folder.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
        if (!names.hasNext()) return found.fileKey();
        // Opening a FIFO waits for a writer, where no cancel reaches; one swapped in after this read still holds the start.
        if (!found.isDirectory()) throw new NotDirectoryException(name.toString());
        var inside = at.resolve(name);
        try (var next = folder.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            return keyIn(next, inside, names);
        } catch (AccessDeniedException _) {
            throw unlistable(inside);
        }
    }

    static ProgramLockException unlistable(Path folder) {
        return new ProgramLockException(("the sandbox cannot protect what is in %s for an MCP server that runs with"
                + " fewer limits: JClaw may not list that folder. Make it readable to JClaw's user (chmod u+r)")
                .formatted(folder));
    }
}
