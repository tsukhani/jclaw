package services.secrets;

import com.google.errorprone.annotations.MustBeClosed;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;
import services.CredentialMask;
import services.SkillSecrets;
import utils.UrlPaths;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The secrets one command run was given (JF-324): a placeholder for each, the proxy login that redeems them, and
 * nothing else. The command's environment holds only the placeholders; the values stay here, in JClaw, and the
 * proxy writes one into a request only when that request goes to one of the secret's hosts. Closing the grant,
 * when the command exits, is stopped or times out, makes every placeholder worthless; revoking a binding, when a
 * change means a new command would no longer be given that secret (JF-390), makes its placeholder worthless. A
 * renewed secret's binding takes the value the secrets proxy stores from a sign-in under the same placeholder
 * (JF-374); a value the operator types stops it, as any change does. A cookie jar (JF-376) has no placeholder: the run
 * holds only its name and hosts, and the proxy adds the jar's cookies as they stand when each request is sent. A jar
 * cookie's value its hosts send back gets a placeholder of its own, which goes back to them only, as that value.
 */
public final class SecretGrant implements AutoCloseable {

    /**
     * One secret as this run holds it. {@code hosts} are as the store keeps them: a lowercase name with an optional
     * {@code :port}, and an optional path the secret is bound to (JF-375), which ends in {@code /} to take what lies below.
     */
    public record Binding(String skill, String name, String value, List<String> hosts, String placeholder) {

        /** Whether a request to {@code where} may carry this secret: a host without a port means 443. */
        public boolean allows(Destination where) {
            return SecretGrant.allows(hosts, where);
        }

        /** Whether any of its entries binds it to a path, so it may never stand in a request's path. */
        public boolean pathBound() {
            return hosts.stream().anyMatch(entry -> entry.indexOf('/') >= 0);
        }
    }

    /**
     * Where a request goes: its host and port, and its encoded path as the server receives it, or null while the stand-in
     * being written is part of that very path, where no path-bound secret may go.
     */
    public record Destination(String host, int port, @Nullable String path) {

        /** As the proxy's refusal names it: its path too when the secret is bound to paths. */
        public String describe(boolean withPath) {
            var authority = port == 443 ? host : host + ":" + port;
            return !withPath || path == null ? authority : authority + path;
        }
    }

    /** Whether {@code hosts}, as a secret stores them, name {@code host} on {@code port}, whatever path an entry names. */
    static boolean allowsHost(List<String> hosts, String host, int port) {
        var bare = host.toLowerCase(Locale.ROOT);
        return hosts.stream().anyMatch(entry -> Entry.of(entry).names(bare, port));
    }

    /** Whether {@code hosts} let a secret go to {@code where}: an entry with no path lets it go anywhere on its host. */
    static boolean allows(List<String> hosts, Destination where) {
        var bare = where.host().toLowerCase(Locale.ROOT);
        for (var raw : hosts) {
            var entry = Entry.of(raw);
            if (!entry.names(bare, where.port())) continue;
            if (entry.path() == null) return true;
            if (where.path() != null && entry.reaches(where.path())) return true;
        }
        return false;
    }

    /** One stored entry: a host, a port or null for 443, and a normalized path or null; {@code prefix} when it ended in {@code /}. */
    private record Entry(String host, @Nullable String port, @Nullable String path, boolean prefix) {

        static Entry of(String stored) {
            var slash = stored.indexOf('/');
            var authority = slash < 0 ? stored : stored.substring(0, slash);
            var path = slash < 0 ? null : stored.substring(slash);
            var colon = authority.lastIndexOf(':');
            var host = colon < 0 ? authority : authority.substring(0, colon);
            var port = colon < 0 ? null : authority.substring(colon + 1);
            if (path == null) return new Entry(host, port, null, false);
            boolean prefix = path.endsWith("/");
            var bare = prefix && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
            return new Entry(host, port, bare, prefix);
        }

        boolean names(String bareHost, int requestPort) {
            return host.equals(bareHost) && (port == null ? requestPort == 443 : port.equals(String.valueOf(requestPort)));
        }

