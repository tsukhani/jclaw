/**
 * The shape of ollama.com/pricing's price table (read 2026-12-22): a Model, Input, Cached input and Output header, one
 * row per model with prices per 1M tokens as {@code $0.30}, a "-" where the page gives no price, and an "(Off-Peak)" row
 * after a model that costs less outside peak hours. Written for the tests from that markup, with a few of its models.
 */
public final class OllamaPricingFixture {

    private OllamaPricingFixture() {}

    /** The page's sentence stating the off-peak hours, as ollama.com/pricing writes it. */
    public static final String PEAK_HOURS = "Off-peak pricing apply outside 12:00 and 18:00 UTC on weekdays and all day "
            + "on weekends.";

    private static final String HEAD = """
            <html><body>
            <p>Pay as you go with usage credits. Prices are per million tokens. %s</p>
            <table class="w-full text-sm border-separate border-spacing-0">
              <thead>
                <tr>
                  <th class="px-4 py-3 text-left font-semibold">Model</th>
                  <th class="border-l px-4 py-3 text-right font-semibold">Input</th>
                  <th class="border-l px-4 py-3 text-right font-semibold">Cached input</th>
                  <th class="border-l px-4 py-3 text-right font-semibold">Output</th>
                </tr>
              </thead>
              <tbody>
            """;

    private static final String TAIL = """
              </tbody>
            </table>
            </body></html>
            """;

    /** A row as the page writes it. */
    public static String row(String model, String input, String cached, String output) {
        return """
                <tr>
                  <td class="border-t px-4 py-3"><a href="/library/%s" class="hover:underline">%s</a></td>
                  <td class="border-l border-t px-4 py-3 text-right">%s</td>
                  <td class="border-l border-t px-4 py-3 text-right">%s</td>
                  <td class="border-l border-t px-4 py-3 text-right">%s</td>
                </tr>
                """.formatted(model.replace(" (Off-Peak)", ""), model, input, cached, output);
    }

    /** A page whose table holds {@code rows}, stating today's off-peak hours. */
    public static String page(String... rows) {
        return pageSaying(PEAK_HOURS, rows);
    }

    /** A page whose table holds {@code rows}, with {@code sentence} where it states its off-peak hours. */
    public static String pageSaying(String sentence, String... rows) {
        return HEAD.formatted(sentence) + String.join("", rows) + TAIL;
    }

    /** Five models: a partly priced one, two with off-peak rows, a tagged one and a plain one. */
    public static String fivePage() {
        return page(
                row("clef", "$0.24", "-", "-"),
                row("deepseek-v4.1-flash", "$0.30", "$0.006", "$1.20"),
                row("deepseek-v4.1-flash (Off-Peak)", "$0.15", "$0.003", "$0.60"),
                row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96"),
                row("deepseek-v4-pro (Off-Peak)", "$0.66", "$0.022", "$1.98"),
                row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"),
                row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));
    }
}
