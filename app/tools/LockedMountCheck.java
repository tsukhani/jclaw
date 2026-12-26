package tools;

import org.jspecify.annotations.Nullable;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.ProgramLock;
import tools.HarnessSandbox.ProgramLockException;
import tools.HarnessSandbox.SealedFolder;
import utils.SandboxHiddenRoots;

import java.io.IOException;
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
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The first step of a Linux command a {@link ProgramLock} is held against: inside the sandbox, before the command, it
 * compares the mounts bwrap made with those it was asked for, and starts nothing where they differ (JF-829). bwrap looks
 * up each path it binds by name, several times over, after JClaw read what stands there. So a command that started before
 * the lock could swap a folder the lock binds for a link into one the sandbox keeps read-only or hidden, and have that
 * bound writable. With a loop swapping the folder, such a link and another folder, 28 of 792 starts read a hidden file and
 * 37 wrote a read-only one; with this step none of 24,000 did either (dev image, bubblewrap 0.11.1).
 *
 * <p>It needs no capability. A second bwrap inside the first, where the kernel would keep the first one's mounts
 * read-only, does: the AppArmor profile Ubuntu 26.04 installs for bwrap denies every one to what bwrap starts, so no
 * command would start there while a server is loosened (read from the profile, not run).
 */
public final class LockedMountCheck {

    private LockedMountCheck() {}

    /** The status a command the check does not start ends with, as a shell's for a program it cannot start. */
    public static final int EXIT_STATUS = 126;

    /** What the operator, or the agent, reads where a command does not start. */
    public static final String REFUSAL = "JClaw did not start this command: while its sandbox started, another program"
            + " moved or replaced a file or folder the sandbox protects for an MCP server that runs with fewer limits."
            + " Try again.";

    /** The same, on a host without the two programs the check runs in either folder, as NixOS is (not run there). */
    public static final String TOOLS_MISSING = "JClaw did not start this command: its sandbox needs awk and stat in"
            + " /usr/bin or /bin to protect an MCP server that runs with fewer limits.";

