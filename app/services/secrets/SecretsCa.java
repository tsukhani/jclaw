package services.secrets;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.SkillSecrets;
import utils.AppClock;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The certificate authority the secrets proxy signs each host's certificate with (JF-324). It lives in memory for
 * one start of JClaw: its private key is never written anywhere, and a command trusts it only through the bundle
 * files JClaw hands that command. The bundle also holds the JDK's own trust anchors, so a tool given it as its
 * whole trust store still verifies every other site.
 */
public final class SecretsCa {

    private static final Duration CA_LIFETIME = Duration.ofDays(400);
    private static final Duration LEAF_LIFETIME = Duration.ofDays(30);
    private static final Duration LEAF_RENEWED_BEFORE_END = Duration.ofDays(1);
    private static final Duration BACKDATE = Duration.ofHours(1);
    private static final int MAX_CACHED_HOSTS = 256;
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] NO_PASSWORD = new char[0];
    private static final FileAttribute<?>[] OWNER_ONLY =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                    ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))}
                    : new FileAttribute<?>[0];

    @SuppressWarnings("java:S3077") // replaced whole; what changes in place is thread-safe or under the class's lock
    private static volatile @Nullable SecretsCa instance;

    private final KeyPair caKeys;
    private final X509Certificate caCert;
    private final String caPem;
    private final String bundlePem;
    private final Path folder;
    private final Path caFile;
    private final Path bundleFile;
    /** Read and replaced under the class's lock. */
    private Mark folderMark;
    private final ConcurrentHashMap<String, Issued> hostContexts = new ConcurrentHashMap<>();

    /** A host's TLS context and the end of the certificate it presents. */
    private record Issued(SSLContext context, Instant notAfter) {
        boolean usable() {
            return AppClock.now().isBefore(notAfter.minus(LEAF_RENEWED_BEFORE_END));
        }
    }

    /**
     * What tells the folder JClaw made from one put at its path later. The inode number alone does not: Linux gave a removed
     * folder's number to the next one made at once (seen in a container).
     */
    private record Mark(@Nullable Object fileKey, FileTime created) {
        static Mark of(Path path) throws IOException {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new Mark(attributes.fileKey(), attributes.creationTime());
        }
    }

    // S5443: createTempDirectory makes the folder owner-only (rwx------) on POSIX. S2308: two files an authority.
    @SuppressWarnings({"java:S5443", "java:S2308"})
    private SecretsCa(KeyPair keys, X509Certificate cert) throws GeneralSecurityException, IOException {
        caKeys = keys;
        caCert = cert;
        caPem = pem(cert);
        var bundle = new StringBuilder(caPem);
        for (var anchor : jdkTrustAnchors()) bundle.append(pem(anchor));
        bundlePem = bundle.toString();

        folder = Files.createTempDirectory("jclaw-secrets-proxy-");
        caFile = folder.resolve("ca.pem");
        bundleFile = folder.resolve("bundle.pem");
        Files.writeString(caFile, caPem);
        Files.writeString(bundleFile, bundlePem);
        folderMark = Mark.of(folder);
        folder.toFile().deleteOnExit();
        caFile.toFile().deleteOnExit();
        bundleFile.toFile().deleteOnExit();
    }

    private static X509Certificate authorityCertificate(KeyPair keys) throws GeneralSecurityException, IOException {
        var name = new X500Name("CN=JClaw secrets proxy (this machine only)");
        var now = AppClock.now();
        var builder = new JcaX509v3CertificateBuilder(name, serial(), Date.from(now.minus(BACKDATE)),
                Date.from(now.plus(CA_LIFETIME)), name, keys.getPublic());
        var ext = new JcaX509ExtensionUtils();
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        builder.addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(keys.getPublic()));
        return sign(builder, keys);
    }

    /**
     * The authority in use, replaced once a host certificate issued now would outlast it. The new one keeps the name and
     * the key pair, so a command started before, which trusts the old certificate, verifies what the new one signs.
     */
    static SecretsCa get() {
        var ca = instance;
        if (ca != null && ca.outlastsAHostCertificate()) return ca;
        synchronized (SecretsCa.class) {
            ca = instance;
            if (ca == null || !ca.outlastsAHostCertificate()) {
                try {
                    var keys = ca == null ? newKeys() : ca.caKeys;
                    ca = new SecretsCa(keys, authorityCertificate(keys));
                } catch (GeneralSecurityException | IOException e) {
                    throw new IllegalStateException("The secrets proxy's certificate authority could not be made", e);
                }
                instance = ca;
            }
            return ca;
        }
    }

    private boolean outlastsAHostCertificate() {
        return !caCert.getNotAfter().toInstant().isBefore(AppClock.now().plus(LEAF_LIFETIME));
    }

    /**
     * {@link #get} with both trust files whole and newly dated, for a command about to be pointed at them: the system's
     * temp cleaner is set to remove a file whose times are 3 days old on macOS, and 10 under systemd-tmpfiles (JF-1781).
     */
    static SecretsCa ensureFiles() {
        synchronized (SecretsCa.class) {
            return withFilesInPlace(get());
        }
    }

    /** {@link #ensureFiles} for the commands still running; nothing while no command has needed the files yet. */
    public static void keepFilesFresh() {
        synchronized (SecretsCa.class) {
            var ca = instance;
            if (ca != null) withFilesInPlace(ca);
        }
    }

    /**
     * The authority {@code ca}, its files written again at the paths running commands hold, or, where its folder cannot be
     * used any more, the one that takes its place with the same certificate and a new folder. Call it with the class's
     * lock held.
     */
    private static SecretsCa withFilesInPlace(SecretsCa ca) {
        String why;
        try {
            if (ca.folderIsOwn()) {
                var now = FileTime.from(AppClock.now());
                renew(ca.caFile, ca.caPem, now);
                renew(ca.bundleFile, ca.bundlePem, now);
                // Taken again: where the file system keeps no creation time, Java gives the folder's last change instead.
                ca.folderMark = Mark.of(ca.folder);
                return ca;
            }
            why = "something else now stands at " + ca.folder;
        } catch (IOException e) {
            why = ca.folder + " can no longer be used (" + e + ")";
        }
        try {
            var next = new SecretsCa(ca.caKeys, ca.caCert);
            instance = next;
            EventLogger.warn(SkillSecrets.LOG_CATEGORY, "Secrets proxy: " + why
                    + ", so the certificate files of new commands are in " + next.folder);
            return next;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("The secrets proxy's certificate files could not be written", e);
        }
    }

    /** Whether the folder JClaw made is at its path, made again there when nothing is. */
    private boolean folderIsOwn() throws IOException {
        try {
            return Mark.of(folder).equals(folderMark);
        } catch (NoSuchFileException _) {
            Files.createDirectory(folder, OWNER_ONLY);
            return true;
        }
    }

    private static void renew(Path file, String pem, FileTime now) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.readString(file).equals(pem)) {
            Files.deleteIfExists(file);
            Files.writeString(file, pem, StandardOpenOption.CREATE_NEW);
        }
        Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setTimes(now, now, null);
    }

    /** The folder holding both trust files, or null while no command has needed them yet. */
    static @Nullable Path folderIfCreated() {
        var ca = instance;
        return ca == null ? null : ca.folder;
    }

    /** The CA alone, for a tool that adds it to its own roots ({@code NODE_EXTRA_CA_CERTS}). */
    Path caFile() {
        return caFile;
    }

    /** The CA plus the JDK's trust anchors, for a tool that takes one file as its whole trust store. */
    Path bundleFile() {
        return bundleFile;
    }

    X509Certificate caCertificate() {
        return caCert;
    }

    /**
     * A server-side TLS context presenting a certificate for {@code host}, issued once per host until the certificate
     * is about to end or {@link #MAX_CACHED_HOSTS} hosts fill the cache, which is then cleared.
     */
    SSLContext serverContext(String host) {
        var cached = hostContexts.get(host);
        if (cached != null && cached.usable()) return cached.context();
        if (hostContexts.size() >= MAX_CACHED_HOSTS) hostContexts.clear();
        return hostContexts.compute(host, (h, held) -> {
            if (held != null && held.usable()) return held;
            try {
                return issue(h);
            } catch (GeneralSecurityException | IOException e) {
                throw new IllegalStateException("No certificate could be issued for " + h, e);
            }
        }).context();
    }

    private Issued issue(String host) throws GeneralSecurityException, IOException {
        var leafKeys = newKeys();
        var now = AppClock.now();
        var builder = new JcaX509v3CertificateBuilder(caCert, serial(), Date.from(now.minus(BACKDATE)),
                Date.from(now.plus(LEAF_LIFETIME)), new X500Name("CN=" + host), leafKeys.getPublic());
        var ext = new JcaX509ExtensionUtils();
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        var san = new GeneralName(IPV4.matcher(host).matches() ? GeneralName.iPAddress : GeneralName.dNSName, host);
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(san));
        // Python 3.13's default context verifies strictly and refuses a leaf without these two.
        builder.addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(leafKeys.getPublic()));
        // Names the key, not caCert's serial, or a client trusting an earlier certificate of this key refuses the leaf.
        builder.addExtension(Extension.authorityKeyIdentifier, false, ext.createAuthorityKeyIdentifier(caKeys.getPublic()));
        var leaf = sign(builder, caKeys);

        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("leaf", leafKeys.getPrivate(), NO_PASSWORD, new Certificate[] {leaf, caCert});
        var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, NO_PASSWORD);
        var context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, RANDOM);
        return new Issued(context, leaf.getNotAfter().toInstant());
    }

    private static KeyPair newKeys() throws GeneralSecurityException {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return generator.generateKeyPair();
    }

    private static BigInteger serial() {
        return new BigInteger(127, RANDOM);
    }

    private static X509Certificate sign(X509v3CertificateBuilder builder, KeyPair issuer)
            throws GeneralSecurityException {
        try {
            var signer = new JcaContentSignerBuilder("SHA256withECDSA").build(issuer.getPrivate());
            return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
        } catch (OperatorCreationException e) {
            throw new GeneralSecurityException(e);
        }
    }

    private static X509Certificate[] jdkTrustAnchors() throws GeneralSecurityException {
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (var manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) return x509.getAcceptedIssuers();
        }
        return new X509Certificate[0];
    }

    static String pem(X509Certificate cert) throws CertificateEncodingException {
        var body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded());
        return "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n";
    }
}
