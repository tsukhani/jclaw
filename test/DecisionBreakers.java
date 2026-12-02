import services.decision.BasetenDecision;
import services.decision.JevApi;
import services.decision.LayaDecision;
import services.decision.OllamaDecision;
import utils.CircuitBreakers;

/**
 * Drops the decision providers' circuit breakers: JEV's {@code decision:jev} (JCLAW-1302), Ollama's
 * {@code decision:ollama} (JCLAW-1336), Laya's {@code decision:laya} (JCLAW-1447) and Baseten's
 * {@code decision:baseten} (JF-133). Each provider's calls all run under its one breaker, which lives in the
 * process-global registry, so the 503s one test sends on purpose would leave it open for the tests and classes its JVM
 * runs after it, which would then send nothing. Call {@link #reset()} in {@code @BeforeEach} and {@code @AfterEach}.
 */
public final class DecisionBreakers {

    private DecisionBreakers() {}

    /** Drop all four breakers, so the next call gets a fresh, closed one. */
    public static void reset() {
        CircuitBreakers.remove(JevApi.BREAKER_NAME);
        CircuitBreakers.remove(OllamaDecision.BREAKER_NAME);
        CircuitBreakers.remove(LayaDecision.BREAKER_NAME);
        CircuitBreakers.remove(BasetenDecision.BREAKER_NAME);
    }
}
