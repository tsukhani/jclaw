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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * A skill's cookie jar (JF-376), as its secret stores it: the cookies the secrets proxy adds to a request to the jar's
 * hosts and replaces from each {@code Set-Cookie} those hosts send. OkHttp's {@link Cookie} parses a {@code Set-Cookie}
 * and judges which cookies a request gets, by domain, path and Secure, per RFC 6265; expiry is judged here, against
 * the caller's clock. It also keeps, for the Secrets panel, what the proxy's last update did and which cookies expired,
 * by name, domain and path alone. Immutable: each change returns a new jar.
 */
public final class CookieJar {

    /** At most this many cookies are kept; past it the oldest go, as RFC 6265 lets a user agent evict them. */
    static final int MAX_COOKIES = 100;
    /** RFC 6265 §6.1's floor for one cookie's name and value; a longer one from a server is dropped. */
    static final int MAX_COOKIE_CHARS = 4096;
    /** At most this many expired cookies are named; past it the oldest go, so one-off names cannot grow the list. */
    static final int MAX_EXPIRED = 50;
    /** The longest paste taken, the panel's limit on an export file too: an export for one site runs to kilobytes. */
    public static final int MAX_EXPORT_CHARS = 1024 * 1024;

    /**
     * What the proxy's last update did to a cookie it holds: {@code REPLACED} is a service's own cookie set where a
     * pasted map had put copies of its name.
     */
    public enum Change {
        CHANGED, ADDED, REPLACED;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One cookie with what RFC 6265 keeps for it, in the order the jar got it, which orders the {@code Cookie} header.
     * {@code expiresAt} is null for a session cookie, kept until replaced, as the jar outlives every command.
     * {@code guessed} marks one pasted by name and value alone, set for each of the jar's hosts: its server's own
     * cookie of that name, on whatever domain and path, replaces it rather than being sent beside it.
     */
    record Entry(String name, String value, String domain, boolean hostOnly, String path, @Nullable Long expiresAt,
                 boolean secure, boolean httpOnly, boolean guessed, @Nullable Change change) {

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

        Slot slot() {
            return new Slot(name, domain, path);
        }

        Entry marked(@Nullable Change mark) {
            return new Entry(name, value, domain, hostOnly, path, expiresAt, secure, httpOnly, guessed, mark);
        }

        Gone gone() {
            return new Gone(name, domain, hostOnly, path);
        }

        static Entry of(Cookie cookie) {
            return new Entry(cookie.name(), cookie.value(), cookie.domain(), cookie.hostOnly(), cookie.path(),
                    cookie.persistent() ? cookie.expiresAt() : null, cookie.secure(), cookie.httpOnly(), false, null);
        }
    }

    /** What names one cookie, RFC 6265 §5.3: a second cookie with all three equal replaces the first. */
    private record Slot(String name, String domain, String path) {}

    private static final Comparator<Slot> BY_SLOT = Comparator.comparing(Slot::name).thenComparing(Slot::domain)
            .thenComparing(Slot::path);

    /**
     * A cookie as the Secrets panel lists it: never its value. {@code guessed} marks one copy of a pasted map's
     * cookie, set for one of the jar's hosts; {@code change} is what the proxy's last update did to it, or null.
     */
    public record Listed(String name, String domain, boolean hostOnly, boolean guessed, String path,
                         @Nullable Instant expiresAt, @Nullable Change change) {}

    /** A cookie the jar no longer holds, by what names it. */
    public record Gone(String name, String domain, boolean hostOnly, String path) {

        Slot slot() {
            return new Slot(name, domain, path);
        }
    }

    /** A cookie whose own expiry, {@code at}, passed: no longer sent, and named until the service sets it again. */
    public record Expired(String name, String domain, boolean hostOnly, String path, Instant at) {

        Slot slot() {
            return new Slot(name, domain, path);
        }
    }

    /**
     * The proxy's last update: each {@code Set-Cookie} it stored for the commands given the jar while one of them ran,
     * compared with the jar before the first. {@code at} is when it stored the last; {@code hosts} each host that sent
     * one, in the order they first did; {@code removed} each cookie a {@code Set-Cookie} deleted. {@code id} tells the
     * proxy which update is still open, and is never listed.
     */
    public record Update(String id, Instant at, List<String> hosts, int changed, int added, List<Gone> removed) {}

