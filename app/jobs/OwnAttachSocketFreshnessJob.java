package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.EventLogger;
import services.OwnAttachListener;
import services.secrets.SecretsCa;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.attribute.FileTime;
import java.util.Locale;

/**
 * Keeps two things JClaw leaves in a temp folder from the system's temp cleaner, hourly, far inside the 10 days
 * systemd-tmpfiles keeps a file in {@code /tmp} on Fedora and Ubuntu and the 3 days macOS does: on Linux JClaw's own
 * attach socket, which the Main Agent's fence covers (JF-686), and everywhere the secrets proxy's trust files, which a
 * long-running command reads whenever it opens a connection (JF-1781).
 */
@Every("1h")
@NoTransaction
public class OwnAttachSocketFreshnessJob extends PeriodicJob {

    @Override
    public void doJob() {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) keepAttachSocketFresh();
        SecretsCa.keepFilesFresh();
    }

    private static void keepAttachSocketFresh() {
        var socket = OwnAttachListener.socket(ProcessHandle.current().pid());
        try {
            OwnAttachListener.keepFresh(socket, FileTime.from(AppClock.now()));
        } catch (IOException e) {
            EventLogger.warn("tool", "Could not keep %s fresh for the temp cleaner: %s".formatted(socket, e.getMessage()));
        }
    }
}
