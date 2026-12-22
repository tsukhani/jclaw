package services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.PaymentModality;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What each subscription's turns would have cost at its provider's published per-model prices, fleet-wide, over the
 * last 7 days, the last 30 days and all time, beside the share of the monthly fee each window accrues (JF-1353). Chat
 * Cost weighs the two to say whether the subscription is worth its fee; only Ollama Cloud publishes prices
 * ({@link OllamaCloudRates}), so another subscription gets its fees alone.
 *
 * <p>Every window's fee is {@code monthly × days ÷ 30}, its days counted from the latest of the window's own start, the
 * subscription's start date (else the provider's first turn) and the Chat Cost reset: the panel shows that fee, so the
 * verdict weighs exactly what the panel bills.
 */
public final class SubscriptionValue {

    private SubscriptionValue() {}

    private static final double DAY_MS = Duration.ofDays(1).toMillis();
    private static final double PER_MILLION = 1_000_000d;

    /** One turn's usage record: when it ran, the provider that served it, and its usage JSON. */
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
     * @param startKind what decided {@code from}: {@code window} (its own length), {@code start-date},
     *                  {@code first-turn} (no start date set), {@code reset}, or {@code none} (all time with no start
     *                  date, no turn and no reset, so no days)
     * @param value     at the published prices; null when the provider publishes none
     */
    public record Window(String key, String from, String to, double days, double fee, String startKind, int turns,
                         long tokens, long cached, @Nullable Double value, long unpricedTokens,
                         List<String> unpricedModels, List<ModelValue> models) {}

    /** JClaw's own turns since the provider's credit period began, or since the reset when that is later. */
    public record CreditPeriod(String from, double value, long unpricedTokens, int turns) {}

