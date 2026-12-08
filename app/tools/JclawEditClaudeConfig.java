package tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.AppClock;
import utils.SubprocessEnv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The folder Claude Code keeps its state in during a run the operator approved to edit JClaw's own files, on macOS
 * (JF-833): {@code claude/} in the run's own temp folder, named by {@link #VARIABLE} and seeded with its sign-in alone.
 * The operator's {@code ~/.claude} and {@code ~/.claude.json} hold the user-level hooks and MCP servers each of the
 * operator's own Claude Code sessions starts outside any sandbox, so the run may only read them (the operator's ruling
 * of 2026-12-08). What the seed leaves out bounds Claude Code's session, not what the run can read: a confined run
 * reads the whole keychain item through {@code security} (measured).
 */
public final class JclawEditClaudeConfig {

    /** The variable that moves Claude Code's state, its {@code .claude.json} included, out of the home folder. */
    public static final String VARIABLE = "CLAUDE_CONFIG_DIR";

    private static final String SECURITY = "/usr/bin/security";

    /**
     * Claude Code's keychain item on macOS, which holds its sign-in beside the operator's MCP servers' tokens. With
     * {@link #VARIABLE} set it reads neither that item nor the operator's sign-in, but {@link #SEED} in the folder
     * (measured, Claude Code 2.1.339).
     */
    private static final String KEYCHAIN_SERVICE = "Claude Code-credentials";

    private static final String SEED = ".credentials.json";
    private static final String SIGN_IN = "claudeAiOauth";

    /** The refresh token outlives the access token by far, so the run's Claude Code lasts what is left of the access token's life. */
    private static final List<String> LEFT_OUT = List.of("refreshToken", "refreshTokenExpiresAt");

    private static final long KEYCHAIN_WAIT_SECONDS = 10;

    /** Claude Code nests its plugin checkouts deepest; a folder deeper than this stays, the seed gone from it. */
    private static final int REMOVAL_DEPTH = 32;

    /**
     * Claude Code under {@code claude-agent-acp} outlives the adapter a run stops by a moment and writes its session as
     * it exits: a removal at once left {@code projects/}, and one 10 s later found it done (measured, JF-833).
     */
    private static final long SECOND_REMOVAL_SECONDS = 10;

    private static final AtomicReference<@Nullable List<String>> KEYCHAIN_COMMAND = new AtomicReference<>();

    private JclawEditClaudeConfig() {}