        /**
         * Whether a request to {@code encodedPath} reaches this entry's path, compared as JF-374's capture rule compares
         * its own (case, {@code ;} parameters and a format suffix aside), so whatever the capture takes as the sign-in
         * the password reaches. A path a server could read more than one way, as with an escaped slash, never matches.
         */
        boolean reaches(String encodedPath) {
            var readings = UrlPaths.readings(encodedPath);
            if (readings.forms().isEmpty() || readings.ambiguous() || path == null) return false;
            if (!prefix) return UrlPaths.matches(readings, path);
            var root = UrlPaths.forMatching(path);
            if (root.equals("/")) return true;
            return readings.forms().stream().allMatch(form -> form.equals(root) || form.startsWith(root + "/"));
        }
    }

    /**
     * The bindings by placeholder, and every value to mask longest first, so a value that contains a shorter one is
     * masked whole. A renewal replaces the whole state; the values it replaced stay among those masked.
     */
    private record State(Map<String, Binding> byPlaceholder, List<Binding> masked) {
        static State of(Map<String, Binding> byPlaceholder, List<Binding> retired) {
            var all = new ArrayList<>(byPlaceholder.values());
            all.addAll(retired);
            all.sort(Comparator.comparingInt((Binding b) -> b.value().length()).reversed());
            return new State(Map.copyOf(byPlaceholder), List.copyOf(all));
        }
    }

    /**
     * How many jar values from earlier answers stay masked beside those of the answer at hand (JF-376). A site that
     * sets a new cookie in every answer would otherwise grow the mask, which runs over every answer, by one value an
     * answer for as long as the command runs.
     */
    static final int EARLIER_JAR_VALUES = 64;

    private final String id;
    private final byte[] token;
    private final String ownerName;
    private final boolean forAgent;
    @SuppressWarnings("java:S3077") // an immutable State swapped whole, never changed in place
    private volatile State state;
    /** Values a renewal or a sign-in replaced, masked for the rest of the run. */
    private final List<Binding> retired = new ArrayList<>();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();
    private final List<SkillSecrets.Jar> jars;
    private final Set<SkillSecrets.Jar> revokedJars = ConcurrentHashMap.newKeySet();
    /** Each jar cookie value masked in an answer to this run, by its placeholder, kept so the placeholder redeems. */
    private final Map<String, Binding> jarValues = new ConcurrentHashMap<>();
    /** The jar values masked now, by value, least recently in an answer first. */
    private final LinkedHashMap<String, Binding> jarMasked = new LinkedHashMap<>();
    private final @Nullable OkHttpClient upstream;
    private final SecretGrants.@Nullable CaptureFaults captureFaults;
    private volatile boolean closed;

    @MustBeClosed
    @SuppressWarnings("java:S2637") // state is assigned below on every path; the rule misses the assignment
    SecretGrant(String id, String token, String ownerName, boolean forAgent, List<Binding> bindings,
                List<SkillSecrets.Jar> jars, @Nullable OkHttpClient upstream,
                SecretGrants.@Nullable CaptureFaults captureFaults) {
        this.id = id;
        this.token = token.getBytes(StandardCharsets.US_ASCII);
        this.ownerName = ownerName;
        this.forAgent = forAgent;
        this.state = State.of(bindings.stream().collect(Collectors.toMap(Binding::placeholder, Function.identity(),
                (_, last) -> last, LinkedHashMap::new)), List.of());
        this.jars = List.copyOf(jars);
        this.upstream = upstream;
        this.captureFaults = captureFaults;
    }

    String id() {
        return id;
    }

    String ownerName() {
        return ownerName;
    }

    /** False for a grant a test opened with no agent behind it, which no agent's change may revoke. */
    boolean forAgent() {
        return forAgent;
    }

    /** The upstream client a test bound with {@link SecretGrants#callWithUpstreamForTest}, or null for the default. */
    @Nullable OkHttpClient upstream() {
        return upstream;
    }

    /** What a test bound with {@link SecretGrants#callWithCaptureFaultsForTest}, or null. */
    SecretGrants.@Nullable CaptureFaults captureFaults() {
        return captureFaults;
    }

    boolean open() {
        return !closed;
    }

    boolean tokenMatches(String candidate) {
        return MessageDigest.isEqual(token, candidate.getBytes(StandardCharsets.US_ASCII));
    }

