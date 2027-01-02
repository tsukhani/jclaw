package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;

import java.time.Instant;

/**
 * What one ended run of a {@link ScrapeJob} read, kept beside the others (JF-1829). Only {@link #place} changes once it
 * is written. Its pages are the scrape's {@link ScrapeJobPage} rows of {@link #number}.
 */
@Entity
@Table(name = "scrape_job_version", uniqueConstraints = @UniqueConstraint(name = "uq_scrape_job_version_number",
        columnNames = {"job_id", "version_number"}))
public class ScrapeJobVersion extends Model {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "job_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public ScrapeJob job;

    /** {@link ScrapeJob#runNumber} of its run; it stays the same wherever the version is moved. */
    @Column(name = "version_number", nullable = false)
    public int number;

    /** Its place in the operator's order, from 0 at the top; {@code services.scrape.ScrapeVersions} writes it. */
    @Column(nullable = false)
    public int place;

    /** Workspace folder of its files. */
    @Column(nullable = false)
    public String folder;

    /** The {@code ScrapeJobRequest} it ran with, as JSON. */
    @Column(columnDefinition = "TEXT", nullable = false)
    public String options;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    public ScrapeJob.State state;

    @Column(name = "pages_read", nullable = false)
    public int pagesRead;

    @Column(name = "pages_fetched", nullable = false)
    public int pagesFetched;

    @Column(name = "pages_discovered", nullable = false)
    public int pagesDiscovered;

    @Column(name = "runtime_millis", nullable = false)
    public long runtimeMillis;

    @Column(name = "stop_reason")
    public String stopReason;

    @Column(name = "error_message", columnDefinition = "TEXT")
    public String errorMessage;

    @Column(columnDefinition = "TEXT")
    public String summary;

    /** As {@link ScrapeJob#egress} records it. */
    @Column(columnDefinition = "TEXT")
    public String egress;

    @Column(name = "asked_at", nullable = false)
    public Instant askedAt;

    @Column(name = "started_at")
    public Instant startedAt;

    @Column(name = "completed_at")
    public Instant completedAt;

    /** The scrape it was before an upgrade made one scrape of each address, which old chats and links still name. */
    @Column(name = "former_job_id")
    public Long formerJobId;

    /** Whether the scrape's page, its download and its agent get this one. */
    public boolean isLatest() {
        return place == 0;
    }

    /** The version {@code job}'s last run leaves, not saved and with no place yet. */
    public static ScrapeJobVersion ofLastRun(ScrapeJob job) {
        var version = new ScrapeJobVersion();
        version.job = job;
        version.number = job.runNumber;
        version.folder = job.runFolder();
        version.options = job.options;
        version.state = job.state;
        version.pagesRead = job.pagesRead;
        version.pagesFetched = job.pagesFetched;
        version.pagesDiscovered = job.pagesDiscovered;
        version.runtimeMillis = job.runtimeMillis;
        version.stopReason = job.stopReason;
        version.errorMessage = job.errorMessage;
        version.summary = job.summary;
        version.egress = job.egress;
        version.askedAt = job.runAskedAt();
        version.startedAt = job.startedAt;
        version.completedAt = job.completedAt;
        return version;
    }
}
