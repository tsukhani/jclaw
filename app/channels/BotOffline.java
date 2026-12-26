package channels;

import java.time.Instant;

/**
 * A bot JClaw could not connect: since when, why the last try failed, and whether JClaw tries again by itself. The
 * bindings API sends it as it is.
 */
public record BotOffline(Instant since, String reason, boolean retrying) {}