    @Nullable Binding binding(String placeholder) {
        if (closed || revoked.contains(placeholder)) return null;
        var bound = state.byPlaceholder().get(placeholder);
        if (bound != null) return bound;
        var cookie = jarValues.get(placeholder);
        return cookie != null && holdsJar(cookie.skill(), cookie.name()) ? cookie : null;
    }

    /** The binding {@code placeholder} stood for until {@link #reconcile} stopped it, or its jar, or null. */
    @Nullable Binding revoked(String placeholder) {
        if (closed) return null;
        if (revoked.contains(placeholder)) return state.byPlaceholder().get(placeholder);
        var cookie = jarValues.get(placeholder);
        return cookie != null && !holdsJar(cookie.skill(), cookie.name()) ? cookie : null;
    }

    /**
     * The placeholder this run holds for secret {@code name} of {@code skill}, or null when it was not given it or a
     * change stopped it: a stopped placeholder no longer sends anything.
     */
    @Nullable String placeholderOf(String skill, String name) {
        var held = held(skill, name);
        return held == null ? null : held.placeholder();
    }

    /** The binding this run holds for secret {@code name} of {@code skill}, with the value it sends now; null as above. */
    @Nullable Binding held(String skill, String name) {
        if (closed) return null;
        return state.byPlaceholder().values().stream()
                .filter(b -> b.skill().equals(skill) && b.name().equals(name) && !revoked.contains(b.placeholder()))
                .findFirst().orElse(null);
    }

    /** Whether this run was given jar {@code name} of {@code skill} and no change has stopped it since. */
    boolean holdsJar(String skill, String name) {
        return heldJar(skill, name) != null;
    }

    /**
     * Jar {@code name} of {@code skill} with the hosts this run was given it for, or null when it was not given it or
     * a change has stopped it since.
     */
    SkillSecrets.@Nullable Jar heldJar(String skill, String name) {
        if (closed) return null;
        return jars.stream().filter(jar -> jar.skill().equals(skill) && jar.name().equals(name)).findFirst()
                .filter(jar -> !revokedJars.contains(jar)).orElse(null);
    }

    /** The state for {@code byPlaceholder}, masking each value a renewal replaced and each jar value masked now. */
    private State withMasked(Map<String, Binding> byPlaceholder) {
        var masked = new ArrayList<>(retired);
        masked.addAll(jarMasked.values());
        return State.of(byPlaceholder, masked);
    }

    /**
     * Mask each of {@code taken}, values the secrets proxy stored from a sign-in this run made (JF-374), in every later
     * answer to it as each binding's placeholder or marker: a run not given the secret, or whose binding a change
     * stopped, holds no binding the reconcile would renew.
     */
    synchronized void maskFromNowOn(List<Binding> taken) {
        boolean added = false;
        for (var b : taken) {
            if (b.value().isEmpty() || state.masked().stream().anyMatch(m -> m.value().equals(b.value()))) continue;
            retired.add(b);
            added = true;
        }
        if (added) state = withMasked(state.byPlaceholder());
    }

    /**
     * Mask each of {@code values}, the cookies of {@code jar} an answer to this run carries, held or set, as a
     * placeholder that a request to the jar's hosts carries back as the value while the run holds the jar (JF-376).
     * A value keeps its placeholder for the run. Besides the answer's own, the {@value #EARLIER_JAR_VALUES} values last
     * seen in an earlier answer stay masked; an older one, which the jar no longer holds, reaches the command as the
     * site sends it, though its placeholder still redeems. A value shorter than {@link CredentialMask#MIN_CHARS} is
     * left alone, as in tool results, so a cookie such as {@code lang=en} does not rewrite every answer.
     */
    synchronized void maskJar(SkillSecrets.Jar jar, Collection<String> values) {
        boolean changed = false;
        int current = 0;
        for (var value : values) {
            if (value.length() < CredentialMask.MIN_CHARS || value.contains(SecretGrants.PLACEHOLDER_PREFIX)) continue;
            var known = jarMasked.get(value);
            if (known != null) {
                current++;
                jarMasked.putLast(value, known);
                continue;
            }
            if (state.masked().stream().anyMatch(m -> m.value().equals(value))) continue;
            String placeholder;
            do {
                placeholder = SecretGrants.newPlaceholder();
            } while (state.byPlaceholder().containsKey(placeholder) || jarValues.containsKey(placeholder));
            var cookie = new Binding(jar.skill(), jar.name(), value, jar.hosts(), placeholder);
            jarValues.put(placeholder, cookie);
            jarMasked.putLast(value, cookie);
            current++;
            changed = true;
        }
        while (jarMasked.size() > current + EARLIER_JAR_VALUES) {
            jarMasked.pollFirstEntry();
            changed = true;
        }
        if (changed) state = withMasked(state.byPlaceholder());
    }

