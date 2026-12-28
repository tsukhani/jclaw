import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.Play;
import play.test.UnitTest;
import utils.ReleaseSignature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Releases carry two signatures (JF-1634): the P-256 one every install since 0.19.26 knows, and a P-384 one, which alone
 * counts from the first release that has it. {@code bin/sign-release.sh} makes both, and {@code jclaw.sh upgrade},
 * {@code install.sh} and {@code install-docker.sh} check them. Each script runs as written, with throwaway keys pinned
 * in place of the real ones, against a stub {@code curl} that serves releases from a folder.
 */
class ReleaseSignatureScriptsTest extends UnitTest {

    private static final String LAST_P256_ONLY = "v1.1.21";
    private static final String FIRST_WITH_BOTH = "v1.1.22";
    private static final String ASSET = "jclaw-bundle.zip";
    private static final String IMAGE = "ghcr.io/tsukhani/jclaw@sha256:" + "a1".repeat(32);

    private static KeyPair p256;
    private static KeyPair p384;

    @TempDir Path tmp;
    private Path stubs;

    private record Run(int exit, String out) {}

    /** What checks a release, and what each says of one it accepts, of a wrong signature and of a missing one. */
    private enum Client {
        UPGRADE("", "Error: the signature on SHA256SUMS for %s does not verify.\n",
                "Error: could not fetch SHA256SUMS and its signature for %s.\n"),
        INSTALL("    release signature verified\n", "error: the signature on SHA256SUMS is not valid — refusing to install.\n",
                "error: could not fetch SHA256SUMS and its signature — refusing to install an unverified bundle.\n"),
        // The stub docker refuses the pull, so an accepted release ends the script there.
        DOCKER("""
                ==> Fetching the signed image digest (%s)
                    signature verified: %s
                ==> Pulling %s
                error: docker pull failed — see the output above.
                """, """
                ==> Fetching the signed image digest (%s)
                error: the signature on IMAGE_DIGEST is not valid — nothing was pulled.
                """, """
                ==> Fetching the signed image digest (%s)
                error: the release's IMAGE_DIGEST carries no signature — nothing was pulled.
                """);

        private final String accepted;
        private final String wrong;
        private final String missing;

        Client(String accepted, String wrong, String missing) {
            this.accepted = accepted;
            this.wrong = wrong;
            this.missing = missing;
        }

        Run accepts(String asked, String version) {
            return new Run(this == DOCKER ? 1 : 0, accepted.formatted(asked, version, IMAGE));
        }

        Run refusesAsWrong(String asked) {
            return new Run(1, wrong.formatted(asked));
        }

        Run refusesAsUnsigned(String asked) {
            return new Run(1, missing.formatted(asked));
        }
    }

    @BeforeAll
    static void throwawayKeys() throws GeneralSecurityException {
        p256 = keys("secp256r1");
        p384 = keys("secp384r1");
    }

    @BeforeEach
    void stubPrograms() throws IOException {
        stubs = Files.createDirectories(tmp.resolve("stubs"));
        stub("curl", "for url; do :; done\ncat '" + tmp + "/releases/'\"${url#*/releases/}\" 2>/dev/null || exit 22");
        stub("docker", "exit 1");
        stub("java", "exec '" + System.getProperty("java.home") + "/bin/java' \"$@\"");
        Files.createDirectories(tmp.resolve("precompiled"));
        Files.createSymbolicLink(tmp.resolve("precompiled/java"), repo("build/classes/java/main"));
    }

    @ParameterizedTest
    @EnumSource
    void aReleaseSignedWithBothKeysIsAccepted(Client client) throws Exception {
        publish(FIRST_WITH_BOTH, p256, p384);

        assertEquals(client.accepts(FIRST_WITH_BOTH, FIRST_WITH_BOTH), check(client, FIRST_WITH_BOTH));
    }

    /** What whoever broke P-256 could publish: the P-256 signature is good, and the release has no other. */
    @ParameterizedTest
    @EnumSource
    void aLaterReleaseWithOnlyTheP256SignatureIsRefused(Client client) throws Exception {
        publish(FIRST_WITH_BOTH, p256, null);

        assertEquals(client.refusesAsUnsigned(FIRST_WITH_BOTH), check(client, FIRST_WITH_BOTH));
    }

    @ParameterizedTest
    @EnumSource
    void aLaterReleaseWhoseP384SignatureIsFromAnotherKeyIsRefused(Client client) throws Exception {
        for (var other : List.of(keys("secp384r1"), p256)) {
            publish(FIRST_WITH_BOTH, p256, other);

            assertEquals(client.refusesAsWrong(FIRST_WITH_BOTH), check(client, FIRST_WITH_BOTH));
        }
    }

    @ParameterizedTest
    @EnumSource
    void anOlderReleaseIsStillCheckedWithTheP256Key(Client client) throws Exception {
        publish(LAST_P256_ONLY, p256, null);
        assertEquals(client.accepts(LAST_P256_ONLY, LAST_P256_ONLY), check(client, LAST_P256_ONLY));

        publish(LAST_P256_ONLY, keys("secp256r1"), null);
        assertEquals(client.refusesAsWrong(LAST_P256_ONLY), check(client, LAST_P256_ONLY));
    }

