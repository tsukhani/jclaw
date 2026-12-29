import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.Play;
import play.test.UnitTest;
import utils.ReleaseSignature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;


/**
 * Jenkins signs each release's {@code SHA256SUMS} with two keys (JF-1634), and {@code jclaw.sh upgrade},
 * {@code install.sh} and {@code install-docker.sh} each pin both public halves and refuse a release they cannot verify.
 * A pin that drifts from the others, or from its signing credential, is therefore a release nobody can install; this
 * fails the build first.
 */
class ReleaseSigningConformanceTest extends UnitTest {

    private static final String SELF_TEST = "jclaw release signing self-test\n";

    /**
     * A release key: the end of the variables that pin it, the file hand checks use, the Jenkins credential that holds
     * its private half, and {@link #SELF_TEST} signed by that half on the Jenkins host. Rotating a key means re-making
     * its signature with the new one.
     */
    private enum ReleaseKey {
        P256("", "release-signing.pub", "jclaw-release-signing-key",
                "MEUCIQDAGdSF7Wdg/ZUlVuyyr4p5q+0YdAG4aTw7QiM04siBcQIgf0wo8eaTvCkHA4PDzZD+wd1MyTVPXL5MAPXOM9+ynjs="),
        P384("_P384", "release-signing-p384.pub", "jclaw-release-signing-key-p384",
                "MGQCMHVOTS/YUPiw2Z1aQVjYmq7G+Cu+c18MV6dTJZp+Mk0ol+DlpCFzzbeqJg6AIE1w2AIwa/l4Vgn6e8ZeIzgjDnEqVxjG"
                        + "jHI+WIWDMEmXRqavWy4ShjRJLamp+MA7Oi9wjzjR");

        private final String suffix;
        private final String file;
        private final String credential;
        private final String selfTestSignature;

        ReleaseKey(String suffix, String file, String credential, String selfTestSignature) {
            this.suffix = suffix;
            this.file = file;
            this.credential = credential;
            this.selfTestSignature = selfTestSignature;
        }

        String pinnedIn(String script) throws IOException {
            return pinned(script, Pattern.compile("(?m)^(?:UPGRADE_)?RELEASE_PUBKEY" + suffix + "='([^']+)'"));
        }