    /**
     * Reads the host's mounts ({@link #hostMounts}), an empty line and a mountinfo ({@code proc_pid_mountinfo(5)}), and
     * exits 1 where a mount is not what was asked for. Its arguments are the number of paths, a word for each path's
     * mount, its place in the order and its kind, and the paths. {@code r} is read-only, {@code w} writable, {@code h} an
     * empty folder hiding what is there, on a device the host has nowhere; the lock's own are {@code R} and {@code W},
     * each of which must stand at its path; and {@code !} follows one that puts something else there than the host has.
     * The last mount asked for at or above a path says what a mount there must be; one covered by another cannot be
     * reached, and says nothing. A mount that should be read-only and is not is printed: bwrap leaves so one it cannot
     * reach, such as another user's.
     *
     * <p>Every other mount must lead where the host's own path does, but for what bwrap puts below a {@code !} of its own,
     * a terminal folder in its {@code /dev} and parts of its {@code /proc} bound over themselves. bwrap looks up a bind's
     * source and its destination apart, so a name swapped in between puts a protected folder at another's path, and a
     * second swap takes that path away again: no look at the path itself then tells, while the one line the kernel writes
     * for the mount holds both. NFS and the cgroups do not say what a mount leads to (the kernel's source, not run), so
     * there only the device counts.
     */
    public static final String MOUNTS = """
            function above(p) { sub(/\\/[^\\/]*$/, "", p); return p == "" ? "/" : p }
            function plain(p) {
              gsub(/\\\\040/, " ", p); gsub(/\\\\011/, "\\t", p); gsub(/\\\\012/, "\\n", p); gsub(/\\\\134/, "\\\\", p)
              return p
            }
            function leads(m,  p, rest) {
              for (p = at[m]; !(p in hostDevice); p = above(p)) if (p == "/") return 0
              if (device[m] != hostDevice[p]) return 0
              if (type[m] ~ /^(nfs|cgroup)/) return 1
              rest = p == "/" ? at[m] : substr(at[m], length(p) + 1)
              if (rest == "/") rest = ""
              return leadsTo[m] == (hostRoot[p] == "/" && rest != "" ? rest : hostRoot[p] rest)
            }
            function ofSandbox(m, by) {
              return at[m] == by || type[m] == "devpts" || device[m] == device[stands[by]]
            }
            function covered(m,  p) {
              for (p = at[m]; p != "/";) { p = above(p); if ((parent[m], p) in mounted) return 1 }
              return parent[m] != id[m] && parent[m] in byId ? covered(byId[parent[m]]) : 0
            }
            BEGIN {
              n = ARGV[1]; split(ARGV[2], word, " ")
              for (i = 1; i <= n; i++) {
                p = ARGV[i + 2]; other = sub(/!$/, "", word[i]); place = word[i] + 0
                if (place > last[p]) { last[p] = place; kind[p] = substr(word[i], length(word[i])); elsewhere[p] = other }
              }
              ARGC = 1
            }
            !hostRead {
              if ($0 == "") hostRead = 1
              else { p = plain($1); hostDevice[p] = $2; hostRoot[p] = plain($3); ofHost[$2] = 1 }
              next
            }
            {
              m = ++mounts
              id[m] = $1; parent[m] = $2; device[m] = $3; leadsTo[m] = plain($4); at[m] = plain($5)
              readOnly[m] = $6 ~ /^ro(,|$)/
              byId[$1] = m; mounted[$2, at[m]] = 1
              for (f = 7; f < NF && $f != "-"; f++);
              type[m] = $(f + 1)
            }
            END {
              for (m = 1; m <= mounts; m++) if (!((id[m], at[m]) in mounted) && !covered(m)) { open[m] = 1; stands[at[m]] = m }
              for (m = 1; m <= mounts; m++) {
                if (!(m in open)) continue
                place = 0; asked = ""; by = ""
                for (p = at[m];; p = above(p)) {
                  if (last[p] > place) { place = last[p]; asked = kind[p]; by = p }
                  if (p == "/") break
                }
                if (asked == "h") { if (by != at[m] || type[m] != "tmpfs" || (device[m] in ofHost)) exit 1 }
                else if (!leads(m) && !(elsewhere[by] && ofSandbox(m, by))) exit 1
                if (tolower(asked) == "r" && !readOnly[m]) { if (at[m] ~ /\\n/) exit 1; print at[m] }
              }
              for (i = 1; i <= n; i++) if (word[i] ~ /[RW]$/ && !(ARGV[i + 2] in stands)) exit 1
            }
            """;

    /**
     * The check, whose arguments are itself, {@link #MOUNTS}, the words for it, the {@code device:inode} of each path of
     * the lock's that stands there bound onto itself, the number of these, of all paths and of the arguments the host's
     * mounts take ({@link #tables}), the paths, these first, those arguments, and the command.
     */
    private static final String CHECK = """
            mounts=$2 words=$3 ids=$4 own=$5 all=$6 host=$7
            shift 7
            refuse() { echo "$1" >&2; exit 1; }
            refusal='%s'
            { command -v awk && command -v stat; } >/dev/null || refuse '%s'
            tables() {
              i=$all
              while [ "$i" -lt "$((all + host))" ]; do i=$((i + 1)); eval "printf \\"\\${$i}\\""; done
              echo; cat /proc/self/mountinfo
            }
            writable=$(tables "$@" | awk "$mounts" "$all" "$words" "$@") || refuse "$refusal"
            if [ -n "$writable" ]; then
              printf '%%s\\n' "$writable" | while IFS= read -r path; do [ ! -e "$path" ] || exit 1; done || refuse "$refusal"
            fi
            i=0 paths=
            while [ "$i" -lt "$own" ]; do i=$((i + 1)); paths="$paths \\"\\${$i}\\""; done
            [ "$own" -eq 0 ] || [ "$(eval "stat -c %%d:%%i -- $paths" 2>/dev/null)" = "$ids" ] || refuse "$refusal"
            """.formatted(REFUSAL, TOOLS_MISSING);