    /**
     * What the Secrets panel shows of a jar: its cookies by name, then domain, then path, and its expired ones oldest
     * first.
     */
    public record Contents(List<Listed> cookies, @Nullable Update lastUpdate, List<Expired> expired) {}

    private final List<Entry> entries;
    private final @Nullable Update update;
    private final List<Expired> expired;

    private CookieJar(List<Entry> entries, @Nullable Update update, List<Expired> expired) {
        this.entries = List.copyOf(entries);
        this.update = update;
        this.expired = List.copyOf(expired);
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
        var out = switch (parsed) {
            case JsonArray list -> fromList(list, hosts, now);
            case JsonObject map -> fromMap(map, hosts);
            default -> throw new SkillSecrets.Refused(NOT_AN_EXPORT);
        };
        if (out.isEmpty()) throw new SkillSecrets.Refused("The export holds no cookie that has not expired.");
        if (out.size() > MAX_COOKIES) throw new SkillSecrets.Refused(tooMany(out, hosts.size()));
        return new CookieJar(out, null, List.of());
    }

    /** The cookies of an export's list of cookie objects that have not expired by {@code now}. */
    private static List<Entry> fromList(JsonArray list, List<String> hosts, Instant now) {
        var out = new ArrayList<Entry>();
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
        return out;
    }

    /** The cookies of an export's map of names to values, each set for every one of {@code hosts}. */
    private static List<Entry> fromMap(JsonObject map, List<String> hosts) {
        var out = new ArrayList<Entry>();
        for (var field : map.entrySet()) {
            if (!(field.getValue() instanceof JsonPrimitive p) || !p.isString()) {
                throw new SkillSecrets.Refused("Cookie %s of the export has no text value.".formatted(field.getKey()));
            }
            for (var e : guessed(field.getKey(), p.getAsString(), hosts, field.getKey())) keep(out, e);
        }
        return out;
    }

    /**
     * The refusal of a paste that would leave the jar {@code out}, more than {@value #MAX_COOKIES} cookies: one pasted
     * with no domain is set for each of the jar's hosts, so with several hosts its copies may be what pass the limit.
     */
    private static String tooMany(List<Entry> out, int hosts) {
        if (hosts < 2 || out.stream().noneMatch(Entry::guessed)) {
            return "The export holds more than %d cookies.".formatted(MAX_COOKIES);
        }
        return ("With %d hosts the jar would hold %d cookies, more than the %d it keeps: each cookie the export names"
                + " without a domain is set once for each host.").formatted(hosts, out.size(), MAX_COOKIES);
    }

