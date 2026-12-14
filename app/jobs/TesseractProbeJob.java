package jobs;

import play.Logger;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.OcrHealthProbe;
import services.OcrInstallHint;

/**
 * JCLAW-177: probe the {@code tesseract} binary at boot. When missing, log
 * WARN naming the affected capability ("OCR-dependent inputs will return
 * empty text") so deployers see exactly what they lose without running an
 * OCR-bearing document through {@link tools.DocumentsTool} themselves.
 *
 * <p>This job probes once, at boot: re-probing on every parse would add a
 * subprocess fork to the hot path. Later changes are seen without a restart:
 * {@link services.DependencyHealth} probes again every 15 minutes while OCR is on,
 * {@code /api/ocr/status} probes on each read, and a failure is probed again after
 * {@link services.ProbeCache#RETRY_FAILED_AFTER} (JF-1053). Off the boot thread (JF-270):
 * waiting for {@code tesseract --version} held the port closed for about 190 ms, and a
 * reader that comes first probes itself.
 */
@OnApplicationStart(async = true)
@NoTransaction // No DB access — just probes the tesseract binary; skip the JPA wrapper.
public class TesseractProbeJob extends Job<Void> {

    @Override
    public void doJob() {
        var r = OcrHealthProbe.probe();
        if (r.available()) {
            Logger.info("OCR: tesseract available — %s", r.version());
        } else {
            Logger.warn("OCR: %s. OCR-dependent inputs (image-only PDFs, plain images, "
                    + "scanned documents) will return empty text. Install with: %s",
                    r.reason(), OcrInstallHint.current());
        }
    }
}
