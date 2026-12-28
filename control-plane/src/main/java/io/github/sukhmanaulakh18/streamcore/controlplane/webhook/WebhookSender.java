package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * One HTTP/1.1 POST over a socket opened to an address the caller has already checked. The JDK's HttpClient resolves the
 * name itself, which would let a second DNS answer (rebinding) lead somewhere else, so it is not used. TLS still sends
 * the host name (SNI) and verifies the certificate against it. Only the status line is read: a redirect is never
 * followed. No HTTP proxy is used.
 */
@Component
public class WebhookSender {

    private final SSLSocketFactory tls;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "webhook-deadline");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public WebhookSender(WebhookProperties properties) {
        this((SSLSocketFactory) SSLSocketFactory.getDefault(), properties.connectTimeout(), properties.requestTimeout());
    }

    WebhookSender(SSLSocketFactory tls, Duration connectTimeout, Duration requestTimeout) {
        this.tls = tls;
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    /** Returns the response status. Exceptions carry no more than what the socket layer says. */
    int post(URI uri, InetAddress address, Map<String, String> headers, byte[] body) throws IOException {
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost().replace("[", "").replace("]", "");
        int port = uri.getPort() > 0 ? uri.getPort() : https ? 443 : 80;
        long end = System.nanoTime() + requestTimeout.toNanos();
        Socket plain = new Socket();
        // Closing the socket is what bounds the whole request, including a receiver that answers a byte at a time.
        ScheduledFuture<?> deadline = deadlines.schedule(() -> close(plain), requestTimeout.toNanos(),
                TimeUnit.NANOSECONDS);
        try (plain) {
            plain.connect(new InetSocketAddress(address, port),
                    (int) Math.min(connectTimeout.toMillis(), requestTimeout.toMillis()));
            plain.setSoTimeout((int) requestTimeout.toMillis());
            Socket socket = plain;
            if (https) {
                SSLSocket ssl = (SSLSocket) tls.createSocket(plain, host, port, true);
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(parameters);
                ssl.startHandshake();
                socket = ssl;
            }
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            StringBuilder head = new StringBuilder("POST ").append(path);
            if (uri.getRawQuery() != null) {
                head.append('?').append(uri.getRawQuery());
            }
            head.append(" HTTP/1.1\r\nHost: ").append(uri.getRawAuthority())
                    .append("\r\nUser-Agent: StreamCore-Webhook\r\nContent-Type: application/json")
                    .append("\r\nConnection: close\r\nContent-Length: ").append(body.length).append("\r\n");
            headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
            head.append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
            return status(socket.getInputStream());
        } catch (IOException e) {
            if (System.nanoTime() >= end) {
                throw new SocketTimeoutException("timed out");
            }
            throw e;
        } finally {
            deadline.cancel(false);
        }
    }

    private static int status(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0 || line.length() > 200) {
                throw new IOException("no HTTP status line");
            }
            line.append((char) c);
        }
        String[] parts = line.toString().strip().split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/1.") || !parts[1].matches("[0-9]{3}")) {
            throw new IOException("no HTTP status line");
        }
        return Integer.parseInt(parts[1]);
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The request fails either way.
        }
    }
}
