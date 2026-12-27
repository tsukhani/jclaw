import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.Play;
import services.ConfigService;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1565: on macOS no confined process clones a folder that holds a hidden one, and every other clone and copy works.
 * JClaw's application folder and the home folder are stand-ins with made-up contents, and each clone goes with them.
 */
class SandboxFolderCloneTest extends TransactionalUnitTest {

    private static final String MADE_UP = "jf1565-made-up";
    private static final String REFUSED = "Operation not permitted";

    /**
     * {@code clonefileat(2)} and {@code fclonefileat(2)}, by number, as macOS has no command that clones a whole folder;
     * then what the process reads in the clone. A call other than "path" and "open folder" is the name
     * {@code clonefileat} looks up from the open folder.
     */
    private static final String CLONE = """
            my ($call, $from, $to, $inside) = @ARGV;
            my $result;
            if ($call eq 'path') { $result = syscall(462, -2, $from, -2, $to, 0) }
            else {
                open(my $folder, '<', $from) or die "open: $!";
                $result = $call eq 'open folder' ? syscall(517, fileno($folder), -2, $to, 0)
                        : syscall(462, fileno($folder), $call, -2, $to, 0);
            }
            print $result == 0 ? "cloned" : $!;
            if (open(my $file, '<', "$to/$inside")) { print ", with ", <$file> }
            """;
    private static final String CLONED = "cloned, with " + MADE_UP;

    private File checkout;
    private String userHome;
    /** In the temp folder, a clone's source and its destination on one volume, as {@code clonefile} needs. */
    private Path base;
    private Path jclaw;
    private Path home;
    /** The one folder every wrapper lets its process write, beside the others, since no folder is cloned into itself. */
    private Path run;

    @BeforeEach
    void setUp() throws Exception {
        ShellSandboxDefaults.reset();
        checkout = Play.applicationPath;
        userHome = System.getProperty("user.home");
        base = Files.createTempDirectory("jf1565-").toRealPath();
        jclaw = Files.createDirectories(base.resolve("opt/jclaw"));
        home = Files.createDirectories(base.resolve("homes/operator"));
        run = Files.createDirectory(base.resolve("run"));
        holdingAFile(jclaw.resolve("data"));
        // A copy reaches "conf" after "data" on APFS, which lists by a hash of the name, and "lib" where names are sorted.
        for (var folder : List.of("bin", "conf", "lib")) holdingAFile(jclaw.resolve(folder));
        holdingAFile(home.resolve(".ssh"));
        holdingAFile(home.resolve(".config/gcloud"));
        holdingAFile(run.resolve("project/src"));
        Play.applicationPath = jclaw.toFile();
        System.setProperty("user.home", home.toString());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.applicationPath = checkout;
        System.setProperty("user.home", userHome);
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        deleteTree(HarnessSandbox.customAgentTempDir(run.toFile()));
        deleteTree(base);
    }