        boolean verifies(String message) throws IOException, GeneralSecurityException {
            return ReleaseSignature.verifies(pinnedIn("jclaw.sh"), Base64.getDecoder().decode(selfTestSignature),
                    message.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String read(String file) throws IOException {
        return Files.readString(Path.of(Play.applicationPath.getAbsolutePath()).resolve(file));
    }

    private static String pinned(String file, Pattern pattern) throws IOException {
        var m = pattern.matcher(read(file));
        assertTrue(m.find(), () -> file + " no longer declares " + pattern.pattern() + " — update this test with it");
        return m.group(1);
    }

    @ParameterizedTest
    @EnumSource
    void everyCopyOfAReleaseKeyIsTheOneTheUpgraderPins(ReleaseKey key) throws IOException {
        var pinned = key.pinnedIn("jclaw.sh");
        for (var script : List.of("install.sh", "install-docker.sh")) {
            assertEquals(pinned, key.pinnedIn(script), script + " and jclaw.sh pin different " + key + " release-signing "
                    + "keys, so one of them would refuse every release: set both to the public half of the "
                    + key.credential + " credential");
        }
        assertEquals(pinned, read(key.file).strip(), key.file + " is not the " + key + " key jclaw.sh pins, so a signed "
                + "IMAGE_DIGEST would not verify under it by hand: write jclaw.sh's key to it");
    }

    @Test
    void theInstallersAndTheUpgraderAgreeOnWhichReleasesCarryWhichSignature() throws IOException {
        var unsigned = "(?m)^(?:UPGRADE_LAST_UNSIGNED|LAST_UNSIGNED_RELEASE)=\"([0-9.]+)\"";
        assertEquals(pinned("jclaw.sh", Pattern.compile(unsigned)), pinned("install.sh", Pattern.compile(unsigned)),
                "jclaw.sh and install.sh disagree on which releases must carry a signature: set UPGRADE_LAST_UNSIGNED "
                        + "and LAST_UNSIGNED_RELEASE to the same version");
        var oneKey = Pattern.compile("(?m)^(?:UPGRADE_LAST_P256_ONLY|LAST_P256_ONLY_RELEASE)=\"([0-9.]+)\"");
        for (var script : List.of("install.sh", "install-docker.sh")) {
            assertEquals(pinned("jclaw.sh", oneKey), pinned(script, oneKey),
                    "jclaw.sh and " + script + " disagree on which releases must carry the P-384 signature: set "
                            + "UPGRADE_LAST_P256_ONLY and LAST_P256_ONLY_RELEASE to the same version");
        }
    }

    @ParameterizedTest
    @EnumSource
    void aPinnedKeyIsThePublicHalfOfItsSigningCredential(ReleaseKey key) throws IOException, GeneralSecurityException {
        assertTrue(key.verifies(SELF_TEST),
                "the pinned " + key + " key does not verify a signature made by the " + key.credential + " credential's "
                        + "key: pin the credential's public half, or, after rotating the key, re-sign SELF_TEST with the "
                        + "new one on the Jenkins host and replace its signature here");
        assertFalse(key.verifies(SELF_TEST + "x"), "the pinned " + key + " key verified a message that was never signed: "
                + "ReleaseSignature.verifies is accepting what it should refuse, which ReleaseSignatureTest pins");
    }

    /** One block for each signed file, and both keys in each: sign-release.sh refuses to run without either. */
    @ParameterizedTest
    @EnumSource
    void theReleaseStageHandsBothSigningsEachKey(ReleaseKey key) throws IOException {
        var use = "file(credentialsId: '" + key.credential + "', variable: 'SIGNING_KEY" + key.suffix + "')";
        assertEquals(2, read("Jenkinsfile").split(Pattern.quote(use), -1).length - 1,
                "the Release stage no longer hands bin/sign-release.sh the " + key + " key for SHA256SUMS and for "
                        + "IMAGE_DIGEST: restore `" + use + "` in both withCredentials blocks");
    }

    @Test
    void theReleaseStageSignsAndPublishesBothSignatures() throws IOException {
        var jenkinsfile = read("Jenkinsfile");
        assertTrue(jenkinsfile.contains("bin/sign-release.sh dist/SHA256SUMS"),
                "the Release stage no longer signs SHA256SUMS: restore `bin/sign-release.sh dist/SHA256SUMS` in the "
                        + "Jenkinsfile's Release stage");
        for (var signature : List.of("SHA256SUMS.sig", "SHA256SUMS.p384.sig")) {
            assertTrue(Pattern.compile("gh release create [^\\n]*dist/" + Pattern.quote(signature)).matcher(jenkinsfile).find(),
                    "the Release stage no longer attaches " + signature + ", so the installed clients that check it would "
                            + "refuse the release: list dist/" + signature + " in its `gh release create`");
        }
        for (var key : ReleaseKey.values()) {
            assertTrue(Pattern.compile("gh release create (?:[^\\n]*\\\\\\n)*[^\\n]*dist/" + Pattern.quote(key.file)).matcher(jenkinsfile).find(),
                    "the Release stage no longer attaches " + key.file + ", which INSTALL.md's check by hand downloads: list "
                            + "dist/" + key.file + " in its `gh release create`");
        }
    }

    @Test
    void theReleaseStagePublishesTheListsUnderTheSignedSums() throws IOException {
        var jenkinsfile = read("Jenkinsfile");
        assertTrue(jenkinsfile.lines().anyMatch(line -> line.contains("shasum -a 256 ")
                        && line.substring(line.indexOf("shasum -a 256 ")).contains("jclaw-?bom.*")
                        && line.substring(line.lastIndexOf("jclaw-?bom.*")).contains("> SHA256SUMS")),
                "SHA256SUMS no longer lists jclaw-?bom.*, so its signature does not cover the component and cryptography "
                        + "lists: name them in the Release stage's shasum line (JF-1199, JF-1623)");
        assertTrue(Pattern.compile("gh release create (?:[^\\n]*\\\\\\n)*[^\\n]*dist/jclaw-\\?bom\\.\\*").matcher(jenkinsfile).find(),
                "the Release stage no longer attaches the component and cryptography lists: list dist/jclaw-?bom.* in its "
                        + "`gh release create` (JF-1199, JF-1623)");
    }

    @Test
    void theReleaseStageSignsTheDigestOfTheImageItPushed() throws IOException {
        var jenkinsfile = read("Jenkinsfile");
        assertTrue(jenkinsfile.contains("--metadata-file dist/image-metadata.json"),
                "the image push no longer records its digest, so IMAGE_DIGEST would be read from a tag anyone with push access can move: "
                        + "restore `--metadata-file dist/image-metadata.json` on the image push");
        assertTrue(jenkinsfile.contains("bin/sign-release.sh dist/IMAGE_DIGEST"),
                "the Release stage no longer signs IMAGE_DIGEST: restore `bin/sign-release.sh dist/IMAGE_DIGEST` in it");
        for (var signature : List.of("IMAGE_DIGEST.sig", "IMAGE_DIGEST.p384.sig")) {
            assertTrue(Pattern.compile("gh release upload [^\\n]*dist/" + Pattern.quote(signature)).matcher(jenkinsfile).find(),
                    "the Release stage no longer attaches " + signature + ": list dist/" + signature + " in its `gh release upload`");
        }
    }

    @Test
    void theReleaseStagePublishesTheCandidatesFilesAndBuildsNone() throws IOException {
        var jenkinsfile = read("Jenkinsfile");
        int start = jenkinsfile.indexOf("stage('Release')");
        int end = jenkinsfile.indexOf("stage('Publish Dev Container')");
        assertTrue(start >= 0 && end > start, "the Jenkinsfile no longer has a Release stage ahead of Publish Dev Container");
        var release = jenkinsfile.substring(start, end);
        assertTrue(release.contains("shasum -a 256 -c PACKAGE_SUMS"),
                "the Release stage no longer checks its zips against the sums the candidate build recorded (JF-449)");
        assertTrue(release.contains("docker buildx imagetools create") && release.contains("dist/CANDIDATE_IMAGE"),
                "the Release stage no longer copies the candidate's image by digest (JF-449)");
        assertFalse(release.contains("docker buildx build"),
                "the Release stage builds an image again, so the published one is not the image the candidate booted");
        assertFalse(release.contains("gradlew"),
                "the Release stage packages again, so the published zips are not the ones the candidate tested");
    }
}
