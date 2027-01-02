package models;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.jspecify.annotations.Nullable;
import play.db.jpa.Model;
import services.scrape.ScrapeAddress;
import services.scrape.ScrapeJobFiles;
import utils.AppClock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * An agent's scrape of one starting address, whose crawl runs as a background job rather than inside a turn
 * (JCLAW-1272). An agent has one row for an address (JF-1829), and running it again reuses it: the fields from
 * {@link #conversation} on are those of the run going on, else of the last one, and each run worth keeping leaves a
 * {@link ScrapeJobVersion}. Its pages are {@link ScrapeJobPage} rows, and their content is in the agent's workspace.
 */
@Entity
@Table(name = "scrape_job", indexes = {
        @Index(name = "idx_sj_state", columnList = "state"),
        @Index(name = "idx_sj_agent", columnList = "agent_id")
}, uniqueConstraints = @UniqueConstraint(name = ScrapeJob.ONE_PER_ADDRESS, columnNames = {"agent_id", "address_hash"}))
public class ScrapeJob extends Model {

    static final String ONE_PER_ADDRESS = "uq_scrape_job_agent_address";

    public enum State {
        PENDING, RUNNING,
        /** Stopped on request, keeping its place; resuming continues from the pages it has. */
        PAUSED,
        /** Left running by a stopped app too many times to be continued on its own; waits to be resumed. */
        INTERRUPTED,
        SUCCEEDED, FAILED, CANCELLED;

        /** The run has ended: nothing resumes it, and the scrape can be run again. */
        public boolean terminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }

        /** Queued or running, so a scheduler owns it. */
        public boolean active() {
            return this == PENDING || this == RUNNING;
        }
    }

    /** The job writes into this agent's workspace, so it goes with the agent. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "agent_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent agent;

    @Column(nullable = false, length = 2048)
    public String url;

    /**
     * {@link ScrapeAddress#hash} of {@link #url}. Null only on a row an earlier JClaw wrote, until the next start gives
     * it one ({@code services.scrape.ScrapeAddressUpgrade}); nulls never collide.
     */
    @Column(name = "address_hash", length = 64)
    public String addressHash;

    /** The run going on, else the last one, counted from 1. Never reused, so a number always means the same run. */
    @Column(name = "run_number", nullable = false)
    @ColumnDefault("1")
    public int runNumber = 1;

    /** Workspace folder of this run's files; null on a scrape from before versions, see {@link #runFolder()}. */
    @Column
    public String folder;

    /** When this run was asked for; null on a scrape from before versions, see {@link #runAskedAt()}. */
    @Column(name = "asked_at")
    public Instant askedAt;

    /** Told when the run ends. Deleting the chat keeps the scrape: the results are the agent's, not the chat's. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "conversation_id")
    @OnDelete(action = OnDeleteAction.SET_NULL)
    public Conversation conversation;

    /** The {@code ScrapeJobRequest} it was accepted with, as JSON. */
    @Column(columnDefinition = "TEXT", nullable = false)
    public String options;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    public State state = State.PENDING;

    /** Pages attempted, whatever their outcome. */
    @Column(name = "pages_read", nullable = false)
    public int pagesRead;

    /** Pages whose content was retrieved. */
    @Column(name = "pages_fetched", nullable = false)
    public int pagesFetched;

    @Column(name = "pages_discovered", nullable = false)
    public int pagesDiscovered;

    /** Whether the turn that asked for it was proven to come from the binding owner; the completion turn keeps that answer. */
    @Column(name = "owner_initiated", nullable = false)
    public boolean ownerInitiated;

    /** Time spent running, its pauses and restarts left out; its time limit counts this. */
    @Column(name = "runtime_millis", nullable = false)
    @ColumnDefault("0")
    public long runtimeMillis;

    /** Times a stopped app left it running; see {@code ScrapeJobService.MAX_INTERRUPTIONS}. */
    @Column(nullable = false)
    @ColumnDefault("0")
    public int interruptions;

    @Column(name = "stop_reason")
    public String stopReason;

    @Column(name = "error_message", columnDefinition = "TEXT")
    public String errorMessage;

    /** What the crawl read, refused and left behind, in the words a crawl inside a turn uses. */
    @Column(columnDefinition = "TEXT")
    public String summary;

    public static final String DIRECT = "direct";

    /** Where it went out, in order, as a JSON array of proxy URLs and {@link #DIRECT}, since one resumed can go out
     *  another way; null on a run from before JCLAW-1333 recorded it. */
    @Column(columnDefinition = "TEXT")
    public String egress;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @Column(name = "started_at")
    public Instant startedAt;

    @Column(name = "completed_at")
    public Instant completedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = AppClock.now();
        if (askedAt == null) askedAt = createdAt;
        // Here rather than where a scrape is started, so that no way of saving one leaves the constraint a null to pass.
        addressHash = ScrapeAddress.hash(url);
    }

    public String runFolder() {
        return folder != null ? folder : ScrapeJobFiles.folder(id);
    }

    public Instant runAskedAt() {
        return askedAt != null ? askedAt : createdAt;
    }

    /** Null when the run is from before its egress was recorded. */
    public @Nullable List<String> egressRoutes() {
        return routesIn(egress);
    }

    /** The routes a recorded {@link #egress} holds. */
    public static @Nullable List<String> routesIn(@Nullable String egress) {
        if (egress == null) return null;
        var routes = new ArrayList<String>();
        JsonParser.parseString(egress).getAsJsonArray().forEach(route -> routes.add(route.getAsString()));
        return routes;
    }

    /** Adds a way out, a proxy URL or null for direct, unless it went that way before. */
    public void recordEgress(@Nullable String proxyUrl) {
        var recorded = egressRoutes();
        var routes = recorded == null ? new ArrayList<String>() : recorded;
        var route = proxyUrl == null ? DIRECT : proxyUrl;
        if (routes.contains(route)) return;
        routes.add(route);
        var array = new JsonArray();
        routes.forEach(array::add);
        egress = array.toString();
    }
}
