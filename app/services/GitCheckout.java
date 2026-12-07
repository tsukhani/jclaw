package services;

import org.jspecify.annotations.Nullable;
import play.Play;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The commit this install's working tree sits on, for the Settings panels.
 *
 * <p>Only a source checkout has one — a dist or bundle install ships without
 * {@code .git} — so every method here returns null on a packaged install and the
 * UI omits the field rather than showing a blank.
 */
public final class GitCheckout {

    /** git commands here are local and index-bound; a slower answer is a broken one. */
    private static final long TIMEOUT_SECONDS = 2;

    /** A slow listing refuses the run it fences, so it gets longer than a Settings read. */
    private static final long IGNORED_TIMEOUT_SECONDS = 10;

    private GitCheckout() {}

    /**
     * Short commit id, suffixed {@code -dirty} when the working tree carries
     * uncommitted changes, or null when this install is not a git checkout.
     *
     * <p>Read live rather than cached at boot: in DEV mode Play recompiles per
     * request, so a boot-time value would drift out of step with the code actually
     * serving the page.
     */
    public static @Nullable String describe() {
        var head = run("rev-parse", "--short=8", "HEAD");
        if (head == null || head.isBlank()) return null;
        var status = run("status", "--porcelain");
        // A failed status read leaves the plain id rather than guessing "-dirty":
        // claiming modifications that may not exist is the worse of the two errors.
        return status != null && !status.isBlank() ? head + "-dirty" : head;
    }

    /**
     * Run {@code git -C <appPath> <args>} and return trimmed stdout, or null when git
     * is absent, the directory is not a repository, or the call outlives its timeout.
     */
    private static @Nullable String run(String... args) {
        var out = output(Play.applicationPath, Duration.ofSeconds(TIMEOUT_SECONDS), Map.of(), args);
        return out == null ? null : out.trim();
    }

    /**
     * What git ignores in the repository whose top folder is {@code checkout} and that exists, relative to it, a
     * folder's name ending in {@code /} and standing for all it holds; null when git cannot list it. Git looks for no
     * repository above {@code checkout}: where its own is broken, the listing fails rather than read an outer one's.
     */
    public static @Nullable List<String> ignoredPaths(Path checkout) {
        var parent = checkout.getParent();
        var out = output(checkout.toFile(), Duration.ofSeconds(IGNORED_TIMEOUT_SECONDS),
                parent == null ? Map.of() : Map.of("GIT_CEILING_DIRECTORIES", parent.toString()),
                "ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--directory");
        if (out == null) return null;
        return Arrays.stream(out.split("\0")).filter(name -> !name.isEmpty()).toList();
    }

    /**
     * {@code git -C <folder> <args>}'s stdout with {@code env} added to git's environment, untrimmed, or null when git
     * is absent, fails, or outlives {@code timeout}.
     */
    private static @Nullable String output(File folder, Duration timeout, Map<String, String> env, String... args) {
        var cmd = new ArrayList<>(List.of("git", "-C", folder.getAbsolutePath()));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        // A dist install fails every one of these; without this the JVM's stderr
        // collects a "not a git repository" line per Settings page load.
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        try {
            var p = pb.start();
            var out = new AtomicReference<>("");
            // readAllBytes blocks until EOF, which a wedged child never reaches — drain
            // off this thread so the bounded waitFor below still bounds us. Mirrors
            // ExecutableProbeSupport.probeCapturing, whose binary+one-arg shape cannot
            // express `git -C <path> …`.
            var drainer = Thread.ofVirtual().start(() -> {
                try (var in = p.getInputStream()) {
                    out.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException _) {
                    // Child died mid-read; the exit check below decides the outcome.
                }
            });
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                drainer.join(Duration.ofSeconds(1));
                return null;
            }
            drainer.join();
            var captured = out.get();
            return p.exitValue() == 0 && captured != null ? captured : null;
        } catch (IOException _) {
            return null;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