    /**
     * Hold each binding still live to what {@code now} returns for it, the value a new command would be given (JF-390,
     * JF-374): its own value keeps it, another value renews it under its placeholder, so the command sends that value
     * at once, and null stops it for the rest of the run. A jar {@code jarStays} rejects stops likewise (JF-376): its
     * cookies change with every {@code Set-Cookie}, so only what it is and where it goes are judged. Returns the names
     * this call stopped, sorted. A stopped binding, and a renewed one's old value, stay in {@link #bindings}, so a
     * value a service sends back is still masked.
     */
    synchronized List<String> reconcile(Function<Binding, @Nullable String> now, Predicate<SkillSecrets.Jar> jarStays) {
        var current = state;
        var next = new LinkedHashMap<>(current.byPlaceholder());
        boolean renewed = false;
        var stopped = new ArrayList<String>();
        for (var b : current.byPlaceholder().values()) {
            if (revoked.contains(b.placeholder())) continue;
            var value = now.apply(b);
            if (value == null) {
                revoked.add(b.placeholder());
                stopped.add(b.name());
            } else if (!value.equals(b.value())) {
                next.put(b.placeholder(), new Binding(b.skill(), b.name(), value, b.hosts(), b.placeholder()));
                if (!b.value().isEmpty()) retired.add(b);
                renewed = true;
            }
        }
        if (renewed) state = withMasked(next);
        for (var jar : jars) {
            if (!revokedJars.contains(jar) && !jarStays.test(jar)) {
                revokedJars.add(jar);
                stopped.add(jar.name());
            }
        }
        stopped.sort(null);
        return stopped;
    }

    /** Every value to turn back into its placeholder, longest first: each binding's, and each a renewal replaced. */
    List<Binding> bindings() {
        return state.masked();
    }

    /** The names of the secrets this run still holds, sorted, for the event that records what a command was given. */
    public List<String> names() {
        return Stream.concat(
                state.byPlaceholder().values().stream().filter(b -> !revoked.contains(b.placeholder())).map(Binding::name),
                jars.stream().filter(jar -> !revokedJars.contains(jar)).map(SkillSecrets.Jar::name)).sorted().toList();
    }

    /**
     * What the command's environment adds: each secret's placeholder under its name, the proxy with this run's
     * login, and the trust bundle, under the names curl, Python, Node and Git read.
     */
    public Map<String, String> environment() {
        var env = state.byPlaceholder().values().stream().collect(Collectors.toMap(Binding::name, Binding::placeholder,
                (_, last) -> last, LinkedHashMap::new));
        var proxy = "http://" + id + ":" + new String(token, StandardCharsets.US_ASCII) + "@127.0.0.1:"
                + SecretProxy.ensure().port();
        env.put("HTTPS_PROXY", proxy);
        env.put("https_proxy", proxy);
        env.put("NO_PROXY", "localhost,127.0.0.1,::1");
        env.put("no_proxy", "localhost,127.0.0.1,::1");
        env.put("NODE_USE_ENV_PROXY", "1");
        var ca = SecretsCa.ensureFiles();
        var bundle = ca.bundleFile().toString();
        env.put("SSL_CERT_FILE", bundle);
        env.put("CURL_CA_BUNDLE", bundle);
        env.put("REQUESTS_CA_BUNDLE", bundle);
        env.put("GIT_SSL_CAINFO", bundle);
        env.put("NODE_EXTRA_CA_CERTS", ca.caFile().toString());
        return env;
    }

    /** {@code text} with each value this run holds replaced by {@code [secret NAME]}: the backstop for tool output. */
    public String mask(String text) {
        var out = text;
        for (var b : state.masked()) {
            if (!b.value().isEmpty()) out = out.replace(b.value(), "[secret " + b.name() + "]");
        }
        return out;
    }

    @Override
    public void close() {
        closed = true;
        SecretGrants.remove(this);
    }
}
