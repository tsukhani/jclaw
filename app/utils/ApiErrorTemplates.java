package utils;

import org.jspecify.annotations.Nullable;
import services.ConversationQueue;

import java.util.Locale;
import java.util.Map;

import static utils.ErrorTemplateSupport.CHECK_LOGS;
import static utils.ErrorTemplateSupport.e;

/**
 * Templates for the {@link ApiResponses} error codes (JCLAW-1130).
 *
 * <p>Keyed off the {@link ApiResponses} constants (JCLAW-1138), so a code has one spelling
 * and renaming its value cannot leave a template stranded under the old key. This costs
 * nothing at runtime: javac inlines a {@code static final String} into the caller, so the
 * reference compiles to the same literal and adds no dependency on {@code ApiResponses}.
 * Registering by code is what makes the surface stories cheap:
 * the API call sites already funnel through {@code ApiResponses}, so they gain a remedy
 * from this table without being edited. Only a site whose default is too generic to help needs
 * to supply its own.
 *
 * <p>Public only for those sites' factories, such as {@link #configValueRejected}.
 */
public final class ApiErrorTemplates {

    private ApiErrorTemplates() {}

    /** A config write {@code ConfigService.setWithSideEffects} refused on its value. */
    public static final String CONFIG_VALUE_REJECTED = "config_value_rejected";

    /**
     * Sent under the wire code {@code forbidden}, whose own row reads as a missing permission and
     * would send the operator looking for one; the rejection names a value to correct.
     */
    public static ErrorTemplate configValueRejected() {
        return new ErrorTemplate(CONFIG_VALUE_REJECTED,
                "The value was refused, so nothing was saved.",
                "The reason above names the rule the value broke. The previous value is still in effect.",
                "Correct the value and save again.");
    }

    /** An {@code /api} path no route matches (JCLAW-1218). */
    public static final String API_PATH_NOT_FOUND = "api_path_not_found";

    /**
     * Sent under the wire code {@code not_found}, whose own row assumes a deleted record and says to
     * pick one from the list; here nothing was ever at the path.
     */
    public static ErrorTemplate apiPathNotFound() {
        return new ErrorTemplate(API_PATH_NOT_FOUND,
                "No API endpoint matches that path.",
                "Check the path and the HTTP method: the route may have been renamed, or the request "
                        + "may carry a typo. This is a missing endpoint, not a missing record.",
                "Correct the path and send the request again.");
    }

    /** An app's invoke whose conversation was deleted before its turn saved the message (JF-1012). */
    public static final String APP_INVOKE_CONVERSATION_GONE = "app_invoke_conversation_gone";

    /**
     * Sent under the wire code {@code not_found}, whose own row says to pick the record from a list; the app never named
     * this conversation, and its next invoke runs in a new one.
     */
    public static ErrorTemplate appInvokeConversationGone() {
        return new ErrorTemplate(APP_INVOKE_CONVERSATION_GONE,
                "The message was not answered: its conversation was deleted first.",
                "Nothing on the app's side. The conversation this invoke started was deleted, as from the "
                        + "Conversations page, before the message was saved.",
                "Invoke again: each invoke runs in a new conversation.");
    }

    /** A request the load-test gate refused (JCLAW-1218). */
    public static final String LOADTEST_ACCESS_DENIED = "loadtest_access_denied";

    /**
     * Sent under the wire code {@code forbidden}, whose own row assumes a signed-in operator lacking a
     * permission. Names the gate's requirements but never the value its header must carry: this
     * reaches whoever sent the refused request.
     */
    public static ErrorTemplate loadtestAccessDenied() {
        return new ErrorTemplate(LOADTEST_ACCESS_DENIED,
                "The load-test endpoints refused this request.",
                "They accept only a request from this machine that carries the X-Loadtest-Auth header. "
                        + "A request from another host, or one without the right header, is refused.",
                "Run the load test from this machine through ./jclaw.sh loadtest, which supplies the header.");
    }

    /** Enabling a skill the agent's workspace has no copy of (JCLAW-1221). */
    public static final String SKILL_NOT_INSTALLED = "skill_not_installed";

