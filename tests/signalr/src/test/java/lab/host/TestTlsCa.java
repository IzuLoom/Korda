package lab.host;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Provisions a private per-attempt test Certificate Authority and loopback server certificate
 * ({@code SAN=IP:127.0.0.1,DNS:localhost}) for verified TLS testing without ever disabling trust validation.
 */
public final class TestTlsCa {
    /** Pattern matching PEM-armored certificate blocks. */
    private static final Pattern CERT_PEM = Pattern.compile(
        "-----BEGIN CERTIFICATE-----\\s*(.*?)\\s*-----END CERTIFICATE-----", Pattern.DOTALL);

    /** Path to CA certificate PEM file. */
    private final Path caCertPem;
    /** Path to server leaf certificate PEM file. */
    private final Path serverCertPem;
    /** Path to server PKCS#8 PEM private key file. */
    private final Path serverKeyPem;

    /**
     * Stores the generated PEM artifact paths.
     *
     * @param caCertPem private CA PEM path
     * @param serverCertPem loopback server cert PEM path
     * @param serverKeyPem loopback server PKCS#8 key PEM path
     */
    private TestTlsCa(Path caCertPem, Path serverCertPem, Path serverKeyPem) {
        this.caCertPem = caCertPem;
        this.serverCertPem = serverCertPem;
        this.serverKeyPem = serverKeyPem;
    }

    /**
     * Generates a fresh ephemeral private test CA and signed loopback server certificate inside {@code dir}.
     *
     * @param dir private attempt subdirectory for TLS materials
     * @return generated private CA bundle
     * @throws IOException if invoking OpenSSL or writing PEM files fails
     * @throws InterruptedException if interrupted while generating keys
     */
    public static TestTlsCa generate(Path dir) throws IOException, InterruptedException {
        Files.createDirectories(dir);
        Path caKey = dir.resolve("ca-key.pem");
        Path caCert = dir.resolve("ca-cert.pem");
        Path serverKeyRaw = dir.resolve("server-key-raw.pem");
        Path serverKey = dir.resolve("server-key.pem");
        Path serverCsr = dir.resolve("server.csr");
        Path serverCert = dir.resolve("server-cert.pem");
        Path extFile = dir.resolve("server-ext.cnf");

        Files.writeString(extFile,
            "basicConstraints=CA:FALSE\n"
                + "keyUsage=digitalSignature,keyEncipherment\n"
                + "extendedKeyUsage=serverAuth\n"
                + "subjectAltName=IP:127.0.0.1,DNS:localhost\n",
            StandardCharsets.UTF_8);

        runOpenssl(dir, List.of(
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", caKey.toString(),
            "-out", caCert.toString(),
            "-days", "2",
            "-subj", "/CN=Korda-SignalR-Lab-Test-CA"));

        runOpenssl(dir, List.of(
            "openssl", "req", "-newkey", "rsa:2048", "-nodes",
            "-keyout", serverKeyRaw.toString(),
            "-out", serverCsr.toString(),
            "-subj", "/CN=127.0.0.1"));

        runOpenssl(dir, List.of(
            "openssl", "pkcs8", "-topk8", "-nocrypt",
            "-in", serverKeyRaw.toString(),
            "-out", serverKey.toString()));

        runOpenssl(dir, List.of(
            "openssl", "x509", "-req",
            "-in", serverCsr.toString(),
            "-CA", caCert.toString(),
            "-CAkey", caKey.toString(),
            "-CAcreateserial",
            "-out", serverCert.toString(),
            "-days", "2",
            "-extfile", extFile.toString()));

        return new TestTlsCa(caCert, serverCert, serverKey);
    }

    /**
     * Returns the private CA certificate PEM path.
     *
     * @return CA certificate PEM path
     */
    public Path caCertPem() {
        return caCertPem;
    }

    /**
     * Returns the loopback server certificate PEM path.
     *
     * @return server certificate PEM path
     */
    public Path serverCertPem() {
        return serverCertPem;
    }

    /**
     * Returns the loopback server PKCS#8 private key PEM path.
     *
     * @return server private key PEM path
     */
    public Path serverKeyPem() {
        return serverKeyPem;
    }

    /**
     * Builds a client {@link SSLContext} trusting solely this private test CA.
     *
     * @return verified client TLS context
     * @throws IOException if reading the CA certificate fails
     * @throws GeneralSecurityException if initializing TLS trust fails
     */
    public SSLContext createClientSslContext() throws IOException, GeneralSecurityException {
        String pem = Files.readString(caCertPem, StandardCharsets.UTF_8);
        Matcher matcher = CERT_PEM.matcher(pem);
        if (!matcher.find()) {
            throw new IllegalStateException("No certificate found in " + caCertPem);
        }
        byte[] der = Base64.getDecoder().decode(matcher.group(1).replaceAll("\\s+", ""));
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(der));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("lab-ca", cert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * Executes an OpenSSL subcommand and asserts zero exit status.
     *
     * @param workDir working directory
     * @param command argv command
     * @throws IOException if spawning OpenSSL fails
     * @throws InterruptedException if interrupted while awaiting OpenSSL
     */
    private static void runOpenssl(Path workDir, List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command)
            .directory(workDir.toFile())
            .redirectErrorStream(true)
            .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("OpenSSL failed (" + rc + "): " + out);
        }
    }
}