    /**
     * Runs {@link #CHECK}, its first argument, and then the command. The check has an environment of its own, with only
     * the system's folders on its {@code PATH}, since a command may write in the others on its own. gawk 5.2 and later
     * keep their variables between runs in the file {@code GAWK_PERSIST_FILE} names, and one an earlier command had
     * filled had the check pass a writable folder as read-only (measured with Debian trixie's gawk 5.2.1).
     */
    private static final String SHELL = """
            /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /bin/sh -c "$1" jclaw "$@" || exit %d
            shift "$(($6 + $7 + 7))"
            exec "$@"
            """.formatted(EXIT_STATUS);

    /**
     * The {@code place}th mount bwrap is asked for, at {@code path}: whether it puts something {@code other} there than
     * the host has, or only remounts what an earlier one did.
     */
    private record Asked(int place, String path, char kind, boolean other, boolean remount) {

        /** Whether this mount puts something of another source where {@code earlier} put its own. */
        private boolean replaces(Asked earlier) {
            return place > earlier.place && path.equals(earlier.path) && other && !remount;
        }

        private String word(boolean ofLock) {
            return place + String.valueOf(ofLock && kind != 'h' ? Character.toUpperCase(kind) : kind)
                    + (other && kind != 'h' ? "!" : "");
        }
    }

