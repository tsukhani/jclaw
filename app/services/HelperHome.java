package services;

import org.jspecify.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The home and temp folders of the programs JClaw starts for itself outside a sandbox: its browser and the sidecars. In a
 * container agents may change JClaw's own home and temp folders, where Chromium and Python look for libraries to load
 * (JF-1748).
 */
public final class HelperHome {

    /**
     * Set by the image, to a folder that is closed to agents. Not a check for a container: a dev container keeps the
     * browser and uv's cache in the home folder, and would no longer find them.
     */
    private static final String VARIABLE = "JCLAW_HELPER_HOME";

    private HelperHome() {}

    /** What such a program gets on top of its environment. */
    public static Map<String, String> settings() {
        return settings(System.getenv(VARIABLE));
    }

    /** {@link #settings()} for {@code home}: none where it is unset, or JClaw runs as an account that cannot write there. */
    public static Map<String, String> settings(@Nullable String home) {
        if (home == null || home.isBlank()) return Map.of();
        var temp = Path.of(home, "tmp");
        return Files.isWritable(temp) ? Map.of("HOME", home, "TMPDIR", temp.toString()) : Map.of();
    }
}
