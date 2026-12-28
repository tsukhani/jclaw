import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Each way a Linux command could take a folder from its path, as scripts a test runs in a sandbox and out of it (JF-1572). */
public final class FolderMoveScripts {

    private static final String ARCH = System.getProperty("os.arch");

    /** What {@link #leaving} prints with no sandbox around it: each host lets a user make so much of a mount namespace. */
    public static final List<String> LEFT_UNFENCED = List.of("left every mount\nmoved\nexit 0",
            // A host that gives no user a mount namespace.
            "no namespace of its own: Operation not permitted\nmoved\nexit 0",
            // Ubuntu, whose AppArmor (kernel.apparmor_restrict_unprivileged_userns) grants one and refuses its mounts.
            "a namespace of its own, whose mounts it cannot change: Permission denied\nexit 0");

    /** What {@link #leaving} prints where the kernel gives the command no mount namespace and keeps the folder in place. */
    public static final String CANNOT_LEAVE = "no namespace of its own: Operation not permitted\nDevice or resource busy\nexit 0";

    /** What {@link #renaming} prints of a folder that is not empty where nothing keeps it in place. */
    public static final String MOVED_EVERY_WAY = """
            by its path: moved
            exchanged with another: moved
            by /proc/self/root: moved
            by a descriptor: moved
            removed: Directory not empty
            exit 0""";

    /** Each way to rename a folder, tried in turn and undone where it worked. */
    private static final String RENAMES = """
            my ($renameat2, $folder, $other) = ($ARGV[0] eq "aarch64" ? 276 : 316, $ARGV[1], $ARGV[2]);
            my ($above, $name) = $folder =~ m{^(.*)/(.*)$};
            open(my $held, "<", $above) or die;
            my ($cwd, $away, $new) = (-100, "$folder.away", "$name.away");
            sub at { syscall($renameat2, @_) == 0 }
            sub worked { print "$_[0]: ", $_[1] ? "moved" : $!, "\\n"; $_[1] }
            worked("by its path", rename($folder, $away)) and rename($away, $folder);
            worked("exchanged with another", at($cwd, $folder, $cwd, $other, 2)) and at($cwd, $folder, $cwd, $other, 2);
            worked("by /proc/self/root", rename("/proc/self/root$folder", "/proc/self/root$away")) and rename($away, $folder);
            worked("by a descriptor", at(fileno($held), $name, fileno($held), $new, 0)) and rename($away, $folder);
            worked("removed", rmdir($folder));
            """;

    // The bare system calls: unshare(1) maps no root in the fence, and not every distribution ships pivot_root(8).
    private static final String LEAVES = """
            my ($unshare, $mount, $pivot, $umount, $renameat2) = $ARGV[0] eq "aarch64" ? (97, 40, 41, 39, 276)
                : (272, 165, 155, 166, 316);
            my ($above, $name, $away) = ($ARGV[1], $ARGV[2], "$ARGV[2].away");
            my ($top, $empty, $here, $old) = ("/", "$above/empty", ".", "old");
            sub call { syscall($_[0], @_[1 .. $#_]) == 0 }
            open(my $held, "<", $above) or die;
            if (!call($unshare, 0x10020000)) {
                print "no namespace of its own: $!\\n";
            } elsif (!call($mount, $top, $top, 0, 0x44000, 0)) {
                print "a namespace of its own, whose mounts it cannot change: $!\\n";
                exit;
            } else {
                call($mount, $empty, $empty, 0, 0x1000, 0) && chdir($empty) && call($pivot, $here, $old) && chdir("/")
                    && call($umount, $old, 2) or die "$!\\n";
                print -e "/usr" ? "" : "left every mount\\n";
            }
            my $moved = call($renameat2, fileno($held), $name, fileno($held), $away, 0);
            print $moved ? "moved" : $!, "\\n";
            call($renameat2, fileno($held), $away, fileno($held), $name, 0) or die "$!\\n" if $moved;
            """;

    /** {@code clone3}'s answer sends a C library to {@code clone}, and a user namespace alone leaves the mounts as they are. */
    private static final String NAMESPACES = """
            $| = 1;
            my ($clone, $unshare) = $ARGV[0] eq "aarch64" ? (220, 97) : (56, 272);
            sub made {
                my ($call, $child) = @_;
                exit 0 if $child == 0;
                print "$call: ", $child < 0 ? $! : "made", "\\n";
            }
            made("clone", syscall($clone, 0x10020011, 0, 0, 0, 0));
            my $asked = pack("Q11", 0x10020000, 0, 0, 0, 17, 0, 0, 0, 0, 0, 0);
            made("clone3", syscall(435, $asked, 88));
            print "unshare: ", syscall($unshare, 0x10020000) == 0 ? "made" : $!, "\\n";
            print "a user namespace alone: ", syscall($unshare, 0x10000000) == 0 ? "made" : $!, "\\n";
            """;

