import play.Play;

import java.nio.file.Path;

/**
 * Points the global skill registry ({@code jclaw.skills.path}) at a folder of a test's own and puts the key back.
 * The key is process-global, and {@code %test.jclaw.skills.path} sets it to {@code tmp/test-skills/<test JVM>}.
 * Removing it after a test, as these classes did, dropped that override too, so every later class in the JVM read
 * the repo's own {@code skills/} folder as the registry: {@code TaskCreatorSkillTest} found {@code task-creator}
 * already there and, but for its precondition, would have deleted the shipped copy. {@link #restore()} puts back the
 * value {@link #point} found.
 */
public final class SkillsPathFixture {

    private static final String KEY = "jclaw.skills.path";
    private static boolean pointed;
    private static String original;

    private SkillsPathFixture() {}

    /** Point the registry at {@code registry}; a second call before {@link #restore()} keeps the first's original. */
    public static void point(Path registry) {
        if (!pointed) {
            original = Play.configuration.getProperty(KEY);
            pointed = true;
        }
        Play.configuration.setProperty(KEY, registry.toString());
    }

    /** Put back the value the first {@link #point} found. Call in {@code @AfterEach}. Idempotent. */
    public static void restore() {
        if (!pointed) return;
        if (original == null) {
            Play.configuration.remove(KEY);
        } else {
            Play.configuration.setProperty(KEY, original);
        }
        pointed = false;
        original = null;
    }
}