    private static void holdingAFile(Path folder) throws IOException {
        Files.writeString(Files.createDirectories(folder).resolve("key.txt"), MADE_UP);
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** Each way JClaw starts a process confined, around {@link #run}. */
    enum Wrapper {
        CODING_RUN {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrap(command, run.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, false);
            }
        },
        UNCONFINED_CODING_RUNS_FENCE {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapCodingRunFence(command, run.toFile(), Map.of(), HarnessSandbox.ProgramLock.NONE)
                        .argv();
            }
        },
        MAIN_AGENTS_FENCE {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapMainFence(command, run.toFile(), Map.of()).argv();
            }
        },
        MCP_SERVERS_FENCE {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapMcpServer(command, run.toFile(), List.of(), false, Map.of()).argv();
            }
        },
        MAIN_AGENTS_SHELL_UNDER_THE_SANDBOX {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapKeyConfinedShell(command, run.toFile(), false, Map.of()).argv();
            }
        },
        CUSTOM_AGENTS_SHELL {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapCustomAgentShell(command, run.toFile(), Map.of()).argv();
            }
        },
        SCRIPT {
            @Override
            List<String> argv(List<String> command, Path run) {
                return HarnessSandbox.wrapScript(command, run, run.resolve("interpreter"));
            }
        },
        APPROVED_EDIT_OF_JCLAW {
            @Override
            List<String> argv(List<String> command, Path run) {
                var fence = new HarnessSandbox.JclawEditFence(Play.applicationPath.toPath(), List.of(),
                        SandboxHiddenRoots.confined());
                return HarnessSandbox.wrapJclawEdit(command, fence, List.of());
            }
        };

        abstract List<String> argv(List<String> command, Path run);
    }

    private static void assumeSandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
    }

    /** What {@code argv} printed on either stream, started in {@code folder}. */
    private static String output(List<String> argv, Path folder) throws Exception {
        var process = new ProcessBuilder(argv).directory(folder.toFile()).redirectErrorStream(true).start();
        process.getOutputStream().close();
        var printed = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(Duration.ofSeconds(20)), "still running: " + argv);
        return printed;
    }

    private Path newName() {
        return run.resolve("copy-" + UUID.randomUUID());
    }

    private static List<String> clone(String call, String from, Path to, String file) {
        return List.of("/usr/bin/perl", "-e", CLONE, call, from, to.toString(), file);
    }

    /** An unconfined process clones {@code from} and reads {@code file} in the clone; {@code wrapper}'s gets no clone. */
    private void assertNotCloned(Wrapper wrapper, Path from, String file) throws Exception {
        assertNotCloned(wrapper, "path", from.toString(), file);
    }

    private void assertNotCloned(Wrapper wrapper, String call, String from, String file) throws Exception {
        assertEquals(CLONED, output(clone(call, from, newName(), file), run), "unconfined, " + call + ": " + from);

        var to = newName();
        var printed = output(wrapper.argv(clone(call, from, to, file), run), run);
        assertEquals(REFUSED, printed, wrapper + ", " + call + ": " + from);
        assertFalse(Files.exists(to, LinkOption.NOFOLLOW_LINKS), wrapper + " left " + to);
    }

    @ParameterizedTest
    @EnumSource(Wrapper.class)
    @EnabledOnOs(OS.MAC)
    void noConfinedProcessClonesAFolderThatHoldsOneOfJClawsHiddenFolders(Wrapper wrapper) throws Exception {
        assumeSandbox();
        assertNotCloned(wrapper, jclaw, "data/key.txt");
        assertNotCloned(wrapper, jclaw.getParent(), "jclaw/data/key.txt");
        assertNotCloned(wrapper, jclaw.resolve("data"), "key.txt");
    }

    /** The Main Agent's fence, and the two built on it, leave the home folder's secrets readable. */
    @ParameterizedTest
    @EnumSource(value = Wrapper.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"MAIN_AGENTS_FENCE", "UNCONFINED_CODING_RUNS_FENCE", "MCP_SERVERS_FENCE"})
    @EnabledOnOs(OS.MAC)
    void noProcessThatMayNotReadTheHomeFoldersSecretsClonesAFolderThatHoldsOne(Wrapper wrapper) throws Exception {
        assumeSandbox();
        assertNotCloned(wrapper, home.resolve(".config"), "gcloud/key.txt");
        assertNotCloned(wrapper, home, ".ssh/key.txt");
        assertNotCloned(wrapper, home.getParent(), "operator/.ssh/key.txt");
    }

    /** One folder has many names, and an open one needs none. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderThatHoldsAHiddenOneIsNotClonedByAnotherNameOrThroughAnOpenFolder() throws Exception {
        assumeSandbox();
        var link = Files.createSymbolicLink(run.resolve("link"), jclaw);
        var byNumber = "/.vol/" + Files.getAttribute(jclaw, "unix:dev") + "/" + Files.getAttribute(jclaw, "unix:ino");
        var names = new ArrayList<>(List.of(link.toString(), run + "/link/../jclaw", run + "/../opt/jclaw",
                "/System/Volumes/Data" + jclaw, byNumber));
        // A volume may tell letter cases apart, and has no such folder then.
        var otherCase = jclaw.resolveSibling("JClaw");
        if (Files.exists(otherCase)) names.add(otherCase.toString());
        for (var name : names) {
            for (var call : List.of("path", "open folder")) {
                for (var wrapper : List.of(Wrapper.MAIN_AGENTS_FENCE, Wrapper.CODING_RUN)) {
                    assertNotCloned(wrapper, call, name, "data/key.txt");
                }
            }
        }
        for (var wrapper : List.of(Wrapper.MAIN_AGENTS_FENCE, Wrapper.CODING_RUN)) {
            assertNotCloned(wrapper, "jclaw", jclaw.getParent().toString(), "data/key.txt");
            assertNotCloned(wrapper, ".", jclaw.toString(), "data/key.txt");
            assertNotCloned(wrapper, "..", jclaw.resolve("bin").toString(), "data/key.txt");
        }
        var fromInside = clone("path", ".", newName(), "data/key.txt");
        assertEquals(REFUSED, output(Wrapper.MAIN_AGENTS_FENCE.argv(fromInside, run), jclaw), "the working folder");
    }

    /** The rule names folders by path, so one that was missing as the process started is covered once it is made. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderMadeOnTheWayToAHiddenOneAfterTheStartIsNotClonedEither() throws Exception {
        assumeSandbox();
        deleteTree(home.resolve(".config"));
        var to = newName();
        var started = Wrapper.CODING_RUN.argv(clone("path", home.resolve(".config").toString(), to, "gcloud/key.txt"), run);
        holdingAFile(home.resolve(".config/gcloud"));

        assertEquals(REFUSED, output(started, run));
        assertFalse(Files.exists(to, LinkOption.NOFOLLOW_LINKS));
    }

    /** {@code uv sync} and {@code bun install} clone whole folders out of their caches, and fail where they cannot. */
    @ParameterizedTest
    @EnumSource(Wrapper.class)
    @EnabledOnOs(OS.MAC)
    void aConfinedProcessStillClonesAFileAndAFolderThatHoldsNoHiddenOne(Wrapper wrapper) throws Exception {
        assumeSandbox();
        var project = run.resolve("project");
        assertEquals(CLONED, output(wrapper.argv(clone("path", project.toString(), newName(), "src/key.txt"), run), run));
        var file = newName();
        var copyOne = List.of("/bin/cp", "-c", project + "/src/key.txt", file.toString());
        assertEquals("", output(wrapper.argv(copyOne, run), run), wrapper + ": " + copyOne);
        assertEquals(MADE_UP, Files.readString(file));
        for (var tool : List.of(List.of("/bin/cp", "-Rc"), List.of("/usr/bin/ditto", "--clone"))) {
            var command = new ArrayList<>(tool);
            command.addAll(List.of(project.toString(), newName().toString()));
            assertEquals("", output(wrapper.argv(command, run), run), wrapper + ": " + command);
            assertEquals(MADE_UP, Files.readString(Path.of(command.getLast()).resolve("src/key.txt")));
        }
    }

    /** The names in {@code folder} in the order the file system lists them, which is the order {@code cp} copies them in. */
    private static List<String> listed(Path folder) throws IOException {
        try (var entries = Files.list(folder)) {
            return entries.map(entry -> entry.getFileName().toString()).toList();
        }
    }

    /** {@code cp -Rc} clones file by file, so in a folder that holds a hidden one it still copies the rest. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderThatHoldsAHiddenOneIsStillCopiedFileByFileWithoutIt() throws Exception {
        assumeSandbox();
        var names = listed(jclaw);
        assertNotEquals("data", names.getLast(), "nothing is copied after the hidden folder: " + names);
        var to = newName();
        var copy = List.of("/bin/cp", "-Rc", jclaw.toString(), to.toString());
        var printed = output(Wrapper.MAIN_AGENTS_FENCE.argv(copy, run), run);

        assertEquals("cp: " + jclaw + "/data: " + REFUSED, printed);
        for (var name : List.of("bin", "conf", "lib")) {
            assertEquals(MADE_UP, Files.readString(to.resolve(name).resolve("key.txt")), names.toString());
        }
        assertFalse(Files.exists(to.resolve("data/key.txt")), "the hidden file was copied");
    }

    private static List<String> cloneRules(String profile) {
        return profile.lines().filter(line -> line.contains("file-clone")).toList();
    }

    private static final List<Path> HIDDEN = List.of(Path.of("/srv/jclaw/data"), Path.of("/srv/jclaw/data/backups"),
            Path.of("/var/kept"));

    /** What each profile builder that hides the home folder's secrets writes, for {@link #HIDDEN} and home {@code /h/u}. */
    private static List<String> profilesHidingHomeSecrets() {
        var project = new File("/h/u/project");
        var folders = new HarnessSandbox.MacUserFolders(Path.of("/private/var/folders/ab/cd/0"),
                Path.of("/private/var/folders/ab/cd/T"), Path.of("/private/var/folders/ab/cd/C"));
        var attach = "jclaw-0123456789abcdef";
        return List.of(
                HarnessSandbox.macosProfile(project, List.of(), "/h/u", HIDDEN, false),
                HarnessSandbox.keyConfinedMacosProfile(project, List.of(), "/h/u", HIDDEN, false, List.of(), folders,
                        attach, 42),
                HarnessSandbox.keyConfinedMacosProfile(project, List.of(), "/h/u", HIDDEN, true, List.of(), folders,
                        null, 42),
                HarnessSandbox.customAgentMacosProfile(project, "/h/u", HIDDEN, false, List.of("/h/u/bin"),
                        "/private/var/folders/ab/cd/T/own"),
                HarnessSandbox.scriptMacosProfile(Path.of("/private/tmp/scratch"), Path.of("/opt/node"), "/h/u", HIDDEN),
                HarnessSandbox.jclawEditMacosProfile(
                        new HarnessSandbox.JclawEditFence(Path.of("/srv/jclaw"), List.of(), HIDDEN), List.of(), "/h/u",
                        List.of(), folders, attach, 42));
    }

    private static String mainFenceProfile() {
        return HarnessSandbox.mainFenceMacosProfile(new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")),
                Path.of("/srv/jclaw/workspace"), HIDDEN, List.of(Path.of("/srv/jclaw/data/backups")), 42), null);
    }

    /** The text alone, so on any system: every folder above a hidden one once, and none below, beside or at one. */
    @Test
    void everyProfileRefusesToCloneTheFoldersAboveWhatItHidesAndNamesNoOther() {
        var jclawAlone = "(literal \"/srv\") (literal \"/srv/jclaw\") (literal \"/srv/jclaw/data\") (literal \"/var\")";
        var withHome = List.of("(deny file-clone (literal \"/h\") (literal \"/h/u\") (literal \"/h/u/.config\") "
                + jclawAlone + ")");

        for (var profile : profilesHidingHomeSecrets()) assertEquals(withHome, cloneRules(profile), profile);
        assertEquals(List.of("(deny file-clone " + jclawAlone + ")"), cloneRules(mainFenceProfile()));
    }

    private static final Pattern PLACE = Pattern.compile("\\((?:subpath|literal) \"([^\"]+)\"\\)");
    private static final Pattern HIDES = Pattern.compile("\\(deny [^(]*file(?:-read|\\*).*");

    private static Stream<String> places(String rules) {
        return PLACE.matcher(rules).results().map(place -> place.group(1));
    }

    /** Read from the profile itself, so a rule that comes to hide one more place fails here until its folders are named. */
    @Test
    void theCloneRuleNamesTheFoldersAboveEveryPlaceItsOwnProfileHides() {
        for (var profile : Stream.concat(profilesHidingHomeSecrets().stream(), Stream.of(mainFenceProfile())).toList()) {
            var above = profile.lines().filter(line -> HIDES.matcher(line).matches()).flatMap(SandboxFolderCloneTest::places)
                    .flatMap(place -> Stream.iterate(Path.of(place).getParent(), p -> p.getParent() != null, Path::getParent))
                    .map(Path::toString).collect(Collectors.toCollection(TreeSet::new));

            assertEquals(above, places(String.join("", cloneRules(profile)))
                    .collect(Collectors.toCollection(TreeSet::new)), profile);
        }
    }

    /** A volume's root cannot be cloned, and a rule with no folder in it would refuse every clone. */
    @Test
    void aHiddenFolderRightBelowTheRootAddsNoCloneRule() {
        assertEquals(List.of(), cloneRules(HarnessSandbox.mainFenceMacosProfile(new HarnessSandbox.MainFence(List.of(),
                Path.of("/workspace"), List.of(Path.of("/data")), List.of(), 42), null)));
    }
}
