import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.WriteMark;

import java.util.LinkedHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** {@link WriteMark#writes}: every statement may write unless its first word is SELECT. */
class WriteMarkTest extends UnitTest {

    @Test
    void aStatementMayWriteUnlessItsFirstWordIsSelect() {
        var verdicts = Stream.of("select 1", "  SELECT", "selected_col", "insert", "update", "delete", "merge", "with",
                "/* c */ select", "").collect(Collectors.toMap(Function.identity(), WriteMark::writes, (_, last) -> last,
                        LinkedHashMap::new));

        var expected = new LinkedHashMap<String, Boolean>();
        expected.put("select 1", false);
        expected.put("  SELECT", false);
        expected.put("selected_col", true);
        expected.put("insert", true);
        expected.put("update", true);
        expected.put("delete", true);
        expected.put("merge", true);
        expected.put("with", true);
        expected.put("/* c */ select", true);
        expected.put("", true);
        assertEquals(expected, verdicts);
    }
}