    /** Add {@code entry}, in place of the cookie of its name, domain and path when there is one. */
    private static void keep(List<Entry> out, Entry entry) {
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).slot().equals(entry.slot())) {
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
                Boolean.TRUE.equals(flag(cookie, "httpOnly", label)), false, null);
        return List.of(checked(entry, label));
    }

    /** {@code name=value} pasted with no domain: a host-only cookie on each of {@code hosts}, on path {@code /}. */
    private static List<Entry> guessed(String name, String value, List<String> hosts, String label) {
        var out = new ArrayList<Entry>();
        for (var host : hosts) {
            var bare = host.replaceFirst("[:/].*$", "");
            out.add(checked(new Entry(name, value, bare, true, "/", null, false, false, true, null), label));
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
            var root = JsonParser.parseString(stored).getAsJsonObject();
            var out = new ArrayList<Entry>();
            for (var element : root.getAsJsonArray("cookies")) {
                var o = element.getAsJsonObject();
                var change = o.get("change");
                out.add(new Entry(o.get("name").getAsString(), o.get("value").getAsString(), o.get("domain").getAsString(),
                        o.get("hostOnly").getAsBoolean(), o.get("path").getAsString(), millis(o.get("expiresAt")),
                        o.get("secure").getAsBoolean(), o.get("httpOnly").getAsBoolean(), o.get("guessed").getAsBoolean(),
                        change == null ? null : Change.valueOf(change.getAsString().toUpperCase(Locale.ROOT))));
            }
            Update update = null;
            if (root.get("update") instanceof JsonObject u) {
                var removed = new ArrayList<Gone>();
                for (var element : u.getAsJsonArray("removed")) {
                    var o = element.getAsJsonObject();
                    removed.add(new Gone(o.get("name").getAsString(), o.get("domain").getAsString(),
                            o.get("hostOnly").getAsBoolean(), o.get("path").getAsString()));
                }
                var hosts = new ArrayList<String>();
                for (var host : u.getAsJsonArray("hosts")) hosts.add(host.getAsString());
                update = new Update(u.get("id").getAsString(), Instant.ofEpochMilli(u.get("at").getAsLong()),
                        List.copyOf(hosts), u.get("changed").getAsInt(), u.get("added").getAsInt(), List.copyOf(removed));
            }
            var gone = new ArrayList<Expired>();
            for (var element : root.getAsJsonArray("expired")) {
                var o = element.getAsJsonObject();
                gone.add(new Expired(o.get("name").getAsString(), o.get("domain").getAsString(),
                        o.get("hostOnly").getAsBoolean(), o.get("path").getAsString(),
                        Instant.ofEpochMilli(o.get("at").getAsLong())));
            }
            return new CookieJar(out, update, gone);
        } catch (RuntimeException e) {
            throw new IllegalStateException("A stored cookie jar does not read as one", e);
        }
    }

    private static @Nullable Long millis(@Nullable JsonElement element) {
        return element == null || element.isJsonNull() ? null : element.getAsLong();
    }

    /** The text its secret stores. */
    public String write() {
        var cookies = new JsonArray();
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
            if (e.change() != null) o.addProperty("change", e.change().wire());
            cookies.add(o);
        }
        var root = new JsonObject();
        root.add("cookies", cookies);
        if (update != null) {
            var u = new JsonObject();
            u.addProperty("id", update.id());
            u.addProperty("at", update.at().toEpochMilli());
            var hosts = new JsonArray();
            update.hosts().forEach(hosts::add);
            u.add("hosts", hosts);
            u.addProperty("changed", update.changed());
            u.addProperty("added", update.added());
            var removed = new JsonArray();
            for (var g : update.removed()) removed.add(named(g.name(), g.domain(), g.hostOnly(), g.path()));
            u.add("removed", removed);
            root.add("update", u);
        }
        var gone = new JsonArray();
        for (var x : expired) {
            var o = named(x.name(), x.domain(), x.hostOnly(), x.path());
            o.addProperty("at", x.at().toEpochMilli());
            gone.add(o);
        }
        root.add("expired", gone);
        return root.toString();
    }

    private static JsonObject named(String name, String domain, boolean hostOnly, String path) {
        var o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("domain", domain);
        o.addProperty("hostOnly", hostOnly);
        o.addProperty("path", path);
        return o;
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
     * The cookies {@code setCookies}, sent in answer to a request to {@code url}, would store: each OkHttp parses and
     * whose domain covers the host, with a name and value within {@value #MAX_COOKIE_CHARS} characters. OkHttp dates a
     * {@code Max-Age} from the system clock, while the proxy judges expiry by {@link utils.AppClock}: the two agree
     * outside a test, and a test that holds AppClock away from the system clock gets a {@code Max-Age} cookie's expiry
     * off by the gap. {@code Max-Age=0} and a past {@code Expires} are expired by either clock.
     */
    public static List<Cookie> parsed(HttpUrl url, List<String> setCookies) {
        var out = new ArrayList<Cookie>();
        for (var header : setCookies) {
            var cookie = Cookie.parse(url, header);
            if (cookie != null && cookie.name().length() + cookie.value().length() <= MAX_COOKIE_CHARS) out.add(cookie);
        }
        return out;
    }

    /**
     * The jar once each of {@code setCookies}, sent in answer to a request to {@code url}, is stored as RFC 6265 §5.3
     * stores it, after {@link #settled}: one {@link #parsed} leaves out is dropped; one replaces the cookie of its
     * name, domain and path in that cookie's place, and one already expired deletes it. Each one stored takes its name,
     * domain and path off the expired list. The last update and its marks are kept for {@link #recorded} to replace.
     */
    public CookieJar absorb(HttpUrl url, List<String> setCookies, Instant now) {
        long millis = now.toEpochMilli();
        var start = settled(now);
        var out = new ArrayList<Entry>(start.entries);
        var gone = new ArrayList<Expired>(start.expired);
        for (var cookie : parsed(url, setCookies)) {
            var entry = Entry.of(cookie);
            if (entry.expired(millis)) out.removeIf(e -> e.slot().equals(entry.slot()));
            else keep(out, entry);
            out.removeIf(e -> e.guessed() && e.name().equals(entry.name()));
            gone.removeIf(x -> x.slot().equals(entry.slot()));
        }
        while (out.size() > MAX_COOKIES) out.removeFirst();
        return new CookieJar(out, start.update, gone);
    }

    /**
     * The jar with each cookie whose own expiry is at or before {@code now} moved to the expired list, under its name,
     * domain and path and when it expired, oldest first, at most {@value #MAX_EXPIRED}; itself when none has.
     */
    public CookieJar settled(Instant now) {
        long millis = now.toEpochMilli();
        if (entries.stream().noneMatch(e -> e.expired(millis))) return this;
        var kept = new ArrayList<Entry>();
        var gone = new ArrayList<Expired>(expired);
        for (var e : entries) {
            if (!e.expired(millis)) {
                kept.add(e);
                continue;
            }
            gone.removeIf(x -> x.slot().equals(e.slot()));
            gone.add(new Expired(e.name(), e.domain(), e.hostOnly(), e.path(),
                    Instant.ofEpochMilli(Objects.requireNonNull(e.expiresAt()))));
        }
        gone.sort(Comparator.comparing(Expired::at).thenComparing(Expired::slot, BY_SLOT));
        while (gone.size() > MAX_EXPIRED) gone.removeFirst();
        return new CookieJar(kept, update, gone);
    }

    /**
     * The id of the proxy's last update, which is still open while it matches the one the proxy holds; null before
     * any.
     */
    public @Nullable String updateId() {
        return update == null ? null : update.id();
    }

    /**
     * The jar with update {@code id}, its last cookie stored at {@code at} from {@code hosts}, recorded against
     * {@code before}, the jar as the update found it: each cookie it holds marked by what the update did to it, and the
     * counts. A cookie set twice counts once, one added then deleted not at all, and the service's own cookie set where
     * a pasted map's copies of its name stood counts once, as changed. A cookie gone from {@code before} is removed,
     * unless its own expiry passed, which the expired list names, or it was such a copy.
     */
    public CookieJar recorded(CookieJar before, String id, List<String> hosts, Instant at) {
        var was = before.entries.stream()
                .collect(Collectors.toMap(Entry::slot, Function.identity(), (_, last) -> last, HashMap::new));
        Set<String> copiedBefore = names(before.entries, Entry::guessed);
        Set<String> copiedNow = names(entries, Entry::guessed);
        Set<String> ownNow = names(entries, e -> !e.guessed());
        var marked = new ArrayList<Entry>();
        int changed = 0;
        int added = 0;
        for (var e : entries) {
            var old = was.get(e.slot());
            boolean set = old == null || old.guessed() != e.guessed() || !old.value().equals(e.value())
                    || !Objects.equals(old.expiresAt(), e.expiresAt());
            Change mark = null;
            if (set && !e.guessed() && copiedBefore.contains(e.name()) && !copiedNow.contains(e.name())) {
                mark = Change.REPLACED;
            } else if (set) {
                mark = old == null ? Change.ADDED : Change.CHANGED;
            }
            if (mark == Change.ADDED) added++;
            else if (mark != null) changed++;
            marked.add(e.marked(mark));
        }
        var now = entries.stream().map(Entry::slot).collect(Collectors.toUnmodifiableSet());
        var lapsed = expired.stream().map(Expired::slot).collect(Collectors.toUnmodifiableSet());
        var removed = new ArrayList<Gone>();
        for (var e : before.entries) {
            if (now.contains(e.slot()) || lapsed.contains(e.slot())) continue;
            if (e.guessed() && ownNow.contains(e.name())) continue;
            removed.add(e.gone());
        }
        removed.sort(Comparator.comparing(Gone::slot, BY_SLOT));
        return new CookieJar(marked, new Update(id, at, List.copyOf(hosts), changed, added, List.copyOf(removed)), expired);
    }

    private static Set<String> names(List<Entry> entries, Predicate<Entry> which) {
        return entries.stream().filter(which).map(Entry::name).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Refuse {@code hosts} for this jar when a request to none of them would get any of its cookies: the jar would
     * send nothing. The refusal names the fewest hosts that would send them all. A jar holding no cookie passes.
     */
    public void refuseIfNoneSent(List<String> hosts) {
        if (entries.isEmpty()) return;
        if (hosts.stream().anyMatch(host -> entries.stream().anyMatch(e -> reaches(e, host)))) return;
        var cover = cover();
        var to = listText(hosts);
        var need = listText(cover);
        var them = cover.size() == 1 ? "it" : "them";
        throw new SkillSecrets.Refused(entries.size() == 1
                ? "The cookie would not be sent to %s: it needs %s. Add %s to Hosts and save again.".formatted(to, need, them)
                : "None of the %d cookies would be sent to %s: they need %s. Add %s to Hosts and save again."
                        .formatted(entries.size(), to, need, them));
    }

    /**
     * Whether a request to {@code host}, a stored host entry whose port cookies ignore, on the cookie's path gets it.
     */
    private static boolean reaches(Entry entry, String host) {
        var bare = host.replaceFirst("[:/].*$", "");
        try {
            var url = new HttpUrl.Builder().scheme("https").host(bare).encodedPath(entry.path()).build();
            return entry.cookie().matches(url);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    /**
     * The fewest of the cookies' own domains that would send every cookie, picked greedily, the one sending the most
     * first and ties by name: a host-only cookie on a subdomain makes that subdomain cover its parent's cookies too.
     */
    private List<String> cover() {
        var candidates = entries.stream().map(Entry::domain).distinct().sorted().toList();
        var left = new ArrayList<>(entries);
        var out = new ArrayList<String>();
        while (!left.isEmpty()) {
            String best = null;
            long most = 0;
            for (var host : candidates) {
                long n = left.stream().filter(e -> reaches(e, host)).count();
                if (n > most) {
                    best = host;
                    most = n;
                }
            }
            if (best == null) break;
            var chosen = best;
            out.add(chosen);
            left.removeIf(e -> reaches(e, chosen));
        }
        return out;
    }

    /** "a", "a and b", "a, b and c". */
    private static String listText(List<String> items) {
        if (items.size() <= 1) return String.join("", items);
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.getLast();
    }

    /** A cookie's name and value, for the mask that keeps the value out of tool results. */
    public record Valued(String name, String value) {}

    public List<Valued> values() {
        return entries.stream().map(e -> new Valued(e.name(), e.value())).toList();
    }

    /** The cookies as the panel lists them, by name, then domain, then path. */
    public List<Listed> listed() {
        return entries.stream().sorted(Comparator.comparing(Entry::slot, BY_SLOT))
                .map(e -> new Listed(e.name(), e.domain(), e.hostOnly(), e.guessed(), e.path(),
                        e.expiresAt() == null ? null : Instant.ofEpochMilli(e.expiresAt()), e.change()))
                .toList();
    }

    /** What the panel shows: call it on the jar {@link #settled} at the time of reading. */
    public Contents contents() {
        return new Contents(listed(), update, expired);
    }

    public int size() {
        return entries.size();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CookieJar jar && jar.entries.equals(entries) && Objects.equals(jar.update, update)
                && jar.expired.equals(expired);
    }

    @Override
    public int hashCode() {
        return Objects.hash(entries, update, expired);
    }

    @Override
    public String toString() {
        return "CookieJar[" + entries.size() + " cookies]";
    }
}
