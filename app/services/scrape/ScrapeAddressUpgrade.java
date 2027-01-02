package services.scrape;

import models.ScrapeJob;
import models.ScrapeJobVersion;
import play.db.jpa.JPA;
import services.EventLogger;
import services.Tx;
import utils.AppClock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Makes the scrapes an earlier JClaw left into one for each agent and address (JF-1829). A scrape gets its address
 * hash, and what its run read becomes its first version. Where an agent has several of one address, one is kept, the
 * newest that has not ended or else the newest, and the others become versions of it, in the order runs of one scrape
 * would have left them. No file is opened or moved, so a scrape whose files are gone upgrades like any other.
 *
 * <p>A scrape without a hash is one still to do, so a start with none to do runs one short query. Each address commits
 * on its own, and one that fails waits for the next start.
 */
public final class ScrapeAddressUpgrade {

    /** Of a scrape that had not ended, where a newer one of its address had not either: one can go on. */
    static final String ENDED_BY_UPGRADE = "ended by an upgrade: another scrape of this address goes on";

    private ScrapeAddressUpgrade() {}

    private record Address(Long agentId, String hash) {}

    /**
     * @param upgraded addresses whose scrapes had no hash, each one scrape now
     * @param merged   scrapes that went into another
     */
    public record Result(int upgraded, int merged) {}

    public static Result run() {
        int upgraded = 0;
        int merged = 0;
        for (var address : withoutAHash().entrySet()) {
            try {
                merged += Tx.run(() -> upgrade(address.getKey(), address.getValue()));
                upgraded++;
            } catch (RuntimeException e) {
                EventLogger.warn(ScrapeJobService.EVENT_CATEGORY, "Scrape jobs %s could not be upgraded and are left as they are: %s"
                        .formatted(address.getValue(), e.getMessage()));
            }
        }
        if (upgraded > 0) {
            EventLogger.info(ScrapeJobService.EVENT_CATEGORY,
                    "Gave %d scrape job(s) an address and versions, and merged %d older one(s) of the same address into them"
                            .formatted(upgraded, merged));
        }
        return new Result(upgraded, merged);
    }

    private static Map<Address, List<Long>> withoutAHash() {
        var found = new LinkedHashMap<Address, List<Long>>();
        var rows = Tx.run(() -> JPA.em().createQuery(
                "SELECT j.id, j.agent.id, j.url FROM ScrapeJob j WHERE j.addressHash IS NULL ORDER BY j.id", Object[].class)
                .getResultList());
        for (var row : rows) {
            found.computeIfAbsent(new Address((Long) row[1], ScrapeAddress.hash((String) row[2])), _ -> new ArrayList<>())
                    .add((Long) row[0]);
        }
        return found;
    }

    /** @return how many scrapes went into another */
    private static int upgrade(Address address, List<Long> withoutAHash) {
        // One that has the hash too: going back to an earlier JClaw for a while adds others beside it.
        List<ScrapeJob> jobs = ScrapeJob.find("id IN ?1 OR (agent.id = ?2 AND addressHash = ?3) ORDER BY id",
                withoutAHash, address.agentId(), address.hash()).fetch();
        var kept = jobs.stream().filter(job -> !job.state.terminal()).reduce((_, newer) -> newer)
                .orElseGet(jobs::getLast);
        var others = jobs.stream().filter(job -> !job.equals(kept)).toList();
        // Ahead of giving them any: one from before versions has no latest to lose.
        var hadOne = ScrapeVersions.latestOf(others.stream().map(job -> job.id).toList()).keySet();
        others.forEach(ScrapeAddressUpgrade::endUnfinished);
        var order = new ArrayList<ScrapeJobVersion>();
        for (var job : jobs) ScrapeVersions.insert(order, versionsOf(job));
        ScrapeIndex.merging(others, kept);
        if (!others.isEmpty()) merge(others, kept, order);
        ScrapeVersions.place(order);
        others.stream().filter(job -> hadOne.contains(job.id)).forEach(job -> ScrapeVersions.latestChanged(job, null));
        if (!order.isEmpty()) ScrapeVersions.latestChanged(kept, order.getFirst());
        kept.askedAt = kept.runAskedAt();
        kept.addressHash = address.hash();
        kept.save();
        return others.size();
    }

    private static void endUnfinished(ScrapeJob job) {
        if (job.state.terminal()) return;
        job.state = ScrapeJob.State.CANCELLED;
        job.stopReason = ENDED_BY_UPGRADE;
        job.completedAt = AppClock.now();
        ScrapeJobService.forgetHarvest(job);
        job.save();
    }

    /** The versions {@code job} has, in order, and one for its last run where that read pages and has none yet. */
    private static List<ScrapeJobVersion> versionsOf(ScrapeJob job) {
        var versions = ScrapeVersions.inOrder(job.id);
        if (ScrapeVersions.leavesOne(job) && ScrapeVersions.numbered(job.id, job.runNumber) == null) {
            ScrapeVersions.insert(versions, List.of(ScrapeJobVersion.ofLastRun(job).<ScrapeJobVersion>save()));
        }
        return versions;
    }

    /** Gives {@code kept} the pages and versions of {@code others}, numbered below its own from the oldest. */
    private static void merge(List<ScrapeJob> others, ScrapeJob kept, List<ScrapeJobVersion> order) {
        int below = others.stream().mapToInt(other -> other.runNumber).sum();
        // Its own first, which frees the numbers the others' take.
        move(kept, kept, below);
        int last = 0;
        for (var other : others) {
            move(other, kept, last);
            last += other.runNumber;
        }
        // Those were bulk updates, which these objects do not know of.
        order.forEach(JPA.em()::refresh);
        kept.runNumber += below;
        others.forEach(ScrapeJob::delete);
        // Before the hash, which one of them may hold.
        JPA.em().flush();
    }

    private static void move(ScrapeJob from, ScrapeJob to, int by) {
        JPA.em().createQuery("UPDATE ScrapeJobPage p SET p.job = :to, p.runNumber = p.runNumber + :by WHERE p.job = :from")
                .setParameter("to", to).setParameter("by", by).setParameter("from", from).executeUpdate();
        // By way of negative numbers: PostgreSQL checks the unique key row by row, so 1 could not become 2 before 2 has moved.
        JPA.em().createQuery("UPDATE ScrapeJobVersion v SET v.job = :to, v.number = -(v.number + :by), "
                        + "v.formerJobId = COALESCE(v.formerJobId, :former) WHERE v.job = :from")
                .setParameter("to", to).setParameter("by", by).setParameter("from", from)
                .setParameter("former", from.equals(to) ? null : from.id).executeUpdate();
        JPA.em().createQuery("UPDATE ScrapeJobVersion v SET v.number = -v.number WHERE v.job = :to AND v.number < 0")
                .setParameter("to", to).executeUpdate();
    }
}
