import llm.ProviderLabels;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.regex.Pattern;

/**
 * The built-in provider labels exist twice (JF-1471): the web UI shows its copy, and the server reads its own for
 * Telegram and so that no display name can take one. They must stay the same, or a label the UI shows could be taken by
 * another provider.
 */
class ProviderLabelsMirrorTest extends UnitTest {

    private static final Pattern BLOCK = Pattern.compile(
            "const BUILT_IN_PROVIDER_LABELS: Record<string, string> = \\{(.*?)\\n}", Pattern.DOTALL);
    private static final Pattern PAIR = Pattern.compile("'([^']+)': '([^']+)'");

    @Test
    void theWebUiAndTheServerShipTheSameBuiltInLabels() throws Exception {
        var source = Files.readString(Path.of("frontend/composables/useProviders.ts"));
        var block = BLOCK.matcher(source);
        assertTrue(block.find(), "useProviders.ts declares BUILT_IN_PROVIDER_LABELS");
        var frontend = new HashMap<String, String>();
        var pair = PAIR.matcher(block.group(1));
        while (pair.find()) frontend.put(pair.group(1), pair.group(2));
        assertEquals(ProviderLabels.BUILT_IN, frontend);
    }
}
