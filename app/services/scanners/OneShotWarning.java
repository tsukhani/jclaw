package services.scanners;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reusable one-shot warning guard. Ensures a warning is emitted at most
 * once per JVM lifetime: callers gate their {@code warn(...)} on
 * {@link #shouldWarn()}.
 */
final class OneShotWarning {
    private final AtomicBoolean warned = new AtomicBoolean(false);

    public boolean shouldWarn() {
        return warned.compareAndSet(false, true);
    }
}
