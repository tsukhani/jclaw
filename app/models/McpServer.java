package models;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CacheConcurrencyStrategy;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.DynamicUpdate;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * Configured MCP (Model Context Protocol) server (JCLAW-31).
 *
 * <p>Each row describes one server jclaw can connect to. Operator-level —
 * not scoped per agent. Per-agent gating happens at the allowlist layer
 * (JCLAW-32) which writes {@link AgentSkillAllowedTool} rows on connect.
 *
 * <p>{@code transport} chooses how {@code configJson} is interpreted:
 *
 * <ul>
 *   <li>{@code STDIO}: {@code configJson} contains {@code command} (string),
 *       {@code args} (array of strings), {@code env} (object of string→string).</li>
 *   <li>{@code HTTP}: {@code configJson} contains {@code url} (string) and
 *       optional {@code headers} (object of string→string).</li>
 * </ul>
 *
 * <p>Two writers change a row: {@code mcp.McpConnectionManager}, which records the runtime state as connections come
 * up and down and turns off a server that keeps failing, and the operator's edit in Settings → MCP Servers
 * ({@code controllers.ApiMcpServersController}, {@code services.McpServerService#syncRuntime}), which also writes some
 * of that state. The admin UI (JCLAW-33) reads it to render badges.
 */
@Entity
@Table(name = "mcp_server", indexes = {
        @Index(name = "idx_mcp_server_enabled", columnList = "enabled"),
        @Index(name = "idx_mcp_server_status", columnList = "status")
})
// JCLAW-205 follow-up: Hibernate L2 cache via Caffeine, for a row read on every McpConnectionManager reconcile (startup
// and after every CRUD). After boot every write goes through .save() or .delete(), never a bulk UPDATE: a bulk update
// clears the region after it commits, so a read that loaded the row before the commit caches the old row afterward
// (JF-1086), where an entity save leaves a soft lock that refuses that copy. The one raw write, CredentialEncryptionJob
// resealing config_json over JDBC, runs at boot before anything reads the row.
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
// An update writes only the columns it changed, so the two writers the class Javadoc names keep each other's columns.
// Each reads the row it changes through McpServerService.findByIdForUpdate, under a write lock: from an unlocked copy,
// a value it sets back to what the copy held is not written. Hibernate caches neither writer's copy: an unversioned
// dynamic-update entity is invalidated on update, and the next reader loads the stored row.
@DynamicUpdate
public class McpServer extends TimestampedModel {

    /** Starts every name {@link #toolName} returns; no native tool's name starts with it. */
    public static final String HANDLE_PREFIX = "mcp_";

    public enum Transport { STDIO, HTTP }

    public enum Status { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

    /**
     * JCLAW-1443: how JClaw opens a connection. {@code AUTOMATIC} probes with
     * {@code server/discover} and speaks 2026-07-28 to a server that answers it;
     * {@code HANDSHAKE} never probes and opens with {@code initialize}.
     */
    public enum Protocol { AUTOMATIC, HANDSHAKE }

    @Column(nullable = false, unique = true, length = 100)
    public String name;

    @Column(nullable = false)
    public boolean enabled;

    /**
     * JCLAW-388: per-server interactive approval flag. When {@code true},
     * every tool call routed through this server's {@code mcp_<server>}
     * handle is treated as a {@linkplain agents.ToolRegistry.Tool#dangerous()
     * dangerous action} — {@link agents.DangerousActionGate} raises the same
     * approve/deny prompt it raises for {@code exec} when the running agent
     * is bound to a channel that supports interactive approval. Default
     * {@code false} (opt-in): until an operator flips this on, the server's
     * tools dispatch with no gate, exactly as before this flag existed.
     *
     * <p>Non-nullable with a {@code false} default. The {@link ColumnDefault}
     * is load-bearing: it makes the auto-DDL {@code ALTER TABLE ... ADD COLUMN}
     * emit {@code DEFAULT false}, so H2 can backfill the column on existing
     * {@code mcp_server} rows. Without it the migration fails with "NULL not
     * allowed" because the Java field default applies only to in-memory
     * instances, not to the DDL that runs against pre-existing rows.
     */
    @Column(name = "requires_approval", nullable = false)
    @ColumnDefault("false")
    public boolean requiresApproval = false;

    /**
     * Offer this server's tools that link an MCP Apps view on every turn. Off, they reach the model only
     * on a web-chat turn of a top-level conversation, the one place a view draws; on, everywhere, for a
     * server such as n8n-mcp whose view tools also return data.
     */
    @Column(name = "offer_view_tools_everywhere", nullable = false)
    // True for the rows the ALTER backfills, so no channel loses a tool at the upgrade; a new server starts off.
    @ColumnDefault("true")
    public boolean offerViewToolsEverywhere = false;

    /**
     * JF-396: start this stdio server without the Main Agent's fence, for a program that cannot run inside a sandbox,
     * such as Chrome's. Only the operator sets it, and while it is on only the operator changes how the server starts.
     */
    @Column(name = "run_unfenced", nullable = false)
    @ColumnDefault("false")
    public boolean runUnfenced = false;

    /**
     * JF-718: on macOS this stdio server's fence leaves LaunchServices open, so it can open an app, a file or a link as
     * {@code open} does; an app it opens runs outside the fence. Only the operator sets it, and while it is on only the
     * operator changes how the server starts.
     */
    @Column(name = "may_open_apps", nullable = false)
    @ColumnDefault("false")
    public boolean mayOpenApps = false;

    /**
     * JF-396: files inside JClaw's hidden folders this stdio server may read through the fence, one absolute path a
     * line, such as a service account's key file under {@code certs/}. Only the operator sets it, and while it holds
     * one only the operator changes how the server starts. A server deleted and added again starts with none.
     */
    @Column(name = "fence_readable", columnDefinition = "TEXT")
    public String fenceReadable;

    /**
     * JF-797: the npm and uv project files, and npm's global program for the package, that the operator confirmed
     * where this loosened stdio server starts, as a JSON object of each path's identity, which an entry made in its
     * place does not share; null on macOS, for a server not loosened, and until the operator saves it. On Linux no mount
     * can keep such a file from being made, so the server does not start while one has been made since, nor, where its
     * start looks for such a file, while this is null ({@code mcp.LoosenedServerPrograms#startRefusal}).
     */
    @Column(name = "saved_project_files", columnDefinition = "TEXT")
    public String savedProjectFiles;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    public Transport transport;

    /** Its env and header secrets stored encrypted (JCLAW-1455); one that will not decrypt keeps its ciphertext here. */
    @Convert(converter = JsonCredentialConverter.McpServerConfig.class)
    @Column(name = "config_json", nullable = false, columnDefinition = "TEXT")
    public String configJson;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    public Status status = Status.DISCONNECTED;

    public static final int LAST_ERROR_MAX_CHARS = 500;

    @Column(name = "last_error", length = LAST_ERROR_MAX_CHARS)
    public String lastError;

    /** Null on a row from before the column existed, and read as {@link Protocol#AUTOMATIC}: see {@link #protocolSetting()}. */
    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    public Protocol protocol = Protocol.AUTOMATIC;

    /** The protocol version JClaw last connected with; display only. */
    @Column(name = "protocol_version", length = 16)
    public String protocolVersion;

    /** When JClaw itself moved this server to {@link Protocol#HANDSHAKE}; cleared when the operator sets the protocol. */
    @Column(name = "protocol_switched_at")
    public Instant protocolSwitchedAt;

    @Column(name = "protocol_switch_reason", length = 500)
    public String protocolSwitchReason;

    /** The last probe ran out its budget unanswered, so connects skip it until the configuration is edited. */
    @Column(name = "probe_timed_out_at")
    public Instant probeTimedOutAt;

    @Column(name = "last_connected_at")
    public Instant lastConnectedAt;

    @Column(name = "last_disconnected_at")
    public Instant lastDisconnectedAt;

    /**
     * When JClaw turned this server off for failing too many connects in a row (JF-1063): the stored status cannot
     * say so, since turning a server off by hand writes it too. Cleared once the server is turned back on.
     */
    @Column(name = "turned_off_at")
    public Instant turnedOffAt;

    @PreUpdate
    void clearTurnedOffOnceOn() {
        if (enabled) turnedOffAt = null;
    }

    /**
     * The registry tool name for {@code action} on the server named {@code serverName} —
     * {@code mcp_<server>} for the server-level handle (empty or null action),
     * {@code mcp_<server>_<action>} for one of its actions.
     *
     * <p>The flat-underscore form keeps the result a valid identifier across LLM tool-call
     * schemas (some OpenAI-style schemas reject {@code .}). Derived from the name on every
     * read rather than stored: JCLAW-983 keys a grant by {@link #id}, so the name a rename
     * changes is display only.
     */
    public static String toolName(String serverName, String action) {
        var handle = HANDLE_PREFIX + serverName;
        return action == null || action.isEmpty() ? handle : handle + "_" + action;
    }

    public Protocol protocolSetting() {
        return protocol != null ? protocol : Protocol.AUTOMATIC;
    }

    public static List<McpServer> findEnabled() {
        return McpServer.find("enabled = true ORDER BY name").fetch();
    }

    /** {@link #fenceReadable} as a list, empty when it holds none. */
    public List<String> fenceReadableFiles() {
        if (fenceReadable == null || fenceReadable.isBlank()) return List.of();
        return Arrays.stream(fenceReadable.split("\n")).map(String::strip).filter(p -> !p.isEmpty()).toList();
    }

    public static McpServer findByName(String name) {
        return McpServer.find("name = ?1", name).first();
    }
}
