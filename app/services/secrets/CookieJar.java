package services.secrets;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import okhttp3.Cookie;
import okhttp3.HttpUrl;
import org.jspecify.annotations.Nullable;
import services.SkillSecrets;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * A skill's cookie jar (JF-376), as its secret stores it: the cookies the secrets proxy adds to a request to the jar's
 * hosts and replaces from each {@code Set-Cookie} those hosts send. OkHttp's {@link Cookie} parses a {@code Set-Cookie}
 * and judges which cookies a request gets, by domain, path and Secure, per RFC 6265; expiry is judged here, against
 * the caller's clock. Immutable: each change returns a new jar.
 */
public final class CookieJar {

    /** At most this many cookies are kept; past it the oldest go, as RFC 6265 lets a user agent evict them. */
    static final int MAX_COOKIES = 100;
    /** RFC 6265 §6.1's floor for one cookie's name and value; a longer one from a server is dropped. */
    static final int MAX_COOKIE_CHARS = 4096;

    /**
     * One cookie with what RFC 6265 keeps for it, in the order the jar got it, which orders the {@code Cookie} header.
     * {@code expiresAt} is null for a session cookie, kept until replaced, as the jar outlives every command.
     * {@code guessed} marks one pasted by name and value alone, set for each of the jar's hosts: its server's own
     * cookie of that name, on whatever domain and path, replaces it rather than being sent beside it.
     */
    record Entry(String name, String value, String domain, boolean hostOnly, String path, @Nullable Long expiresAt,
                 boolean secure, boolean httpOnly, boolean guessed) {

        Cookie cookie() {
            var builder = new Cookie.Builder().name(name).value(value).path(path);
            if (hostOnly) builder.hostOnlyDomain(domain);
            else builder.domain(domain);
            if (secure) builder.secure();
            if (httpOnly) builder.httpOnly();
            return builder.build();
        }

        boolean expired(long nowMillis) {
            return expiresAt != null && expiresAt <= nowMillis;
        }

        boolean sameSlot(Entry other) {
            return name.equals(other.name) && domain.equals(other.domain) && path.equals(other.path);
        }

        static Entry of(Cookie cookie) {
            return new Entry(cookie.name(), cookie.value(), cookie.domain(), cookie.hostOnly(), cookie.path(),
                    cookie.persistent() ? cookie.expiresAt() : null, cookie.secure(), cookie.httpOnly(), false);
        }
    }

    /** A cookie as the Secrets panel lists it: never its value. */
    public record Listed(String name, String domain, String path, @Nullable Instant expiresAt) {}

    private final List<Entry> entries;

    private CookieJar(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /**
     * The jar an operator pasted: a list of cookie objects as a cookie-export extension saves them ({@code name},
     * {@code value}, and optionally {@code domain}, {@code hostOnly}, {@code path}, {@code expirationDate} in seconds,
     * {@code session}, {@code secure}, {@code httpOnly}), or a map of names to values, each set for every one of
     * {@code hosts} on path {@code /}. A cookie already expired is left out. A refusal names a cookie by its place
     * and name, never by its value.
     */
    public static CookieJar fromPaste(String text, List<String> hosts, Instant now) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (JsonParseException _) {
            throw new SkillSecrets.Refused(NOT_AN_EXPORT);
        }
        var out = new ArrayList<Entry>();
        if (parsed instanceof JsonArray list) {
            int at = 0;
            for (var element : list) {
                at++;
                if (!(element instanceof JsonObject cookie)) {
                    throw new SkillSecrets.Refused("Cookie %d of the export is not an object with a name and a value."
                            .formatted(at));
                }
                for (var e : listed(cookie, at, hosts)) {
                    if (!e.expired(now.toEpochMilli())) keep(out, e);
                }
            }
        } else if (parsed instanceof JsonObject map) {
            for (var field : map.entrySet()) {
                if (!(field.getValue() instanceof JsonPrimitive p) || !p.isString()) {
                    throw new SkillSecrets.Refused("Cookie %s of the export has no text value.".formatted(field.getKey()));
                }
                for (var e : guessed(field.getKey(), p.getAsString(), hosts, field.getKey())) keep(out, e);
            }
        } else {
            throw new SkillSecrets.Refused(NOT_AN_EXPORT);
        }
        if (out.isEmpty()) throw new SkillSecrets.Refused("The export holds no cookie that has not expired.");
        if (out.size() > MAX_COOKIES) {
            throw new SkillSecrets.Refused("The export holds more than %d cookies.".formatted(MAX_COOKIES));
        }
        return new CookieJar(out);
    }

