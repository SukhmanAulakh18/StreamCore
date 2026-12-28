package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** TLS over the pinned address: the certificate must name the URL's host, not the address connected to. */
class WebhookSenderTest {

    @Test
    void theCertificateIsVerifiedAgainstTheHostName(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("receiver.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "EC", "-alias", "r", "-dname", "CN=receiver.test", "-ext",
                "SAN=dns:receiver.test", "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", "changeit").inheritIO().start();
        assertThat(keytool.waitFor()).isZero();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "changeit".toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        SSLContext serverSide = SSLContext.getInstance("TLS");
        serverSide.init(keyManagers.getKeyManagers(), null, null);
        SSLContext clientSide = SSLContext.getInstance("TLS");
        clientSide.init(null, trust.getTrustManagers(), null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSide));
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            WebhookSender sender = new WebhookSender(clientSide.getSocketFactory(), Duration.ofSeconds(5),
                    Duration.ofSeconds(10));
            InetAddress address = InetAddress.getByName("127.0.0.1");
            int port = server.getAddress().getPort();
            assertThat(sender.post(URI.create("https://receiver.test:" + port + "/x"), address, Map.of(), new byte[2]))
                    .isEqualTo(204);
            assertThatThrownBy(() -> sender.post(URI.create("https://other.test:" + port + "/x"), address, Map.of(),
                    new byte[2])).isInstanceOf(SSLException.class);
            // The JDK's default trust store does not hold the test certificate.
            WebhookSender strict = new WebhookSender(new WebhookProperties(java.util.List.of(), false, false, false, Duration.ofSeconds(5), 1,
                    java.util.List.of(), Duration.ofSeconds(5), Duration.ofSeconds(10), 1));
            assertThatThrownBy(() -> strict.post(URI.create("https://receiver.test:" + port + "/x"), address, Map.of(),
                    new byte[2])).isInstanceOf(IOException.class);
        } finally {
            server.stop(0);
        }
    }
}
