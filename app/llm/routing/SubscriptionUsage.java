package llm.routing;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider.LlmException;
import llm.LlmTypes.ProviderConfig;
import llm.ProviderRegistry;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.HttpFactories;
import utils.HttpKeys;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * How much of each prepaid provider's quota is spent (JCLAW-1222), from two sources.
 *
 * <p><b>Proactive.</b> The router's read asks ollama.com's {@code GET /api/balance} (JF-1238). A plan with
 * session and weekly limits answers {@code included.<window>.remaining_percent} and {@code resets_at} for each;
 * a monthly plan answers its included and purchased credit and no windows. {@code GET /api/usage} carried the
 * used fraction of each window as {@code limits.<window>.usage} on 2026-09-17 and request counts only from
 * 2026-10-15 (JCLAW-1449), so the router's read also takes the 7d request history, through that view's own cache
 * entry, and its {@code limits} win whenever a body carries them. It skips the 7d read when the balance carries a
 * used share of included credit, so a monthly plan costs one read a minute of the account's ten, plus a 24h read an
 * hour from which {@link #chargedFrom(String, Instant)} learns when charging in dollars began. Request history
 * is read for {@code range} {@code 24h}, {@code 7d} or {@code 30d}, grouped by model. Routing reads the cached
 * value and never waits on the fetch; a refresh starts in the background once the value is a minute old, or an
 * hour old while it carries neither windows nor included credit. ollama.com allows an account 10 reads a minute
 * across both endpoints, so a 429 stops every read of the provider until its {@code Retry-After} has passed.
 *
 * <p><b>Reactive.</b> A call that fails for exhausted credit marks what failed as unavailable for a
 * while. On a host with a usage source only the model is marked — Ollama answers 402 for a model
 * whose tier the plan does not include while the plan itself has headroom — and, while the guard is
 * on, the next route re-reads the usage; elsewhere the whole provider is, since a balance is account-wide.
 */
public final class SubscriptionUsage {

    /** One model's requests over a span; {@code usageUsd} is null for a legacy plan's requests, which carry counts only. */
    public record Group(String model, long requestCount, @Nullable Double usageUsd) {}

    /** One span of request history, as {@code /api/usage} reports it; the newest may still be running. */
    public record Bucket(Instant from, Instant until, long requestCount, boolean partial, List<Group> groups) {

        public Bucket {
            groups = List.copyOf(groups);
        }
    }

    /**
     * @param range                   the span the provider reported, null when the body named none
     * @param total                   requests over that span
     * @param buckets                 request counts over that span, oldest first
     * @param groups                  the most-used models over the span, at most ten, in ollama.com's order
     * @param otherModelsRequestCount requests by the models beyond {@code groups}
     */
    public record History(@Nullable String range, long total, List<Bucket> buckets, List<Group> groups,
                          long otherModelsRequestCount) {

        public History {
            buckets = List.copyOf(buckets);
            groups = List.copyOf(groups);
        }
    }

    /**
     * Each figure is null when the plan does not report it: a plan with session and weekly limits reports
     * only the purchased balance.
     *
     * @param includedUsd  included credit left this period
     * @param allowanceUsd included credit for the whole period
     * @param periodFrom   start of the included period, inclusive
     * @param periodUntil  end of the included period, exclusive
     * @param purchasedUsd purchased credit left, unexpired only
     */
    public record Credit(@Nullable Double includedUsd, @Nullable Double allowanceUsd, @Nullable Instant periodFrom,
                         @Nullable Instant periodUntil, @Nullable Double purchasedUsd) {

        /**
         * The used share of the included credit, in [0, 1]; null without an allowance above 0 and an included
         * figure. Purchased credit is left out: the budget guard protects what the plan includes.
         */
        public @Nullable Double usedShare() {
            if (includedUsd == null || allowanceUsd == null || allowanceUsd <= 0) return null;
            return Math.clamp(1 - includedUsd / allowanceUsd, 0.0, 1.0);
        }
    }

    /**
     * @param windows  used fraction of each quota window, in [0, 1], keyed by the provider's window name
     * @param resetsAt when each window resets, for the windows whose reset the provider reported
     * @param credit   null when the reading carried no credit balance
     * @param history  null when the reading carried no request history
     */
    public record Snapshot(Map<String, Double> windows, Map<String, Instant> resetsAt, @Nullable Credit credit,
                           @Nullable History history, Instant fetchedAt) {

        public Snapshot {
            windows = Map.copyOf(windows);
            resetsAt = Map.copyOf(resetsAt);
        }

        public Snapshot(Map<String, Double> windows, Instant fetchedAt) {
            this(windows, Map.of(), null, null, fetchedAt);
        }

        public @Nullable String range() {
            return history != null ? history.range() : null;
        }

        public long total() {
            return history != null ? history.total() : 0;
        }

        public List<Bucket> buckets() {
            return history != null ? history.buckets() : List.of();
        }

        public List<Group> groups() {
            return history != null ? history.groups() : List.of();
        }

        public long otherModelsRequestCount() {
            return history != null ? history.otherModelsRequestCount() : 0;
        }

        /** The used share of {@link #fullest()}, 0 when the reading carries neither a window nor included credit. */
        public double pressure() {
            var fullest = fullest();
            return fullest != null ? fullest.used() : 0;
        }

        /**
         * What sets the pressure: the fullest window, or the included credit when its used share is larger, since
         * whichever runs out first stops the provider. A tie goes to the window. Null when the reading has neither.
         */
        public @Nullable Fullest fullest() {
            var window = windows.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
            var credit = creditUsed();
            if (credit != null && (window == null || credit > window.getValue())) return new Fullest(null, credit);
            return window != null ? new Fullest(window.getKey(), window.getValue()) : null;
        }

        /** {@link Credit#usedShare()} of this reading's credit, null when it has none. */
        public @Nullable Double creditUsed() {
            return credit != null ? credit.usedShare() : null;
        }

        /** Whether the budget guard has a figure to act on: a quota window or a share of included credit. */
        public boolean guarded() {
            return !windows.isEmpty() || creditUsed() != null;
        }
    }

    /**
     * @param window the window's name, or null for the included credit
     * @param used   its used share, in [0, 1]
     */
    public record Fullest(@Nullable String window, double used) {}

    /** A history span {@code /api/usage?range=} accepts; ollama.com answers anything else with a 400. */
    public enum Range {
        DAY("24h"), WEEK("7d"), MONTH("30d");

        public final String param;

        Range(String param) {
            this.param = param;
        }

        public static @Nullable Range parse(@Nullable String param) {
            return Arrays.stream(values()).filter(r -> r.param.equals(param)).findFirst().orElse(null);
        }
    }

    /** Where a read of a provider's history stands, as {@link #cachedHistory} finds it. */
    public enum HistoryState {
        /** A read no older than {@link #CACHED_HISTORY_MAX_AGE} is at hand. */
        PRESENT("present"),
        /** None is, and a read is under way, so a poll seconds later can find one. */
        PENDING("pending"),
        /** None is, and none is under way: the last read found nothing or failed, or a 429 holds the provider off. */
        UNAVAILABLE("unavailable"),
        /** The provider is not on ollama.com, so it has no history to read. */
        NO_SOURCE("no-source");

        public final String value;

        HistoryState(String value) {
            this.value = value;
        }
    }

    /** {@link #cachedHistory}'s answer: {@code snapshot} is set exactly while {@code state} is {@code PRESENT}. */
    public record CachedHistory(@Nullable Snapshot snapshot, HistoryState state) {}

    /** One cache entry: the router's own read of {@code /api/balance} ({@code range} null), or one span of {@code /api/usage}. */
    private record Key(String provider, @Nullable Range range) {}

    private record Balance(Map<String, Double> windows, Map<String, Instant> resetsAt, @Nullable Credit credit) {}

    static final Duration TTL = Duration.ofSeconds(60);
    /** A history read longer ago than this is too far behind the turns it would be set beside. */
    static final Duration CACHED_HISTORY_MAX_AGE = Duration.ofMinutes(10);
    /** How long the router's own read stands while its provider reports neither quota windows nor included credit. */
    static final Duration GUARD_OFF_RECHECK = Duration.ofHours(1);
    static final Duration MODEL_QUOTA_COOLDOWN = Duration.ofMinutes(60);
    static final Duration PROVIDER_QUOTA_COOLDOWN = Duration.ofMinutes(15);
    /** A 429 whose {@code Retry-After} is missing or unreadable waits out the per-minute limit. */
    static final Duration DEFAULT_RETRY_AFTER = TTL;
    /** The header is the server's to set: a larger value would blind the guard past its hourly recheck. */
    static final Duration MAX_RETRY_AFTER = GUARD_OFF_RECHECK;
    private static final long FETCH_TIMEOUT_MS = 5_000;

    private static final Map<Key, Snapshot> SNAPSHOTS = new ConcurrentHashMap<>();
    private static final Map<Key, Instant> LAST_ATTEMPT = new ConcurrentHashMap<>();
    private static final Set<Key> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    /** Reads under way through {@link #fresh}, a caller waiting on them or not; with {@link #IN_FLIGHT}, a read coming. */
    private static final Set<Key> READING = ConcurrentHashMap.newKeySet();
    private static final Map<Key, Object> FETCH_LOCKS = new ConcurrentHashMap<>();
    private static final Set<Key> WARNED = ConcurrentHashMap.newKeySet();
    private static final Map<String, Instant> UNAVAILABLE_UNTIL = new ConcurrentHashMap<>();
    /** Per provider, since ollama.com's limit is per account across both endpoints. */
    private static final Map<String, Instant> RETRY_AFTER = new ConcurrentHashMap<>();
    /** Providers whose last router read gave the guard nothing to act on: see {@link Snapshot#guarded()}. */
    private static final Set<String> GUARD_OFF = ConcurrentHashMap.newKeySet();
    /** Providers already warned about it; never cleared, so the warning is once per process. */
    private static final Set<String> GUARD_OFF_WARNED = ConcurrentHashMap.newKeySet();

    /** The record {@code usage.<provider>.chargedFrom} keeps: when charging began in the period from {@code periodFrom}. */
    private record ChargedFrom(Instant periodFrom, Instant chargedFrom) {}

    /** Loaded, and no record kept. */
    private static final ChargedFrom NO_CHARGED_FROM = new ChargedFrom(Instant.EPOCH, Instant.EPOCH);
    static final Duration CHARGED_FROM_RECHECK = Duration.ofHours(1);
    private static final Map<String, ChargedFrom> CHARGED_FROM = new ConcurrentHashMap<>();
    private static final Map<String, Instant> CHARGED_FROM_READ = new ConcurrentHashMap<>();
    private static final Object CHARGED_FROM_LOCK = new Object();

    private SubscriptionUsage() {}

    public static boolean hasUsageSource(ProviderConfig config) {
        var host = host(config.baseUrl());
        return host != null && (host.equals("ollama.com") || host.endsWith(".ollama.com"));
    }

    /** The last usage read for {@code config}, or null when none exists yet. Never blocks. */
    public static @Nullable Snapshot current(ProviderConfig config) {
        var key = new Key(config.name(), null);
        if (hasUsageSource(config) && isStale(key) && IN_FLIGHT.add(key)) {
            Thread.ofVirtual().name("router-usage").start(() -> {
                try {
                    refreshNow(config);
                } finally {
                    IN_FLIGHT.remove(key);
                }
            });
        }
        return SNAPSHOTS.get(key);
    }

    /** {@link #current}, but fetching first when the value is missing or stale — for a caller that can wait on it. */
    public static @Nullable Snapshot fresh(ProviderConfig config) {
        return fresh(config, null);
    }

    private static @Nullable Snapshot fresh(ProviderConfig config, @Nullable Range range) {
        var key = new Key(config.name(), range);
        if (!hasUsageSource(config)) return SNAPSHOTS.get(key);
        // A reader arriving mid-fetch would otherwise find the attempt stamped and no new snapshot yet.
        synchronized (FETCH_LOCKS.computeIfAbsent(key, _ -> new Object())) {
            if (!isStale(key)) return SNAPSHOTS.get(key);
            READING.add(key);
            try {
                var fetched = refreshNow(config, range);
                return fetched != null ? fetched : SNAPSHOTS.get(key);
            } finally {
                READING.remove(key);
            }
        }
    }

    /**
     * {@code provider}'s request history over {@code range}, read at most {@link #TTL} ago through the
     * same cache as the router's own read. Null when there is no such reading: the provider has no key
     * or is not on ollama.com, or ollama.com refused, failed or did not answer within that minute.
     */
    public static @Nullable Snapshot history(String provider, Range range) {
        var registered = ProviderRegistry.get(provider);
        if (registered == null) {
            warnOnce(new Key(provider, range), "no API key is set");
            return null;
        }
        return history(registered.config(), range);
    }

    /** {@link #history(String, Range)} for a provider already resolved. */
    public static @Nullable Snapshot history(ProviderConfig config, Range range) {
        if (!hasUsageSource(config)) {
            warnOnce(new Key(config.name(), range), "its base URL is not on ollama.com");
            return null;
        }
        var snapshot = fresh(config, range);
        return snapshot != null && snapshot.fetchedAt().plus(TTL).isAfter(AppClock.now()) ? snapshot : null;
    }

    /**
     * {@code config}'s last request history over {@code range}, starting a read in the background once it is a minute
     * old: for a page that polls, as Chat Cost does, and shows the next read on its next tick rather than wait on
     * ollama.com. No snapshot before a first read lands, once the last is older than {@link #CACHED_HISTORY_MAX_AGE},
     * and for a provider not on ollama.com; the state says which, and {@code PENDING} that a read is still coming.
     */
    public static CachedHistory cachedHistory(ProviderConfig config, Range range) {
        if (!hasUsageSource(config)) return new CachedHistory(null, HistoryState.NO_SOURCE);
        var key = new Key(config.name(), range);
        if (isStale(key) && IN_FLIGHT.add(key)) {
            Thread.ofVirtual().name("router-usage").start(() -> {
                try {
                    fresh(config, range);
                } finally {
                    IN_FLIGHT.remove(key);
                }
            });
        }
        // The marks before the snapshot: a read stores its snapshot before it clears them, so no mark and no snapshot
        // means no read is coming, never that one landed between the two looks.
        var coming = IN_FLIGHT.contains(key) || READING.contains(key);
        var snapshot = SNAPSHOTS.get(key);
        if (snapshot != null && snapshot.fetchedAt().plus(CACHED_HISTORY_MAX_AGE).isAfter(AppClock.now())) {
            return new CachedHistory(snapshot, HistoryState.PRESENT);
        }
        return new CachedHistory(null, coming ? HistoryState.PENDING : HistoryState.UNAVAILABLE);
    }

    /** Fetch {@code config}'s usage now. Returns the stored snapshot, or null when the source gave nothing usable. */
    public static @Nullable Snapshot refreshNow(ProviderConfig config) {
        return refreshNow(config, null);
    }

    private static @Nullable Snapshot refreshNow(ProviderConfig config, @Nullable Range range) {
        var key = new Key(config.name(), range);
        LAST_ATTEMPT.put(key, AppClock.now());
        var origin = origin(config.baseUrl());
        if (origin == null || backingOff(config.name())) return null;
        return range == null ? refreshRouter(config, key, origin) : refreshHistory(config, key, range, origin);
    }

    /**
     * The router's read: the windows of {@code /api/usage}'s {@code limits} when the 7d read carries any, else
     * those of {@code /api/balance}. Without either, the last snapshot stands.
     */
    private static @Nullable Snapshot refreshRouter(ProviderConfig config, Key key, String origin) {
        var root = get(config, key, origin + "/api/balance");
        var balance = root != null ? balance(root) : null;
        if (root != null && balance == null) warnOnce(key, "the response carried neither quota windows nor credit");
        var credit = balance != null ? balance.credit() : null;
        var week = credit != null && credit.usedShare() != null ? null : history(config, Range.WEEK);
        var usageWindows = week != null ? week.windows() : Map.<String, Double>of();
        if (balance == null && usageWindows.isEmpty()) return null;
        var windows = shownWindows(usageWindows, balance);
        var resetsAt = new LinkedHashMap<String, Instant>();
        if (balance != null) {
            balance.resetsAt().forEach((window, at) -> {
                if (windows.containsKey(window)) resetsAt.put(window, at);
            });
            WARNED.remove(key);
        }
        var snapshot = new Snapshot(windows, resetsAt, credit, null, AppClock.now());
        SNAPSHOTS.put(key, snapshot);
        noteGuard(config.name(), snapshot);
        var periodFrom = credit != null ? credit.periodFrom() : null;
        if (periodFrom != null) detectChargedFrom(config, periodFrom);
        return snapshot;
    }

    /**
     * Learn from the 24h history when ollama.com began charging the account in dollars this period, at most once
     * an hour. Before then its buckets carry request counts with no {@code usage_usd} (seen 2026-12-22, JF-1390).
     */
    private static void detectChargedFrom(ProviderConfig config, Instant periodFrom) {
        var provider = config.name();
        var now = AppClock.now();
        var last = CHARGED_FROM_READ.get(provider);
        if (last != null && last.plus(CHARGED_FROM_RECHECK).isAfter(now) || backingOff(provider)) return;
        CHARGED_FROM_READ.put(provider, now);
        var day = history(config, Range.DAY);
        if (day == null) {
            // A 429 is no answer: ask again once it has passed rather than an hour on.
            if (backingOff(provider)) CHARGED_FROM_READ.remove(provider, now);
            return;
        }
        var found = firstChargedHour(day.buckets(), periodFrom);
        if (found != null) rememberChargedFrom(provider, periodFrom, found);
    }

    /**
     * The {@code from} of the first charged bucket after the period's last counts-only one; null without either. A
     * bucket is in the period when it ends after {@code periodFrom}, counts-only when it has requests and no group
     * carries a {@code usage_usd}, and charged when any group does.
     */
    private static @Nullable Instant firstChargedHour(List<Bucket> buckets, Instant periodFrom) {
        var inPeriod = buckets.stream().filter(b -> b.until().isAfter(periodFrom))
                .sorted(Comparator.comparing(Bucket::from)).toList();
        int lastCountsOnly = -1;
        for (int i = 0; i < inPeriod.size(); i++) {
            var b = inPeriod.get(i);
            if (b.requestCount() > 0 && b.groups().stream().allMatch(g -> g.usageUsd() == null)) lastCountsOnly = i;
        }
        if (lastCountsOnly < 0) return null;
        for (int i = lastCountsOnly + 1; i < inPeriod.size(); i++) {
            var b = inPeriod.get(i);
            if (b.groups().stream().anyMatch(g -> g.usageUsd() != null)) return b.from();
        }
        return null;
    }

    /** Keep {@code found} unless the record for this period already holds it or a later moment. */
    private static void rememberChargedFrom(String provider, Instant periodFrom, Instant found) {
        if (!found.isAfter(periodFrom)) return;
        synchronized (CHARGED_FROM_LOCK) {
            var known = storedChargedFrom(provider);
            if (known != null && known.periodFrom().equals(periodFrom) && !found.isAfter(known.chargedFrom())) return;
            CHARGED_FROM.put(provider, new ChargedFrom(periodFrom, found));
            var record = new JsonObject();
            record.addProperty("periodFrom", periodFrom.toString());
            record.addProperty("chargedFrom", found.toString());
            try {
                // Its own transaction: a failed write must not doom the request or job that read the balance.
                Tx.inOwnTransaction(() -> ConfigService.set(chargedFromKey(provider), record.toString()));
            } catch (RuntimeException e) {
                EventLogger.warn("router", ("Could not keep when ollama.com began charging provider '%s' (%s); the "
                        + "moment stands until a restart").formatted(provider, e.getClass().getSimpleName()));
            }
        }
    }

    /**
     * When ollama.com began charging {@code provider}'s account in dollars within the credit period that began at
     * {@code periodFrom}: null unless a counts-only hour of that period was followed by a charged one.
     */
    public static @Nullable Instant chargedFrom(String provider, Instant periodFrom) {
        var known = storedChargedFrom(provider);
        return known != null && known.periodFrom().equals(periodFrom) ? known.chargedFrom() : null;
    }

    /** The Config key that keeps {@code provider}'s {@link #chargedFrom(String, Instant)} record. */
    public static String chargedFromKey(String provider) {
        return "usage." + provider + ".chargedFrom";
    }

    private static @Nullable ChargedFrom storedChargedFrom(String provider) {
        var known = CHARGED_FROM.get(provider);
        if (known == null) {
            var loaded = parseChargedFrom(ConfigService.get(chargedFromKey(provider)));
            known = Objects.requireNonNullElse(CHARGED_FROM.putIfAbsent(provider, loaded), loaded);
        }
        return known == NO_CHARGED_FROM ? null : known;
    }

    private static ChargedFrom parseChargedFrom(@Nullable String json) {
        var root = json != null ? jsonObject(json) : null;
        var periodFrom = root != null ? instant(root, "periodFrom") : null;
        var chargedFrom = root != null ? instant(root, "chargedFrom") : null;
        return periodFrom != null && chargedFrom != null ? new ChargedFrom(periodFrom, chargedFrom) : NO_CHARGED_FROM;
    }

    /** The 7d read's windows when it carries any, else the balance's. */
    private static Map<String, Double> shownWindows(Map<String, Double> usageWindows, @Nullable Balance balance) {
        if (!usageWindows.isEmpty() || balance == null) return usageWindows;
        return balance.windows();
    }

    private static @Nullable Snapshot refreshHistory(ProviderConfig config, Key key, Range range, String origin) {
        var root = get(config, key, origin + "/api/usage?range=" + range.param + "&group_by=model");
        if (root == null) return null;
        var windows = windows(root);
        var history = requestHistory(root);
        if (windows.isEmpty() && history == null) {
            warnOnce(key, "the response carried neither usage windows nor request history");
            return null;
        }
        var snapshot = new Snapshot(windows, Map.of(), null, history, AppClock.now());
        SNAPSHOTS.put(key, snapshot);
        WARNED.remove(key);
        return snapshot;
    }

    /** One GET with the provider's key: the body as a JSON object, or null once {@code key}'s warning says why not. */
    private static @Nullable JsonObject get(ProviderConfig config, Key key, String url) {
        try {
            // OkHttp refuses a key with a character a header cannot carry; that is a failed read, not a 500.
            var request = new Request.Builder()
                    .url(url)
                    .header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + config.apiKey())
                    .get()
                    .build();
            var call = HttpFactories.general().newCall(request);
            call.timeout().timeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try (var response = call.execute()) {
                var body = response.body().string();
                if (response.code() == 429) {
                    var until = backOff(config.name(), response.header("Retry-After"));
                    warnOnce(key, "HTTP 429, so no read of it before " + until);
                    return null;
                }
                if (response.code() != 200) {
                    warnOnce(key, "HTTP " + response.code());
                    return null;
                }
                var root = jsonObject(body);
                if (root == null) warnOnce(key, "the response was not a JSON object");
                return root;
            }
        } catch (IOException | RuntimeException e) {
            // An exception message is not ours to vouch for: keep the key out of the log whatever it says.
            var message = Objects.toString(e.getMessage());
            var apiKey = config.apiKey();
            warnOnce(key, e.getClass().getSimpleName() + ": "
                    + (apiKey.isEmpty() ? message : message.replace(apiKey, "****")));
            return null;
        }
    }

    /** Stop reading {@code provider} until its {@code Retry-After}, in whole seconds as ollama.com sends it, has passed. */
    private static Instant backOff(String provider, @Nullable String retryAfter) {
        var wait = DEFAULT_RETRY_AFTER;
        if (retryAfter != null) {
            try {
                wait = Duration.ofSeconds(Math.clamp(Long.parseLong(retryAfter.trim()), 1, MAX_RETRY_AFTER.toSeconds()));
            } catch (NumberFormatException _) {
                // An HTTP-date or garbage: the default wait stands.
            }
        }
        var until = AppClock.now().plus(wait);
        RETRY_AFTER.put(provider, until);
        return until;
    }

    private static boolean backingOff(String provider) {
        var until = RETRY_AFTER.get(provider);
        if (until == null) return false;
        if (until.isAfter(AppClock.now())) return true;
        RETRY_AFTER.remove(provider, until);
        return false;
    }

    /**
     * An {@code /api/balance} body's windows, their resets and its credit; null when it carries none of them.
     * Any object under {@code included} with a {@code remaining_percent} is a window, used = (100 − remaining) / 100.
     */
    private static @Nullable Balance balance(JsonObject root) {
        var included = object(root, "included");
        var purchased = object(root, "purchased");
        var windows = new LinkedHashMap<String, Double>();
        var resetsAt = new LinkedHashMap<String, Instant>();
        if (included != null) {
            for (var entry : included.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                var window = entry.getValue().getAsJsonObject();
                var remaining = number(window, "remaining_percent");
                if (remaining == null) continue;
                windows.put(entry.getKey(), Math.clamp((100 - remaining) / 100, 0.0, 1.0));
                var resets = instant(window, "resets_at");
                if (resets != null) resetsAt.put(entry.getKey(), resets);
            }
        }
        var period = included != null ? object(included, "period") : null;
        var credit = new Credit(
                included != null ? number(included, "balance_usd") : null,
                included != null ? number(included, "allowance_usd") : null,
                period != null ? instant(period, "from") : null,
                period != null ? instant(period, "until") : null,
                purchased != null ? number(purchased, "balance_usd") : null);
        var hasCredit = credit.includedUsd() != null || credit.allowanceUsd() != null || credit.purchasedUsd() != null;
        if (windows.isEmpty() && !hasCredit) return null;
        return new Balance(windows, resetsAt, hasCredit ? credit : null);
    }

    /** The body's request history, or null when it carries no {@code buckets}. */
    private static @Nullable History requestHistory(JsonObject root) {
        var buckets = buckets(root);
        if (buckets == null) return null;
        var totals = object(root, "totals");
        var remainder = totals != null ? object(totals, "remainder") : null;
        var other = remainder != null ? count(remainder) : null;
        return new History(string(root, "range"), total(totals, buckets), buckets,
                totals != null ? groups(totals) : List.of(), other != null ? other : 0);
    }

    /** Every {@code limits.<window>.usage} fraction in an {@code /api/usage} body; empty when there are none. */
    public static Map<String, Double> parseWindows(String body) {
        var root = jsonObject(body);
        return root != null ? windows(root) : Map.of();
    }

    private static Map<String, Double> windows(JsonObject root) {
        var limits = object(root, "limits");
        if (limits == null) return Map.of();
        var out = new LinkedHashMap<String, Double>();
        for (var window : limits.entrySet()) {
            if (!window.getValue().isJsonObject()) continue;
            var usage = number(window.getValue().getAsJsonObject(), "usage");
            if (usage != null) out.put(window.getKey(), Math.clamp(usage, 0.0, 1.0));
        }
        return out;
    }

    /** The body's {@code buckets}, skipping any entry that is not a well-formed span; null when it has none. */
    private static @Nullable List<Bucket> buckets(JsonObject root) {
        var buckets = root.get("buckets");
        if (buckets == null || !buckets.isJsonArray()) return null;
        var out = new ArrayList<Bucket>();
        for (var element : buckets.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            var bucket = element.getAsJsonObject();
            var from = instant(bucket, "from");
            var until = instant(bucket, "until");
            var count = count(bucket);
            if (from == null || until == null || count == null) continue;
            var partial = bucket.get("partial");
            out.add(new Bucket(from, until, count,
                    partial != null && partial.isJsonPrimitive() && partial.getAsJsonPrimitive().isBoolean()
                            && partial.getAsBoolean(),
                    groups(bucket)));
        }
        return out;
    }

    /** A summary's {@code groups}, skipping any entry without a model and a count; empty when it has none. */
    private static List<Group> groups(JsonObject summary) {
        var groups = summary.get("groups");
        if (groups == null || !groups.isJsonArray()) return List.of();
        var out = new ArrayList<Group>();
        for (var element : groups.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            var group = element.getAsJsonObject();
            var model = string(group, "model");
            var count = count(group);
            if (model != null && count != null) out.add(new Group(model, count, number(group, "usage_usd")));
        }
        return out;
    }

    /** {@code totals.request_count}, or the buckets' sum when the body carries no total. */
    private static long total(@Nullable JsonObject totals, List<Bucket> buckets) {
        var total = totals != null ? count(totals) : null;
        return total != null ? total : buckets.stream().mapToLong(Bucket::requestCount).sum();
    }

    private static @Nullable Long count(JsonObject object) {
        var n = number(object, "request_count");
        return n != null && n >= 0 ? n.longValue() : null;
    }

    private static @Nullable Double number(JsonObject object, String field) {
        var value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        var n = value.getAsDouble();
        return Double.isFinite(n) ? n : null;
    }

    private static @Nullable JsonObject object(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static @Nullable Instant instant(JsonObject object, String field) {
        var value = string(object, field);
        if (value == null) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    private static @Nullable String string(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static @Nullable JsonObject jsonObject(String body) {
        try {
            var root = JsonParser.parseString(body);
            return root.isJsonObject() ? root.getAsJsonObject() : null;
        } catch (RuntimeException _) {
            return null;
        }
    }

    /**
     * Learn from a failed call. Only exhausted credit marks anything; a rate limit on a host with a
     * usage source whose last reading has quota windows just makes the next route re-read the usage, since a
     * spent session window surfaces as a 429 before the fraction next refreshes. A reading without windows has
     * no such window, and each read counts against the account's ten a minute. With the guard off there is no
     * fraction to re-read, so neither failure hastens the hourly read.
     */
    public static void noteFailure(Throwable failure) {
        if (!(failure instanceof LlmException e)) return;
        var f = e.failure();
        if (f == null) return;
        var provider = ProviderRegistry.get(f.provider());
        var usageSource = provider != null && hasUsageSource(provider.config());
        switch (f.remedy()) {
            case QUOTA_EXHAUSTED -> {
                var model = f.model();
                if (usageSource && model != null) {
                    markUnavailable(f.provider() + "/" + model, MODEL_QUOTA_COOLDOWN);
                } else {
                    markUnavailable(f.provider(), PROVIDER_QUOTA_COOLDOWN);
                }
                if (usageSource) hastenRead(f.provider());
            }
            case RATE_LIMITED -> {
                var last = SNAPSHOTS.get(new Key(f.provider(), null));
                if (usageSource && last != null && !last.windows().isEmpty()) hastenRead(f.provider());
            }
            case IN_FLIGHT_BUDGET, INVALID_KEY, MODEL_NOT_FOUND, CONTEXT_WINDOW_EXCEEDED, PROVIDER_PAUSED,
                 PROVIDER_ISOLATED, UNCLASSIFIED -> {
                // Other failures say nothing about credit.
            }
        }
    }

    /** True while a quota failure has marked {@code provider}, or {@code model} on it, unavailable. */
    public static boolean isMarkedUnavailable(String provider, String model) {
        return activeMark(provider) || activeMark(provider + "/" + model);
    }

    /** The router's own readings, by provider. */
    public static Map<String, Snapshot> snapshots() {
        var out = new LinkedHashMap<String, Snapshot>();
        SNAPSHOTS.forEach((k, snapshot) -> {
            if (k.range() == null) out.put(k.provider(), snapshot);
        });
        return out;
    }

    /** Active unavailability marks, keyed {@code provider} or {@code provider/model}. */
    public static Map<String, Instant> unavailableMarks() {
        var now = AppClock.now();
        var out = new LinkedHashMap<String, Instant>();
        UNAVAILABLE_UNTIL.forEach((k, until) -> {
            if (until.isAfter(now)) out.put(k, until);
        });
        return out;
    }

    public static void putSnapshotForTest(String provider, Map<String, Double> windows) {
        putSnapshotForTest(provider, new Snapshot(windows, AppClock.now()));
    }

    /** {@code snapshot} as the router's fresh reading of {@code provider}. */
    public static void putSnapshotForTest(String provider, Snapshot snapshot) {
        var key = new Key(provider, null);
        SNAPSHOTS.put(key, snapshot);
        LAST_ATTEMPT.put(key, AppClock.now());
    }

    /**
     * {@code snapshot} as a fresh read of {@code provider}'s history over {@code range}, or a read that found nothing when
     * it is null: either way no read of ollama.com starts for a minute, which a test's canned transport could not reach.
     */
    public static void putHistoryForTest(String provider, Range range, @Nullable Snapshot snapshot) {
        var key = new Key(provider, range);
        if (snapshot != null) SNAPSHOTS.put(key, snapshot);
        else SNAPSHOTS.remove(key);
        LAST_ATTEMPT.put(key, AppClock.now());
        IN_FLIGHT.remove(key);
    }

    /**
     * A read of {@code provider}'s history over {@code range} under way since just now and not landed, as
     * {@link #cachedHistory} starts one, until {@link #putHistoryForTest} lands it: no test transport reaches its thread.
     */
    public static void putHistoryInFlightForTest(String provider, Range range) {
        var key = new Key(provider, range);
        LAST_ATTEMPT.put(key, AppClock.now());
        IN_FLIGHT.add(key);
    }

    public static void clearForTest(String provider) {
        SNAPSHOTS.keySet().removeIf(k -> k.provider().equals(provider));
        IN_FLIGHT.removeIf(k -> k.provider().equals(provider));
        LAST_ATTEMPT.keySet().removeIf(k -> k.provider().equals(provider));
        WARNED.removeIf(k -> k.provider().equals(provider));
        GUARD_OFF.remove(provider);
        GUARD_OFF_WARNED.remove(provider);
        RETRY_AFTER.remove(provider);
        UNAVAILABLE_UNTIL.keySet().removeIf(k -> k.equals(provider) || k.startsWith(provider + "/"));
        FETCH_LOCKS.keySet().removeIf(k -> k.provider().equals(provider));
        CHARGED_FROM.remove(provider);
        CHARGED_FROM_READ.remove(provider);
    }

    /** Never stale while a 429 holds the provider off, so no read is started before its {@code Retry-After}. */
    private static boolean isStale(Key key) {
        if (backingOff(key.provider())) return false;
        var last = LAST_ATTEMPT.get(key);
        var maxAge = key.range() == null && GUARD_OFF.contains(key.provider()) ? GUARD_OFF_RECHECK : TTL;
        return last == null || !last.plus(maxAge).isAfter(AppClock.now());
    }

    private static void hastenRead(String provider) {
        if (!GUARD_OFF.contains(provider)) LAST_ATTEMPT.remove(new Key(provider, null));
    }

    private static void markUnavailable(String key, Duration cooldown) {
        var until = AppClock.now().plus(cooldown);
        UNAVAILABLE_UNTIL.put(key, until);
        EventLogger.warn("router", "%s is out of credit: not routing to it until %s".formatted(key, until));
    }

    private static boolean activeMark(String key) {
        var until = UNAVAILABLE_UNTIL.get(key);
        if (until == null) return false;
        if (until.isAfter(AppClock.now())) return true;
        UNAVAILABLE_UNTIL.remove(key, until);
        return false;
    }

    /** One warning per read and failure: a key warns again only after a read of it has succeeded. */
    private static void warnOnce(Key key, String why) {
        if (!WARNED.add(key)) return;
        var range = key.range();
        if (range == null) {
            EventLogger.warn("router", "Could not read the balance for provider '%s' (%s); its budget guard is blind until it can"
                    .formatted(key.provider(), why));
        } else {
            EventLogger.warn("router", "Could not read the %s request history for provider '%s' (%s)"
                    .formatted(range.param, key.provider(), why));
        }
    }

    /**
     * Track whether the router's read still gives the guard a figure to act on. Going without one warns once per
     * process, however many refreshes follow; its return is logged on every recovery.
     */
    private static void noteGuard(String provider, Snapshot reading) {
        if (reading.guarded()) {
            if (GUARD_OFF.remove(provider)) {
                var carries = new ArrayList<String>(2);
                if (!reading.windows().isEmpty()) carries.add("quota windows");
                if (reading.creditUsed() != null) carries.add("included credit");
                EventLogger.info("router", "Usage for provider '%s' carries %s; its budget guard is back on"
                        .formatted(provider, String.join(" and ", carries)));
            }
        } else if (GUARD_OFF.add(provider) && GUARD_OFF_WARNED.add(provider)) {
            EventLogger.warn("router", ("Usage for provider '%s' reports neither quota windows nor included credit, so its "
                    + "budget guard is off; the router relies on 402 and 429 replies to bench it").formatted(provider));
        }
    }

    private static @Nullable String host(String baseUrl) {
        try {
            var h = URI.create(baseUrl.trim()).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static @Nullable String origin(String baseUrl) {
        try {
            var uri = URI.create(baseUrl.trim());
            if (uri.getScheme() == null || uri.getHost() == null) return null;
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
        } catch (IllegalArgumentException _) {
            return null;
        }
    }
}