    /**
     * Sent under the wire code {@code invalid_request}, whose own row says to fix malformed fields; this
     * request is well formed and names a skill the agent does not have.
     */
    public static ErrorTemplate skillNotInstalled() {
        return new ErrorTemplate(SKILL_NOT_INSTALLED,
                "The skill is not installed on this agent, so it cannot be enabled.",
                "Only a skill copied into the agent's workspace can be switched on. On the Skills page, "
                        + "drag the skill from the global list onto the agent to install it.",
                "Install the skill on the agent, then switch it on again.");
    }

    /** Deleting an agent's skill that holds values, unconfirmed or confirmed against an outdated preview (JF-356). */
    public static final String SKILL_REMOVAL_UNCONFIRMED = "skill_removal_unconfirmed";

    /** Sent under the wire code {@code conflict}, whose own row is about a clash with an existing record. */
    public static ErrorTemplate skillRemovalUnconfirmed() {
        return new ErrorTemplate(SKILL_REMOVAL_UNCONFIRMED,
                "The skill was not deleted: what deleting it removes or moves was not confirmed, or has changed since it was shown.",
                "A skill that holds secrets, settings, key files or saved state is deleted only with the plan its removal "
                        + "preview gave, and a value added or a skill switched since then changes that plan.",
                "Delete the skill again, read what it removes and moves, and confirm.");
    }

    private static final String LENGTH_RULE_CHECK =
            "Length is the only rule — there are no composition requirements.";

    private static final String LENGTH_CAP_CHECK =
            "The cap bounds how long each sign-in takes to check; it is not a strength judgment.";

    /** A setup or reset password under the minimum, naming the minimum rather than only its existence. */
    public static ErrorTemplate passwordTooShort(int minLength) {
        return new ErrorTemplate(ApiResponses.PASSWORD_TOO_SHORT,
                "That password is shorter than %d characters, the minimum.".formatted(minLength),
                LENGTH_RULE_CHECK,
                "Choose a password of at least %d characters and submit again.".formatted(minLength));
    }

    /** A setup or reset password over the cap, naming the cap. */
    public static ErrorTemplate passwordTooLong(int maxLength) {
        return new ErrorTemplate(ApiResponses.PASSWORD_TOO_LONG,
                "That password is longer than %d characters, the maximum.".formatted(maxLength),
                LENGTH_CAP_CHECK,
                "Choose a password of at most %d characters and submit again.".formatted(maxLength));
    }

    /**
     * A webhook body over its endpoint's cap, naming the size when it is known and the cap with the
     * key that sets it — the only sites that send {@code payload_too_large} are the webhook gates.
     *
     * @param bodyBytes the declared or read size, or null when the request did not declare one
     */
    public static ErrorTemplate payloadTooLarge(@Nullable Long bodyBytes, long limitBytes,
                                                String limitKey) {
        var broke = bodyBytes == null
                ? String.format(Locale.ROOT,
                        "The request body is over the %,d-byte limit for this endpoint.", limitBytes)
                : String.format(Locale.ROOT,
                        "The request body is %,d bytes, over the %,d-byte limit for this endpoint.",
                        bodyBytes, limitBytes);
        return new ErrorTemplate(ApiResponses.PAYLOAD_TOO_LARGE, broke,
                ("The endpoint refuses a body over the limit %s sets before handling it, so nothing "
                        + "in this request was processed.").formatted(limitKey),
                "Send a smaller body, or raise %s in application.conf and restart JClaw.".formatted(limitKey));
    }

