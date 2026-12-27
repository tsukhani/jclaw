package services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ProviderConfig;
import llm.PaymentModality;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What each subscription's turns would have cost at its provider's published per-model prices, fleet-wide, over the
 * last 7 days, the last 30 days and all time, beside the share of the monthly fee each window accrues (JF-1353). Chat
 * Cost weighs the two to say whether the subscription is worth its fee; only Ollama Cloud publishes prices
 * ({@link OllamaCloudRates}), so another subscription gets its fees alone.
 *
 * <p>Every window's fee is {@code monthly × days ÷ 30}. 7 and 30 days start at the latest of their own start, the
 * subscription's start date and the Chat Cost reset. All starts at the later of the reset and the start date, else the
 * provider's first turn, else the earliest turn of any provider, so an unused subscription's fee still shows. The panel
 * shows these fees, so the verdict weighs exactly what the panel bills.
 *
 * <p>The operator can measure the verdicts from the start date instead ({@link MeasureFrom}): a subscription
 * measured so, with a start date, also gets verdict windows that ignore the reset, 7 and 30 days starting at the later of
 * their own start and the start date and All at the start date. The windows above and their fees stay cut at the reset,
 * since Chat Cost's tables bill them.
 *
 * <p>A credit plan also gets its {@link AccountShare}: this instance's turns over the span its provider's own count of the
 * account covers, which neither the reset nor that choice cuts (JF-1428).
 *
 * <p>A request reads the last 30 days of usage, or back to the UTC day a credit period of up to 31 days began on, once: All's
 * figures before then are held per provider. The request that finds them missing, stale or built for other prices, start
 * date, fee, reset, choice of where to measure from or credit period's start rebuilds them, one rebuild at a time,
 * reading back to the start date or the reset, or to the first turn of any provider when a subscription has no start
 * date; it does so at most every {@link #REBUILD_EVERY} otherwise, so a deleted conversation leaves the figure by then.
 */
public final class SubscriptionValue {

    private SubscriptionValue() {}

    private static final double DAY_MS = Duration.ofDays(1).toMillis();
    private static final double PER_MILLION = 1_000_000d;
    private static final Duration READ_BACK = Duration.ofDays(30);
    /** The longest credit period Ollama bills, a calendar month, so its first day is never left out. */
    private static final Duration CREDIT_READ_BACK = Duration.ofDays(31);
    static final Duration REBUILD_EVERY = Duration.ofMinutes(10);

    /** One turn's usage record: when it ran, the provider it counts under, and its usage JSON. */
    public record Turn(Instant at, String provider, String usageJson) {}

    /** Where a subscription's money's-worth verdicts start: {@code provider.<name>.subscriptionMeasureFrom}. */
    public enum MeasureFrom {
        /** The later of the start date and the Chat Cost reset, as every fee: the choice until one is made. */
        RESET("reset"),
        /** The start date, whatever the reset; with no start date set, as {@link #RESET}. */
        START_DATE("start-date");

        private final String value;

        MeasureFrom(String value) {
            this.value = value;
        }

        /** As stored and sent. */
        public String value() {
            return value;
        }

        /** The choice {@code value} names exactly; null for any other value. */
        public static @Nullable MeasureFrom parse(@Nullable String value) {
            for (var m : values()) {
                if (m.value.equals(value)) return m;
            }
            return null;
        }
    }

    /**
     * A subscription as Chat Cost bills it.
     *
     * @param credit         its provider's last credit reading; null without one
     * @param chargedFrom    when its provider began charging the account in dollars this credit period; null when not
     *                       learned
     * @param outOfTurnSince when this instance first recorded a call outside its turns ({@link OutOfTurnCalls}); null
     *                       before it did
     */
    public record Plan(String provider, double monthlyUsd, @Nullable LocalDate startedAt,
                       SubscriptionUsage.@Nullable Credit credit, MeasureFrom measureFrom, @Nullable Instant chargedFrom,
                       @Nullable Instant outOfTurnSince) {

        public Plan(String provider, double monthlyUsd, @Nullable LocalDate startedAt,
                    SubscriptionUsage.@Nullable Credit credit, MeasureFrom measureFrom) {
            this(provider, monthlyUsd, startedAt, credit, measureFrom, null);
        }

        public Plan(String provider, double monthlyUsd, @Nullable LocalDate startedAt,
                    SubscriptionUsage.@Nullable Credit credit, MeasureFrom measureFrom, @Nullable Instant chargedFrom) {
            this(provider, monthlyUsd, startedAt, credit, measureFrom, chargedFrom, null);
        }

        /** When its provider's current credit period began, or began charging in dollars when that is later. */
        @Nullable Instant creditFrom() {
            var periodFrom = credit != null ? credit.periodFrom() : null;
            if (periodFrom == null) return null;
            return chargedFrom != null && chargedFrom.isAfter(periodFrom) ? chargedFrom : periodFrom;
        }

        /** Measured from its start date: the verdicts then ignore the reset. */
        boolean fromStartDate() {
            return measureFrom == MeasureFrom.START_DATE && startedAt != null;
        }
    }

    /**
     * One model's turns in a window.
     *
     * @param tokens        prompt and output tokens
     * @param value         at the published prices; null when none of its tokens could be priced
     * @param offPeakTokens tokens of its turns priced at the off-peak prices
     */
    public record ModelValue(String modelId, int turns, long tokens, long uncachedInput, long cached, long output,
                             @Nullable Double value, long unpricedTokens, double inputCost, double cachedCost,
                             double outputCost, OllamaCloudRates.@Nullable Rates rates,
                             OllamaCloudRates.@Nullable Rates offPeakRates, long offPeakTokens) {}

    /**
     * @param days      fractional days from {@code from} to {@code to}
     * @param fee       the monthly fee × {@code days} ÷ 30
     * @param startKind what decided {@code from}: {@code window} (its own length), {@code start-date}, {@code reset};
     *                  for all time also {@code first-turn} (no start date), {@code earliest-turn} (no start date and no
     *                  turn of this provider: the earliest turn of any provider) or {@code none} (no turn at all)
     * @param turns     the turns this provider served, a failed-over turn counted once, under its first part's provider
     * @param value     at the published prices; null when the provider publishes none
     */
    public record Window(String key, String from, String to, double days, double fee, String startKind, int turns,
                         long tokens, long cached, @Nullable Double value, long unpricedTokens,
                         List<String> unpricedModels, List<ModelValue> models) {}

    /**
     * This instance's part of what its provider counts for the whole account: its turns, and the calls and searches no
     * turn records ({@link OutOfTurnCalls}), since the credit period's start, or since its provider began charging in
     * dollars if that is later, at most a 31-day period ago. Neither the reset nor the measure-from choice cuts it, since
     * the provider's count knows of neither and Chat Cost divides one by the other.
     *
     * @param value            this instance's turns and calls at the published prices, and its searches at what the
     *                         provider charged the account for one on average over the rows by model
     * @param unpricedTokens   their tokens no published price covers, which make {@code value} a floor
     * @param calls            plain chat calls no turn records, such as a compaction summary or the Chrome bridge's finder
     * @param searches         web searches through the provider's own search
     * @param unpricedSearches searches left out of {@code value} while no charged search in the history gives a price,
     *                         which make it a floor too
     * @param outOfTurnFrom    when this instance began recording its calls and searches, set only while that is later
     *                         than {@code from}: none before it is counted
     * @param byModel          the span by model beside the provider's history; null while no history read is at hand
     * @param history          where the read of that history stands, a {@link SubscriptionUsage.HistoryState} value:
     *                         {@code pending} while none is at hand and one is under way, when the searches and
     *                         {@code byModel} only wait for it
     */
    public record AccountShare(String from, double value, long unpricedTokens, int turns, int calls, int searches,
                               int unpricedSearches, @Nullable String outOfTurnFrom, @Nullable ByModel byModel,
                               String history) {}

    /**
     * The provider's history by model beside this instance's turns, both from {@code from} to {@code to}, when the
     * history was read. {@code from} is where the history bucket holding the share's start begins, moved on to when
     * charging began and past each finished bucket that counts requests and no dollars: a day bucket that straddles a
     * period's renewal holds charges from before it, so both sides start where the bucket does.
     *
     * @param models every model either side names, the most the account spent on first
     */
    public record ByModel(String from, String to, List<ModelShare> models) {}

    /**
     * @param value      this instance's turns and calls at the published prices, or its web searches at the account's
     *                   average charge for one; null for a model the published prices do not list, and for searches
     *                   while no charged search gives a price
     * @param accountUsd what the provider charged the whole account; null when its history names no charge for it
     */
    public record ModelShare(String model, @Nullable Double value, long unpricedTokens, @Nullable Double accountUsd) {}

    /**
     * @param ratesFetchedAt when the published prices were last read; null when the provider has none stored
     * @param measureFrom    the operator's {@link MeasureFrom} choice, as stored: {@code reset} or {@code start-date}
     * @param verdictWindows 7d, 30d and all measured from the start date, ignoring the reset; null unless measured from
     *                       a start date that is set, when the verdicts weigh {@code windows}
     * @param accountShare   null without a cached credit reading or published prices
     */
    public record ProviderValue(String provider, double monthlyUsd, @Nullable String startedAt,
                                @Nullable String firstTurnAt, @Nullable String ratesFetchedAt, List<Window> windows,
                                String measureFrom, @Nullable List<Window> verdictWindows,
                                @Nullable AccountShare accountShare) {}

    /**
     * All's figures for the turns up to {@code builtAt}, and what decided where All starts. {@code fromStart} holds the
     * figures from the start date for a plan measured from it, and is null otherwise.
     */
    private record Held(Key key, Instant builtAt, @Nullable Instant firstTurn, @Nullable Instant from, String kind,
                        Acc acc, @Nullable Acc fromStart) {}

    /** What a held figure was built from: a change in any of it rebuilds the figure. */
    private record Key(@Nullable Instant ratesFetchedAt, @Nullable LocalDate startedAt, double monthlyUsd,
                       @Nullable Instant resetAt, boolean fromStartDate, @Nullable Instant creditFrom) {}

    private static final Map<String, Held> HELD = new ConcurrentHashMap<>();

    /** Forget every held All figure, so a test's next read rebuilds from its own rows. */
    public static void forgetForTest() {
        HELD.clear();
    }

    /** Every subscription provider's windows, fleet-wide, read from the database as of {@code now}. */
    public static List<ProviderValue> forFleet(@Nullable Instant resetAt, Instant now) {
        return forFleet(resetAt, now, null, List.of());
    }

    /**
     * As {@link #forFleet(Instant, Instant)}, given the fleet-wide usage rows the caller already read from
     * {@code readFrom}, so rows that cover what this needs are not read again.
     */
    public static List<ProviderValue> forFleet(@Nullable Instant resetAt, Instant now, @Nullable Instant readFrom,
                                               List<UsageTurns.Row> read) {
        var reader = new Reader(readFrom, read);
        var zone = TimezoneResolver.appZone();
        var plans = new ArrayList<Plan>();
        var configs = new HashMap<String, ProviderConfig>();
        for (var provider : ProviderRegistry.listAll()) {
            var config = provider.config();
            if (config.paymentModality() != PaymentModality.SUBSCRIPTION) continue;
            var snapshot = SubscriptionUsage.snapshots().get(config.name());
            var credit = snapshot != null ? snapshot.credit() : null;
            var periodFrom = credit != null ? credit.periodFrom() : null;
            plans.add(new Plan(config.name(), config.subscriptionMonthlyUsd().doubleValue(),
                    config.subscriptionStartedAt(), credit, measureFrom(config.name()),
                    periodFrom != null ? SubscriptionUsage.chargedFrom(config.name(), periodFrom) : null,
                    OutOfTurnCalls.recordingSince()));
            configs.put(config.name(), config);
        }
        if (plans.isEmpty()) return List.of();
        var names = plans.stream().map(Plan::provider).collect(Collectors.toUnmodifiableSet());
        var table = OllamaCloudRates.stored();
        Function<String, OllamaCloudRates.@Nullable Table> ratesFor =
                name -> OllamaCloudRates.PROVIDER.equals(name) ? table : null;

        var mine = held(plans, ratesFor, names, reader, resetAt, now, zone);
        var recentFrom = now.minus(READ_BACK);
        // A verdict measured from the start date reaches back past the reset, 30 days at most, as without one.
        if (resetAt != null && resetAt.isAfter(recentFrom) && plans.stream().noneMatch(Plan::fromStartDate)) {
            recentFrom = resetAt;
        }
        var histories = new HashMap<String, SubscriptionUsage.CachedHistory>();
        for (var plan : plans) {
            var shareFrom = creditFloor(plan, now);
            if (shareFrom == null) continue;
            // The share ignores the reset, and its rows by model can start where the UTC day of its start does.
            var day = shareFrom.truncatedTo(ChronoUnit.DAYS);
            if (day.isBefore(recentFrom)) recentFrom = day;
            if (ratesFor.apply(plan.provider()) == null) continue;
            histories.put(plan.provider(), SubscriptionUsage.cachedHistory(
                    Objects.requireNonNull(configs.get(plan.provider())), historyRange(shareFrom, now)));
        }
        var recent = parts(turns(reader.since(recentFrom), names));
        var outOfTurn = OutOfTurnCalls.since(recentFrom);
        var out = new ArrayList<ProviderValue>();
        for (var plan : plans) {
            var rates = ratesFor.apply(plan.provider());
            out.add(value(plan, Objects.requireNonNull(mine.get(plan.provider())), recent, rates,
                    histories.getOrDefault(plan.provider(), NOT_READ), unrecorded(plan.provider(), outOfTurn, rates, now),
                    resetAt, now, zone));
        }
        return out;
    }

    /** For a plan whose share is not drawn, so no history was asked for. */
    private static final SubscriptionUsage.CachedHistory NOT_READ =
            new SubscriptionUsage.CachedHistory(null, SubscriptionUsage.HistoryState.UNAVAILABLE);

    /**
     * The shortest history whose buckets reach back to {@code from}: a day's, in hours, else 7 or 30 days', in UTC days.
     * Each limit stops a bucket short of its range, whose first bucket can start after the range's own start.
     */
    private static SubscriptionUsage.Range historyRange(Instant from, Instant now) {
        var age = Duration.between(from, now);
        if (age.compareTo(Duration.ofHours(23)) <= 0) return SubscriptionUsage.Range.DAY;
        if (age.compareTo(Duration.ofDays(6)) <= 0) return SubscriptionUsage.Range.WEEK;
        return SubscriptionUsage.Range.MONTH;
    }

    /** The stored choice; absent, or a value no write could store, is the last reset. */
    private static MeasureFrom measureFrom(String provider) {
        var choice = MeasureFrom.parse(ConfigService.get("provider." + provider
                + ProviderRegistry.SUBSCRIPTION_MEASURE_FROM_SUFFIX));
        return choice != null ? choice : MeasureFrom.RESET;
    }

    private static final ReentrantLock REBUILD = new ReentrantLock();

    /**
     * Each plan's held All figures, rebuilding those missing or stale. One rebuild runs at a time: a request that finds
     * one running uses the figures already held when they were built for its prices, start date, fee, reset,
     * whether it is measured from its start date and its credit period's start, and waits for the rebuild otherwise. A rebuilt figure is held only while no newer one is, so a request that read the
     * settings before a change never replaces the figure built after it; each request uses the figures it built.
     */
    private static Map<String, Held> held(List<Plan> plans,
                                          Function<String, OllamaCloudRates.@Nullable Table> ratesFor,
                                          Set<String> names, Reader reader, @Nullable Instant resetAt, Instant now,
                                          ZoneId zone) {
        var mine = new LinkedHashMap<String, Held>();
        var stale = stale(plans, ratesFor, resetAt, now, mine);
        if (stale.isEmpty()) return mine;
        var mustWait = stale.stream().anyMatch(p -> {
            var held = HELD.get(p.provider());
            return held == null || !held.key().equals(key(p, ratesFor.apply(p.provider()), resetAt));
        });
        if (!REBUILD.tryLock()) {
            if (!mustWait) {
                stale.forEach(p -> mine.put(p.provider(), Objects.requireNonNull(HELD.get(p.provider()))));
                return mine;
            }
            REBUILD.lock();
        }
        try {
            stale = stale(stale, ratesFor, resetAt, now, mine);
            if (stale.isEmpty()) return mine;
            var since = stale.stream().map(p -> lowerBound(p, resetAt, zone)).min(Comparator.naturalOrder())
                    .orElse(Instant.EPOCH);
            var rows = reader.since(since);
            var earliest = rows.stream().map(UsageTurns.Row::at).filter(at -> !at.isAfter(now))
                    .min(Comparator.naturalOrder()).orElse(null);
            var parts = parts(turns(rows, names));
            for (var plan : stale) {
                var built = hold(plan, parts, earliest, ratesFor.apply(plan.provider()), resetAt, now, zone);
                HELD.compute(plan.provider(), (_, held) ->
                        held == null || !held.builtAt().isAfter(built.builtAt()) ? built : held);
                mine.put(plan.provider(), built);
            }
            return mine;
        } finally {
            REBUILD.unlock();
        }
    }

    /** The plans whose held figures are missing or stale; each other plan's are put in {@code fresh}. */
    private static List<Plan> stale(List<Plan> plans, Function<String, OllamaCloudRates.@Nullable Table> ratesFor,
                                    @Nullable Instant resetAt, Instant now, Map<String, Held> fresh) {
        var out = new ArrayList<Plan>();
        for (var plan : plans) {
            var held = HELD.get(plan.provider());
            if (fresh(held, key(plan, ratesFor.apply(plan.provider()), resetAt), now)) {
                fresh.put(plan.provider(), Objects.requireNonNull(held));
            } else {
                out.add(plan);
            }
        }
        return out;
    }

    /** Usage read once per request: a read from an earlier point serves every later one. */
    private static final class Reader {
        private @Nullable Instant from;
        private List<UsageTurns.Row> rows;

        Reader(@Nullable Instant from, List<UsageTurns.Row> rows) {
            this.from = from;
            this.rows = rows;
        }

        List<UsageTurns.Row> since(Instant at) {
            var readFrom = from;
            if (readFrom == null || at.isBefore(readFrom)) {
                rows = UsageTurns.since(at, null, null);
                from = at;
                return rows;
            }
            return rows.stream().filter(r -> !r.at().isBefore(at)).toList();
        }
    }

    /**
     * The earliest a plan's credit period figure reaches back: its start, or when its provider began charging in dollars
     * if that is later, at most one period ago; null with none.
     */
    private static @Nullable Instant creditFloor(Plan plan, Instant now) {
        var creditFrom = plan.creditFrom();
        if (creditFrom == null) return null;
        var periodAgo = now.minus(CREDIT_READ_BACK);
        return creditFrom.isBefore(periodAgo) ? periodAgo : creditFrom;
    }

    private static Key key(Plan plan, OllamaCloudRates.@Nullable Table table, @Nullable Instant resetAt) {
        return new Key(table != null ? table.fetchedAt() : null, plan.startedAt(), plan.monthlyUsd(), resetAt,
                plan.fromStartDate(), plan.creditFrom());
    }

    private static boolean fresh(@Nullable Held held, Key key, Instant now) {
        return held != null && held.key().equals(key) && now.isBefore(held.builtAt().plus(REBUILD_EVERY));
    }

    /**
     * The earliest turn a rebuild of {@code plan} needs: from its start date or the reset, else every turn; from its start
     * date when measured from it.
     */
    private static Instant lowerBound(Plan plan, @Nullable Instant resetAt, ZoneId zone) {
        var started = plan.startedAt();
        if (started == null) return Instant.EPOCH;
        var start = started.atStartOfDay(zone).toInstant();
        return resetAt != null && resetAt.isAfter(start) && !plan.fromStartDate() ? resetAt : start;
    }

    /**
     * The rows that can count for a subscription, each under the provider its record names. Most rows are another
     * provider's, and one whose conversation is none of {@code providers} and whose record names none of them anywhere
     * cannot hold a part of theirs, failover included, so it is never parsed.
     */
    private static List<Turn> turns(List<UsageTurns.Row> rows, Set<String> providers) {
        var out = new ArrayList<Turn>();
        for (var r : rows) {
            if (providers.contains(r.provider()) || providers.stream().anyMatch(r.usageJson()::contains)) {
                out.add(new Turn(r.at(), UsageTurns.recordedProvider(r.usageJson(), r.provider()), r.usageJson()));
            }
        }
        return out;
    }

    private static @Nullable Instant earliestTurn(List<Turn> turns, Instant now) {
        return turns.stream().map(Turn::at).filter(at -> !at.isAfter(now)).min(Comparator.naturalOrder()).orElse(null);
    }

    /**
     * The windows of each plan over {@code turns}, as of {@code now}, built in full: a pure function of its arguments, so
     * a test can pin the clock and the prices. {@code ratesFor} gives a provider's published prices, or null when it has
     * none. {@code turns} holds every provider's turns, back to each plan's start date, or, for a plan with none, to the
     * first turn of any provider, which All then starts at when the plan's provider has no turn.
     */
    public static List<ProviderValue> compute(List<Plan> plans, List<Turn> turns, @Nullable Instant resetAt, Instant now,
                                              ZoneId zone,
                                              Function<String, OllamaCloudRates.@Nullable Table> ratesFor) {
        return compute(plans, turns, resetAt, now, zone, ratesFor, _ -> NOT_READ, List.of());
    }

    /**
     * As {@link #compute(List, List, Instant, Instant, ZoneId, Function)}, with where each provider's history read
     * stands, and the calls no turn records.
     */
    @SuppressWarnings("java:S107") // compute's own arguments and the two the share adds
    public static List<ProviderValue> compute(List<Plan> plans, List<Turn> turns, @Nullable Instant resetAt, Instant now,
                                              ZoneId zone,
                                              Function<String, OllamaCloudRates.@Nullable Table> ratesFor,
                                              Function<String, SubscriptionUsage.CachedHistory> historyFor,
                                              List<OutOfTurnCalls.Call> outOfTurn) {
        var parts = parts(turns);
        var earliest = earliestTurn(turns, now);
        var out = new ArrayList<ProviderValue>();
        for (var plan : plans) {
            var table = ratesFor.apply(plan.provider());
            var held = hold(plan, parts, earliest, table, resetAt, now, zone);
            out.add(value(plan, held, parts, table, historyFor.apply(plan.provider()),
                    unrecorded(plan.provider(), outOfTurn, table, now), resetAt, now, zone));
        }
        return out;
    }

    /** {@code provider}'s calls and searches outside its turns, up to {@code now}: the calls priced as a turn's parts are. */
    private record Unrecorded(List<PricedPart> calls, List<Instant> searches) {}

    private static Unrecorded unrecorded(String provider, List<OutOfTurnCalls.Call> outOfTurn,
                                         OllamaCloudRates.@Nullable Table table, Instant now) {
        var calls = new ArrayList<PricedPart>();
        var searches = new ArrayList<Instant>();
        for (var c : outOfTurn) {
            if (!c.provider().equals(provider) || c.at().isAfter(now)) continue;
            if (c.search()) {
                searches.add(c.at());
                continue;
            }
            var tokens = new Tokens(c.promptTokens() - c.cachedTokens(), c.cachedTokens(), c.completionTokens());
            if (tokens.total() > 0) calls.add(price(new Part(c.at(), provider, c.modelId(), tokens, false), table));
        }
        return new Unrecorded(List.copyOf(calls), List.copyOf(searches));
    }

    private static Held hold(Plan plan, List<Part> parts, @Nullable Instant earliestAny,
                             OllamaCloudRates.@Nullable Table table, @Nullable Instant resetAt, Instant builtAt,
                             ZoneId zone) {
        var own = parts.stream().filter(p -> p.provider().equals(plan.provider()) && !p.at().isAfter(builtAt)).toList();
        Instant firstTurn = own.stream().map(Part::at).min(Comparator.naturalOrder()).orElse(null);
        var started = plan.startedAt();
        Instant from;
        String kind;
        if (started != null) {
            from = started.atStartOfDay(zone).toInstant();
            kind = "start-date";
        } else if (firstTurn != null) {
            from = firstTurn;
            kind = "first-turn";
        } else {
            from = earliestAny;
            kind = "earliest-turn";
        }
        if (resetAt != null && (from == null || resetAt.isAfter(from))) {
            from = resetAt;
            kind = "reset";
        }
        if (from == null) kind = "none";
        var acc = new Acc();
        var fromStart = plan.fromStartDate() ? new Acc() : null;
        var floor = started != null && fromStart != null ? started.atStartOfDay(zone).toInstant() : from;
        if (floor != null) {
            for (var part : own) {
                if (part.at().isBefore(floor)) continue;
                var priced = price(part, table);
                if (fromStart != null) fromStart.add(priced);
                if (from != null && !part.at().isBefore(from)) acc.add(priced);
            }
        }
        return new Held(key(plan, table, resetAt), builtAt, firstTurn, from, kind, acc, fromStart);
    }

    @SuppressWarnings("java:S107") // the windows' arguments and the share's
    private static ProviderValue value(Plan plan, Held held, List<Part> recent, OllamaCloudRates.@Nullable Table table,
                                       SubscriptionUsage.CachedHistory history, Unrecorded unrecorded,
                                       @Nullable Instant resetAt, Instant now, ZoneId zone) {
        var own = recent.stream()
                .filter(p -> p.provider().equals(plan.provider()) && !p.at().isAfter(now))
                .map(p -> price(p, table))
                .toList();
        var started = plan.startedAt();
        var start = started != null ? started.atStartOfDay(zone).toInstant() : null;

        var allFrom = held.from() != null ? held.from() : now;
        var all = held.acc().copy();
        own.stream().filter(p -> p.at().isAfter(held.builtAt()) && !p.at().isBefore(allFrom)).forEach(all::add);

        var windows = List.of(
                window("7d", windowFrom(now.minus(Duration.ofDays(7)), start, resetAt), own, plan, table, now),
                window("30d", windowFrom(now.minus(Duration.ofDays(30)), start, resetAt), own, plan, table, now),
                window("all", new From(allFrom, held.kind()), all, plan, table, now));

        List<Window> verdictWindows = null;
        var heldFromStart = held.fromStart();
        if (heldFromStart != null && start != null) {
            var fromStart = heldFromStart.copy();
            own.stream().filter(p -> p.at().isAfter(held.builtAt()) && !p.at().isBefore(start)).forEach(fromStart::add);
            verdictWindows = List.of(
                    window("7d", windowFrom(now.minus(Duration.ofDays(7)), start, null), own, plan, table, now),
                    window("30d", windowFrom(now.minus(Duration.ofDays(30)), start, null), own, plan, table, now),
                    window("all", new From(start, "start-date"), fromStart, plan, table, now));
        }

        var fetchedAt = table != null ? table.fetchedAt() : null;
        var firstTurn = held.firstTurn();
        return new ProviderValue(plan.provider(), plan.monthlyUsd(), started != null ? started.toString() : null,
                firstTurn != null ? firstTurn.toString() : null, fetchedAt != null ? fetchedAt.toString() : null,
                windows, plan.measureFrom().value(), verdictWindows,
                accountShare(plan, own, unrecorded, table, history, now));
    }

    private record From(Instant at, String kind) {}

    /** A 7- or 30-day window's start: its own, cut by the start date and the reset, never by a first turn. */
    private static From windowFrom(Instant nominal, @Nullable Instant start, @Nullable Instant resetAt) {
        var from = new From(nominal, "window");
        if (start != null && start.isAfter(from.at())) from = new From(start, "start-date");
        if (resetAt != null && resetAt.isAfter(from.at())) from = new From(resetAt, "reset");
        return from;
    }

    private static Window window(String key, From from, List<PricedPart> parts, Plan plan,
                                 OllamaCloudRates.@Nullable Table table, Instant now) {
        var acc = new Acc();
        parts.stream().filter(p -> !p.at().isBefore(from.at())).forEach(acc::add);
        return window(key, from, acc, plan, table, now);
    }

    private static Window window(String key, From from, Acc acc, Plan plan, OllamaCloudRates.@Nullable Table table,
                                 Instant now) {
        var start = from.at().isAfter(now) ? now : from.at();
        var days = Duration.between(start, now).toMillis() / DAY_MS;
        return new Window(key, start.toString(), now.toString(), days, plan.monthlyUsd() * days / 30d, from.kind(),
                acc.turns, acc.tokens, acc.cached, table != null ? acc.value : null, acc.unpricedTokens,
                List.copyOf(acc.unpricedModels), acc.models(table));
    }

    private static @Nullable AccountShare accountShare(Plan plan, List<PricedPart> own, Unrecorded unrecorded,
                                                       OllamaCloudRates.@Nullable Table table,
                                                       SubscriptionUsage.CachedHistory read, Instant now) {
        var from = creditFloor(plan, now);
        if (from == null || table == null) return null;
        var history = read.snapshot();
        var span = history != null ? historySpan(plan, history, from, now) : null;
        var perSearch = span != null ? perSearch(span) : null;
        var acc = new Acc();
        own.stream().filter(p -> !p.at().isBefore(from)).forEach(acc::add);
        var calls = unrecorded.calls().stream().filter(p -> !p.at().isBefore(from)).toList();
        calls.forEach(acc::add);
        var searches = (int) unrecorded.searches().stream().filter(at -> !at.isBefore(from)).count();
        var value = acc.value + (perSearch != null ? searches * perSearch : 0);
        var since = plan.outOfTurnSince();
        return new AccountShare(from.toString(), value, acc.unpricedTokens, acc.turns, calls.size(), searches,
                perSearch != null ? 0 : searches, since != null && since.isAfter(from) ? since.toString() : null,
                span != null ? byModel(span, own, unrecorded, perSearch, table) : null, read.state().value);
    }

    /**
     * The provider's history over the rows by model: from the start of the bucket holding the share's start, moved on to
     * when charging began and past each finished bucket that counts requests and no dollars, to when it was read; and
     * what it charged, with the requests it charged for, by model. Null while the span is empty or charged nothing.
     */
    private record HistorySpan(Instant from, Instant to, Map<String, Double> charged, Map<String, Long> requests) {

        boolean holds(Instant at) {
            return !at.isBefore(from) && !at.isAfter(to);
        }
    }

    private static @Nullable HistorySpan historySpan(Plan plan, SubscriptionUsage.Snapshot history, Instant shareFrom,
                                                     Instant now) {
        var to = history.fetchedAt().isAfter(now) ? now : history.fetchedAt();
        var buckets = history.buckets().stream()
                .filter(b -> b.until().isAfter(shareFrom) && b.from().isBefore(to))
                .sorted(Comparator.comparing(SubscriptionUsage.Bucket::from))
                .toList();
        if (buckets.isEmpty()) return null;
        var from = buckets.getFirst().from();
        var chargedFrom = plan.chargedFrom();
        if (chargedFrom != null && chargedFrom.isAfter(from)) from = chargedFrom;
        for (var b : buckets) {
            // The running bucket is left alone: its newest requests may simply not be priced yet.
            var countsOnly = !b.partial() && b.requestCount() > 0
                    && b.groups().stream().allMatch(g -> g.usageUsd() == null);
            if (countsOnly && b.until().isAfter(from)) from = b.until();
        }
        if (!from.isBefore(to)) return null;
        var charged = new HashMap<String, Double>();
        var requests = new HashMap<String, Long>();
        for (var b : buckets) {
            if (!b.until().isAfter(from)) continue;
            for (var g : b.groups()) {
                var usd = g.usageUsd();
                if (usd == null) continue;
                charged.merge(g.model(), usd, Double::sum);
                requests.merge(g.model(), g.requestCount(), Long::sum);
            }
        }
        return charged.isEmpty() ? null : new HistorySpan(from, to, Map.copyOf(charged), Map.copyOf(requests));
    }

    /**
     * What the provider charged the account for one web search, on average over the span: its price per search varies
     * (from $0.009 to $0.015 an hour on 2026-12-23 and 24), and no published table gives it. Null without one charged.
     */
    private static @Nullable Double perSearch(HistorySpan span) {
        var usd = span.charged().get(OutOfTurnCalls.WEB_SEARCH);
        long requests = span.requests().getOrDefault(OutOfTurnCalls.WEB_SEARCH, 0L);
        return usd != null && requests > 0 ? usd / requests : null;
    }

    private static final Comparator<ModelShare> MOST_SPENT_FIRST = Comparator
            .comparing(ModelShare::accountUsd, Comparator.nullsLast(Comparator.<Double>reverseOrder()))
            .thenComparing(ModelShare::value, Comparator.nullsLast(Comparator.<Double>reverseOrder()))
            .thenComparing(ModelShare::model);

    private static ByModel byModel(HistorySpan span, List<PricedPart> own, Unrecorded unrecorded,
                                   @Nullable Double perSearch, OllamaCloudRates.Table table) {
        var mine = new Acc();
        own.stream().filter(p -> span.holds(p.at())).forEach(mine::add);
        unrecorded.calls().stream().filter(p -> span.holds(p.at())).forEach(mine::add);
        long searches = unrecorded.searches().stream().filter(span::holds).count();
        var models = new TreeSet<>(span.charged().keySet());
        models.addAll(mine.byModel.keySet());
        if (searches > 0) models.add(OutOfTurnCalls.WEB_SEARCH);
        var out = new ArrayList<ModelShare>();
        for (var model : models) {
            var m = mine.byModel.get(model);
            Double value = null;
            if (OutOfTurnCalls.WEB_SEARCH.equals(model)) {
                if (perSearch != null) value = searches * perSearch;
            } else if (table.lookup(model) != null) {
                value = m != null ? m.inputCost + m.cachedCost + m.outputCost : 0d;
            }
            out.add(new ModelShare(model, value, m != null ? m.unpriced : 0, span.charged().get(model)));
        }
        out.sort(MOST_SPENT_FIRST);
        return new ByModel(span.from().toString(), span.to().toString(), List.copyOf(out));
    }

    /** A window's sums over its priced parts, mergeable so held figures and newer turns add up. */
    private static final class Acc {
        int turns;
        long tokens;
        long cached;
        double value;
        long unpricedTokens;
        final Set<String> unpricedModels = new TreeSet<>();
        final Map<String, ModelAcc> byModel = new LinkedHashMap<>();

        void add(PricedPart p) {
            if (p.carriesTurn()) turns++;
            tokens += p.tokens().total();
            cached += p.tokens().cached();
            value += p.value();
            unpricedTokens += p.unpricedTokens();
            if (p.unpricedTokens() > 0) unpricedModels.add(p.modelId());
            byModel.computeIfAbsent(p.modelId(), _ -> new ModelAcc()).add(p);
        }

        Acc copy() {
            var c = new Acc();
            c.turns = turns;
            c.tokens = tokens;
            c.cached = cached;
            c.value = value;
            c.unpricedTokens = unpricedTokens;
            c.unpricedModels.addAll(unpricedModels);
            byModel.forEach((id, m) -> c.byModel.put(id, m.copy()));
            return c;
        }

        List<ModelValue> models(OllamaCloudRates.@Nullable Table table) {
            var out = new ArrayList<ModelValue>();
            byModel.forEach((id, m) -> {
                var rates = table != null ? table.lookup(id) : null;
                var noneCouldBePriced = rates == null || m.unpriced == m.tokens;
                out.add(new ModelValue(id, m.turns, m.tokens, m.uncached, m.cached, m.output,
                        noneCouldBePriced ? null : m.inputCost + m.cachedCost + m.outputCost, m.unpriced, m.inputCost,
                        m.cachedCost, m.outputCost, rates != null ? rates.peak() : null,
                        rates != null ? rates.offPeak() : null, m.offPeakTokens));
            });
            return out;
        }
    }

    private static final class ModelAcc {
        int turns;
        long tokens;
        long uncached;
        long cached;
        long output;
        long unpriced;
        long offPeakTokens;
        double inputCost;
        double cachedCost;
        double outputCost;

        void add(PricedPart p) {
            if (p.carriesTurn()) turns++;
            tokens += p.tokens().total();
            uncached += p.tokens().uncachedInput();
            cached += p.tokens().cached();
            output += p.tokens().output();
            unpriced += p.unpricedTokens();
            inputCost += p.inputCost();
            cachedCost += p.cachedCost();
            outputCost += p.outputCost();
            if (p.offPeak()) offPeakTokens += p.tokens().total();
        }

        ModelAcc copy() {
            var c = new ModelAcc();
            c.turns = turns;
            c.tokens = tokens;
            c.uncached = uncached;
            c.cached = cached;
            c.output = output;
            c.unpriced = unpriced;
            c.offPeakTokens = offPeakTokens;
            c.inputCost = inputCost;
            c.cachedCost = cachedCost;
            c.outputCost = outputCost;
            return c;
        }
    }

    /**
     * A part's tokens. Output is the completion count, or what the total holds beyond the prompt when that is more:
     * Ollama's completion count already holds the thinking it bills, and the {@code reasoning} JClaw records beside it
     * is an estimate from the streamed thinking text, so adding the two would count the thinking twice.
     */
    record Tokens(long uncachedInput, long cached, long output) {
        long total() {
            return uncachedInput + cached + output;
        }

        static Tokens of(JsonObject usage) {
            long prompt = count(usage, "prompt");
            long cached = Math.min(prompt, count(usage, "cached"));
            long completion = count(usage, "completion");
            long beyondPrompt = usage.has("total") ? count(usage, "total") - prompt : 0;
            return new Tokens(prompt - cached, cached, Math.max(completion, beyondPrompt));
        }

        private static long count(JsonObject usage, String field) {
            var e = usage.get(field);
            return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? Math.max(0, e.getAsLong()) : 0;
        }
    }

    /**
     * The tokens one model served in a turn, under that model's provider: a turn's own model's, and its fallback's when
     * it failed over (JF-1251). The first carries the turn, as Chat Cost's tables count it, so a turn counts once.
     */
    private record Part(Instant at, String provider, String modelId, Tokens tokens, boolean carriesTurn) {}

    /** {@code turns} as their parts with tokens; a record with none, or one that does not parse, has no part. */
    private static List<Part> parts(List<Turn> turns) {
        var out = new ArrayList<Part>();
        for (var turn : turns) {
            JsonObject usage;
            try {
                var root = JsonParser.parseString(turn.usageJson());
                if (!root.isJsonObject()) continue;
                usage = root.getAsJsonObject();
            } catch (RuntimeException _) {
                continue;
            }
            var failover = usage.get("failover") instanceof JsonObject f ? f : null;
            var fallbackAnsweredAll = failover != null && usage.has("calls") && Tokens.count(usage, "calls") == 0;
            if (!fallbackAnsweredAll) {
                var modelId = string(usage.get("modelId"));
                add(out, new Part(turn.at(), turn.provider(), modelId != null ? modelId : "(unknown)",
                        Tokens.of(usage), true));
            }
            if (failover != null) {
                var provider = string(failover.get("provider"));
                var model = string(failover.get("model"));
                if (provider != null && model != null) {
                    add(out, new Part(turn.at(), provider, model, Tokens.of(failover), fallbackAnsweredAll));
                }
            }
        }
        return out;
    }

    private static void add(List<Part> into, Part part) {
        if (part.tokens().total() > 0) into.add(part);
    }

    /**
     * A part's cost by kind of token, and the tokens no price covers. A price the page does not give leaves only that
     * kind of token unpriced, and a model it does not list leaves them all.
     */
    private record PricedPart(Instant at, String modelId, Tokens tokens, boolean carriesTurn, double inputCost,
                              double cachedCost, double outputCost, long unpricedTokens, boolean offPeak) {
        double value() {
            return inputCost + cachedCost + outputCost;
        }
    }

    private static PricedPart price(Part part, OllamaCloudRates.@Nullable Table table) {
        var tokens = part.tokens();
        var rates = table != null ? table.lookup(part.modelId()) : null;
        if (rates == null) {
            return new PricedPart(part.at(), part.modelId(), tokens, part.carriesTurn(), 0, 0, 0,
                    table != null ? tokens.total() : 0, false);
        }
        var offPeakRates = rates.offPeak();
        var offPeak = offPeakRates != null && OllamaCloudRates.offPeak(part.at());
        var applied = offPeakRates != null && offPeak ? offPeakRates : rates.peak();
        long unpriced = 0;
        double input = 0;
        double cached = 0;
        double output = 0;
        if (applied.input() != null) input = tokens.uncachedInput() / PER_MILLION * applied.input();
        else unpriced += tokens.uncachedInput();
        if (applied.cachedInput() != null) cached = tokens.cached() / PER_MILLION * applied.cachedInput();
        else unpriced += tokens.cached();
        if (applied.output() != null) output = tokens.output() / PER_MILLION * applied.output();
        else unpriced += tokens.output();
        return new PricedPart(part.at(), part.modelId(), tokens, part.carriesTurn(), input, cached, output, unpriced,
                offPeak);
    }

    private static @Nullable String string(@Nullable JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }
}
