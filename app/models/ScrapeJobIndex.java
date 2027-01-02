package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
 * That the operator made a {@link ScrapeJob} searchable, and how far that is (JF-1830); a scrape without a row is not.
 * {@code services.scrape.ScrapeIndex} writes it, under the scrape's lock. Not columns of the scrape, which a crawl saves
 * whole with each page it reads, and would put back what it read before a change here.
 */
@Entity
@Table(name = "scrape_job_index",
        uniqueConstraints = @UniqueConstraint(name = "uq_scrape_job_index_job", columnNames = "job_id"))
public class ScrapeJobIndex extends Model {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "job_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public ScrapeJob job;

    /** The version whose pages a search finds, always the latest; null while that one is still to be indexed. */
    @Column(name = "version_number")
    public Integer version;

    /** When a version of it was last indexed; null until the first was. */
    @Column(name = "indexed_at")
    public Instant indexedAt;

    /** The pages of {@link #version} a search reads. */
    @Column(nullable = false)
    public int pages;

    /** The pages of {@link #version} whose file was gone, or could not be read, when it was indexed. */
    @Column(name = "left_out", nullable = false)
    public int leftOut;

    /** Why the latest version could not be indexed; null when it was, or has still to be. */
    @Column(columnDefinition = "TEXT")
    public String error;
}
