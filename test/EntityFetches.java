import org.hibernate.SessionFactory;
import play.db.jpa.JPA;
import services.Tx;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a block returned, how many times it loaded an entity through a select of its own: the per-row query a dropped
 * fetch join brings back, and how many of its rows it loaded at all, a find's included, which {@code fetches} does not
 * count.
 */
public record EntityFetches<T>(T result, long fetches, long loads) {

    public static <T> EntityFetches<T> of(Class<?> entity, Supplier<T> block) {
        var factory = Tx.run(() -> JPA.em().getEntityManagerFactory());
        // A second-level cache hit runs no select, so a per-row load of a cached entity would count nothing.
        factory.getCache().evict(entity);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        assertTrue(stats.isStatisticsEnabled(), "precondition: hibernate.generate_statistics counts each fetch");
        var name = entity.getName();
        long before = stats.getEntityStatistics(name).getFetchCount();
        long loadedBefore = stats.getEntityStatistics(name).getLoadCount();
        var result = block.get();
        return new EntityFetches<>(result, stats.getEntityStatistics(name).getFetchCount() - before,
                stats.getEntityStatistics(name).getLoadCount() - loadedBefore);
    }
}
