package utils;

/**
 * Gradle's test task runs the suite in several JVMs over one checkout and numbers each from 1 in the
 * {@code play.test.jvm} system property; {@code play autotest} runs one JVM and sets none. A test-mode path built in
 * code takes this number, as the {@code %test.} paths in application.conf take {@code ${play.test.jvm:0}}, so no test
 * JVM writes a file another one reads.
 */
public final class TestJvm {

    private TestJvm() {}

    /** This JVM's number in the run, or {@code 0} outside Gradle's test task. */
    public static String number() {
        return System.getProperty("play.test.jvm", "0");
    }
}