    /**
     * The arguments that go between {@code bwrapArgv}, bwrap's own and no command, and the command: none where
     * {@code lock} binds nothing there, so a command no lock is held against starts as before. {@code runtimeMounts} are
     * those of its own that empty the host's runtime folders ({@link HarnessSandbox#linuxOwnRuntime}).
     */
    public static List<String> ahead(List<String> bwrapArgv, ProgramLock lock, List<String> runtimeMounts) {
        var paths = pathsOf(lock);
        var asked = asked(bwrapArgv, paths.keySet(), runtimeMounts);
        var emptied = asked.stream().filter(m -> m.kind() == 'h').toList();
        // A folder emptied after a mount in it leaves the command nothing there to reach, nor the check to find.
        var ofLock = asked.stream().filter(m -> {
            var path = paths.get(m.path());
            return path != null && emptied.stream().noneMatch(e -> e.place() > m.place() && path.startsWith(e.path()));
        }).collect(Collectors.toCollection(LinkedHashSet::new));
        if (ofLock.isEmpty()) return List.of();
        // A locked file can be a display cookie too, which the fence covers with /dev/null after the lock's own mount.
        var own = ofLock.stream().filter(m -> !m.other() && asked.stream().noneMatch(later -> later.replaces(m)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        var host = tables(hostMounts());
        var ownFirst = Stream.concat(own.stream(), asked.stream().filter(m -> !own.contains(m))).toList();
        var out = new ArrayList<>(List.of("/bin/sh", "-c", SHELL, "jclaw", CHECK, MOUNTS,
                ownFirst.stream().map(m -> m.word(ofLock.contains(m))).collect(Collectors.joining(" ")),
                own.stream().map(m -> identity(Objects.requireNonNull(paths.get(m.path())))).collect(Collectors.joining("\n")),
                String.valueOf(own.size()), String.valueOf(ownFirst.size()), String.valueOf(host.size())));
        for (var mount : ownFirst) out.add(mount.path());
        out.addAll(host);
        return List.copyOf(out);
    }

    /** This process's own mounts; none where it cannot read them, and the check then starts nothing. */
    private static List<String> hostMounts() {
        try {
            // A name in it may be of no charset: read as UTF-8, one such mount anywhere had every locked command refused.
            return hostMounts(Files.readString(Path.of("/proc/self/mountinfo"), StandardCharsets.ISO_8859_1));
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
        // Not lines(): a name may hold a carriage return, which the table does not escape.
        var mounts = Stream.of(mountinfo.split("\n")).filter(l -> !l.isEmpty()).map(l -> l.split(" ", 6))
                .map(f -> new Mount(f[0], f[1], f[2], f[3], f[4])).toList();
        var ids = mounts.stream().map(Mount::id).collect(Collectors.toSet());
        var top = mounts.stream().filter(m -> m.at().equals("/") && (!ids.contains(m.parent()) || m.ontoItself())).findFirst();
        if (top.isEmpty()) return List.of();
        var onto = mounts.stream().filter(m -> !m.ontoItself())
                .collect(Collectors.toMap(m -> m.parent() + " " + m.at(), Function.identity(), (_, later) -> later));
        return mounts.stream().filter(m -> leadsTo(m.at(), top.get(), onto) == m)
                .map(m -> m.at() + " " + m.device() + " " + m.root()).toList();
    }

    /** Under the 128 KiB Linux allows one argument, with room for a line of two longest paths, each byte four characters. */
    private static final int TABLE_CHARS = 1 << 16;

    /**
     * {@code mounts}, each character a byte, as arguments for {@code printf} to write out as lines; public so a test can
     * pin it. In ASCII, since Java writes a character its own charset lacks as {@code ?}, and a JClaw started with no
     * locale has only ASCII; and few, since bwrap takes no more than 9000 arguments.
     */
    public static List<String> tables(List<String> mounts) {
        var out = new ArrayList<String>();
        var table = new StringBuilder();
        for (var mount : mounts) {
            for (var c : mount.toCharArray()) {
                if (c == '%') table.append("%%");
                else if (c == '\\' || c < ' ' || c > '~') table.append("\\%03o".formatted((int) c));
                else table.append(c);
            }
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
    private record Mount(String id, String parent, String device, String root, String at) {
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
    private static List<Asked> asked(List<String> bwrapArgv, Set<String> locked, List<String> runtimeMounts) {
        var out = new ArrayList<Asked>();
        for (int i = 1; i < bwrapArgv.size(); i++) {
            var flag = bwrapArgv.get(i);
            var kind = switch (flag) {
                case "--ro-bind", "--ro-bind-try", "--remount-ro" -> 'r';
                case "--bind", "--bind-try", "--dev-bind", "--dev-bind-try", "--dev", "--proc" -> 'w';
                case "--tmpfs" -> 'h';
                default -> ' ';
            };
            if (kind == ' ') continue;
            var bind = flag.contains("bind");
            var path = bwrapArgv.get(bind ? i + 2 : i + 1);
            var ofItself = bind && path.equals(bwrapArgv.get(i + 1));
            var real = locked.contains(path) ? path : SandboxHiddenRoots.canonical(path).toString();
            // A link on the PATH bound over itself below an emptied runtime folder, as fnm's is, stands there by its name.
            // Any other bind was asked for at its real path, so a link there by now was swapped in.
            var other = !ofItself || kind == 'r' && !path.equals(real) && runtimeMounts.contains(path);
            out.add(new Asked(out.size() + 1, ofItself ? path : real, kind, other, flag.equals("--remount-ro")));
        }
        return out;
    }

    /** The paths {@code lock} may have bwrap mount something at, each by its name. */
    private static Map<String, Path> pathsOf(ProgramLock lock) {
        return Stream.of(lock.pinned().stream(), lock.locked().stream().map(LockedPath::path),
                        lock.sealed().stream().map(SealedFolder::subfolders).flatMap(List::stream))
                .flatMap(Function.identity()).distinct().collect(Collectors.toMap(Path::toString, Function.identity()));
    }

    /**
     * What tells {@code path} from what another program puts there, or a word nothing answers to where it is gone, a link
     * or reached through one. The lock's paths are canonical, so a link means a swap: the link's own inode, which
     * {@code stat} in the sandbox read again, had the check pass in 5 of 8000 starts with the folder it leads to bound
     * writable, and so did a parent swapped for one while its folder's inode is read (forced, not raced; dev image).
     */
    private static String identity(Path path) {
        try {
            var found = Files.readAttributes(path, "unix:dev,ino,fileKey,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
            return !Boolean.TRUE.equals(found.get("isSymbolicLink"))
                    && Objects.equals(found.get("fileKey"), keyThroughNoLink(path))
                    ? asStatPrints((long) Objects.requireNonNull(found.get("dev")), (long) Objects.requireNonNull(found.get("ino")))
                    : "gone";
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
