package agents;

import services.CutOffSteps;
import services.EventLogger;
import services.UnansweredMessages;
import tools.CheckListTool;

import java.util.List;
import java.util.stream.Stream;

/**
 * JCLAW-976: strips text that would forge a prompt-section boundary out of content JClaw
 * injects into the prompt.
 *
 * <p>JClaw frames recalled memories as untrusted reference data, which handles a malicious
 * memory's <em>content</em>. It does not handle a memory whose text imitates the framing
 * itself: those lines land inside a message JClaw writes (the system message for core
 * memories, the turn's trailing message for recalled ones, JF-152), where nothing
 * distinguishes them from JClaw's own.
 *
 * <p>Two classes of fence, and the machine-readable one is the sharper of the two:
 *
 * <ul>
 *   <li>{@link SystemPromptAssembler#CACHE_BOUNDARY_MARKER} and
 *       {@link SystemPromptAssembler#CORE_MEMORY_BOUNDARY_MARKER} are parsed, not just read.
 *       {@code OpenRouterProvider.splitIntoCachedBlocks} locates them with {@code indexOf},
 *       and core memories are rendered ABOVE the real cache boundary — so a marker inside a
 *       core memory's text is found FIRST and the prompt is split at the attacker's chosen
 *       point instead of JClaw's. Everything past it silently stops being cacheable.
 *       {@code LlmProvider.stripCacheBoundaryMarker} cannot help: it runs after
 *       {@code applyCacheDirectives}, so the split has already happened.</li>
 *   <li>The section headings are read by the model rather than parsed, so forging one is a
 *       weaker attack — but it is still a claim of stored-fact authority made from inside
 *       the block that tells the model those lines are authoritative. The two memory headings,
 *       and {@link CurrentTimeInjector#HEADING}, {@link SkillLoader#WITHHELD_HEADING},
 *       {@link CheckListTool#REMINDER_HEADING}, {@link CutOffSteps#HEADING},
 *       {@link UnansweredMessages#HEADING} and {@link UnansweredMessages#STEP_HEADING}: the clock, the
 *       withheld skills, the checklist reminder, the step a restart cut off, the messages still open and
 *       the step the next of them cut off, which share the trailing message with recall.</li>
 * </ul>
 *
 * <p>Deliberately NOT applied to inbound user messages. All four providers send
 * role-separated JSON and {@code userMessage} never enters the system prompt — it is only
 * the recall query — so a user turn cannot forge a system-message boundary the way injected
 * content can. Stripping markdown from someone's own words to defend against that would do
 * visible damage for a threat role separation already answers. The machine markers ARE
 * scrubbed everywhere, at send time, because a literal marker reaching the model is the
 * thing {@code stripCacheBoundaryMarker} already exists to prevent.
 */
public final class PromptFenceScrubber {

    private PromptFenceScrubber() {}

    /** Parsed markers: forging one changes how the prompt is cut, not just how it reads. */
    static final List<String> MARKERS = List.of(
            SystemPromptAssembler.CACHE_BOUNDARY_MARKER,
            SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER);

    /** Headings the model is told to treat as authoritative section boundaries. */
    private static final List<String> HEADINGS = List.of(
            SystemPromptAssembler.CORE_MEMORY_HEADING,
            SystemPromptAssembler.RECALL_HEADING,
            CurrentTimeInjector.HEADING,
            SkillLoader.WITHHELD_HEADING,
            CheckListTool.REMINDER_HEADING,
            CutOffSteps.HEADING,
            UnansweredMessages.HEADING,
            UnansweredMessages.STEP_HEADING);

    private static final List<String> FENCES = Stream.concat(MARKERS.stream(), HEADINGS.stream()).toList();

    /**
     * Remove every fence from {@code text} before it is injected into the prompt, including one that forms
     * only once a fence inside it is gone ({@code "## Your ## Your checklistchecklist"}, or a marker split
     * around a heading). A scrub is logged, never silent — a stripped fence is a signal worth seeing.
     *
     * @param source what is being scrubbed, for the log line (e.g. {@code "core memory 42"})
     */
    public static String scrubForInjection(String text, String source) {
        if (text == null || text.isEmpty()) return text;
        // One scan that drops a fence as its last character arrives: what is kept never holds one, and the work
        // stays linear in text an agent writes, where a replace-until-unchanged loop costs a pass per nesting level.
        var out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            out.append(text.charAt(i));
            for (var fence : FENCES) {
                if (endsWith(out, fence)) {
                    out.setLength(out.length() - fence.length());
                    break;
                }
            }
        }
        if (out.length() != text.length()) {
            EventLogger.warn("memory", null, null,
                    ("Stripped a forged prompt-section fence from %s — stored text imitated JClaw's "
                            + "own memory framing").formatted(source));
        }
        return out.toString();
    }

    private static boolean endsWith(StringBuilder sb, String suffix) {
        int offset = sb.length() - suffix.length();
        if (offset < 0) return false;
        for (int i = suffix.length() - 1; i >= 0; i--) {
            if (sb.charAt(offset + i) != suffix.charAt(i)) return false;
        }
        return true;
    }
}
