package services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.PaymentModality;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>A request reads no usage older than 30 days: All's figures before then are held per provider, and rebuilt in full
 * from every turn when the prices, the start date, the fee or the reset change, and at most every {@link #REBUILD_EVERY}
 * otherwise, so a deleted conversation leaves the figure by then.
 */
public final class SubscriptionValue {

    private SubscriptionValue() {}

    private static final double DAY_MS = Duration.ofDays(1).toMillis();
    private static final double PER_MILLION = 1_000_000d;
    private static final Duration READ_BACK = Duration.ofDays(30);
    static final Duration REBUILD_EVERY = Duration.ofMinutes(10);

    /** One turn's usage record: when it ran, the provider it counts under, and its usage JSON. */
    public record Turn(Instant at, String provider, String usageJson) {}

    /** A subscription as Chat Cost bills it; {@code creditFrom} is when its provider's current credit period began. */
    public record Plan(String provider, double monthlyUsd, @Nullable LocalDate startedAt, @Nullable Instant creditFrom) {}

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

    /** JClaw's own turns since the latest of the credit period's start, the reset and {@link #READ_BACK} ago. */
    public record CreditPeriod(String from, double value, long unpricedTokens, int turns) {}

    /**
     * @param ratesFetchedAt when the published prices were last read; null when the provider has none stored
     * @param creditPeriod   null without a cached credit reading or published prices
     */
    public record ProviderValue(String provider, double monthlyUsd, @Nullable String startedAt,
                                @Nullable String firstTurnAt, @Nullable String ratesFetchedAt, List<Window> windows,
                                @Nullable CreditPeriod creditPeriod) {}

    /** All's figures for the turns up to {@code builtAt}, and what decided where All starts. */
    private record Held(Key key, Instant builtAt, @Nullable Instant firstTurn, @Nullable Instant from, String kind,
                        Acc acc) {}

    /** What a held figure was built from: a change in any of it rebuilds the figure. */
    private record Key(@Nullable Instant ratesFetchedAt, @Nullable LocalDate startedAt, double monthlyUsd,
                       @Nullable Instant resetAt) {}

    private static final Map<String, Held> HELD = new ConcurrentHashMap<>();

    /** Forget every held All figure, so a test's next read rebuilds from its own rows. */
    public static void forgetForTest() {
        HELD.clear();
    }

    /** Every subscription provider's windows, fleet-wide, read from the database as of {@code now}. */
    public static List<ProviderValue> forFleet(@Nullable Instant resetAt, Instant now) {
        var zone = TimezoneResolver.appZone();
        var plans = new ArrayList<Plan>();
        for (var provider : ProviderRegistry.listAll()) {
            var config = provider.config();
            if (config.paymentModality() != PaymentModality.SUBSCRIPTION) continue;
            var snapshot = SubscriptionUsage.snapshots().get(config.name());
            var credit = snapshot != null ? snapshot.credit() : null;
            plans.add(new Plan(config.name(), config.subscriptionMonthlyUsd().doubleValue(),
                    config.subscriptionStartedAt(), credit != null ? credit.periodFrom() : null));
        }
        if (plans.isEmpty()) return List.of();
        var names = plans.stream().map(Plan::provider).collect(Collectors.toSet());
        var table = OllamaCloudRates.stored();
        Function<String, OllamaCloudRates.@Nullable Table> ratesFor =
                name -> OllamaCloudRates.PROVIDER.equals(name) ? table : null;

        var stale = plans.stream()
                .filter(p -> !fresh(HELD.get(p.provider()), key(p, ratesFor.apply(p.provider()), resetAt), now))
                .toList();
        if (!stale.isEmpty()) {
            var since = stale.stream().map(p -> lowerBound(p, resetAt, zone)).min(Comparator.naturalOrder())
                    .orElse(Instant.EPOCH);
            var rows = UsageTurns.since(since, null, null);
            var earliest = rows.stream().map(UsageTurns.Row::at).filter(at -> !at.isAfter(now))
                    .min(Comparator.naturalOrder()).orElse(null);
            var parts = parts(turns(rows, names));
            for (var plan : stale) {
                HELD.put(plan.provider(), hold(plan, parts, earliest, ratesFor.apply(plan.provider()), resetAt, now,
                        zone));
            }
        }
        var readFrom = now.minus(READ_BACK);
        var recent = parts(turns(UsageTurns.since(resetAt != null && resetAt.isAfter(readFrom) ? resetAt : readFrom,
                null, null), names));
        var out = new ArrayList<ProviderValue>();
        for (var plan : plans) {
            var held = Objects.requireNonNull(HELD.get(plan.provider()));
            out.add(value(plan, held, recent, ratesFor.apply(plan.provider()), resetAt, now, zone));
        }
        return out;
    }

    private static Key key(Plan plan, OllamaCloudRates.@Nullable Table table, @Nullable Instant resetAt) {
        return new Key(table != null ? table.fetchedAt() : null, plan.startedAt(), plan.monthlyUsd(), resetAt);
    }

    private static boolean fresh(@Nullable Held held, Key key, Instant now) {
        return held != null && held.key().equals(key) && now.isBefore(held.builtAt().plus(REBUILD_EVERY));
    }

    /** The earliest turn a rebuild of {@code plan} needs: from its start date or the reset, else every turn. */
    private static Instant lowerBound(Plan plan, @Nullable Instant resetAt, ZoneId zone) {
        var started = plan.startedAt();
        if (started == null) return Instant.EPOCH;
        var start = started.atStartOfDay(zone).toInstant();
        return resetAt != null && resetAt.isAfter(start) ? resetAt : start;
    }

    /**
     * Only the rows that can count for a subscription: most rows are another provider's, and an unparsed one that names
     * none of {@code providers} anywhere cannot hold a part of theirs, failover included.
     */
    private static List<Turn> turns(List<UsageTurns.Row> rows, Set<String> providers) {
        var out = new ArrayList<Turn>();
        for (var r : rows) {
            if (providers.contains(r.provider()) || providers.stream().anyMatch(r.usageJson()::contains)) {
                out.add(new Turn(r.at(), r.provider(), r.usageJson()));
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
     * none. {@code turns} must reach back to each plan's start date, or to the first turn when it has none.
     */
    public static List<ProviderValue> compute(List<Plan> plans, List<Turn> turns, @Nullable Instant resetAt, Instant now,
                                              ZoneId zone,
                                              Function<String, OllamaCloudRates.@Nullable Table> ratesFor) {
        var parts = parts(turns);
        var earliest = earliestTurn(turns, now);
        var out = new ArrayList<ProviderValue>();
        for (var plan : plans) {
            var table = ratesFor.apply(plan.provider());
            var held = hold(plan, parts, earliest, table, resetAt, now, zone);
            out.add(value(plan, held, parts, table, resetAt, now, zone));
        }
        return out;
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
        if (from != null) {
            var start = from;
            own.stream().filter(p -> !p.at().isBefore(start)).forEach(p -> acc.add(price(p, table)));
        }
        return new Held(key(plan, table, resetAt), builtAt, firstTurn, from, kind, acc);
    }

    private static ProviderValue value(Plan plan, Held held, List<Part> recent, OllamaCloudRates.@Nullable Table table,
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
        var fetchedAt = table != null ? table.fetchedAt() : null;
        var firstTurn = held.firstTurn();
        return new ProviderValue(plan.provider(), plan.monthlyUsd(), started != null ? started.toString() : null,
                firstTurn != null ? firstTurn.toString() : null, fetchedAt != null ? fetchedAt.toString() : null,
                windows, creditPeriod(plan, own, table, resetAt, now));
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

    private static @Nullable CreditPeriod creditPeriod(Plan plan, List<PricedPart> parts,
                                                       OllamaCloudRates.@Nullable Table table,
                                                       @Nullable Instant resetAt, Instant now) {
        var creditFrom = plan.creditFrom();
        if (creditFrom == null || table == null) return null;
        var from = creditFrom;
        if (resetAt != null && resetAt.isAfter(from)) from = resetAt;
        var readFrom = now.minus(READ_BACK);
        if (readFrom.isAfter(from)) from = readFrom;
        var acc = new Acc();
        var start = from;
        parts.stream().filter(p -> !p.at().isBefore(start)).forEach(acc::add);
        return new CreditPeriod(from.toString(), acc.value, acc.unpricedTokens, acc.turns);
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
