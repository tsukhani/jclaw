package services;

import org.jspecify.annotations.Nullable;
import play.Play;
import utils.TikaHolder;

import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Health check for the {@code tesseract} binary that Apache Tika
 * shells out to for OCR. Apache Tika's TesseractOCRParser fires opportunistically
 * when the binary is on PATH and silently no-ops otherwise — so without an
 * explicit probe, deployers learn that OCR is broken only by feeding an image
 * to {@code DocumentsTool} and getting empty text back.
 *
 * <p>{@link jobs.TesseractProbeJob} runs {@link #probe()} at boot and
 * logs at WARN if the binary is missing or returns non-zero, and
 * {@link DependencyHealth} runs {@link #refresh()} every 15 minutes while OCR is on,
 * alerting the operator when it stops working (JF-1053). {@link tools.DocumentsTool}
 * consults {@link #current()} when a parse returns empty text, and appends
 * a clear install hint instead of the silently-empty default.
 */
public class OcrHealthProbe {

    public record ProbeResult(boolean available, @Nullable String version, @Nullable String reason) { }

    /**
     * The command Tika itself will run, so a green probe means OCR actually works.
     * Mirrors {@code TesseractOCRParser}: the executable is {@code tesseract.exe} on
     * Windows, and {@code ocr.tesseract.path} pins the directory when the binary is
     * not on PATH — the default on Windows, whose installer does not add itself.
     * Probing a bare "tesseract" against PATH would report unavailable for an install
     * the parser can reach perfectly well, and vice versa (JCLAW-1107).
     */
    static String tesseractCommand() {
        return tesseractCommand(System.getProperty("os.name", ""),
                Play.configuration != null
                        ? Play.configuration.getProperty(TikaHolder.OCR_PATH_KEY) : null);
    }

    /**
     * Pure so it is testable: os.name and Play.configuration are process-global, so a
     * test that flipped either to exercise the Windows branch would have to put it back
     * before anything else in the JVM read it. Public because Play 1.x
     * tests live in the default package.
     */
    public static String tesseractCommand(String osName, @Nullable String configuredDir) {
        var prog = osName != null && osName.startsWith("Windows") ? "tesseract.exe" : "tesseract";
        if (configuredDir == null || configuredDir.isBlank()) return prog;
        return Paths.get(configuredDir.trim()).resolve(prog).toString();
    }

    /** Set while a test has forced a result, so {@link #refresh} serves it instead of forking. */
    private static final AtomicBoolean PINNED_FOR_TEST =
            new AtomicBoolean(false);

    private static final ProbeCache<ProbeResult> CACHE = new ProbeCache<>(
            new ProbeResult(false, null, "tesseract probe has not run yet"));

    /**
     * Execute {@code tesseract --version} and cache the outcome. Safe to call
     * repeatedly (e.g. from tests) — each call replaces the cached result.
     * Delegates the bounded child-process exec to
     * {@link ExecutableProbeSupport#probeCapturing} so a tesseract binary that
     * accepts the invocation but never exits can't stall the boot
     * probe ({@link jobs.TesseractProbeJob}) forever — the shared helper caps
     * the wait and {@code destroyForcibly()}'s a hung child, yielding an
     * unavailable result instead of hanging. On success the printed version's
     * first line is surfaced.
     */
    public static ProbeResult probe() {
        return CACHE.set(run());
    }

    public static ProbeResult lastResult() {
        return CACHE.get();
    }

    /**
     * The boot probe's result, probing now if it has not run (it runs off the boot thread, and a document can come
     * first), and again for a failure once {@link ProbeCache#RETRY_FAILED_AFTER} has passed, so installing tesseract
     * needs no restart.
     */
    public static ProbeResult current() {
        return CACHE.currentOrProbe(OcrHealthProbe::run, ProbeResult::available);
    }

    /**
     * Probe now and return the fresh result, for callers that must not serve a
     * stale answer. {@code /api/ocr/status} uses this: it backs the Settings
     * panel and is reachable by agents through {@code jclaw_api}, so an operator
     * who installs tesseract and asks "is OCR available yet?" would otherwise be
     * told no until the next restart. Costs one bounded {@code tesseract
     * --version} fork (5s ceiling, ~30ms typical) per call, which a page load
     * and a tool call can both afford -- unlike {@link tools.DocumentsTool}, which
     * stays on {@link #current()} because it would fork on every empty parse.
     *
     * <p>A pinned test result wins over the probe. Without that, any test forcing
     * the unavailable path through {@link #setForTest} would fork the real binary
     * instead, and pass or fail on whether the host happens to have tesseract
     * installed.
     */
    public static ProbeResult refresh() {
        return PINNED_FOR_TEST.get() ? CACHE.get() : probe();
    }

    /**
     * Test seam: replace the cached probe result without invoking the binary.
     * Lets tests exercise the missing-tesseract code path on a host where the
     * binary is actually installed (and vice versa).
     */
    public static void setForTest(ProbeResult forced) {
        PINNED_FOR_TEST.set(forced != null && !CACHE.isUnrun(forced));
        CACHE.setForTest(forced);
    }

    private static ProbeResult run() {
        var r = ExecutableProbeSupport.probeCapturing(tesseractCommand(), "--version", "");
        if (r.available()) {
            var firstLine = r.resolvedOutput().lines().findFirst().orElse("(no version output)").trim();
            return new ProbeResult(true, firstLine, null);
        }
        return new ProbeResult(false, null, r.reason());
    }
}
