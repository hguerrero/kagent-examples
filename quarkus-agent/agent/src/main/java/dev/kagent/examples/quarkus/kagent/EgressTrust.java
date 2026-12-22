package dev.kagent.examples.quarkus.kagent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Optional;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Makes the JVM trust the egress gateway.
 *
 * <p>An actor has no route to the internet. Its HTTPS traffic goes through Substrate's egress
 * gateway, which checks the destination against the egress policy, adds the real credential, and
 * re-signs the connection with its own certificate authority. kagent mounts that CA at
 * {@code /run/kagent/egress/trust-bundle.pem} and points {@code SSL_CERT_FILE} and similar variables
 * at it. Go, Python, and Node read those variables. The JVM does not. It reads a Java keystore.
 *
 * <p>So at start-up this class converts the PEM file to a PKCS12 keystore and sets the standard
 * {@code javax.net.ssl.trustStore} properties, before any HTTPS client exists. Outside an actor the
 * property {@code agent.egress-ca} is unset, and the JVM keeps its normal trust.
 */
@ApplicationScoped
public class EgressTrust {

    private static final Logger LOG = Logger.getLogger(EgressTrust.class);
    private static final char[] PASSWORD = "changeit".toCharArray();

    @ConfigProperty(name = "agent.egress-ca")
    Optional<Path> bundle;

    void onStart(@Observes @Priority(1) StartupEvent event) throws IOException, GeneralSecurityException {
        if (bundle.isEmpty()) {
            return;
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        int count = 0;
        try (InputStream pem = Files.newInputStream(bundle.get())) {
            for (Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(pem)) {
                store.setCertificateEntry("egress-" + count++, cert);
            }
        }
        Path file = Files.createTempFile("egress-trust-", ".p12");
        try (OutputStream out = Files.newOutputStream(file)) {
            store.store(out, PASSWORD);
        }
        System.setProperty("javax.net.ssl.trustStore", file.toString());
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.trustStorePassword", new String(PASSWORD));
        LOG.infof("trusting %d certificate(s) from %s", count, bundle.get());
    }
}
