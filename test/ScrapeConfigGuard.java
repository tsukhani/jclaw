import services.ConfigService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Capture-and-restore for the runtime config keys a test moves, first written for the scrape suites.
 *
 * <p>{@link ConfigService#set} persists, so an {@code @AfterEach} that writes a hardcoded
 * default leaves the key materialized at a value the test invented rather than at what
 * the install had. A key absent reads its compiled-in default, so restoring a key that
 * was absent means deleting it, not writing today's default back.
 *
 * <p>Capture-and-restore is right only while no other guard moves the same key between this
 * one's capture and its restore, which would leave this one restoring the other's temporary
 * value: the old hardcoded restore was wrong in principle but self-healing, and this is not.
 * One guard per test, restored in its {@code @AfterEach}, keeps the windows apart.
 */
final class ScrapeConfigGuard {

    private final Map<String, String> prior = new LinkedHashMap<>();

    void set(String key, String value) {
        remember(key);
        // No clearCache: set() seeds the cache so a crawl's own threads see the value before this
        // test's transaction commits, and clearing it hands them the uncommitted database instead.
        ConfigService.set(key, value);
    }

    void delete(String key) {
        remember(key);
        ConfigService.delete(key);
    }

    /** Restore every key this guard touched. Safe to call when nothing was touched. */
    void restore() {
        try {
            prior.forEach((key, value) -> {
                if (value == null) {
                    ConfigService.delete(key);
                } else {
                    ConfigService.set(key, value);
                }
            });
        } finally {
            prior.clear();
        }
    }

    private void remember(String key) {
        // containsKey, not computeIfAbsent: an absent key captures as null, which
        // computeIfAbsent would decline to store and then re-capture after the write.
        if (!prior.containsKey(key)) prior.put(key, ConfigService.get(key));
    }
}
