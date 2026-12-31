package tools;

import models.Task;
import org.jspecify.annotations.Nullable;
import services.ScheduleShorthandParser;
import services.TimezoneResolver;

/**
 * JCLAW-726: {@link TaskTool}'s schedule parsing — turning the LLM's
 * {@code schedule} shorthand + optional {@code timezone} into a
 * {@link ScheduleShorthandParser.ScheduleSpec}, and formatting a scheduled
 * fire instant for the agent-facing response. Pure functions over their arguments; no JSON / arg-accessor
 * coupling (the caller extracts the raw strings).
 */
final class TaskScheduleSupport {

    private TaskScheduleSupport() {}

    /**
     * Parse the {@code schedule} shorthand in the effective timezone. The zone
     * is resolved up front (per-request {@code timezone} → operator default →
     * JVM default via {@link TimezoneResolver}) so an absolute date-time
     * schedule ("2026-06-13T15:00") is interpreted in the same zone the task is
     * saved with. Throws {@link IllegalArgumentException} on a malformed
     * schedule (the caller maps it to a tool error).
     */
    static ScheduleShorthandParser.ScheduleSpec parse(String scheduleShorthand, @Nullable String timezone) {
        var zone = TimezoneResolver.resolve(timezone);
        return ScheduleShorthandParser.parse(scheduleShorthand, zone);
    }

    /**
     * Format a SCHEDULED task's fire instant in the task's effective IANA zone
     * (per-task override → operator default → JVM default via
     * {@link TimezoneResolver}). The returned string is a
     * {@link java.time.ZonedDateTime#toString() ZonedDateTime ISO-8601
     * representation} — local time + offset + bracketed zone, e.g.
     * {@code 2026-05-26T23:17:31.538+08:00[Asia/Kuala_Lumpur]} — so the agent
     * can't silently re-label the UTC {@code Z}-suffixed
     * {@link java.time.Instant#toString() Instant.toString()} as the operator's
     * local zone.
     */
    static String formatScheduledAt(Task task) {
        var zone = TimezoneResolver.resolve(task);
        return task.scheduledAt.atZone(zone).toString();
    }
}
