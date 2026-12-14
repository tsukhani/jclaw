import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The one boot-job ordering the app cannot start without (JCLAW-1266).
 *
 * <p>{@link jobs.ApiTokenLegacyColumnsJob} relaxes the NOT NULL that stops the internal token
 * being minted on an upgraded database. {@link jobs.DefaultConfigJob} performs that mint, and runs
 * at {@code priority = -100} precisely because it is meant to go early. If the migration does not
 * run first, the boot dies inside the mint and the migration never executes — the failure the
 * migration exists to prevent, with the fix present but too late.
 *
 * <p>Ordering between {@code @OnApplicationStart} jobs is otherwise unconstrained here — most of
 * them carry no priority at all — so this pins the single pair that matters rather than imposing
 * an order nobody needs. Lower runs earlier.
 *
 * <p>Read from source rather than by reflection so the check works without booting the jobs, with
 * comments stripped: a priority quoted in prose is not a priority.
 */
class BootJobOrderConformanceTest extends UnitTest {

    private static final Pattern PRIORITY =
            Pattern.compile("@OnApplicationStart\\(\\s*priority\\s*=\\s*(-?\\d+)");

    private static final String MIGRATION = "ApiTokenLegacyColumnsJob";
    private static final String MINTER = "DefaultConfigJob";

    /** Job simple name to declared priority; absent means Play's default of 0. */
    private static TreeMap<String, Integer> declaredPriorities() throws IOException {
        var out = new TreeMap<String, Integer>();
        var dir = Path.of(Play.applicationPath.getAbsolutePath()).resolve("app/jobs");
        try (Stream<Path> files = Files.walk(dir)) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var name = file.getFileName().toString().replace(".java", "");
                var source = ResourceLeakGateConformanceTest.withoutComments(Files.readString(file));
                var matcher = PRIORITY.matcher(source);
                out.put(name, matcher.find() ? Integer.parseInt(matcher.group(1)) : 0);
            }
        }
        return out;
    }

    @Test
    void theApiTokenMigrationRunsBeforeTheJobThatMintsTheToken() throws IOException {
        var priorities = declaredPriorities();

        assertTrue(priorities.containsKey(MIGRATION) && priorities.containsKey(MINTER),
                "both jobs must exist for this check to mean anything; saw " + priorities.keySet()
                        + ". If one was renamed, update MIGRATION or MINTER to its new name");

        int migration = priorities.get(MIGRATION);
        int minter = priorities.get(MINTER);
        assertTrue(migration < minter,
                MIGRATION + " (priority " + migration + ") must run before " + MINTER + " (priority "
                        + minter + "), which mints the internal token. Lower runs earlier. At or after "
                        + "it, an upgraded database dies inside the mint and this migration never runs. Give "
                        + MIGRATION + " an @OnApplicationStart priority below " + minter + ".");
    }

    @Test
    void nothingElseClaimsToRunBeforeTheMigration() throws IOException {
        var priorities = declaredPriorities();
        int migration = priorities.get(MIGRATION);

        var earlier = new TreeMap<String, Integer>();
        priorities.forEach((job, priority) -> {
            if (!job.equals(MIGRATION) && priority <= migration) earlier.put(job, priority);
        });

        assertTrue(earlier.isEmpty(),
                "these jobs run at or before " + MIGRATION + " (priority " + migration + "). Anything "
                        + "touching api_token or the config table from there would run against the "
                        + "un-migrated schema. Give each a priority above " + migration + ", or lower the "
                        + "migration's below theirs: " + earlier);
    }

    @Test
    void theCredentialPassRunsAfterTheBindingColumnsAreWidenedAndBeforeTheChannelsStart() throws IOException {
        var priorities = declaredPriorities();
        int columns = priorities.get("BindingCredentialColumnsJob");
        int pass = priorities.get("CredentialEncryptionJob");
        // A long token's ciphertext does not fit the 255-character column the widening replaces (JCLAW-1455).
        assertTrue(columns < pass, "BindingCredentialColumnsJob (" + columns + ") must run before CredentialEncryptionJob ("
                + pass + "), or the pass fails on a token whose ciphertext the old column cannot hold. Give "
                + "BindingCredentialColumnsJob a priority below " + pass);
        assertTrue(pass < priorities.get("ChannelRunnerJob") && pass < priorities.get("McpStartupJob"),
                "CredentialEncryptionJob must run before the channel runners and the MCP connections read a credential: "
                        + "give it a priority below ChannelRunnerJob's and McpStartupJob's");
    }

    @Test
    void theMessageCountRecountRunsBeforeTheChannelsStart() throws IOException {
        var priorities = declaredPriorities();
        int recount = priorities.get("MessageCountRecountJob");
        int channels = priorities.get("ChannelRunnerJob");
        // A row a channel's turn appends while the recount reads the rows can leave the count off by it (JF-1075).
        assertTrue(recount < channels, "MessageCountRecountJob (" + recount + ") must run before ChannelRunnerJob ("
                + channels + ") starts taking messages: give it a priority below " + channels);
    }

    /** A regex that stopped matching would make both checks above pass on an empty reading. */
    @Test
    void theScanActuallyReadsTheAnnotations() throws IOException {
        var priorities = declaredPriorities();
        assertTrue(priorities.size() >= 30,
                "expected 30+ job classes under app/jobs, found " + priorities.size() + ". If jobs were removed, "
                        + "lower the floor; otherwise the walk is not reaching app/jobs");
        assertEquals(-100, priorities.get(MINTER),
                "DefaultConfigJob's priority is the anchor this check compares against; if it moved, "
                        + "re-derive the migration's rather than trusting the comparison");
        assertTrue(priorities.containsValue(100),
                "expected DbSchedulerBootstrapJob's +100 to still be read, or the parser is matching "
                        + "nothing and every comparison above is vacuous. If its priority moved, check for the "
                        + "new value; otherwise fix PRIORITY for the annotation's current form");
    }
}
