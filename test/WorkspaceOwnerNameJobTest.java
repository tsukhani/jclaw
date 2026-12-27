import jobs.WorkspaceOwnerNameJob;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.Fixtures;
import services.AgentService;
import services.WorkspaceFiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/** The start's pass over the workspaces: each one is checked once, however many subagents share it (JF-1550). */
class WorkspaceOwnerNameJobTest extends TransactionalUnitTest {

    private final List<Agent> roots = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @AfterEach
    void deleteWorkspaces() {
        roots.forEach(AgentService::delete);
    }

    @Test
    void thePassSendsNoMoreStatementsForMoreSubagents() throws SQLException {
        var root = personal("owner-pass-many");
        subagents(root, 0, 1);
        WorkspaceOwnerNameJob.addToEveryWorkspace();
        var withOne = agentStatementsOf(WorkspaceOwnerNameJob::addToEveryWorkspace);

        subagents(root, 1, 12);

        assertTrue(withOne > 0, "the pass reads the agents");
        assertEquals(withOne, agentStatementsOf(WorkspaceOwnerNameJob::addToEveryWorkspace));
    }

    @Test
    void aPersonalWorkspaceGainsTheNameLineAndAServiceWorkspaceLosesItsOwnerFilesWithSubagentsInBoth() throws Exception {
        var personal = personal("owner-pass-personal");
        var service = AgentService.createServiceAgent("owner-pass-service", "openrouter", "gpt-4.1", null, null);
        roots.add(service);
        subagents(personal, 0, 2);
        subagents(service, 0, 2);
        var personalDir = WorkspaceFiles.workspacePath(personal.name);
        var serviceDir = WorkspaceFiles.workspacePath(service.name);
        WorkspaceFiles.writeWorkspaceFile(personal.name, "USER.md", "# User Information\n\n## Movies\n\n- Likes sci-fi\n");
        Files.writeString(serviceDir.resolve("USER.md"), "# User Information\n\nName: Ada\n");
        Files.writeString(serviceDir.resolve("BOOTSTRAP.md"), "# Bootstrap\n");
        var folders = folderNames(personalDir.getParent());

        WorkspaceOwnerNameJob.addToEveryWorkspace();

        assertEquals("# User Information\n\nName:\n\n## Movies\n\n- Likes sci-fi\n",
                Files.readString(personalDir.resolve("USER.md")));
        assertEquals(WorkspaceFiles.BOOTSTRAP_TEMPLATE, Files.readString(personalDir.resolve("BOOTSTRAP.md")));
        assertFalse(Files.exists(serviceDir.resolve("USER.md")));
        assertFalse(Files.exists(serviceDir.resolve("BOOTSTRAP.md")));
        assertEquals(folders, folderNames(personalDir.getParent()), "a subagent has no folder of its own");
    }

    private Agent personal(String name) {
        var agent = AgentService.create(name, "openrouter", "gpt-4.1");
        roots.add(agent);
        return agent;
    }

    private static void subagents(Agent root, int from, int to) {
        IntStream.range(from, to).forEach(i -> AgentService.create(root.name + "-sub-" + i, "openrouter", "gpt-4.1",
                null, null, false, root));
    }

    private static List<String> folderNames(Path workspaces) throws Exception {
        try (var folders = Files.list(workspaces)) {
            return folders.map(folder -> folder.getFileName().toString()).sorted().toList();
        }
    }

    /** How many statements {@code action} sent that read the agents or their approved persona files. */
    private static long agentStatementsOf(Runnable action) throws SQLException {
        try (var conn = DB.getDataSource().getConnection(); var st = conn.createStatement()) {
            st.execute("SET QUERY_STATISTICS TRUE");
            try {
                action.run();
                try (var sent = st.executeQuery("SELECT COALESCE(SUM(EXECUTION_COUNT), 0) FROM"
                        + " INFORMATION_SCHEMA.QUERY_STATISTICS WHERE REGEXP_LIKE(SQL_STATEMENT,"
                        + " 'from (agent|persona_file_version) ', 'i')")) {
                    sent.next();
                    return sent.getLong(1);
                }
            } finally {
                st.execute("SET QUERY_STATISTICS FALSE");
            }
        }
    }
}