    /**
     * Makes {@code claude/} in {@code runFolder}, mode 700, and seeds it with Claude Code's sign-in from the keychain,
     * without the refresh token or anything else the item holds. Where the keychain gives none, or one already expired,
     * which Claude Code could not renew, the folder stays empty and Claude Code starts signed out, never with the
     * operator's own folder: the reason is logged, never what the keychain printed.
     *
     * @param runFolder the run's own folder in the temp folder, which the run cannot rename or remove
     * @throws HarnessSandbox.SandboxUnavailableException when the folder cannot be made
     */
    public static Path make(Path runFolder) {
        var config = runFolder.resolve("claude");
        try {
            Files.createDirectory(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            var seed = signIn();
            if (seed != null) {
                Files.writeString(Files.createFile(config.resolve(SEED),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))), seed);
            }
        } catch (IOException e) {
            remove(config);
            throw new HarnessSandbox.SandboxUnavailableException(
                    "sandbox: the run's Claude Code folder could not be made in %s: %s".formatted(runFolder, e.getMessage()));
        }
        return config;
    }

    /**
     * Removes {@code config} once its run ended: the seed first, then each entry by its name in the folder, held open,
     * through {@link HarnessSandbox#emptyFolder}, so no link the run left there leads the removal outside it. A link at
     * {@code config}'s own name is not the run's folder and stays.
     *
     * @return whether nothing is left at {@code config}
     */
    public static boolean remove(Path config) {
        var parent = config.getParent();
        var name = config.getFileName();
        if (parent == null || name == null) return false;
        try (var open = Files.newDirectoryStream(parent)) {
            if (!(open instanceof SecureDirectoryStream<Path> runFolder)) return false;
            try (var folder = runFolder.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                deleteSeed(folder, Objects.requireNonNull(config.resolve(SEED).getFileName()));
            }
            // Opened again: macOS reads a folder's entries when it is opened, so the first would still list the seed.
            try (var folder = runFolder.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                if (!HarnessSandbox.emptyFolder(folder, REMOVAL_DEPTH)) return false;
            }
            runFolder.deleteDirectory(name);
            return true;
        } catch (IOException | DirectoryIteratorException _) {
            return !Files.exists(config, LinkOption.NOFOLLOW_LINKS);
        }
    }

    /**
     * {@link #remove}s {@code config} once its run ended, and again 10 s later on a platform thread, whatever the first
     * found, since a late write makes the folder again; what is left then is logged. The seed goes with the first. This
     * removes JClaw's copy of the sign-in, not one the run made, which it can, since it reads the seed; a folder the run
     * moved away is logged as gone.
     */
    public static void removeAfterRun(Path config) {
        if (!Files.exists(config, LinkOption.NOFOLLOW_LINKS)) {
            EventLogger.warn("tool", "An approved coding run's Claude Code folder %s was gone before its removal: the run"
                    .formatted(config) + " moved or removed it");
        }
        remove(config);
        CompletableFuture.runAsync(() -> {
            if (!remove(config)) {
                EventLogger.warn("tool", "An approved coding run's Claude Code folder %s was not all removed"
                        .formatted(config));
            }
        }, CompletableFuture.delayedExecutor(SECOND_REMOVAL_SECONDS, TimeUnit.SECONDS));
    }

    private static void deleteSeed(SecureDirectoryStream<Path> folder, Path seed) {
        try {
            folder.deleteFile(seed);
        } catch (IOException _) {
            // Gone already, or a folder the run made at its name, which emptyFolder removes with the rest.
        }
    }

    /**
     * Test seam: the keychain is read with {@code command} in place of {@code security}, whose output stands in for
     * the item; null reads the keychain. Process-global, so a class sets it before its run and clears it in teardown.
     */
    public static void setKeychainCommandForTest(@Nullable List<String> command) {
        KEYCHAIN_COMMAND.set(command);
    }

    private static @Nullable String signIn() {
        var printed = keychainItem();
        if (printed == null) return null;
        JsonObject item;
        try {
            item = JsonParser.parseString(printed).getAsJsonObject();
        } catch (RuntimeException _) {
            signedOut("the keychain's Claude Code item is not the JSON Claude Code writes");
            return null;
        }
        if (!(item.get(SIGN_IN) instanceof JsonObject oauth)
                || !(oauth.get("accessToken") instanceof JsonPrimitive token) || !token.isString()) {
            signedOut("the keychain's Claude Code item holds no sign-in");
            return null;
        }
        if (oauth.get("expiresAt") instanceof JsonPrimitive expires && expires.isNumber()) {
            var at = Instant.ofEpochMilli(expires.getAsLong());
            if (!at.isAfter(AppClock.now())) {
                signedOut("the keychain's Claude Code sign-in expired at " + at);
                return null;
            }
        }
        var kept = oauth.deepCopy();
        LEFT_OUT.forEach(kept::remove);
        var seed = new JsonObject();
        seed.add(SIGN_IN, kept);
        return seed.toString();
    }

    private static @Nullable String keychainItem() {
        var command = KEYCHAIN_COMMAND.get();
        var argv = command != null ? command : List.of(SECURITY, "find-generic-password", "-a",
                System.getProperty("user.name", ""), "-s", KEYCHAIN_SERVICE, "-w");
        try {
            var pb = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD);
            SubprocessEnv.apply(pb);
            var process = pb.start();
            process.getOutputStream().close();
            // Drained while waiting: the item carries the MCP servers' tokens too, and could outgrow the pipe.
            var printed = new AtomicReference<>("");
            var drainer = Thread.ofVirtual().start(() -> {
                try (var in = process.getInputStream()) {
                    printed.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException _) {
                    // Killed on the timeout below, which is what is reported.
                }
            });
            if (!process.waitFor(KEYCHAIN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                drainer.join(Duration.ofSeconds(1));
                signedOut("the keychain gave no answer within %d s".formatted(KEYCHAIN_WAIT_SECONDS));
                return null;
            }
            // Bounded too: something the command started can keep its output open after it exits.
            if (!drainer.join(Duration.ofSeconds(1))) {
                signedOut("the keychain command's output stayed open after it exited");
                return null;
            }
            if (process.exitValue() != 0) {
                signedOut("the keychain gave no Claude Code sign-in (security exited %d)".formatted(process.exitValue()));
                return null;
            }
            return Objects.requireNonNullElse(printed.get(), "").strip();
        } catch (IOException e) {
            signedOut("the keychain could not be asked: " + e.getMessage());
            return null;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            signedOut("interrupted while asking the keychain");
            return null;
        }
    }

    private static void signedOut(String reason) {
        EventLogger.warn("tool", "An approved coding run's Claude Code starts signed out: " + reason);
    }
}
