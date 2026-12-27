import agents.DangerousActionGate;
import channels.TelegramSettings;
import jakarta.persistence.EntityManager;
import jobs.DefaultConfigJob;
import jobs.EventLogCleanupJob;
import llm.ProviderRegistry;
import memory.JpaMemoryStore;
import memory.MemoryAutoCapture;
import memory.MemoryClusters;
import memory.MemoryReranker;
import models.Agent;
import models.Config;
import org.hibernate.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import services.decision.DecisionSettings;
import services.decision.OllamaDecision;
import services.telemetry.OtelConfig;
import services.voice.VoiceSettings;
import tools.DocumentsTool;
import tools.SubagentSpawnTool;
import tools.jev.JevSettings;
import tools.scrape.WebScrapeSettings;
import utils.CredentialCipher;
import utils.HttpFactories;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

class ConfigServiceTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @Test
    void theBrowserEngineIsPlaywrightOrJev() {
        // JCLAW-1274: an engine the tool does not know would read as Playwright without a word.
        var rejected = ConfigService.setWithSideEffects(JevSettings.ENGINE, "foo");
        assertNotNull(rejected, "an unknown engine must be refused at the write");
        assertTrue(rejected.contains("playwright") && rejected.contains("jev"), rejected);
        assertNotEquals("foo", ConfigService.get(JevSettings.ENGINE), "a refused value is not saved");

        for (var other : new String[] {"browser.jev.model", DecisionSettings.LEGACY_API_KEY}) {
            var unknownKey = ConfigService.setWithSideEffects(other, "jev-latest");
            assertNotNull(unknownKey, "no browser.* key other than the engine exists: " + other);
            assertNull(ConfigService.get(other));
        }

        assertNull(JevSettings.rejectionFor(JevSettings.ENGINE, "playwright"));
        assertNull(JevSettings.rejectionFor(JevSettings.ENGINE, "jev"));
        // The panel's radios compare the stored value exactly, so a padded engine is refused, not trimmed.
        assertNotNull(JevSettings.rejectionFor(JevSettings.ENGINE, " jev"));
        assertNotNull(JevSettings.rejectionFor(JevSettings.ENGINE, "JEV"));
    }

    @Test
    void theJevProviderNameIsReservedForTheRoutersClassifier() {
        // JCLAW-1300: router.classifier.provider=jev names TypeSafe's judge, so no LLM provider may take it.
        for (var key : new String[] {"provider.jev.baseUrl", "provider.jev.apiKey", "provider.jev.models"}) {
            var rejected = ConfigService.setWithSideEffects(key, "x");
            assertNotNull(rejected, key);
            assertTrue(rejected.contains("reserved"), rejected);
            assertNull(ConfigService.get(key), "a refused value is not saved");
        }
    }

    @Test
    void aSecretsMaskReadBackIsRefusedInsteadOfSavedOverIt() {
        // JCLAW-1330: saving what a read returned would replace the key with its mask.
        var key = "search.exa.apiKey";
        assertNull(ConfigService.setWithSideEffects(key, "sk-real-key-123"));
        var rejected = ConfigService.setWithSideEffects(key, ConfigService.maskValue(key, "sk-real-key-123"));
        assertNotNull(rejected, "the mask must be refused at the write");
        assertTrue(rejected.contains(key), rejected);
        assertEquals("sk-real-key-123", ConfigService.get(key), "the secret survives");
        assertEquals("That is the saved value's mask, not a new value. Enter the whole new value, or leave "
                + "search.exa.apiKey unchanged.", ConfigService.setWithSideEffects(key, "sk-r****"),
                "a mask read while it still carried four characters is refused as well");
        assertEquals("sk-real-key-123", ConfigService.get(key));
        assertNull(ConfigService.setWithSideEffects("jclaw1330.note", "a****"), "only a secret's mask is refused");
    }

    @Test
    void anyOtherDecisionProviderSettingIsRefused() {
        // JCLAW-1302: consumer settings stay with their consumers, so any other decision.* key is refused.
        assertTrue(ConfigService.isSensitive(DecisionSettings.API_KEY), "the JEV key is masked on every read");
        var rejected = ConfigService.setWithSideEffects("decision.jev.timeoutSeconds", "3");
        assertNotNull(rejected);
        assertTrue(rejected.contains(DecisionSettings.API_KEY), rejected);
        assertNull(ConfigService.get("decision.jev.timeoutSeconds"), "a refused value is not saved");
    }

    @Test
    void theStoredJevKeyMovesToDecisionProvidersOnBoot() throws Exception {
        // JCLAW-1302.
        var job = new DefaultConfigJob();
        var renameMovedKeys = DefaultConfigJob.class.getDeclaredMethod("renameMovedKeys");
        renameMovedKeys.setAccessible(true);
        try {
            ConfigService.set(DecisionSettings.LEGACY_API_KEY, "ts-stored");
            renameMovedKeys.invoke(job);
            assertEquals("ts-stored", DecisionSettings.apiKey(), "the key needs no re-entering");
            Tx.run(() -> assertNull(Config.findByKey(DecisionSettings.LEGACY_API_KEY), "the old row is gone"));
        } finally {
            ConfigService.delete(DecisionSettings.LEGACY_API_KEY);
            ConfigService.delete(DecisionSettings.API_KEY);
        }

        // A key already under the new name is kept, and the old row still goes; stand-in keys, same helper.
        var rename = DefaultConfigJob.class.getDeclaredMethod("renameKeyIfPresent", String.class, String.class);
        rename.setAccessible(true);
        var legacy = "cfgtest1302.browser.apiKey";
        var current = "cfgtest1302.decision.apiKey";
        ConfigService.set(current, "ts-stored");
        ConfigService.set(legacy, "ts-stale");
        rename.invoke(job, legacy, current);
        assertEquals("ts-stored", ConfigService.get(current));
        Tx.run(() -> assertNull(Config.findByKey(legacy)));
    }

    @Test
    void theRetiredModelSelectionsAreDeletedOnBoot() throws Exception {
        // JF-135: the Model Router offers every decision model, so the selections the cards ticked are gone.
        var retired = new String[] {"decision.ollama.models", "decision.laya.models", "decision.baseten.models"};
        var renameMovedKeys = DefaultConfigJob.class.getDeclaredMethod("renameMovedKeys");
        renameMovedKeys.setAccessible(true);
        for (var key : retired) ConfigService.set(key, "[\"english\"]");
        renameMovedKeys.invoke(new DefaultConfigJob());
        for (var key : retired) {
            Tx.run(() -> assertNull(Config.findByKey(key), key));
            assertNull(ConfigService.get(key), key);
        }
    }

    @Test
    void aRetiredRowIsDeletedAtBootAndARowTheCodeReadsStays() {
        var kept = "printer.default.option.jf440-media";
        ConfigService.set("chat.compaction.onToolRound", "false");
        ConfigService.set("transcription.language", "en");
        ConfigService.set(kept, "iso_a4_210x297mm");

        DefaultConfigJob.deleteRetiredKeys();

        for (var key : new String[] {"chat.compaction.onToolRound", "transcription.language"}) {
            Tx.run(() -> assertNull(Config.findByKey(key), key));
            assertNull(ConfigService.get(key), key);
        }
        assertEquals("iso_a4_210x297mm", ConfigService.get(kept));
        DefaultConfigJob.deleteRetiredKeys();
        assertEquals("iso_a4_210x297mm", ConfigService.get(kept), "a second boot deletes nothing more");
        ConfigService.delete(kept);
    }

    @Test
    void aSavedTokenCoalescingSizeIsDeletedAtBoot() {
        var key = "chat.stream.token_coalesce_chars";
        ConfigService.set(key, "16");
        try {
            DefaultConfigJob.deleteRetiredKeys();

            Tx.run(() -> assertNull(Config.findByKey(key)));
            assertNull(ConfigService.get(key));
        } finally {
            ConfigService.delete(key);
        }
    }

    @Test
    void theOutsideTextBackfillMarkerIsDeletedAtBootWhateverItHolds() {
        // "true" is what the backfill wrote; "skipped" is what an install used to step past it (JF-892).
        var key = "conversation.outsideTextBackfillApplied";
        for (var value : new String[] {"true", "skipped"}) {
            ConfigService.set(key, value);
            try {
                DefaultConfigJob.deleteRetiredKeys();

                Tx.run(() -> assertNull(Config.findByKey(key), value));
                assertNull(ConfigService.get(key), value);
            } finally {
                ConfigService.delete(key);
            }
        }
    }

    @Test
    void theOllamaDecisionAddressIsScreenedLikeAProviderUrl() {
        // JCLAW-1336.
        var key = OllamaDecision.BASE_URL_KEY;
        for (var ok : new String[] {"", "http://localhost:11434", "http://127.0.0.1:11434", "http://192.168.1.20:11434",
                "http://10.0.0.5:11434/", "http://ollama.local:11434"}) {
            assertNull(DecisionSettings.rejectionFor(key, ok), () -> "refused " + ok);
        }
        for (var bad : new String[] {"http://169.254.169.254", "http://169.254.169.254:11434", "http://0.0.0.0:11434",
                "http://224.0.0.1:11434", "file:///etc/passwd"}) {
            assertNotNull(DecisionSettings.rejectionFor(key, bad), () -> "accepted " + bad);
        }
        assertNotNull(ConfigService.setWithSideEffects(key, "http://169.254.169.254"), "refused through the write path");
        assertNull(ConfigService.get(key), "a refused value is not saved");
    }

    @Test
    void theOllamaDecisionKeepAliveIsAnOllamaDuration() {
        var key = OllamaDecision.KEEP_ALIVE_KEY;
        for (var ok : new String[] {"", "-1", "0", "30s", "5m", "1h", "90m", "1.5h", "0s", " 30m "}) {
            assertNull(DecisionSettings.rejectionFor(key, ok), () -> "refused " + ok);
        }
        for (var bad : new String[] {"-2", "1", "300", "5", "-1m", "5d", "5 m", "m", "1.m", "forever", "5M", "1h30m"}) {
            var rejected = DecisionSettings.rejectionFor(key, bad);
            assertNotNull(rejected, () -> "accepted " + bad);
            assertTrue(rejected.contains(key), rejected);
        }
        assertNotNull(ConfigService.setWithSideEffects(key, "forever"), "refused through the write path");
        assertNull(ConfigService.get(key), "a refused value is not saved");
    }

    @Test
    void theOllamaDecisionProviderNameIsReservedForTheRoutersClassifier() {
        for (var key : new String[] {"provider.ollama-decision.baseUrl", "provider.ollama-decision.apiKey"}) {
            var rejected = ConfigService.setWithSideEffects(key, "x");
            assertNotNull(rejected, key);
            assertTrue(rejected.contains("reserved"), rejected);
            assertNull(ConfigService.get(key), "a refused value is not saved");
        }
    }

    @Test
    void theJevKeyMustSurviveAnAuthorizationHeader() {
        assertNull(DecisionSettings.rejectionFor(DecisionSettings.API_KEY, "ts-anything_1.2/3+4="));
        assertNull(DecisionSettings.rejectionFor(DecisionSettings.API_KEY, ""), "a blank key clears it");
        for (var bad : new String[] {"ts key", " ts-key", "ts-key\n", "ts\tkey", "ts-kéy", "ts-key\u0000"}) {
            var rejected = DecisionSettings.rejectionFor(DecisionSettings.API_KEY, bad);
            assertNotNull(rejected, "refused: " + bad.replace("\n", "\\n"));
            assertFalse(rejected.contains(bad), "the refusal does not echo the key");
        }
    }

    @Test
    void acpModelProviderMustNameAConfiguredProvider() {
        // POST /api/config reaches this key directly; a typo would otherwise surface only as a
        // refused acp spawn much later.
        var key = SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY;
        var rejected = ConfigService.setWithSideEffects(key, "no-such-provider");
        assertNotNull(rejected, "an unconfigured provider name must be refused at the write");
        assertTrue(rejected.contains("no-such-provider") && rejected.contains(key), rejected);

        // The registry lists a provider only once both its baseUrl and apiKey are set.
        ConfigService.set("provider.acp-cfg-prov.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.acp-cfg-prov.apiKey", "k");
        ProviderRegistry.refresh();
        assertNull(ConfigService.setWithSideEffects(key, "acp-cfg-prov"),
                "a configured provider name is accepted");
        assertNull(ConfigService.setWithSideEffects(key, ""), "clearing the key is always accepted");
    }

    @Test
    void setAndGet() {
        ConfigService.set("test.key", "test-value");
        assertEquals("test-value", ConfigService.get("test.key"));
    }

    @Test
    void getWithDefault() {
        assertEquals("fallback", ConfigService.get("missing.key", "fallback"));
    }

    @Test
    void getReturnsNullForMissing() {
        assertNull(ConfigService.get("nonexistent"));
    }

    // --- getLong: parses / defaults with the same semantics as getInt ---

    @Test
    void getLongParsesStoredValue() {
        // A value beyond int range proves it's a genuine long parse, not getInt.
        ConfigService.set("some.long", "5000000000");
        assertEquals(5_000_000_000L, ConfigService.getLong("some.long", -1L));
    }

    @Test
    void getLongReturnsDefaultForMissing() {
        assertEquals(3_600_000L, ConfigService.getLong("no.such.long", 3_600_000L));
    }

    @Test
    void getLongReturnsDefaultForNonNumeric() {
        ConfigService.set("bad.long", "not-a-number");
        assertEquals(7L, ConfigService.getLong("bad.long", 7L));
    }

    // --- getDouble: rejects the non-finite values parseDouble accepts (JCLAW-1016) ---

    @Test
    void parseDoubleAcceptsTheNonFiniteLiterals() {
        // Pinned so the next reader does not re-derive why getDouble's catch was insufficient:
        // these three parse successfully, so a NumberFormatException arm can never reject them.
        assertEquals(Double.NaN, Double.parseDouble("NaN"));
        assertEquals(Double.POSITIVE_INFINITY, Double.parseDouble("Infinity"));
        assertEquals(Double.NEGATIVE_INFINITY, Double.parseDouble("-Infinity"));
    }

    @Test
    void getDoubleReturnsDefaultForNonFiniteValues() {
        for (var stored : new String[] {"NaN", "Infinity", "-Infinity", "  NaN  "}) {
            ConfigService.set("some.double", stored);
            assertEquals(0.25, ConfigService.getDouble("some.double", 0.25),
                    "a stored '" + stored + "' must not reach the caller as a non-finite double");
        }
    }

    @Test
    void getDoubleStillParsesFiniteValues() {
        // The guard must reject non-finite values, not every value.
        ConfigService.set("some.double", "0.62");
        assertEquals(0.62, ConfigService.getDouble("some.double", -1.0));
        ConfigService.set("some.double", "-1.0");
        assertEquals(-1.0, ConfigService.getDouble("some.double", 99.0));
    }

    @Test
    void getDoubleReturnsDefaultForNonNumeric() {
        ConfigService.set("bad.double", "not-a-number");
        assertEquals(0.5, ConfigService.getDouble("bad.double", 0.5));
    }

    @Test
    void setOverwrites() {
        ConfigService.set("key", "v1");
        ConfigService.set("key", "v2");
        assertEquals("v2", ConfigService.get("key"));
    }

    // --- JCLAW-782: setIfAbsent is the atomic first-writer-wins primitive behind
    // the unauthenticated /api/auth/setup bootstrap. Unlike set() (last-writer-wins
    // via upsert), it inserts only when the key is absent so a check-then-write race
    // can't land two credentials. ---

    @Test
    void setIfAbsentInsertsWhenAbsentThenReportsPresent() {
        assertTrue(ConfigService.setIfAbsent("boot.key", "first"),
                "first setIfAbsent on an absent key must insert and return true");
        assertEquals("first", ConfigService.get("boot.key"));
        // A second attempt must NOT overwrite (contrast with set()'s last-writer-wins).
        assertFalse(ConfigService.setIfAbsent("boot.key", "second"),
                "setIfAbsent on a present key must return false");
        // Only the inserting call seeds the cache, so a cached get() would read "first" over a rewritten row.
        ConfigService.clearCache();
        assertEquals("first", ConfigService.get("boot.key"),
                "setIfAbsent must never overwrite an existing value");
    }

    @Test
    void setIfAbsentIsAtomicUnderConcurrentInserts() throws InterruptedException {
        // Two threads race to bootstrap the same key from fresh, each in its own
        // committed transaction (the seedPassword cross-thread pattern). The
        // config_key unique constraint must arbitrate so exactly one insert wins;
        // the loser trips the constraint and returns false, never overwriting.
        var key = "race.setifabsent";
        var barrier = new CyclicBarrier(2);
        var results = new ConcurrentLinkedQueue<Boolean>();
        var err = new AtomicReference<Throwable>();

        Runnable attempt = () -> {
            try {
                barrier.await(); // align both threads on the starting line
                results.add(ConfigService.setIfAbsent(key, "v-" + Thread.currentThread().threadId()));
            } catch (Throwable ex) { err.set(ex); }
        };
        var t1 = Thread.ofVirtual().start(attempt);
        var t2 = Thread.ofVirtual().start(attempt);
        t1.join();
        t2.join();

        if (err.get() != null) throw new RuntimeException(err.get());
        assertEquals(2, results.size(), "both attempts must complete");
        long wins = results.stream().filter(Boolean::booleanValue).count();
        assertEquals(1, wins, "exactly one concurrent setIfAbsent must win");
        var stored = ConfigService.get(key);
        assertNotNull(stored, "the winning insert must persist");
        assertTrue(stored.startsWith("v-"), "the persisted value must be a winner's, not absent: " + stored);
    }

    @Test
    void deleteRemovesEntry() {
        ConfigService.set("to-delete", "value");
        assertNotNull(ConfigService.get("to-delete"));
        ConfigService.delete("to-delete");
        assertNull(ConfigService.get("to-delete"));
    }

    @Test
    void listAllReturnsAll() {
        ConfigService.set("a", "1");
        ConfigService.set("b", "2");
        var all = ConfigService.listAll();
        assertEquals(2, all.size());
    }

    @Test
    void entriesUnderReturnsOnlyTheRowsWhoseKeysStartWithThePrefixThoughItHoldsAWildcard() {
        ConfigService.set("under_test.a", "1");
        ConfigService.set("under_test.b.c", "2");
        ConfigService.set("underXtest.d", "3");
        ConfigService.set("under_test", "4");

        var under = ConfigService.entriesUnder("under_test.").stream()
                .map(e -> e.key() + "=" + e.value()).sorted().toList();

        assertEquals(List.of("under_test.a=1", "under_test.b.c=2"), under);
        assertEquals(List.of(), ConfigService.entriesUnder("nothing-under."));
    }

    @Test
    void isSensitiveDetectsKeys() {
        assertTrue(ConfigService.isSensitive("provider.openrouter.apiKey"));
        assertTrue(ConfigService.isSensitive("jclaw.admin.password"));
        assertTrue(ConfigService.isSensitive("slack.signing.secret"));
        assertTrue(ConfigService.isSensitive("telegram.bot.token"));
        assertFalse(ConfigService.isSensitive("provider.openrouter.baseUrl"));
        assertFalse(ConfigService.isSensitive("jclaw.workspace.path"));
    }

    @Test
    void everyCredentialStaysSensitiveAndNamesThatMerelyContainAWordDoNot() {
        // JCLAW-1332: the frontend's utils/secrets.ts test carries the same two lists.
        for (var key : new String[] {
                "provider.openrouter.apiKey", "search.exa.apiKey", "scanner.malwarebazaar.authKey",
                "scanner.virustotal.apiKey", "imagegen.local.hfToken", "diarize.hfToken", DecisionSettings.API_KEY,
                WebScrapeSettings.PROXY_PASSWORD, OtelConfig.KEY_SECRET_HEADERS, "jclaw.skills.catalog.github.token",
                "http.proxyPassword", "auth.internal.apiToken", "application.secret", "certificate.password",
                "OPENAI_API_KEY", "GITHUB_TOKEN", "AWS_SECRET_ACCESS_KEY", "API_KEYS", "webhookSecret"}) {
            assertTrue(ConfigService.isSensitive(key), key);
        }
        for (var key : new String[] {
                "telegram.keyboardScope", "tools.maskTokenShapes", "chat.compactionReserveTokens",
                "memory.autocapture.maxTokens", "auth.password.breach-check.enabled", "certificate.key.file",
                "web_scrape.proxy.username", "TOKENIZERS_PARALLELISM", "NODE_ENV", ""}) {
            assertFalse(ConfigService.isSensitive(key), key);
        }
    }

    @Test
    void aSettingThatOnlyLooksLikeASecretReadsBackUnmasked() {
        assertEquals("group", ConfigService.maskValue("telegram.keyboardScope", "group"));
        assertEquals("15000", ConfigService.maskValue("chat.compactionReserveTokens", "15000"));
        assertNull(ConfigService.setWithSideEffects("jclaw1332.maxTokens", "24****"),
                "a value that ends like a mask is only refused for a secret");
    }

    @Test
    void aMaskedSecretShowsNoneOfItsCharacters() {
        assertEquals("****", ConfigService.maskValue("apiKey", "sk-test-123"));
        assertEquals("****", ConfigService.maskValue("apiKey", "abcd"), "a short secret is not shown whole");
        assertEquals("****", ConfigService.maskValue("apiKey", "a"));
        assertEquals("", ConfigService.maskValue("apiKey", ""), "an unset secret reads as unset");
        assertNull(ConfigService.maskValue("apiKey", null));
        assertEquals("https://openrouter.ai/api/v1",
                ConfigService.maskValue("baseUrl", "https://openrouter.ai/api/v1"));
    }

    // --- setWithSideEffects: app.timezone IANA validation ---

    @Test
    void setWithSideEffectsRejectsInvalidAppTimezone() {
        // A typo'd zone must be rejected at the write boundary so the system
        // prompt never injects a bad zone (the resolver would silently fall
        // back to the server default, hiding the operator's mistake).
        var error = ConfigService.setWithSideEffects("app.timezone", "Not/A/Zone");
        assertNotNull(error, "invalid IANA zone must be rejected");
        assertTrue(error.toLowerCase().contains("timezone"),
                "error must explain the timezone rejection: " + error);
        // The rejected value must NOT be persisted.
        assertNull(ConfigService.get("app.timezone"));
    }

    @Test
    void setWithSideEffectsAcceptsValidAppTimezone() {
        var error = ConfigService.setWithSideEffects("app.timezone", "Asia/Kuala_Lumpur");
        assertNull(error, "a valid IANA zone must be accepted");
        assertEquals("Asia/Kuala_Lumpur", ConfigService.get("app.timezone"));
    }

    // --- setWithSideEffects: memory providers must stay on this machine ---

    @Test
    void setWithSideEffectsRejectsANonLocalRerankProvider() {
        // Reranking renders the candidate memories into its prompt, so whatever serves it
        // sees memory text — the same exposure that restricts embeddings (JCLAW-939).
        // Enforced here and not only in the Settings picker, because the key is reachable
        // through POST /api/config directly.
        var error = ConfigService.setWithSideEffects(MemoryReranker.KEY_PROVIDER, "openrouter");
        assertNotNull(error, "a non-local rerank provider must be rejected");
        assertTrue(error.contains("reranking"),
                "the error must name the feature it is protecting: " + error);
        assertNull(ConfigService.get(MemoryReranker.KEY_PROVIDER),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsAcceptsBlankRerankProviderAsTheOffSwitch() {
        // Clearing the provider is how an operator turns the reranker back off without
        // hunting for the enabled flag; a blank must not trip the locality guard.
        assertNull(ConfigService.setWithSideEffects(MemoryReranker.KEY_PROVIDER, ""));
    }

    // --- setWithSideEffects: recall knobs that poison ranking (JCLAW-970) ---

    @Test
    void setWithSideEffectsRejectsNegativeRrfK() {
        // k = -1 makes RRF's first term 1.0/0 = Infinity; top-normalization then hands the
        // best hit NaN and everything else 0.0, pinning one memory above every other.
        var error = ConfigService.setWithSideEffects(JpaMemoryStore.KEY_RRF_K, "-1");
        assertNotNull(error, "a negative rrfK must be rejected");
        assertNull(ConfigService.get(JpaMemoryStore.KEY_RRF_K),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsAcceptsAValidRrfK() {
        assertNull(ConfigService.setWithSideEffects(JpaMemoryStore.KEY_RRF_K, "5"));
        assertEquals("5", ConfigService.get(JpaMemoryStore.KEY_RRF_K));
    }

    @Test
    void setWithSideEffectsRejectsNonFiniteMinCosine() {
        // getDouble refuses non-finite values since JCLAW-1016, so this guard is not the last
        // line of defense — it is what turns a silent fallback into an error the operator sees.
        var error = ConfigService.setWithSideEffects(
                JpaMemoryStore.KEY_RECALL_MIN_COSINE, "NaN");
        assertNotNull(error, "a NaN minCosine must be rejected");
        assertNull(ConfigService.get(JpaMemoryStore.KEY_RECALL_MIN_COSINE),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsRejectsAnOutOfRangeMinCosine() {
        // It is a cosine, so anything outside [-1, 1] can never be met by a real hit —
        // 1.5 would disable the vector leg just as silently as NaN.
        assertNotNull(ConfigService.setWithSideEffects(
                JpaMemoryStore.KEY_RECALL_MIN_COSINE, "1.5"));
    }

    @Test
    void setWithSideEffectsAcceptsAValidMinCosine() {
        assertNull(ConfigService.setWithSideEffects(
                JpaMemoryStore.KEY_RECALL_MIN_COSINE, "0.6"));
        assertEquals("0.6", ConfigService.get(JpaMemoryStore.KEY_RECALL_MIN_COSINE));
    }

    @Test
    void aClusterSizeMustBeAWholeNumberOfAtLeastOne() {
        var refused = "memory.recall.clusterMax must be a whole number of memories, at least 1.";
        assertNull(ConfigService.rejectionFor(MemoryClusters.CLUSTER_MAX_KEY, "1"));
        assertEquals(refused, ConfigService.rejectionFor(MemoryClusters.CLUSTER_MAX_KEY, "0"));
        assertEquals(refused, ConfigService.rejectionFor(MemoryClusters.CLUSTER_MAX_KEY, "2.5"));
        assertEquals(refused, ConfigService.rejectionFor(MemoryClusters.CLUSTER_MAX_KEY, "ten"));
    }

    @Test
    void aShortlistOverlapMustBeAboveZeroAndAtMostOne() {
        var key = MemoryAutoCapture.SHORTLIST_CONTAINMENT_KEY;
        var refused = "memory.consolidation.shortlist.minContainment must be a number above 0 and at most 1.";
        assertNull(ConfigService.rejectionFor(key, "1"));
        assertNull(ConfigService.rejectionFor(key, "0.01"));
        assertEquals(refused, ConfigService.rejectionFor(key, "1.01"));
        assertEquals(refused, ConfigService.rejectionFor(key, "0"));
        assertEquals(refused, ConfigService.rejectionFor(key, "NaN"));
        assertEquals(refused, ConfigService.rejectionFor(key, "a third"));
    }

    // --- setWithSideEffects: settings moved out of application.conf ---

    @Test
    void setWithSideEffectsRejectsOcrTuningTesseractCannotUse() {
        assertNotNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_LANGUAGES, "eng fra"));
        assertNotNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_TIMEOUT, "0"));
        assertNotNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_PDF_STRATEGY, "sometimes"));
        assertNull(ConfigService.get(DocumentsTool.KEY_OCR_PDF_STRATEGY),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsAcceptsOcrTuning() {
        // The defaults: the document-reading classes its JVM runs after this one read these keys.
        assertNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_LANGUAGES, "eng"));
        assertNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_TIMEOUT, "60"));
        assertNull(ConfigService.setWithSideEffects(DocumentsTool.KEY_OCR_PDF_STRATEGY, "auto"));
    }

    @Test
    void setWithSideEffectsRejectsARetentionThatWouldEmptyTheEventLog() {
        assertNotNull(ConfigService.setWithSideEffects(EventLogCleanupJob.CONFIG_KEY, "0"));
        assertNull(ConfigService.setWithSideEffects(EventLogCleanupJob.CONFIG_KEY, "30"));
    }

    @Test
    void setWithSideEffectsRejectsANegativeTaskTimeLimit() {
        assertNotNull(ConfigService.setWithSideEffects("tasks.fireMaxDurationSeconds", "-1"));
        assertNull(ConfigService.setWithSideEffects("tasks.fireMaxDurationSeconds", "600"));
    }

    @Test
    void primaryProviderMustBeConfiguredAndReordersTheRegistryOnSave() {
        var key = ProviderRegistry.PRIMARY_PROVIDER_KEY;
        assertNotNull(ConfigService.setWithSideEffects(key, "no-such-provider"));

        // "zz-" sorts last, so only the pin can put this provider first.
        ConfigService.set("provider.zz-primary-pin.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.zz-primary-pin.apiKey", "k");
        ProviderRegistry.refresh();
        try {
            assertNull(ConfigService.setWithSideEffects(key, "zz-primary-pin"));
            var primary = ProviderRegistry.getPrimary();
            assertNotNull(primary);
            assertEquals("zz-primary-pin", primary.config().name(),
                    "the save must reorder the registry without waiting for its refresh interval");
        } finally {
            assertNull(ConfigService.setWithSideEffects(key, ""));
        }
    }

    @Test
    void setWithSideEffectsRoutesVoiceKeysThroughTheirRules() {
        // The rules themselves are pinned in VoiceSettingsTest.
        assertNotNull(ConfigService.setWithSideEffects(VoiceSettings.MAX_RUN_ON_CHARS, "0"));
        assertNull(ConfigService.get(VoiceSettings.MAX_RUN_ON_CHARS),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsRejectsAnApprovalTimeoutBelowOneSecond() {
        assertNotNull(ConfigService.setWithSideEffects(DangerousActionGate.APPROVAL_TIMEOUT_KEY, "0"));
        assertNull(ConfigService.get(DangerousActionGate.APPROVAL_TIMEOUT_KEY),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsRoutesTelegramKeysThroughTheirRules() {
        // The rules themselves are pinned in TelegramSettingsTest.
        assertNotNull(ConfigService.setWithSideEffects(TelegramSettings.KEYBOARD_SCOPE, "everywhere"));
        assertNull(ConfigService.get(TelegramSettings.KEYBOARD_SCOPE),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsRoutesBreakerKeysThroughTheirBounds() {
        // The bounds themselves are pinned in LlmBreakerTest.
        assertNotNull(ConfigService.setWithSideEffects("llm.breaker.window", "0"));
        assertNull(ConfigService.get("llm.breaker.window"), "the rejected value must not be persisted");
    }

    // --- setWithSideEffects: web_scrape settings (rules pinned in WebScrapeSettingsTest) ---

    @Test
    void setWithSideEffectsRejectsAPageLimitBelowOne() {
        assertNotNull(ConfigService.setWithSideEffects(WebScrapeSettings.MAX_PAGES, "0"));
        assertNull(ConfigService.get(WebScrapeSettings.MAX_PAGES),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsRejectsANegativeDepthLimit() {
        assertNotNull(ConfigService.setWithSideEffects(WebScrapeSettings.MAX_DEPTH, "-1"));
        assertNull(ConfigService.get(WebScrapeSettings.MAX_DEPTH),
                "the rejected value must not be persisted");
    }

    @Test
    void setWithSideEffectsAcceptsValidCrawlLimits() {
        // The tool defaults: the scrape test classes its JVM runs after this one read these keys.
        assertNull(ConfigService.setWithSideEffects(WebScrapeSettings.MAX_PAGES, "25"));
        assertNull(ConfigService.setWithSideEffects(WebScrapeSettings.MAX_DEPTH, "2"));
        assertEquals("25", ConfigService.get(WebScrapeSettings.MAX_PAGES));
        assertEquals("2", ConfigService.get(WebScrapeSettings.MAX_DEPTH));
    }

    // --- setWithSideEffects: the privilege-guard path ---

    @Test
    void setWithSideEffectsRejectsShellBypassForNonMainAgent() {
        // Security-critical: shell bypass / global path privileges are only
        // legal for the main agent. A custom agent attempting to flip them
        // must be rejected BEFORE the set lands in the DB.
        var custom = AgentService.create("not-main", "openrouter", "gpt-4.1");
        assertFalse(custom.isMain(), "precondition: custom agent is not main");

        var error = ConfigService.setWithSideEffects(
                "agent.not-main.shell.bypassAllowlist", "true");
        assertNotNull(error, "non-main agent must be rejected with an error string");
        assertTrue(error.toLowerCase().contains("main"),
                "error must mention the main-agent restriction");

        // Critical invariant: the rejected value must NOT be persisted.
        assertNull(ConfigService.get("agent.not-main.shell.bypassAllowlist"));
    }

    @Test
    void setWithSideEffectsRejectsAllowGlobalPathsForNonMainAgent() {
        AgentService.create("helper", "openrouter", "gpt-4.1");
        var error = ConfigService.setWithSideEffects(
                "agent.helper.shell.allowGlobalPaths", "true");
        assertNotNull(error);
        assertNull(ConfigService.get("agent.helper.shell.allowGlobalPaths"));
    }

    @Test
    void setWithSideEffectsAcceptsShellPrivilegeForMainAgent() {
        // Seed main agent via direct construction — AgentService.create rejects
        // "main" by convention, but the router identifies it by name so it
        // must exist under that name for the privilege check to pass.
        var main = new Agent();
        main.name = Agent.MAIN_AGENT_NAME;
        main.modelProvider = "openrouter";
        main.modelId = "gpt-4.1";
        main.save();

        var error = ConfigService.setWithSideEffects(
                "agent." + Agent.MAIN_AGENT_NAME + ".shell.bypassAllowlist", "true");
        assertNull(error, "main agent must be allowed");
        assertEquals("true", ConfigService.get(
                "agent." + Agent.MAIN_AGENT_NAME + ".shell.bypassAllowlist"));
    }

    @Test
    void deleteEvictsCacheSoSubsequentGetReturnsNull() {
        // After delete, the in-memory cache entry must be removed or invalidated
        // so the next get() either returns null (if the caller knows to avoid
        // defaults) or forces a DB round-trip that also returns null.
        ConfigService.set("evict.me", "present");
        assertEquals("present", ConfigService.get("evict.me"));

        ConfigService.delete("evict.me");
        assertNull(ConfigService.get("evict.me"),
                "cache must not serve a stale value after delete");
    }

    // --- setWithSideEffects: ollama-cloud LLM key → ollama search key linkage ---

    @Test
    void setWithSideEffectsMirrorsOllamaCloudKeyToSearchWhenSearchKeyEmpty() {
        // Fresh state: no search.ollama.apiKey set. Operator sets the LLM key
        // via Settings — both providers hit the same Ollama account, so the
        // search key should auto-populate AND the search provider should flip
        // enabled=true. Saves the operator a redundant paste.
        assertNull(ConfigService.get("search.ollama.apiKey"));

        var error = ConfigService.setWithSideEffects(
                "provider.ollama-cloud.apiKey", "sk-ollama-abc");
        assertNull(error);

        assertEquals("sk-ollama-abc", ConfigService.get("provider.ollama-cloud.apiKey"));
        assertEquals("sk-ollama-abc", ConfigService.get("search.ollama.apiKey"),
                "search key must be auto-populated from the LLM key");
        assertEquals("true", ConfigService.get("search.ollama.enabled"),
                "web search must be enabled when the search key is auto-populated");
    }

    @Test
    void setWithSideEffectsLeavesExistingSearchKeyAlone() {
        // The "set once, owned by you" rule: once the operator has explicitly
        // set search.ollama.apiKey, a later rotation of the LLM key must NOT
        // overwrite it. Search-key independence is preserved.
        ConfigService.set("search.ollama.apiKey", "operator-set-key");
        ConfigService.set("search.ollama.enabled", "false");

        var error = ConfigService.setWithSideEffects(
                "provider.ollama-cloud.apiKey", "sk-ollama-xyz");
        assertNull(error);

        assertEquals("operator-set-key", ConfigService.get("search.ollama.apiKey"),
                "operator-set search key must not be overwritten");
        assertEquals("false", ConfigService.get("search.ollama.enabled"),
                "operator-set enabled flag must not be flipped");
    }

    @Test
    void setWithSideEffectsDoesNotMirrorBlankLlmKey() {
        // Clearing the LLM key (operator pastes empty / removes credentials)
        // must not mirror the empty value into the search key — that would
        // silently break a working search-only setup. The mirror is a
        // strictly-additive convenience.
        var error = ConfigService.setWithSideEffects(
                "provider.ollama-cloud.apiKey", "");
        assertNull(error);

        assertNull(ConfigService.get("search.ollama.apiKey"),
                "blank LLM key must not propagate to the search key");
        assertNull(ConfigService.get("search.ollama.enabled"),
                "blank LLM key must not enable the search provider");
    }

    @Test
    void theOllamaCloudKeyFillsTheEmptySearchKeyEveryInstallIsSeededWith() {
        // What DefaultConfigJob seeds on every install.
        ConfigService.set("search.ollama.apiKey", "");
        ConfigService.set("search.ollama.enabled", "false");

        assertNull(ConfigService.setWithSideEffects("provider.ollama-cloud.apiKey", "sk-ollama-abc"));

        assertEquals("sk-ollama-abc", ConfigService.get("search.ollama.apiKey"));
        assertEquals("true", ConfigService.get("search.ollama.enabled"));
    }

    @Test
    void theOllamaCloudKeyLeavesASearchKeyThatWillNotDecryptAlone() {
        var foreign = CredentialCipher.of("jf1161-some-other-secret", null)
                .encrypt("config.search.ollama.apiKey", "sk-old");
        Tx.run(() -> Config.upsert("search.ollama.apiKey", foreign));

        assertNull(ConfigService.setWithSideEffects("provider.ollama-cloud.apiKey", "sk-new"));

        assertEquals("sk-new", ConfigService.get("provider.ollama-cloud.apiKey"));
        assertEquals(foreign, storedValue("search.ollama.apiKey"),
                "only the operator's re-entry may replace a credential sealed under another secret");
        assertTrue(ConfigService.isUnreadable("search.ollama.apiKey"));
        assertNull(ConfigService.get("search.ollama.enabled"));
    }

    @Test
    void aProviderBaseUrlInTheMetadataRangeIsRefused() {
        // JCLAW-1229: the chat path dials this value on every turn, so a host in the
        // metadata range is a credential-theft primitive. Refused at the write, where
        // the message can name the range, rather than as a DNS error mid-turn.
        var rejected = ConfigService.setWithSideEffects(
                "provider.metadata-probe.baseUrl", "http://169.254.169.254/v1");

        assertNotNull(rejected, "the cloud-metadata address must be refused");
        assertTrue(rejected.contains("169.254.169.254"), rejected);
    }

    @Test
    void aProviderBaseUrlOnLoopbackOrTheLanIsAccepted() {
        // The relaxed posture, pinned: self-hosted inference is a core use case here,
        // so blocking loopback or RFC-1918 would break more than it protects.
        assertNull(ConfigService.setWithSideEffects(
                "provider.local-ollama.baseUrl", "http://127.0.0.1:11434/v1"));
        assertNull(ConfigService.setWithSideEffects(
                "provider.lan-box.baseUrl", "http://192.168.1.50/v1"));
        assertNull(ConfigService.setWithSideEffects("provider.lan-box.baseUrl", ""),
                "clearing the key is always accepted");
    }

    @Test
    void setWithSideEffectsIgnoresUnrelatedProviderApiKey() {
        // Sanity guard: the linkage is specific to provider.ollama-cloud.apiKey.
        // Setting a different provider's apiKey must not touch search.ollama.*.
        var error = ConfigService.setWithSideEffects(
                "provider.openrouter.apiKey", "sk-or-some-key");
        assertNull(error);

        assertNull(ConfigService.get("search.ollama.apiKey"));
        assertNull(ConfigService.get("search.ollama.enabled"));
    }

    @Test
    void setWithSideEffectsRejectsShellPrivilegeForNonMainAgent() {
        // The shell-exec privilege gate only allows the main agent to bypass
        // the allowlist. A non-main agent → rejection message returned.
        AgentService.create("non-main-shell", "openrouter", "gpt-4.1");
        var error = ConfigService.setWithSideEffects(
                "agent.non-main-shell.shell.bypassAllowlist", "true");
        assertNotNull(error);
        assertTrue(error.contains("main agent"), "rejection message: " + error);
    }

    @Test
    void setWithSideEffectsRejectsShellPrivilegeForUnknownAgent() {
        // Unknown-agent path of the gate — same rejection.
        var error = ConfigService.setWithSideEffects(
                "agent.does-not-exist.shell.allowGlobalPaths", "true");
        assertNotNull(error);
        assertTrue(error.contains("main agent"));
    }

    @Test
    void setWithSideEffectsAppliesDispatcherTotalCapLiveAndADeleteRevertsIt() {
        var key = "dispatcher.llm.maxRequests";
        var previous = ConfigService.get(key);
        try {
            assertNull(ConfigService.setWithSideEffects(key, "200"));
            assertEquals(200, HttpFactories.llmDispatcherMaxRequests());

            ConfigService.deleteWithSideEffects(key);

            assertEquals(128, HttpFactories.llmDispatcherMaxRequests(),
                    "a deleted cap must revert the live dispatcher to the compiled default");
        } finally {
            if (previous == null) ConfigService.delete(key);
            else ConfigService.set(key, previous);
            HttpFactories.applyDispatcherConfig();
        }
    }

    @Test
    void deleteWithSideEffectsRevertsTheDispatcherCapToItsDefault() {
        // JCLAW-1231: deleteWithSideEffects had no dispatcher arm, so clearing the key
        // left the live OkHttp dispatcher on the deleted cap until the next restart.
        var key = "dispatcher.llm.maxRequestsPerHost";
        var previous = ConfigService.get(key);
        try {
            assertNull(ConfigService.setWithSideEffects(key, "9"));
            assertEquals(9, HttpFactories.llmDispatcherMaxRequestsPerHost());

            ConfigService.deleteWithSideEffects(key);

            assertEquals(64, HttpFactories.llmDispatcherMaxRequestsPerHost(),
                    "a deleted cap must revert the live dispatcher to the compiled default");
        } finally {
            if (previous == null) ConfigService.delete(key);
            else ConfigService.set(key, previous);
            HttpFactories.applyDispatcherConfig();
        }
    }

    // --- JCLAW-832: set() caches eagerly for read-your-writes; if it joined an
    // ambient transaction that ROLLS BACK the entry must be evicted, but on COMMIT
    // it must stand. The eviction is driven by an afterCompletion synchronization
    // (registered by scheduleRollbackEviction). We exercise that against a FRESH,
    // thread-unbound EntityManager so the test never disturbs the harness's ambient
    // JPA context — driving startTx/withTransaction from a UnitTest body would. ---

    /** Cache a value the DB does NOT hold — the phantom state set() leaves when its
     *  surrounding transaction rolls back. Seeded via committed fresh-EM operations
     *  (NOT ConfigService.set): the UnitTest body runs inside an ambient tx, so set()
     *  would leave the row uncommitted (invisible to the fresh-EM delete) and register
     *  an extra synchronization on the harness transaction. */
    private void seedCacheOnlyPhantom(String key) {
        EntityManager ins = JPA.newEntityManager("default"); // durable insert (own connection commits)
        try {
            ins.getTransaction().begin();
            var row = new Config();
            row.key = key;
            row.value = "phantom-value"; // @PrePersist stamps updatedAt
            ins.persist(row);
            ins.getTransaction().commit();
        } finally {
            if (ins.isOpen()) ins.close();
        }
        assertEquals("phantom-value", ConfigService.get(key)); // warm the service cache from the row
        EntityManager del = JPA.newEntityManager("default"); // durable delete — cache still serves the value
        try {
            del.getTransaction().begin();
            del.createQuery("delete from Config c where c.key = :k")
                    .setParameter("k", key).executeUpdate();
            del.getTransaction().commit();
        } finally {
            if (del.isOpen()) del.close();
        }
        assertEquals("phantom-value", ConfigService.get(key),
                "precondition: the cache still serves the phantom (DB row gone)");
    }

    @Test
    void rollbackEvictsPhantomFromCache() {
        var key = "jclaw832.phantom.rollback";
        seedCacheOnlyPhantom(key);
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            ConfigService.scheduleRollbackEviction(em.unwrap(Session.class), key);
            em.getTransaction().rollback(); // fires afterCompletion(ROLLEDBACK) -> evict
        } finally {
            if (em.isOpen()) em.close();
        }
        assertNull(ConfigService.get(key),
                "rolled-back config write must be evicted from the cache, not linger");
    }

    @Test
    void commitKeepsPhantomInCache() {
        var key = "jclaw832.phantom.commit";
        seedCacheOnlyPhantom(key);
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            ConfigService.scheduleRollbackEviction(em.unwrap(Session.class), key);
            em.getTransaction().commit(); // fires afterCompletion(COMMITTED) -> keep
        } finally {
            if (em.isOpen()) em.close();
        }
        assertEquals("phantom-value", ConfigService.get(key),
                "a committed transaction must NOT evict the eagerly-cached value");
    }

    @Test
    void aSetWhoseTransactionRollsBackIsNotServedFromTheCache() {
        var key = "jclaw832.set.rollback";
        Runnable rolledBack = () -> {
            ConfigService.set(key, "never-saved");
            throw new IllegalStateException("the caller fails after its set");
        };

        assertThrows(IllegalStateException.class, () -> SeparateTx.run(rolledBack));

        assertNull(ConfigService.get(key));
    }

    @Test
    void aDeleteWhoseTransactionRollsBackLeavesTheValueServed() {
        var key = "jclaw832.delete.rollback";
        SeparateTx.run(() -> ConfigService.set(key, "kept"));
        Runnable rolledBack = () -> {
            ConfigService.delete(key);
            throw new IllegalStateException("the caller fails after its delete");
        };

        assertThrows(IllegalStateException.class, () -> SeparateTx.run(rolledBack));

        assertEquals("kept", ConfigService.get(key));
    }

    // --- JCLAW-1042 / VULN-100: a delete must not leave a window for a racing reader to
    // re-cache the row the commit is about to remove. ---

    /** Insert {@code key} on its own connection so the row is committed and visible to every
     *  other connection — the state a racing reader would actually observe. */
    private void seedCommittedRow(String key, String value) {
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            var row = new Config();
            row.key = key;
            row.value = value;
            em.persist(row);
            em.getTransaction().commit();
        } finally {
            if (em.isOpen()) em.close();
        }
    }

    @Test
    void deleteDoesNotLetAReaderOnAnotherConnectionRecacheTheUncommittedRow() throws Exception {
        // The delete below runs in this test's ambient transaction and is NOT committed, so a
        // reader on its own connection still sees the row. Before the fix, delete() invalidated
        // the cache inline: that reader missed, loaded the still-present row and re-cached it
        // for the full 60s TTL, so a deleted password hash outlived its own deletion.
        var key = "jclaw1042.vuln100.recache";
        seedCommittedRow(key, "old-password-hash");
        assertEquals("old-password-hash", ConfigService.get(key),
                "precondition: the cache is warm from the committed row");

        ConfigService.delete(key);

        var seen = new AtomicReference<String>("<unset>");
        var reader = new Thread(() -> seen.set(ConfigService.get(key)));
        reader.start();
        reader.join(10_000);
        assertFalse(reader.isAlive(),
                "the reader must not block on the uncommitted delete — it reads its own connection");
        assertNull(seen.get(),
                "a reader on another connection must be served the absence, not the value the "
                        + "delete is removing; serving the value is what let it survive the commit");
    }

    // --- JCLAW-1455: credentials encrypted at rest ---

    private static final String CREDENTIAL_KEY = "jclaw1455.example.apiKey";

    private static String storedValue(String key) {
        return Tx.run(() -> Config.findByKey(key).value);
    }

    @Test
    void aCredentialIsStoredEncryptedAndReadsBackWhole() {
        ConfigService.set(CREDENTIAL_KEY, "fake-credential-1455");
        var stored = storedValue(CREDENTIAL_KEY);
        assertTrue(stored.startsWith(CredentialCipher.PREFIX), stored);
        assertFalse(stored.contains("fake-credential-1455"));

        ConfigService.clearCache();
        assertEquals("fake-credential-1455", ConfigService.get(CREDENTIAL_KEY), "decrypted on a cache miss");
        assertFalse(ConfigService.isUnreadable(CREDENTIAL_KEY));
        assertEquals("fake-credential-1455", ConfigService.entry(CREDENTIAL_KEY).value());
        var listed = ConfigService.listAll().stream().filter(e -> e.key().equals(CREDENTIAL_KEY)).findFirst().orElseThrow();
        assertEquals("fake-credential-1455", listed.value());
        assertFalse(listed.unreadable());
    }

    @Test
    void onlyACredentialIsEncrypted() {
        ConfigService.set("jclaw1455.example.timeoutSeconds", "30");
        assertEquals("30", storedValue("jclaw1455.example.timeoutSeconds"));
        ConfigService.set(CREDENTIAL_KEY, "");
        assertEquals("", storedValue(CREDENTIAL_KEY), "an empty value holds no secret");
        // auth.* holds a password hash and session state; one that would not decrypt would lock the operator out.
        assertTrue(ConfigService.isSensitive("auth.admin.passwordHash"));
        assertFalse(ConfigService.encryptsAtRest("auth.admin.passwordHash"));
        assertTrue(ConfigService.encryptsAtRest("provider.openrouter.apiKey"));
        assertFalse(ConfigService.encryptsAtRest("provider.openrouter.baseUrl"));
    }

    @Test
    void aCredentialWrittenBeforeEncryptionStillReads() {
        Tx.run(() -> Config.upsert(CREDENTIAL_KEY, "sk-written-before-1455"));
        assertEquals("sk-written-before-1455", ConfigService.get(CREDENTIAL_KEY));
        assertFalse(ConfigService.isUnreadable(CREDENTIAL_KEY));
    }

    @Test
    void aCiphertextCopiedToAnotherKeyDoesNotOpen() {
        var other = "jclaw1455.other.apiKey";
        ConfigService.set(CREDENTIAL_KEY, "fake-credential-1455");
        var stored = storedValue(CREDENTIAL_KEY);
        Tx.run(() -> Config.upsert(other, stored));
        ConfigService.clearCache();
        assertNull(ConfigService.get(other));
        assertTrue(ConfigService.isUnreadable(other));
        assertEquals("fake-credential-1455", ConfigService.get(CREDENTIAL_KEY));
    }

    @Test
    void aCredentialThatWillNotDecryptReadsAsUnsetAndIsLeftAlone() throws Exception {
        var foreign = CredentialCipher.of("jclaw1455-some-other-secret", null)
                .encrypt("config." + CREDENTIAL_KEY, "fake-credential-1455");
        Tx.run(() -> Config.upsert(CREDENTIAL_KEY, foreign));

        assertNull(ConfigService.get(CREDENTIAL_KEY));
        assertEquals("fallback", ConfigService.get(CREDENTIAL_KEY, "fallback"));
        assertTrue(ConfigService.isUnreadable(CREDENTIAL_KEY));
        var entry = ConfigService.entry(CREDENTIAL_KEY);
        assertNull(entry.value());
        assertTrue(entry.unreadable());

        // Boot seeding and a key rename both leave it for the right secret to recover.
        var seed = DefaultConfigJob.class.getDeclaredMethod("seedIfAbsent", String.class, String.class);
        seed.setAccessible(true);
        seed.invoke(new DefaultConfigJob(), CREDENTIAL_KEY, "");
        assertEquals(foreign, storedValue(CREDENTIAL_KEY));
        assertFalse(ConfigService.renameIfPresent(CREDENTIAL_KEY, "jclaw1455.renamed.apiKey"));
        assertEquals(foreign, storedValue(CREDENTIAL_KEY));
        Tx.run(() -> assertNull(Config.findByKey("jclaw1455.renamed.apiKey")));

        // The operator's re-entry replaces it.
        ConfigService.set(CREDENTIAL_KEY, "fake-credential-reentered");
        ConfigService.clearCache();
        assertEquals("fake-credential-reentered", ConfigService.get(CREDENTIAL_KEY));
        assertFalse(ConfigService.isUnreadable(CREDENTIAL_KEY));
    }

    @Test
    void aRenamedCredentialIsReEncryptedForItsNewName() {
        ConfigService.set("jclaw1455.legacy.apiKey", "fake-credential-1455");
        assertTrue(ConfigService.renameIfPresent("jclaw1455.legacy.apiKey", CREDENTIAL_KEY));
        assertEquals("fake-credential-1455", ConfigService.get(CREDENTIAL_KEY));
        assertTrue(storedValue(CREDENTIAL_KEY).startsWith(CredentialCipher.PREFIX));

        ConfigService.set("agent.jclaw1455a.probe.apiKey", "fake-credential-agent");
        ConfigService.set("agent.jclaw1455a.queue.mode", "queue");
        Tx.run(() -> ConfigService.renamePrefix("agent.jclaw1455a.", "agent.jclaw1455b."));
        assertEquals("fake-credential-agent", ConfigService.get("agent.jclaw1455b.probe.apiKey"));
        assertEquals("queue", ConfigService.get("agent.jclaw1455b.queue.mode"));
        assertNull(ConfigService.get("agent.jclaw1455a.probe.apiKey"));
    }
}
