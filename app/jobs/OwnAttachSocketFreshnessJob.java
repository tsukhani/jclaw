package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.EventLogger;
import services.OwnAttachListener;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.attribute.FileTime;
import java.util.Locale;

/**
 * {@link OwnAttachListener#keepFresh} on JClaw's own attach socket, which the Main Agent's fence covers on Linux
 * (JF-686). Hourly, far inside the 10 days systemd-tmpfiles keeps a file in {@code /tmp} on Fedora and Ubuntu.
 */
@Every("1h")
@NoTransaction
public class OwnAttachSocketFreshnessJob extends PeriodicJob {

    @Override
    public void doJob() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) return;
        var socket = OwnAttachListener.socket(ProcessHandle.current().pid());
        try {
            OwnAttachListener.keepFresh(socket, FileTime.from(AppClock.now()));
        } catch (IOException e) {
            EventLogger.warn("tool", "Could not keep %s fresh for the temp cleaner: %s".formatted(socket, e.getMessage()));
        }
    }
}
