package jobs;

import play.jobs.Job;
import services.EventLogger;
import utils.AotTraining;

import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * The base of a start job that takes or starts work from outside the JVM. The AOT cache's training run
 * ({@code play aot-gen}) runs every start job and is stopped as soon as it has started, cutting a message or a task
 * fire taken there, so a job extending this one does its work, {@link #start()}, only in a serving JVM (JF-927).
 * The classes such a job loads therefore stay out of the AOT cache, measured at about 29 ms on the main thread and
 * about 150 ms on the async channel-start thread of a real start.
 */
public abstract class ServingStartJob extends Job<Void> {

    @Override
    public final void doJob() throws Exception {
        startIn(ManagementFactory.getRuntimeMXBean().getInputArguments());
    }

    /** Runs {@link #start()}, unless {@code jvmArgs} are a training run's, where it logs one line instead. */
    public final void startIn(List<String> jvmArgs) throws Exception {
        if (leftToTheRealStart(getClass(), jvmArgs)) {
            return;
        }
        start();
    }

    /** Whether {@code jvmArgs} are a training run's, logging that {@code job} is left to the real start if so. */
    static boolean leftToTheRealStart(Class<?> job, List<String> jvmArgs) {
        if (!AotTraining.isTrainingRun(jvmArgs)) {
            return false;
        }
        EventLogger.info("system", "AOT training run: %s left to the real start".formatted(job.getSimpleName()));
        return true;
    }

    /** The job's work, which may throw what Play's {@link Job#doJob()} may: a scheduler's start throws checked ones. */
    protected abstract void start() throws Exception;
}
