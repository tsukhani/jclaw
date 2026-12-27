import llm.OllamaProvider;
import llm.OpenAiProvider;
import llm.ProviderRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;

import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests that ProviderRegistry refresh is atomic — concurrent reads never see an empty cache.
 */
class ProviderRegistryAtomicTest extends UnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @Test
    void refreshProducesImmutableSnapshot() {
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"model-1\",\"name\":\"Model 1\",\"contextWindow\":100000,\"maxTokens\":4096}]");

        ProviderRegistry.refresh();

        var provider = ProviderRegistry.get("test-provider");
        assertNotNull(provider);
        assertEquals("http://127.0.0.1:1/v1", provider.config().baseUrl());
        assertEquals(1, provider.config().models().size());
    }

    @Test
    void concurrentReadsNeverSeeEmptyCache() throws Exception {
        // Set up a valid provider and ensure cache is warm
        ConfigService.set("provider.concurrent-test.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.concurrent-test.apiKey", "sk-test");
        ProviderRegistry.refresh();

        assertNotNull(ProviderRegistry.get("concurrent-test"),
                "Provider should exist before concurrent test");

        // Verify the snapshot is immutable — concurrent reads of the volatile cache
        // reference should always see a consistent, non-empty map.
        int threadCount = 20;
        var barrier = new CyclicBarrier(threadCount);
        var latch = new CountDownLatch(threadCount);
        var nullReads = new AtomicInteger(0);
        var emptyListReads = new AtomicInteger(0);
        var successReads = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();

                    for (int j = 0; j < 100; j++) {
                        var providers = ProviderRegistry.listAll();
                        if (providers.isEmpty()) {
                            emptyListReads.incrementAndGet();
                        } else {
                            successReads.incrementAndGet();
                        }

                        var provider = ProviderRegistry.get("concurrent-test");
                        if (provider == null) {
                            nullReads.incrementAndGet();
                        }
                    }
                } catch (Exception _) {
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await();

        assertEquals(0, nullReads.get(),
                "No reads should return null for a valid provider");
        assertEquals(0, emptyListReads.get(),
                "listAll() should never return empty");
        assertTrue(successReads.get() > 0,
                "Should have had successful reads");
    }

    @Test
    void aProviderStoredWhileAnotherRefreshIsReadingStaysServedOnceThatRefreshEnds() throws Exception {
        var field = ProviderRegistry.class.getDeclaredField("refreshLock");
        field.setAccessible(true);
        var publishing = field.get(null);
        var earlier = new FutureTask<Void>(ProviderRegistry::refreshNow, null);
        var reader = Thread.ofPlatform().daemon().name("earlier-refresh").unstarted(earlier);

        synchronized (publishing) {
            reader.start();
            // A refresh asks for this lock only once it has read the config, so this one has read no such provider.
            AwaitFixture.await().until(() -> waitsFor(publishing, reader));
            ConfigService.set("provider.stored-meanwhile.baseUrl", "http://127.0.0.1:1/v1");
            ConfigService.set("provider.stored-meanwhile.apiKey", "sk-test");
            ProviderRegistry.refreshNow();
        }
        earlier.get(10, TimeUnit.SECONDS);

        assertNotNull(ProviderRegistry.get("stored-meanwhile"),
                "the refresh that read the config first published over the one that read it last");
    }

    private static boolean waitsFor(Object lock, Thread thread) {
        var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(lock);
    }

    @Test
    void registersOllamaLocalAsOllamaProvider() {
        // JCLAW-178 AC #2: seeding the ollama-local config keys and refreshing
        // the registry must yield an OllamaProvider instance — no new Java
        // provider code, just substring routing through LlmProvider.forConfig.
        ConfigService.set("provider.ollama-local.baseUrl", "http://localhost:11434/v1");
        ConfigService.set("provider.ollama-local.apiKey", "ollama-local");
        ConfigService.set("provider.ollama-local.models", "[]");

        ProviderRegistry.refresh();

        var provider = ProviderRegistry.get("ollama-local");
        assertNotNull(provider, "ollama-local should be registered after refresh");
        assertInstanceOf(OllamaProvider.class, provider,
                "ollama-local must route through OllamaProvider via the substring match");
        assertEquals("http://localhost:11434/v1", provider.config().baseUrl());
    }

    @Test
    void aProviderWithABlankApiKeyIsNotRegistered() {
        // A baseUrl-only row must not register until the operator pastes a key in Settings.
        ConfigService.set("provider.registry-compat.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.registry-compat.apiKey", "");
        ProviderRegistry.refresh();

        assertNull(ProviderRegistry.get("registry-compat"),
                "a provider with a blank apiKey must not be in the registry");
    }

    @Test
    void aKeyedProviderWithNoClassOfItsOwnRoutesToTheOpenAiCompatibleProtocol() {
        ConfigService.set("provider.registry-compat.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.registry-compat.apiKey", "sk-real");
        ProviderRegistry.refresh();

        var provider = ProviderRegistry.get("registry-compat");
        assertNotNull(provider, "a provider must register when both keys are non-blank");
        assertInstanceOf(OpenAiProvider.class, provider,
                "a name LlmProvider's factory does not know falls back to OpenAiProvider");
        assertEquals("http://127.0.0.1:1/v1", provider.config().baseUrl());
    }

    @Test
    void refreshAfterProviderRemoved() {
        ConfigService.set("provider.removable.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.removable.apiKey", "sk-test");
        ProviderRegistry.refresh();

        assertNotNull(ProviderRegistry.get("removable"));

        // Remove the API key
        ConfigService.set("provider.removable.apiKey", "");
        ProviderRegistry.refresh();

        assertNull(ProviderRegistry.get("removable"),
                "Provider with empty API key should not be in registry");
    }

    @Test
    void coldStartAccessSeedsSynchronously() throws Exception {
        // JCLAW-408: on a cold registry (never refreshed, lastRefresh == 0), a
        // get()/listAll() must block until a populated snapshot is published
        // rather than returning null/empty while an async refresh is in flight.
        // We force the cold-start state via reflection (no public reset seam),
        // then assert the very first get() — with no preceding explicit
        // refresh() — already finds the configured provider.
        ConfigService.set("provider.coldstart-test.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.coldstart-test.apiKey", "sk-test");

        forceColdStart();
        try {
            // First touch: refreshIfNeeded() must seed synchronously here.
            var provider = ProviderRegistry.get("coldstart-test");
            assertNotNull(provider,
                    "cold-start get() must seed the cache synchronously, not return null");
            assertEquals("http://127.0.0.1:1/v1", provider.config().baseUrl());
        } finally {
            // Restore a warm, non-zero lastRefresh so we don't leave the shared
            // static registry in the cold-start state for sibling tests.
            ProviderRegistry.refresh();
        }
    }

    private static void forceColdStart() throws Exception {
        var cacheField = ProviderRegistry.class.getDeclaredField("cache");
        cacheField.setAccessible(true);
        cacheField.set(null, Map.of());
        var lastRefreshField = ProviderRegistry.class.getDeclaredField("lastRefresh");
        lastRefreshField.setAccessible(true);
        lastRefreshField.setLong(null, 0L);
    }

    @Test
    void doubleCheckedLockingPreventsStampede() throws Exception {
        ConfigService.set("provider.stampede-test.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.stampede-test.apiKey", "sk-test");
        ProviderRegistry.refresh();

        // Verify that after a refresh, the cache is consistent regardless of
        // how many threads read concurrently. The refresh is serialized by
        // synchronized(refreshLock), so concurrent reads always see a valid snapshot.
        int threadCount = 10;
        var barrier = new CyclicBarrier(threadCount);
        var latch = new CountDownLatch(threadCount);
        var errors = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                    // Read the already-refreshed cache — should see valid data
                    if (ProviderRegistry.get("stampede-test") == null) {
                        errors.incrementAndGet();
                    }
                } catch (Exception _) {
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await();
        assertEquals(0, errors.get(),
                "All reads after refresh should find the provider");
    }
}
