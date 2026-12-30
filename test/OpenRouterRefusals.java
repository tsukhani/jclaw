/**
 * OpenRouter's four 402 bodies, in the shape its limits page documents (read 2026-12-30). Only {@link #IN_FLIGHT} clears
 * by waiting, and only its reply carries a {@code Retry-After}.
 */
final class OpenRouterRefusals {

    static final String IN_FLIGHT = body("This request would exceed your available credits given your current in-flight "
            + "requests. Retry after in-flight requests settle, or add credits.",
            "\"reason\":\"in_flight_budget_exhausted\",\"limit_source\":\"openrouter_in_flight_budget\"");

    static final String OVER_THE_WHOLE_BUDGET = body("This request costs more than your available credits.",
            "\"reason\":\"weight_exceeds_budget\",\"limit_source\":\"openrouter_credits\"");

    static final String OUT_OF_CREDIT = body("Insufficient credits.", "\"limit_source\":\"openrouter_credits\"");

    static final String KEY_LIMIT = body("Key limit exceeded.", "\"limit_source\":\"openrouter_key_limit\"");

    private OpenRouterRefusals() {}

    private static String body(String message, String metadata) {
        return "{\"error\":{\"code\":402,\"message\":\"" + message + "\",\"metadata\":{" + metadata + "}}}";
    }
}
