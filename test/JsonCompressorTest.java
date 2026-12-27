import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.compression.JsonCompressor;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JCLAW-461: JSON SmartCrusher. Verifies schema/key preservation, array
 * elision with anomaly survival, value truncation, and the inflation guard.
 */
class JsonCompressorTest extends UnitTest {

    private final JsonCompressor compressor = new JsonCompressor();

    @Test
    void crushesLargeArrayWithSavings() {
        var json = IntStream.range(0, 500)
                .mapToObj(i -> "{\"id\":" + i + ",\"title\":\"Result number " + i
                        + " with a fairly long descriptive title that repeats\"}")
                .collect(Collectors.joining(",", "[", "]"));

        var result = compressor.compress(json);
        assertTrue(result.changed());
        // ≥60% char savings on a 500-item array (in practice ~99%).
        assertTrue(result.content().length() < json.length() * 0.4,
                "expected >=60% savings, got " + result.content().length() + " of " + json.length());
        assertTrue(result.content().contains("\"id\":0"), "first item kept in full");
        assertTrue(result.content().contains("items elided"), "elision marker present");
    }

    @Test
    void compressesJsonAfterAStatusPrefixAndKeepsThePrefix() {
        // Mirrors jclaw_api: "HTTP 200\n" + a large JSON array.
        var content = IntStream.range(0, 100)
                .mapToObj(i -> "{\"id\":" + i + ",\"name\":\"item " + i + " with a moderately long description\"}")
                .collect(Collectors.joining(",", "HTTP 200\n[", "]"));

        var result = compressor.compress(content);
        assertTrue(result.changed());
        assertTrue(result.content().startsWith("HTTP 200\n"), "status prefix preserved");
        assertTrue(result.content().contains("items elided"));
        assertTrue(result.content().length() < content.length() / 2);
    }

    @Test
    void preservesAllObjectKeys() {
        var json = "{\"alpha\":\"" + "x".repeat(100) + "\",\"beta\":1,\"gamma\":true,\"delta\":null}";
        var out = compressor.compress(json).content();
        assertTrue(out.contains("\"alpha\""));
        assertTrue(out.contains("\"beta\""));
        assertTrue(out.contains("\"gamma\""));
        assertTrue(out.contains("\"delta\""));
    }

    @Test
    void preservesErrorItemsBeyondTheKeepWindow() {
        // 20 items; the error sits at index 10, past the first-3 keep window.
        var json = IntStream.range(0, 20)
                .mapToObj(i -> i == 10 ? "{\"status\":\"ERROR\",\"msg\":\"disk full\"}"
                        : "{\"status\":\"ok\",\"n\":" + i + "}")
                .collect(Collectors.joining(",", "[", "]"));

        var out = compressor.compress(json).content();
        assertTrue(out.toLowerCase().contains("disk full"),
                "anomaly should survive elision: " + out);
    }

    @Test
    void truncatesLongStringsButKeepsShortAndHighEntropy() {
        var uuid = "550e8400-e29b-41d4-a716-446655440000";
        var json = "{\"short\":\"hello\",\"id\":\"" + uuid + "\",\"blurb\":\""
                + "lorem ipsum dolor sit amet ".repeat(20) + "\"}";
        var out = compressor.compress(json).content();
        assertTrue(out.contains("\"hello\""), "short value kept");
        assertTrue(out.contains(uuid), "high-entropy id kept verbatim");
        assertTrue(out.contains("chars)"), "long value truncated with marker");
    }

    @Test
    void inflationGuardReturnsOriginalForTinyJson() {
        var json = "{\"a\":1}";
        var result = compressor.compress(json);
        assertFalse(result.changed());
        assertEquals(json, result.content());
    }

    @Test
    void leavesInvalidJsonUnchanged() {
        var bad = "{not valid";
        var result = compressor.compress(bad);
        assertFalse(result.changed());
        assertEquals(bad, result.content());
    }

    @Test
    void leavesNonStructuredJsonUnchanged() {
        var result = compressor.compress("\"just a string\"");
        assertFalse(result.changed());
    }
}
