import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JF-1251: a load-test run's token and cost totals count a reply's failover part, the calls a fallback answered, beside
 * the reply's own counts. The row parser is private to {@code services.LoadTestRunner}, so it is reached by reflection.
 */
class LoadTestTokenRowTest extends UnitTest {

    /** Sixteen characters, which the run counts as four visible tokens. */
    private static final String CONTENT = "Sixteen letters.";

    @Test
    void aRowsFailoverPartAddsItsTokensAndBillToTheRepliesOwn() throws Exception {
        var row = parse("""
                {"prompt":100,"completion":20,"costUsd":0.001,"durationMs":1000,
                 "failover":{"provider":"openrouter","model":"big","calls":1,"prompt":200,"completion":9,"costUsd":0.0123}}""");

        assertEquals(0.0133, (double) row.remove("costUsd"), 1e-12);
        assertEquals(Map.of("visible", 4L, "internal", 25L, "rate", 4.0, "prompt", 300L, "completion", 29L), row);
    }

    @Test
    void aFailoverPartWithNoBillAddsItsTokensAndNoCost() throws Exception {
        var row = parse("""
                {"prompt":100,"completion":20,"durationMs":1000,
                 "failover":{"provider":"llama-cpp","model":"small","calls":1,"prompt":200,"completion":9}}""");

        assertEquals(Map.of("visible", 4L, "internal", 25L, "rate", 4.0, "prompt", 300L, "completion", 29L,
                "costUsd", 0d), row);
    }

    @Test
    void aRowWithNoFailoverPartCountsItsOwnAlone() throws Exception {
        var row = parse("""
                {"prompt":100,"completion":20,"costUsd":0.001,"durationMs":1000}""");

        assertEquals(Map.of("visible", 4L, "internal", 16L, "rate", 4.0, "prompt", 100L, "completion", 20L,
                "costUsd", 0.001), row);
    }

    /** The parsed row's fields by name. */
    private static Map<String, Object> parse(String usageJson) throws Exception {
        var method = Class.forName("services.LoadTestRunner").getDeclaredMethod("parseTokenRow", Object[].class);
        method.setAccessible(true);
        var parsed = method.invoke(null, (Object) new Object[] {CONTENT, usageJson});
        assertNotNull(parsed, "the row parses");
        var fields = new LinkedHashMap<String, Object>();
        for (var component : parsed.getClass().getRecordComponents()) {
            var accessor = component.getAccessor();
            accessor.setAccessible(true);
            fields.put(component.getName(), accessor.invoke(parsed));
        }
        return fields;
    }
}
