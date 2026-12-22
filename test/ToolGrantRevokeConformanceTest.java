import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code DangerousActionGate.hasStandingGrant} ORs a never-pruned in-process set with the
 * {@code tool_approval_grant} table (docs/agents/trust.md), so deleting a grant's row alone leaves the tool
 * approved: the operator revokes "always allow" and the tool keeps running without asking. A revoke drops the
 * in-process grant too, and an agent's delete, whose grant rows go by {@code ON DELETE CASCADE}, drops all of the
 * agent's.
 */
class ToolGrantRevokeConformanceTest extends UnitTest {

    private static final Set<String> MODEL_DELETES = Set.of("delete", "deleteAll", "_delete");
    private static final Pattern GRANT_ROWS_SQL = Pattern.compile("(?i)delete\\s+from\\s+(?:ToolApprovalGrant|tool_approval_grant)\\b");
    private static final Pattern AGENT_ROWS_SQL = Pattern.compile("(?i)delete\\s+from\\s+agent\\b");

    @Test
    void everyRevokeOfAGrantRowAlsoDropsTheGrantTheGateHoldsInProcess() throws IOException {
        var offenders = new ArrayList<String>();
        int sites = 0;
        for (var file : appSources()) {
            var source = source(file);
            int revokes = count(source, "ToolApprovalGrant.revoke(");
            sites += revokes;
            if (revokes > count(source, "DangerousActionGate.revokeGrant(")) offenders.add(file.getFileName().toString());
        }
        assertEquals(List.of(), offenders, "these files revoke a tool grant's row without DangerousActionGate.revokeGrant,"
                + " so the gate's in-process set keeps the grant and the tool keeps running unasked");
        assertTrue(sites >= 1, "the scan must still find ToolApprovalGrant.revoke; it found " + sites
                + ". If revoke was renamed, update this test to the new name");
    }

    @Test
    void grantRowsAreDeletedOnlyThroughToolApprovalGrantRevoke() throws IOException {
        var callers = callersOf("models.ToolApprovalGrant");
        assertEquals(List.of("models.ToolApprovalGrant.revoke"), callers, "a grant row deleted anywhere but"
                + " ToolApprovalGrant.revoke skips the pairing the revoke call sites are held to");
        assertEquals(List.of(), filesMatching(GRANT_ROWS_SQL), "these files delete tool_approval_grant rows in a query;"
                + " go through ToolApprovalGrant.revoke and pair it with DangerousActionGate.revokeGrant");
    }

    @Test
    void onlyTheAgentCascadeDeletesAgentsAndItDropsTheirInProcessGrants() throws IOException {
        var callers = callersOf("models.Agent");
        assertTrue(!callers.isEmpty(), "the scan must still find the cascade's Agent delete");
        assertEquals(List.of(), callers.stream().filter(c -> !c.startsWith("services.AgentDeletionCascade")).toList(),
                "an Agent is deleted outside AgentDeletionCascade, so its grants stay in the gate's in-process set;"
                        + " delete it through AgentService.delete");
        assertEquals(List.of(), filesMatching(AGENT_ROWS_SQL), "these files delete agent rows in a query, past"
                + " AgentDeletionCascade and its DangerousActionGate.revokeGrantsForAgent");
        var cascade = source(Path.of(Play.applicationPath.getAbsolutePath(), "app/services/AgentDeletionCascade.java"));
        assertEquals(1, count(cascade, "DangerousActionGate.revokeGrantsForAgent("),
                "AgentDeletionCascade must drop each deleted agent's in-process grants");
    }

    /** Every method that calls a delete on {@code ownerFqn}, as {@code owner.method}, sorted and distinct. */
    private static List<String> callersOf(String ownerFqn) {
        return ArchitectureTest.APP_CLASSES.stream()
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(call -> call.getTargetOwner().getName().equals(ownerFqn) && MODEL_DELETES.contains(call.getName()))
                .map(ToolGrantRevokeConformanceTest::origin)
                .distinct()
                .sorted()
                .toList();
    }

    private static String origin(JavaMethodCall call) {
        return call.getOriginOwner().getName() + "." + call.getOrigin().getName();
    }

    private static List<String> filesMatching(Pattern pattern) throws IOException {
        var hits = new ArrayList<String>();
        for (var file : appSources()) {
            if (pattern.matcher(source(file)).find()) hits.add(file.getFileName().toString());
        }
        return hits;
    }

    private static List<Path> appSources() throws IOException {
        try (var files = Files.walk(Path.of(Play.applicationPath.getAbsolutePath(), "app"))) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String source(Path file) throws IOException {
        return ResourceLeakGateConformanceTest.withoutComments(Files.readString(file));
    }

    private static int count(String source, String needle) {
        int n = 0;
        for (int at = source.indexOf(needle); at >= 0; at = source.indexOf(needle, at + needle.length())) n++;
        return n;
    }
}
