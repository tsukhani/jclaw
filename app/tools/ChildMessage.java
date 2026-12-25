package tools;

import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.EventLogger;

import java.io.IOException;
import java.util.List;

/**
 * What a child's first message holds: its task, and the files its spawn staged for it (JF-1006). The turn that saves the
 * message moves the files into the child's conversation, so whatever keeps that turn from starting calls
 * {@link #discardFiles}.
 *
 * @param stagedFor the spawning agent, whose workspace a subagent shares, staging folder included; null with no files
 */
record ChildMessage(String task, @Nullable String stagedFor, List<AttachmentService.Input> files) {

    /** A message with no files. */
    static ChildMessage of(String task) {
        return new ChildMessage(task, null, List.of());
    }

    /** Deletes the staged files no message took; does nothing once one did. Never throws. */
    void discardFiles() {
        if (stagedFor == null || files.isEmpty()) return;
        try {
            AttachmentService.discardStaged(stagedFor, files);
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, stagedFor, null,
                    "Files staged for a subagent that did not start stay in attachments/staging: " + e.getMessage());
        }
    }
}
