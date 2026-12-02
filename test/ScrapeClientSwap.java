import okhttp3.OkHttpClient;
import tools.WebScrapeTool;

import java.lang.reflect.Field;

/**
 * Swaps {@code WebScrapeTool.CLIENT}, a process-global, for one test and restores it, so the classes the JVM runs
 * after it crawl with the SSRF-guarded client again. Call {@link #restore()} from a {@code finally}, or a throwing
 * teardown line leaves the swapped client in place.
 */
final class ScrapeClientSwap {

    private static final Field CLIENT;

    static {
        try {
            CLIENT = WebScrapeTool.class.getDeclaredField("CLIENT");
            CLIENT.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private OkHttpClient original;

    void install(OkHttpClient client) throws IllegalAccessException {
        if (original == null) original = (OkHttpClient) CLIENT.get(null);
        CLIENT.set(null, client);
    }

    /** Put the original back. Safe to call when nothing was installed. */
    void restore() throws IllegalAccessException {
        try {
            if (original != null) CLIENT.set(null, original);
        } finally {
            original = null;
        }
    }
}