    /** Add {@code entry}, in place of the cookie of its name, domain and path when there is one. */
    private static void keep(List<Entry> out, Entry entry) {
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).sameSlot(entry)) {
                out.set(i, entry);
                return;
            }
        }
        out.add(entry);
    }

    private static final String NOT_AN_EXPORT = "The cookie export is not a list of cookies or a map of names to values:"
            + " paste the JSON a cookie-export extension saves for the site, or one of cookie names to values.";

    private static List<Entry> listed(JsonObject cookie, int at, List<String> hosts) {
        var name = text(cookie, "name", at, null);
        if (name == null || name.isEmpty()) throw new SkillSecrets.Refused("Cookie %d of the export has no name.".formatted(at));
        var label = "%d (%s)".formatted(at, name);
        var value = text(cookie, "value", at, label);
        if (value == null) throw new SkillSecrets.Refused("Cookie %s of the export has no value.".formatted(label));
        var domainText = text(cookie, "domain", at, label);
        if (domainText == null || domainText.isBlank()) return guessed(name, value, hosts, label);
        var path = text(cookie, "path", at, label);
        var hostOnlyFlag = flag(cookie, "hostOnly", label);
        boolean hostOnly = hostOnlyFlag != null ? hostOnlyFlag : !domainText.startsWith(".");
        var domain = domainText.startsWith(".") ? domainText.substring(1) : domainText;
        Long expiresAt = null;
        if (!Boolean.TRUE.equals(flag(cookie, "session", label)) && cookie.get("expirationDate") instanceof JsonPrimitive p) {
            if (!p.isNumber()) {
                throw new SkillSecrets.Refused("Cookie %s of the export has an expirationDate that is not a number of seconds."
                        .formatted(label));
            }
            expiresAt = (long) (p.getAsDouble() * 1000);
        }
        var entry = new Entry(name, value, domain.toLowerCase(Locale.ROOT), hostOnly,
                path == null || path.isEmpty() ? "/" : path, expiresAt, Boolean.TRUE.equals(flag(cookie, "secure", label)),
                Boolean.TRUE.equals(flag(cookie, "httpOnly", label)), false);
        return List.of(checked(entry, label));
    }

    /** {@code name=value} pasted with no domain: a host-only cookie on each of {@code hosts}, on path {@code /}. */
    private static List<Entry> guessed(String name, String value, List<String> hosts, String label) {
        var out = new ArrayList<Entry>();
        for (var host : hosts) {
            var bare = host.replaceFirst("[:/].*$", "");
            out.add(checked(new Entry(name, value, bare, true, "/", null, false, false, true), label));
        }
        return out;
    }

    /** {@code entry} once OkHttp would build it, so every cookie stored can be matched and sent. */
    private static Entry checked(Entry entry, String label) {
        if (!sendable(entry.name()) || entry.name().indexOf('=') >= 0) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a name no Cookie header can carry.".formatted(label));
        }
        if (!sendable(entry.value())) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a value no Cookie header can carry.".formatted(label));
        }
        if (!entry.path().startsWith("/")) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a path that does not start with /.".formatted(label));
        }
        try {
            entry.cookie();
        } catch (IllegalArgumentException _) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a domain that is not a host name.".formatted(label));
        }
        return entry;
    }

    /** No control character, no {@code ;}, and no space at either end, which OkHttp's cookie refuses. */
    private static boolean sendable(String text) {
        if (!text.equals(text.strip())) return false;
        return text.chars().noneMatch(c -> c < 0x20 || c == 0x7f || c == ';');
    }

    private static @Nullable String text(JsonObject cookie, String field, int at, @Nullable String label) {
        var element = cookie.get(field);
        if (element == null || element.isJsonNull()) return null;
        if (!(element instanceof JsonPrimitive p) || !p.isString()) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a %s that is not text.".formatted(
                    label == null ? String.valueOf(at) : label, field));
        }
        return p.getAsString();
    }

    private static @Nullable Boolean flag(JsonObject cookie, String field, String label) {
        var element = cookie.get(field);
        if (element == null || element.isJsonNull()) return null;
        if (!(element instanceof JsonPrimitive p) || !p.isBoolean()) {
            throw new SkillSecrets.Refused("Cookie %s of the export has a %s that is not true or false.".formatted(label, field));
        }
        return p.getAsBoolean();
    }

    /** The jar as its secret stores it; a stored jar that will not read is a fault, never an empty jar. */
    public static CookieJar read(String stored) {
        try {
            var out = new ArrayList<Entry>();
            for (var element : JsonParser.parseString(stored).getAsJsonArray()) {
                var o = element.getAsJsonObject();
                var expires = o.get("expiresAt");
                out.add(new Entry(o.get("name").getAsString(), o.get("value").getAsString(), o.get("domain").getAsString(),
                        o.get("hostOnly").getAsBoolean(), o.get("path").getAsString(),
                        expires == null || expires.isJsonNull() ? null : expires.getAsLong(), o.get("secure").getAsBoolean(),
                        o.get("httpOnly").getAsBoolean(), o.get("guessed").getAsBoolean()));
            }
            return new CookieJar(out);
        } catch (RuntimeException e) {
            throw new IllegalStateException("A stored cookie jar does not read as one", e);
        }
    }

    /** The text its secret stores. */
    public String write() {
        var out = new JsonArray();
        for (var e : entries) {
            var o = new JsonObject();
            o.addProperty("name", e.name());
            o.addProperty("value", e.value());
            o.addProperty("domain", e.domain());
            o.addProperty("hostOnly", e.hostOnly());
            o.addProperty("path", e.path());
            if (e.expiresAt() != null) o.addProperty("expiresAt", e.expiresAt());
            o.addProperty("secure", e.secure());
            o.addProperty("httpOnly", e.httpOnly());
            o.addProperty("guessed", e.guessed());
            out.add(o);
        }
        return out.toString();
    }

    /**
     * The {@code Cookie} header a request to {@code url} gets from the jar, or null when no cookie applies: each
     * unexpired cookie whose domain, path and Secure match it, longer paths first, then oldest first (RFC 6265 §5.4).
     */
    public @Nullable String header(HttpUrl url, Instant now) {
        long millis = now.toEpochMilli();
        var sent = entries.stream().filter(e -> !e.expired(millis) && e.cookie().matches(url))
                .sorted(Comparator.comparingInt((Entry e) -> e.path().length()).reversed()).toList();
        if (sent.isEmpty()) return null;
        var out = new StringBuilder();
        for (var e : sent) {
            if (!out.isEmpty()) out.append("; ");
            out.append(e.name()).append('=').append(e.value());
        }
        return out.toString();
    }

    /**
     * The jar once each of {@code setCookies}, sent in answer to a request to {@code url}, is stored as RFC 6265 §5.3
     * stores it: one OkHttp cannot parse, or whose domain does not cover the host, is dropped; one replaces the cookie
     * of its name, domain and path in that cookie's place, and an expired one deletes it. Expired cookies go too.
     */
    public CookieJar absorb(HttpUrl url, List<String> setCookies, Instant now) {
        long millis = now.toEpochMilli();
        var out = new ArrayList<Entry>(entries);
        for (var header : setCookies) {
            var cookie = Cookie.parse(url, header);
            if (cookie == null || cookie.name().length() + cookie.value().length() > MAX_COOKIE_CHARS) continue;
            var entry = Entry.of(cookie);
            keep(out, entry);
            out.removeIf(e -> e.guessed() && e.name().equals(entry.name()));
        }
        out.removeIf(e -> e.expired(millis));
        while (out.size() > MAX_COOKIES) out.removeFirst();
        return new CookieJar(out);
    }

    /** A cookie's name and value, for the mask that keeps the value out of tool results. */
    public record Valued(String name, String value) {}

    public List<Valued> values() {
        return entries.stream().map(e -> new Valued(e.name(), e.value())).toList();
    }

    public List<Listed> listed() {
        return entries.stream().map(e -> new Listed(e.name(), e.domain(), e.path(),
                e.expiresAt() == null ? null : Instant.ofEpochMilli(e.expiresAt()))).toList();
    }

    public int size() {
        return entries.size();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CookieJar jar && jar.entries.equals(entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }

    @Override
    public String toString() {
        return "CookieJar[" + entries.size() + " cookies]";
    }
}
