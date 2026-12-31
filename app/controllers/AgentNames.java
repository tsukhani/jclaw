package controllers;

import models.Agent;
import org.jspecify.annotations.Nullable;
import services.LoadTestRunner;
import utils.ApiResponses;

import java.util.regex.Pattern;

/** Which names the API lets an agent have, on create and on rename alike. */
final class AgentNames {

    /**
     * What a name from the API may be (JCLAW-115): no path separator, dot segment or whitespace, since it names the agent's
     * folder. An underscore may come first, as in {@code __loadtest__}.
     */
    private static final Pattern ALLOWED = Pattern.compile("^\\w[\\w-]{0,63}$");

    private AgentNames() {}

    /**
     * Refuses {@code name}, with a 400 or a 409, unless {@code self} may take it, or a new agent where that is null. The
     * name {@code self} has passes whatever it is: one from before a rule must not fail that agent's every other save.
     */
    static void validate(String name, @Nullable Agent self) {
        if (self != null && name.equals(self.name)) return;
        if (!ALLOWED.matcher(name).matches()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Agent name must match " + ALLOWED.pattern()
                    + " (letters, digits, hyphen, underscore; 1-64 chars; starts with alphanumeric)");
        }
        // In letter case too: JClaw looks the Main Agent up by its exact name, and a start that misses it makes another.
        if (self != null && self.isMain()) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "The main agent cannot be renamed");
        }
        if (Agent.MAIN_AGENT_NAME.equalsIgnoreCase(name)) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "The agent name 'main' is reserved for the built-in agent");
        }
        if (isReserved(name)) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "The agent name '%s' is reserved for internal use"
                    .formatted(name));
        }
        // On Linux too, where two such names are two folders, so an install can move to a disk that ignores letter case.
        Agent.namesInAnyCase(name).stream().filter(taken -> self == null || !taken.equals(self.name)).findFirst()
                .ifPresent(taken -> ApiResponses.error(409, ApiResponses.CONFLICT,
                        "An agent named '" + taken + "' already exists"));
    }

    /**
     * Whether {@code name}, in any letter case, is one no user-facing API can create, read, update or delete. The load test
     * writes these rows itself.
     */
    static boolean isReserved(String name) {
        return LoadTestRunner.LOADTEST_AGENT_NAME.equalsIgnoreCase(name)
                || LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME.equalsIgnoreCase(name);
    }
}