    /** The upgrade never asks for "latest": it has the version from GitHub by then. */
    @ParameterizedTest
    @EnumSource(names = {"INSTALL", "DOCKER"})
    void theLatestReleaseNeedsTheP384SignatureWhateverVersionItSaysItIs(Client client) throws Exception {
        publish(FIRST_WITH_BOTH, p256, p384);
        assertEquals(client.accepts("latest", FIRST_WITH_BOTH), check(client, "latest"));

        publish(LAST_P256_ONLY, p256, null);
        assertEquals(client.refusesAsUnsigned("latest"), check(client, "latest"));
    }

    @Test
    void theReleaseStageSignsWithBothKeysAndTheOldNameKeepsTheKeyOldInstallsKnow() throws Exception {
        var run = signRelease(p256, p384);

        assertEquals(new Run(0, "sign-release: signed " + tmp.resolve("SHA256SUMS")
                + ", verified under both pinned keys by openssl and the shipped verifier\n"), run);
        assertTrue(signedBy(p256, "SHA256SUMS.sig"));
        assertTrue(signedBy(p384, "SHA256SUMS.p384.sig"));
    }

    @Test
    void aSigningKeyThatIsNotThePinnedOneLeavesNoSignatureAtAll() throws Exception {
        var diverged = """
                sign-release: no %s signature that verifies under the key pinned in jclaw.sh —
                              the signing credential cannot be read or has diverged from the
                              pinned key, or the shipped verifier cannot run.
                """;
        assertEquals(new Run(1, diverged.formatted("P-256")), signRelease(keys("secp256r1"), p384));
        assertEquals(List.of(), signatures());
        assertEquals(new Run(1, diverged.formatted("P-384")), signRelease(p256, keys("secp384r1")));
        assertEquals(List.of(), signatures());
    }

    /** openssl creates the signature file before it reads the key, so a key it cannot read leaves an empty one. */
    @Test
    void aSigningKeyThatCannotBeReadLeavesNoSignatureAtAll() throws Exception {
        var good256 = privateKeyFile("old.pem", p256);
        var good384 = privateKeyFile("new.pem", p384);
        var bad = Files.writeString(tmp.resolve("bad.pem"), "not a key\n").toString();

        assertEquals(1, signRelease(bad, good384).exit());
        assertEquals(List.of(), signatures());
        assertEquals(1, signRelease(good256, bad).exit());
        assertEquals(List.of(), signatures());
    }

    // --- the release server ---