    /** What {@link #askingForNamespaces} prints where no call gives the command a mount namespace. */
    public static final String NO_MOUNT_NAMESPACE = """
            clone: Operation not permitted
            clone3: Function not implemented
            unshare: Operation not permitted
            a user namespace alone: made
            exit 0""";

    /**
     * {@code open_tree}'s OPEN_TREE_NAMESPACE, new in Linux 7.0, makes a mount namespace with none of the calls above, so there
     * {@code setns} alone keeps a command out of it. On an older kernel {@code setns} gets no descriptor, and the filter still
     * answers first.
     */
    private static final String ENTERS = """
            my ($unshare, $setns) = $ARGV[0] eq "aarch64" ? (97, 268) : (272, 308);
            my $top = "/";
            syscall($unshare, 0x10000000);
            my $made = syscall(428, -100, $top, 0x8002);
            print "its kind not named: ", syscall($setns, $made, 0) == 0 ? "entered" : $!, "\\n";
            print "named a mount namespace: ", syscall($setns, $made, 0x20000) == 0 ? "entered" : $!, "\\n";
            """;

    /** What {@link #entering} prints where no command enters a mount namespace. */
    public static final String CANNOT_ENTER = entered("Operation not permitted");

    /** What {@link #entering} prints with no sandbox around it. */
    public static final List<String> ENTERED_UNFENCED = List.of(entered("entered"),
            // A kernel before 7.0, or one that gives the user no capability in its own namespace.
            entered("Bad file descriptor"),
            // A container whose own filter refuses setns, as Docker's does.
            entered("Operation not permitted"));

    private FolderMoveScripts() {}

    private static String entered(String answer) {
        return "its kind not named: " + answer + "\nnamed a mount namespace: " + answer + "\nexit 0";
    }

    /** Has {@code open_tree} make a mount namespace, then asks {@code setns} for it both ways. */
    public static String entering(Path scripts) throws IOException {
        return "perl %s %s".formatted(Files.writeString(scripts.resolve("enters.pl"), ENTERS), ARCH);
    }

    /** Asks for a mount namespace by each call that gives one, then for a user namespace alone. */
    public static String askingForNamespaces(Path scripts) throws IOException {
        return "perl %s %s".formatted(Files.writeString(scripts.resolve("namespaces.pl"), NAMESPACES), ARCH);
    }

    /** Tries every way to rename {@code folder}, or to remove it, with the script kept in {@code scripts}. */
    public static String renaming(Path scripts, Path folder) throws IOException {
        return "perl %s %s %s %s".formatted(Files.writeString(scripts.resolve("renames.pl"), RENAMES), ARCH, folder,
                Files.createDirectories(folder.resolveSibling("exchanged")));
    }

    /** What {@link #renaming} prints where the kernel refuses each way for the reason {@code why}. */
    public static String refusedEveryWay(String why) {
        return """
                by its path: %1$s
                exchanged with another: %1$s
                by /proc/self/root: %1$s
                by a descriptor: %1$s
                removed: %1$s
                exit 0""".formatted(why);
    }

    /** Leaves every mount in a namespace of its own and renames {@code folder} from there by a descriptor it held. */
    public static String leaving(Path scripts, Path folder) throws IOException {
        Files.createDirectories(folder.resolveSibling("empty/old"));
        return "perl %s %s %s %s".formatted(Files.writeString(scripts.resolve("leaves.pl"), LEAVES), ARCH, folder.getParent(),
                folder.getFileName());
    }

    /** What {@code argv} prints, its errors among it, and how it ends. */
    public static String outputOf(List<String> argv, Map<String, String> environment) throws Exception {
        var process = builder(argv, environment).start();
        process.getOutputStream().close();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return out + "exit " + process.waitFor();
    }

    public static ProcessBuilder builder(List<String> argv, Map<String, String> environment) {
        var builder = new ProcessBuilder(new ArrayList<>(argv)).redirectErrorStream(true).directory(new File("/"));
        SubprocessEnv.apply(builder, environment);
        return builder;
    }

    /** {@code script} with no sandbox around it. */
    public static String unfenced(String script) throws Exception {
        return outputOf(List.of("/bin/sh", "-c", script), SubprocessEnv.filteredHostEnv());
    }
}
