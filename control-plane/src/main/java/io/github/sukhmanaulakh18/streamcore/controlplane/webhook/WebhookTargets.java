package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.BootstrapServers;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * The SSRF guard for webhook URLs (threat T-27). A target must use https, its host must be on the webhook host allowlist
 * ({@code streamcore.webhooks.allowed-hosts}, not the cluster one) and every address it resolves to must be acceptable. It is checked when the
 * endpoint is created and again before every delivery, and the delivery connects to the address that was checked.
 */
@Component
public class WebhookTargets {

    private static final int MAX_URL = 2000;

    /** Why a target may not be contacted. The message holds no part of the path or query, which can be a secret. */
    public static final class Blocked extends Exception {
        Blocked(String message) {
            super(message);
        }
    }

    private final WebhookProperties webhooks;
    private final HostResolver resolver;

    public WebhookTargets(WebhookProperties webhooks, HostResolver resolver) {
        this.webhooks = webhooks;
        this.resolver = resolver;
    }

    /** Validates a URL from a request: a 400 problem on syntax, a 422 problem when it may not be contacted. */
    URI require(String url) {
        URI uri = parse(url);
        try {
            resolve(uri);
        } catch (Blocked e) {
            throw ApiException.hostNotAllowed("url", e.getMessage());
        }
        return uri;
    }

    private URI parse(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL) {
            throw ApiException.validation("url", "Is required and must be at most " + MAX_URL + " characters.");
        }
        URI uri;
        try {
            uri = new URI(new URI(url).toASCIIString());
        } catch (URISyntaxException e) {
            throw ApiException.validation("url", "Is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && webhooks.allowHttp())) {
            throw ApiException.validation("url", "Must be an https URL.");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw ApiException.validation("url", "Needs a host, and may not hold a user name, password or fragment.");
        }
        return uri;
    }

    /** The address to connect to. Every resolved address must pass, so a mixed answer is refused. */
    InetAddress resolve(URI uri) throws Blocked {
        String host = uri.getHost().replace("[", "").replace("]", "");
        try {
            BootstrapServers.requireAllowed(List.of(new BootstrapServers.HostPort(host, 443)),
                    webhooks.allowedHosts());
        } catch (ApiException e) {
            throw new Blocked("Host '" + host + "' is not on the webhook allowlist.");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new Blocked("Host '" + host + "' does not resolve.");
        }
        for (InetAddress address : addresses) {
            AddressClass kind = AddressClass.of(address);
            if (kind == AddressClass.FORBIDDEN
                    || kind == AddressClass.PRIVATE && !webhooks.allowPrivateAddresses()) {
                throw new Blocked("Host '" + host + "' resolves to an address that webhooks may not reach.");
            }
        }
        if (addresses.length == 0) {
            throw new Blocked("Host '" + host + "' does not resolve.");
        }
        return addresses[0];
    }
}