    private static final Map<String, ErrorTemplate> TEMPLATES = Map.ofEntries(
            e(ApiResponses.INVALID_REQUEST, "The request was not in a form the server could accept.",
                    "The message above names the field or value that was refused.",
                    "Correct that value and submit again."),
            e(ApiResponses.INTERNAL_ERROR, "Something failed on the server while handling the request.",
                    CHECK_LOGS,
                    "Retry the operation. If it fails the same way twice, the log entry is the thing to report."),
            e(ApiResponses.CONFLICT, "The change clashes with something that already exists.",
                    "Check whether the name, binding or record you are creating is already in use.",
                    "Choose a different name, or edit the existing record instead of creating one."),
            e(ApiResponses.NOT_FOUND, "The thing you addressed does not exist.",
                    "Check the id or name in the address bar — it may have been deleted, or renamed.",
                    "Go back to the list and pick the record from there."),

            // --- authentication and session ---
            e(ApiResponses.AUTHENTICATION_REQUIRED, "You are not signed in.", "Nothing to check — the session is absent or expired.",
                    "Sign in and try again."),
            e(ApiResponses.CREDENTIALS_CHANGED, "Your session was ended because the admin password changed.",
                    "This is expected after a password change or reset; every other session is signed out too.",
                    "Sign in with the new password."),
            e(ApiResponses.SESSION_REVOKED, "This session was signed out.",
                    "Expected if you signed out in another tab or window. Only that session is ended; "
                            + "any other stays signed in.",
                    "Sign in again."),
            e(ApiResponses.INVALID_CREDENTIALS, "That username and password were not accepted.",
                    "Check for caps lock and stray whitespace. Repeated failures are throttled per source.",
                    "Try again, or reset the password if you no longer have it."),
            e(ApiResponses.INVALID_TOKEN, "The API token was not accepted.",
                    "Check the token has not been revoked and was copied whole.",
                    "Issue a fresh token and retry with it."),
            e(ApiResponses.PASSWORD_UNSET, "This instance has no admin password yet.",
                    "A fresh install, or one whose password row was cleared.",
                    "Complete the setup flow to choose a password."),
            e(ApiResponses.TOO_MANY_ATTEMPTS, "Too many attempts from this source in a short window.",
                    "The throttle is per source address and clears on its own.",
                    "Wait for the window to pass, then try again."),
            e(ApiResponses.ALREADY_SET, "The admin password is already configured.",
                    "Setup only applies to an instance that has none — this one is past that point.",
                    "Sign in instead, or reset the password if you no longer have it."),
            e(ApiResponses.PASSWORD_TOO_SHORT, "That password is shorter than the minimum length.",
                    LENGTH_RULE_CHECK, "Choose a longer password and submit again."),
            e(ApiResponses.PASSWORD_TOO_LONG, "That password is longer than the maximum length.",
                    LENGTH_CAP_CHECK, "Shorten it and submit again."),
            e(ApiResponses.PASSWORD_BREACHED, "That password appears in a known breach corpus.",
                    "The check is against published breach data, not a judgment of its strength.",
                    "Choose a different password. This one cannot be used even if retried."),

            // --- authorization ---
            e(ApiResponses.FORBIDDEN, "You are signed in, but not allowed to do this.",
                    "Check whether the operation is operator-only.", null),
            e(ApiResponses.OPERATOR_ONLY, "Only the operator can make this change — an agent cannot.",
                    "This is a deliberate boundary: an agent must not widen its own configuration.",
                    "Make the change yourself in the admin UI."),
            e(ApiResponses.APP_SCOPE, "A hosted app tried to reach outside its own agent.",
                    "An app may only invoke the agent it was installed for.",
                    "If the app genuinely needs this, it needs installing against that agent."),
            e(ApiResponses.AGENT_SCOPE,
                    "An agent tried to reach another agent's row, or a route that answers only the operator and main.",
                    "An agent other than main reaches only its own rows, such as its conversations, tasks and "
                            + "settings. Every other agent's rows, and the instance's setup, status and the calls "
                            + "that spend, are the operator's and main's.",
                    "Do it yourself in the admin UI, or ask main."),

            // --- agents and apps ---
            e(ApiResponses.NO_AGENT, "No agent was specified.", "Check the request names an agent.",
                    "Pick an agent and retry."),
            e(ApiResponses.UNKNOWN_AGENT, "No agent by that name or id exists.",
                    "Check the name — an agent may have been renamed or deleted.",
                    "Pick an agent from the list and retry."),
            e(ApiResponses.BAD_AGENT, "That agent cannot serve this request.",
                    "Check the agent is enabled and has a model configured.",
                    "Fix the agent's configuration, then retry."),
            e(ApiResponses.NO_SUCH_APP, "No installed app by that slug.",
                    "Check the slug against the installed apps list.",
                    "Install the app, or correct the slug."),
            e(ApiResponses.WORKSPACE_REFUSED, "JClaw did not open this agent's workspace, and nothing was changed.",
                    "The message above names the workspace and where it leads. JClaw opens no file for an agent in a "
                            + "folder it keeps from the agent or in another agent's workspace.",
                    "Put a real folder in the link's place, then retry."),

            // --- providers ---
            e(ApiResponses.MODEL_IN_USE, "The model is still in use, so it was not deleted.",
                    "The list with this error names each agent, task or setting that still uses the model.",
                    "Switch each one to another model, then delete the model again."),
            e(ApiResponses.PROVIDER_IN_USE, "The provider is still in use, so it was not deleted.",
                    "The list with this error names each agent, task or setting that still uses the provider.",
                    "Switch each one to another provider, then delete the provider again."),

            // --- channel bindings ---
            e(ApiResponses.AGENT_ALREADY_BOUND, "That agent already backs another binding on this channel.",
                    "An agent backs one binding per channel, so two bots or numbers never share its memory. "
                            + "Check which binding uses it.",
                    "Pick another agent, or first move that binding to another agent or delete it."),
            e(ApiResponses.BOT_TOKEN_CONFLICT, "That bot token is already bound to another agent.",
                    "A token drives exactly one binding; check which agent already holds it.",
                    "Release the existing binding, or use a different bot token."),
            e(ApiResponses.PHONE_NUMBER_CONFLICT, "That phone number is already bound to another agent.",
                    "A number drives exactly one binding; check which agent already holds it.",
                    "Release the existing binding, or use a different number."),
            e(ApiResponses.CLOUD_API_VERIFICATION_FAILED, "The channel provider rejected the credentials.",
                    "Check the phone number id and access token against the provider's console.",
                    "Correct the credentials and save again to re-verify."),
            e(ApiResponses.CLOUD_API_SUBSCRIBE_FAILED, "Meta refused to subscribe the app to the business account.",
                    "Check that the access token holds the whatsapp_business_management permission.",
                    "Fix the token's permissions in Meta and try Subscribe again."),

            // --- request shape and limits ---
            e(ApiResponses.NO_INPUT, "The request carried no content to act on.",
                    "Check that a message, file or field was actually included.",
                    "Add the content and submit again."),
            e(ApiResponses.PAYLOAD_TOO_LARGE, "The request body is larger than this endpoint accepts.",
                    "The endpoint refuses a body over its limit before handling it, so nothing in this "
                            + "request was processed.",
                    "Send a smaller body, or raise the endpoint's max-body-bytes setting in application.conf "
                            + "and restart JClaw."),
            e(ApiResponses.RESERVED_KEY, "That configuration key is reserved and cannot be set here.",
                    "Reserved namespaces are enforced by the server; a stored row could not take effect anyway.",
                    null),
            e(ApiResponses.NOT_EXPORTABLE, "Claude would not accept this skill as it stands.",
                    "The response lists each problem Anthropic's skill validator finds in the SKILL.md frontmatter.",
                    "Fix the skill with the skill-creator skill, promote it again, then export it."),

            // --- Chat's queue (JF-228) ---
            e(ApiResponses.QUEUE_FULL, "The message was not queued: %d messages are already waiting."
                            .formatted(ConversationQueue.MAX_QUEUE_SIZE),
                    "A Chat conversation holds at most %d waiting messages, paused ones included."
                            .formatted(ConversationQueue.MAX_QUEUE_SIZE),
                    "Cancel or run a waiting message, then send again."),
            e(ApiResponses.QUEUE_ITEM_GONE, "That message is no longer waiting.",
                    "It already ran or was canceled.",
                    null),
            e(ApiResponses.QUEUE_LINE_CHANGED, "The waiting messages are no longer in the order the move named.",
                    "The list now shows the current order.",
                    "Move the message again in the current order."),
            e(ApiResponses.SCRAPE_EXISTS, "This agent already has a scrape of that address.",
                    "http and https, www and a slash at the end make no difference to an address.",
                    "Run that scrape again, or open it."),
            e(ApiResponses.SCRAPE_VERSIONS_CHANGED, "The versions are no longer in the order the move named.",
                    "A run that ended, or a change in another tab, changed the list.",
                    "Move the version again in the current order."),
            e(ApiResponses.QUEUE_FILE_MISSING, "The message was not queued again: a file it was sent with is gone.",
                    "It would run without that file, so it stays under Interrupted.",
                    "Dismiss it, then send it again with the file attached."),
            e(ApiResponses.SIDE_NOT_ANSWERED, "The side conversation has no answer to include.",
                    "It is still running, it failed, or it has not answered yet.",
                    "Wait for its answer, or open it and ask again."),
            e(ApiResponses.SIDE_ALREADY_INCLUDED, "The side conversation's latest answer is already included.",
                    "Each answer is included once; a new answer can be included again.",
                    null),
            e(ApiResponses.SIDES_READ_ONLY, "Nothing was changed: a service agent's side questions and side conversations are read-only.",
                    "A service agent has no owner to ask them, so it takes no new ones, and those it has can be read but not changed.",
                    null),
            e(ApiResponses.REPLY_RUNNING, "The included answer was not sent again: a reply is running here.",
                    "Sending it again takes out every message after it, and the running reply is writing there.",
                    "Wait for the reply to end, then press Regenerate again."),

            // --- tasks ---
            e(ApiResponses.TASK_STATE, "Nothing was changed: the task or run is in another state than this needs.",
                    "It may have moved on a moment before: a run ended, or the task was canceled or brought back. "
                            + "The list shows the state it is in now.",
                    null),

            // --- Steer (JF-205) ---
            e(ApiResponses.STEER_NO_TURN, "Nothing was steered: no reply is running, or another one runs now.",
                    "A Steer joins only the reply it was sent for. The message keeps its place in line.",
                    null),
            e(ApiResponses.STEER_NOT_YOURS, "The running reply didn't start from you, so it can't take your message.",
                    "A message joins only a reply started with the same trust as its sender. It runs as its own turn.",
                    null),
            e(ApiResponses.STEER_ATTACHMENTS, "A message with attachments can't join a running reply.",
                    "It keeps its place in line and runs as its own turn.",
                    null),

            // --- upstream and capacity ---
            e(ApiResponses.RATE_LIMITED, "An upstream service is rate-limiting these requests.",
                    "This is the provider throttling us, not a fault in the request.",
                    "Wait and retry. If it persists, check the provider's quota."),
            e(ApiResponses.UPSTREAM_ERROR, "An upstream service returned an error.",
                    CHECK_LOGS + " It records what the provider actually returned.",
                    "Retry. If it repeats, check the provider's status page."),
            e(ApiResponses.UNAVAILABLE, "The feature is not available on this instance.",
                    "Check whether the provider or sidecar it needs is configured and running.",
                    "Configure the missing dependency, then retry."),
            e(ApiResponses.TTS_UNAVAILABLE, "Speech synthesis is not available.",
                    "Check the configured voice provider, and that its sidecar is running.",
                    "Fix the voice configuration in Settings, then retry."),
            e(ApiResponses.POOL_UNAVAILABLE, "No capacity was free to serve the request.",
                    "Usually transient — a burst rather than a misconfiguration.",
                    "Retry shortly."),
            e(ApiResponses.IO_ERROR, "A file or network operation failed.",
                    CHECK_LOGS + " It names the path or host involved.",
                    "Retry. If it repeats, check disk space and permissions."),
            e(ApiResponses.SEARCH_FAILED, "The search could not be completed.",
                    "Usually the full-text index rather than the query — check Logs for an index error.",
                    "Retry the search. A persistent failure needs the index rebuilding."),
            e(ApiResponses.SEARCH_INDEX_REBUILDING, "The delete was refused. Nothing was deleted.",
                    "Settings > Database shows how far the rebuild has got.",
                    "When the rebuild ends, the page runs your search again. Check the new count, then delete."));

    static Map<String, ErrorTemplate> templates() {
        return TEMPLATES;
    }
}