    /**
     * @param ratesFetchedAt when the published prices were read; null when the provider has none stored
     * @param creditPeriod   null without a cached credit reading or published prices
     */
    public record ProviderValue(String provider, double monthlyUsd, @Nullable String startedAt,
                                @Nullable String firstTurnAt, @Nullable String ratesFetchedAt, List<Window> windows,
                                @Nullable CreditPeriod creditPeriod) {}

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
        var since = plans.stream().map(p -> lowerBound(p, resetAt, zone)).min(Comparator.naturalOrder())
                .orElse(Instant.EPOCH);
        var names = plans.stream().map(Plan::provider).collect(Collectors.toSet());
        var table = OllamaCloudRates.stored();
        return compute(plans, turnsSince(since, names), resetAt, now, zone,
                name -> OllamaCloudRates.PROVIDER.equals(name) ? table : null);
    }

    /**
     * The earliest turn {@code plan} needs: from its start date or the reset, whichever is later, or from its credit
     * period if that began first; without a start date, every turn, since All then counts from the provider's first.
     */
    private static Instant lowerBound(Plan plan, @Nullable Instant resetAt, ZoneId zone) {
        var started = plan.startedAt();
        if (started == null) return Instant.EPOCH;
        var start = started.atStartOfDay(zone).toInstant();
        var from = resetAt != null && resetAt.isAfter(start) ? resetAt : start;
        var creditFrom = plan.creditFrom();
        return creditFrom != null && creditFrom.isBefore(from) ? creditFrom : from;
    }

    /**
     * The windows of each plan over {@code turns}, as of {@code now}: a pure function of its arguments, so a test can
     * pin the clock and the prices. {@code ratesFor} gives a provider's published prices, or null when it has none.
     */
    public static List<ProviderValue> compute(List<Plan> plans, List<Turn> turns, @Nullable Instant resetAt, Instant now,
                                              ZoneId zone,
                                              Function<String, OllamaCloudRates.@Nullable Table> ratesFor) {
        var out = new ArrayList<ProviderValue>();
        for (var plan : plans) {
            var table = ratesFor.apply(plan.provider());
            var priced = new ArrayList<PricedTurn>();
            for (var turn : turns) {
                if (!turn.provider().equals(plan.provider()) || turn.at().isAfter(now)) continue;
                var p = price(turn, table);
                if (p != null) priced.add(p);
            }
            Instant firstTurn = priced.stream().map(PricedTurn::at).min(Comparator.naturalOrder()).orElse(null);
            var started = plan.startedAt();
            Instant origin = started != null ? started.atStartOfDay(zone).toInstant() : firstTurn;
            var originKind = started != null ? "start-date" : "first-turn";
            var windows = List.of(
                    window("7d", now.minus(Duration.ofDays(7)), origin, originKind, resetAt, now, plan, priced, table),
                    window("30d", now.minus(Duration.ofDays(30)), origin, originKind, resetAt, now, plan, priced, table),
                    window("all", null, origin, originKind, resetAt, now, plan, priced, table));
            var fetchedAt = table != null ? table.fetchedAt() : null;
            out.add(new ProviderValue(plan.provider(), plan.monthlyUsd(), started != null ? started.toString() : null,
                    firstTurn != null ? firstTurn.toString() : null, fetchedAt != null ? fetchedAt.toString() : null,
                    windows, creditPeriod(plan, priced, table, resetAt)));
        }
        return out;
    }

    private static Window window(String key, @Nullable Instant nominal, @Nullable Instant origin, String originKind,
                                 @Nullable Instant resetAt, Instant now, Plan plan, List<PricedTurn> turns,
                                 OllamaCloudRates.@Nullable Table table) {
        Instant from = nominal;
        var kind = "window";
        if (origin != null && (from == null || origin.isAfter(from))) {
            from = origin;
            kind = originKind;
        }
        if (resetAt != null && (from == null || resetAt.isAfter(from))) {
            from = resetAt;
            kind = "reset";
        }
        if (from == null) {
            from = now;
            kind = "none";
        }
        if (from.isAfter(now)) from = now;
        var days = Duration.between(from, now).toMillis() / DAY_MS;
        var start = from;
        var inWindow = turns.stream().filter(t -> !t.at().isBefore(start)).toList();
        var total = Totals.of(inWindow, table != null);
        return new Window(key, from.toString(), now.toString(), days, plan.monthlyUsd() * days / 30d, kind,
                total.turns, total.tokens, total.cached, total.value, total.unpricedTokens,
                List.copyOf(total.unpricedModels), byModel(inWindow, table));
    }

    private static @Nullable CreditPeriod creditPeriod(Plan plan, List<PricedTurn> turns,
                                                       OllamaCloudRates.@Nullable Table table,
                                                       @Nullable Instant resetAt) {
        var creditFrom = plan.creditFrom();
        if (creditFrom == null || table == null) return null;
        var from = resetAt != null && resetAt.isAfter(creditFrom) ? resetAt : creditFrom;
        var total = Totals.of(turns.stream().filter(t -> !t.at().isBefore(from)).toList(), true);
        return new CreditPeriod(from.toString(), total.value != null ? total.value : 0d, total.unpricedTokens,
                total.turns);
    }

    /** A window's sums; {@code value} stays null when the provider publishes no prices. */
    private static final class Totals {
        int turns;
        long tokens;
        long cached;
        @Nullable Double value;
        long unpricedTokens;
        final Set<String> unpricedModels = new TreeSet<>();

        static Totals of(List<PricedTurn> turns, boolean hasRates) {
            var t = new Totals();
            double value = 0;
            for (var turn : turns) {
                t.turns++;
                t.tokens += turn.tokens.total();
                t.cached += turn.tokens.cached();
                if (turn.cost != null) {
                    value += turn.cost.total();
                } else if (hasRates) {
                    t.unpricedTokens += turn.tokens.total();
                    if (turn.tokens.total() > 0) t.unpricedModels.add(turn.modelId);
                }
            }
            t.value = hasRates ? value : null;
            return t;
        }
    }

    private static List<ModelValue> byModel(List<PricedTurn> turns, OllamaCloudRates.@Nullable Table table) {
        var grouped = new LinkedHashMap<String, List<PricedTurn>>();
        for (var turn : turns) grouped.computeIfAbsent(turn.modelId, _ -> new ArrayList<>()).add(turn);
        var out = new ArrayList<ModelValue>();
        for (var entry : grouped.entrySet()) {
            var rates = table != null ? table.lookup(entry.getKey()) : null;
            long tokens = 0;
            long uncached = 0;
            long cached = 0;
            long output = 0;
            long unpriced = 0;
            long offPeakTokens = 0;
            double input = 0;
            double cachedCost = 0;
            double outputCost = 0;
            for (var turn : entry.getValue()) {
                tokens += turn.tokens.total();
                uncached += turn.tokens.uncachedInput();
                cached += turn.tokens.cached();
                output += turn.tokens.output();
                if (turn.cost == null) {
                    if (table != null) unpriced += turn.tokens.total();
                    continue;
                }
                input += turn.cost.input();
                cachedCost += turn.cost.cached();
                outputCost += turn.cost.output();
                if (turn.cost.offPeak()) offPeakTokens += turn.tokens.total();
            }
            var noneCouldBePriced = rates == null || (unpriced > 0 && unpriced == tokens);
            out.add(new ModelValue(entry.getKey(), entry.getValue().size(), tokens, uncached, cached, output,
                    noneCouldBePriced ? null : input + cachedCost + outputCost, unpriced, input, cachedCost,
                    outputCost, rates != null ? rates.peak() : null, rates != null ? rates.offPeak() : null,
                    offPeakTokens));
        }
        return out;
    }

    /**
     * A turn's tokens. Output is the completion count, or what the total holds beyond the prompt when that is more:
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

    /** A priced turn's cost by kind of token; {@code offPeak} when it was priced at the off-peak prices. */
    record Cost(double input, double cached, double output, boolean offPeak) {
        double total() {
            return input + cached + output;
        }
    }

    /** {@code cost} is null when the turn's model, or a price its tokens need, is not published. */
    private record PricedTurn(Instant at, String modelId, Tokens tokens, @Nullable Cost cost) {}

    private static @Nullable PricedTurn price(Turn turn, OllamaCloudRates.@Nullable Table table) {
        JsonObject usage;
        try {
            var root = JsonParser.parseString(turn.usageJson());
            if (!root.isJsonObject()) return null;
            usage = root.getAsJsonObject();
        } catch (RuntimeException _) {
            return null;
        }
        var modelId = string(usage.get("modelId"));
        var model = modelId != null ? modelId : "(unknown)";
        var tokens = Tokens.of(usage);
        var rates = table != null ? table.lookup(model) : null;
        if (rates == null) return new PricedTurn(turn.at(), model, tokens, null);
        var offPeakRates = rates.offPeak();
        var offPeak = offPeakRates != null && OllamaCloudRates.offPeak(turn.at());
        var applied = offPeakRates != null && offPeak ? offPeakRates : rates.peak();
        var input = cost(tokens.uncachedInput(), applied.input());
        var cached = cost(tokens.cached(), applied.cachedInput());
        var output = cost(tokens.output(), applied.output());
        if (input == null || cached == null || output == null) return new PricedTurn(turn.at(), model, tokens, null);
        return new PricedTurn(turn.at(), model, tokens, new Cost(input, cached, output, offPeak));
    }

    /** {@code tokens} at {@code perMillion}; null when tokens need a price the page does not give. */
    private static @Nullable Double cost(long tokens, @Nullable Double perMillion) {
        if (tokens == 0) return 0d;
        return perMillion == null ? null : tokens / PER_MILLION * perMillion;
    }

    private static @Nullable String string(@Nullable JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    /**
     * Every turn since {@code since} served by one of {@code providers}: chat replies, scheduled task replies and
     * {@code /btw} answers, each under the provider its usage record names, else its conversation's or agent's.
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    static List<Turn> turnsSince(Instant since, Set<String> providers) {
        var turns = new ArrayList<Turn>();
        var chat = JPA.em().createQuery("SELECT m.createdAt, m.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM Message m JOIN m.conversation c WHERE m.createdAt >= :since AND m.usageJson IS NOT NULL",
                Object[].class).setParameter("since", since);
        addTurns(turns, chat.getResultList(), providers);
        var task = JPA.em().createQuery("SELECT m.createdAt, m.usageJson, t.agent.modelProvider "
                        + "FROM TaskRunMessage m JOIN m.taskRun r JOIN r.task t "
                        + "WHERE m.createdAt >= :since AND m.usageJson IS NOT NULL", Object[].class)
                .setParameter("since", since);
        addTurns(turns, task.getResultList(), providers);
        var btw = JPA.em().createQuery("SELECT u.createdAt, u.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM SideAnswerUsage u JOIN u.conversation c WHERE u.createdAt >= :since", Object[].class)
                .setParameter("since", since);
        addTurns(turns, btw.getResultList(), providers);
        return turns;
    }

    private static void addTurns(List<Turn> into, List<Object[]> rows, Set<String> providers) {
        for (var r : rows) {
            var usageJson = (String) r[1];
            if (usageJson == null) continue;
            var provider = recordedProvider(usageJson, (String) r[2], providers);
            if (provider != null && providers.contains(provider)) into.add(new Turn((Instant) r[0], provider, usageJson));
        }
    }

    /**
     * The provider the usage record names, else {@code otherwise}. A record that names a provider and mentions none of
     * {@code providers} is skipped unparsed: most rows are another provider's, and this runs on every panel refresh.
     */
    private static @Nullable String recordedProvider(String usageJson, @Nullable String otherwise, Set<String> providers) {
        if (!usageJson.contains("\"modelProvider\"")) return otherwise;
        if (providers.stream().noneMatch(usageJson::contains)) return null;
        try {
            var recorded = JsonParser.parseString(usageJson).getAsJsonObject().get("modelProvider");
            return recorded != null && recorded.isJsonPrimitive() ? recorded.getAsString() : otherwise;
        } catch (RuntimeException _) {
            return otherwise;
        }
    }
}