    /** Puts a release under its tag, and as the latest, signed by the given keys; null leaves that signature out. */
    private void publish(String tag, KeyPair oldKey, @Nullable KeyPair newKey) throws Exception {
        var sums = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bundle())) + "  " + ASSET + "\n";
        for (var folder : List.of("download/" + tag, "latest/download")) {
            var dir = Files.createDirectories(tmp.resolve("releases").resolve(folder));
            for (var file : Map.of("SHA256SUMS", sums, "IMAGE_DIGEST", tag + "  " + IMAGE + "\n").entrySet()) {
                var data = file.getValue().getBytes(StandardCharsets.UTF_8);
                Files.write(dir.resolve(file.getKey()), data);
                Files.write(dir.resolve(file.getKey() + ".sig"), sign(oldKey, data));
                Files.deleteIfExists(dir.resolve(file.getKey() + ".p384.sig"));
                if (newKey != null) Files.write(dir.resolve(file.getKey() + ".p384.sig"), sign(newKey, data));
            }
        }
    }

    private static byte[] bundle() {
        return "the bundle".getBytes(StandardCharsets.UTF_8);
    }

    // --- the scripts ---

    private Run check(Client client, String asked) throws Exception {
        var work = Files.createDirectories(tmp.resolve("work"));
        Files.write(work.resolve(ASSET), bundle());
        return switch (client) {
            case UPGRADE -> run(List.of("/bin/bash", "-c", "set -euo pipefail\nIS_WINDOWS=0 SCRIPT_DIR='" + tmp + "'\n"
                    + parts("jclaw.sh", List.of("UPGRADE_REPO", "UPGRADE_DL", "UPGRADE_LAST_P256_ONLY",
                            "UPGRADE_RELEASE_PUBKEY", "UPGRADE_RELEASE_PUBKEY_P384"),
                            List.of("native_path", "installed_classes", "http_get_text", "version_gt", "sha256_file",
                                    "upgrade_verify_release"))
                    + "upgrade_verify_release " + asked + " " + ASSET + " '" + work + "'"), Map.of());
            case INSTALL -> run(List.of("/bin/sh", "-c", "set -eu\nwarn() { echo \"warning: $1\"; }\n"
                    + "die() { echo \"error: $1\"; exit 1; }\nsubstep() { echo \"    $1\"; }\n"
                    + "URL=https://github.com/tsukhani/jclaw/releases/"
                    + ("latest".equals(asked) ? "latest/download" : "download/" + asked) + "/" + ASSET + "\n"
                    + parts("install.sh", List.of("JCLAW_VERSION", "JCLAW_BUNDLE_URL", "ASSET", "LAST_UNSIGNED_RELEASE",
                            "LAST_P256_ONLY_RELEASE", "RELEASE_PUBKEY", "RELEASE_PUBKEY_P384"),
                            List.of("http_get", "no_later_than", "verify_bundle"))
                    + "verify_bundle '" + work.resolve(ASSET) + "' '" + work + "'"), Map.of("JCLAW_VERSION", asked));
            case DOCKER -> run(List.of("/bin/sh", Files.writeString(tmp.resolve("install-docker.sh"),
                    withThrowawayKeys("install-docker.sh")).toString()), Map.of("JCLAW_VERSION", asked));
        };
    }

    private Run signRelease(KeyPair oldKey, KeyPair newKey) throws Exception {
        return signRelease(privateKeyFile("old.pem", oldKey), privateKeyFile("new.pem", newKey));
    }

    private Run signRelease(String oldKeyFile, String newKeyFile) throws Exception {
        Files.createDirectories(tmp.resolve("bin"));
        Files.writeString(tmp.resolve("bin/sign-release.sh"), Files.readString(repo("bin/sign-release.sh")));
        Files.writeString(tmp.resolve("jclaw.sh"), withThrowawayKeys("jclaw.sh"));
        Files.write(tmp.resolve("SHA256SUMS"), bundle());
        return run(List.of("/bin/bash", tmp.resolve("bin/sign-release.sh").toString(), tmp.resolve("SHA256SUMS").toString()),
                Map.of("SIGNING_KEY", oldKeyFile, "SIGNING_KEY_P384", newKeyFile));
    }

    private String privateKeyFile(String name, KeyPair keys) throws IOException {
        return Files.writeString(tmp.resolve(name), pem("PRIVATE KEY", keys.getPrivate().getEncoded())).toString();
    }

    private List<String> signatures() throws IOException {
        try (var files = Files.list(tmp)) {
            return files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".sig")).toList();
        }
    }

    private boolean signedBy(KeyPair keys, String signature) throws Exception {
        return ReleaseSignature.verifies(publicPem(keys), Files.readAllBytes(tmp.resolve(signature)), bundle());
    }

    /** {@code script}'s own lines that set {@code settings}, then its {@code functions}, one by one. */
    private static String parts(String script, List<String> settings, List<String> functions) throws IOException {
        var text = withThrowawayKeys(script);
        return settings.stream().map(name -> find(text, "(?m)^" + name + "=(?:'[^']*'|.*)\\n", script, name)).collect(Collectors.joining())
                + functions.stream().map(name -> find(text, "(?ms)^" + name + "\\(\\) \\{\\n.*?^\\}\\n", script, name))
                        .collect(Collectors.joining());
    }

    private static String withThrowawayKeys(String script) throws IOException {
        var text = Files.readString(repo(script));
        for (var pin : Map.of("RELEASE_PUBKEY", p256, "RELEASE_PUBKEY_P384", p384).entrySet()) {
            var old = find(text, "(?m)^(?:UPGRADE_)?" + pin.getKey() + "='[^']+'", script, pin.getKey());
            text = text.replace(old, old.substring(0, old.indexOf('=')) + "='" + publicPem(pin.getValue()) + "'");
        }
        return text;
    }

    private static String find(String text, String regex, String script, String name) {
        var m = Pattern.compile(regex).matcher(text);
        assertTrue(m.find(), () -> script + " no longer defines " + name);
        return m.group();
    }

    private static Path repo(String file) {
        return Play.applicationPath.toPath().toAbsolutePath().resolve(file);
    }

    private void stub(String name, String body) throws IOException {
        var file = Files.writeString(stubs.resolve(name), "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Run run(List<String> command, Map<String, String> environment) throws Exception {
        var out = tmp.resolve("out.txt");
        var pb = new ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        pb.environment().putAll(environment);
        pb.environment().merge("PATH", stubs.toString(), (path, first) -> first + ":" + path);
        var p = pb.start();
        var ended = p.waitFor(Duration.ofSeconds(30));
        if (!ended) p.destroyForcibly();
        assertTrue(ended, "the script hung");
        return new Run(p.exitValue(), Files.readString(out));
    }

    // --- keys ---

    private static KeyPair keys(String curve) throws GeneralSecurityException {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    private static byte[] sign(KeyPair keys, byte[] data) throws GeneralSecurityException {
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(data);
        return signer.sign();
    }

    private static String publicPem(KeyPair keys) {
        return pem("PUBLIC KEY", keys.getPublic().getEncoded()).strip();
    }

    private static String pem(String kind, byte[] key) {
        return "-----BEGIN " + kind + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(key)
                + "\n-----END " + kind + "-----\n";
    }
}
