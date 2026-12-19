package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Parses and validates a comma-separated {@code host:port} list against the operator's host allowlist. */
public final class BootstrapServers {

    public record HostPort(String host, int port) {
        @Override
        public String toString() {
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    private static final int MAX_ENTRIES = 20;
    private static final Pattern DNS_HOST = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private BootstrapServers() {}

    /** Parses the list; throws a 400 problem on any syntax error. Does not check the allowlist. */
    public static List<HostPort> parse(String value) {
        List<HostPort> result = new ArrayList<>();
        for (String part : value.split(",", -1)) {
            result.add(parseOne(part.trim()));
        }
        if (result.size() > MAX_ENTRIES) {
            throw bad("At most " + MAX_ENTRIES + " servers are allowed.");
        }
        return result;
    }

    /** The canonical form that is stored: trimmed {@code host:port} entries joined by commas. */
    public static String normalize(List<HostPort> servers) {
        return servers.stream().map(HostPort::toString).collect(Collectors.joining(","));
    }

    /** Throws a 422 problem when any host is not allowed. */
    public static void requireAllowed(List<HostPort> servers, List<String> allowedHosts) {
        for (HostPort server : servers) {
            if (!isAllowed(server.host(), allowedHosts)) {
                throw ApiException.hostNotAllowed("Host '" + server.host() + "' is not on the allowlist.");
            }
        }
    }

    static boolean isAllowed(String host, List<String> allowedHosts) {
        String h = strip(host);
        for (String entry : allowedHosts) {
            String e = strip(entry.trim());
            if (e.startsWith("*.")) {
                String suffix = e.substring(1); // ".example.com"
                if (h.length() > suffix.length() && h.endsWith(suffix)) {
                    return true;
                }
            } else if (!e.isEmpty() && e.equals(h)) {
                return true;
            }
        }
        return false;
    }

    private static String strip(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
    }

    private static HostPort parseOne(String entry) {
        if (entry.isEmpty()) {
            throw bad("Empty server entry.");
        }
        String host;
        String portText;
        if (entry.startsWith("[")) {
            int close = entry.indexOf(']');
            if (close < 0 || close + 1 >= entry.length() || entry.charAt(close + 1) != ':') {
                throw bad("Expected [ipv6]:port.");
            }
            host = entry.substring(1, close);
            portText = entry.substring(close + 2);
            if (!IPV6.matcher(host).matches() || host.indexOf(':') < 0) {
                throw bad("Invalid IPv6 address.");
            }
        } else {
            int colon = entry.lastIndexOf(':');
            if (colon <= 0) {
                throw bad("Expected host:port.");
            }
            host = entry.substring(0, colon);
            portText = entry.substring(colon + 1);
            if (!DNS_HOST.matcher(host).matches()) {
                throw bad("Invalid host name.");
            }
        }
        if (portText.isEmpty() || portText.length() > 5 || !portText.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw bad("Port must be a number between 1 and 65535.");
        }
        int port = Integer.parseInt(portText);
        if (port < 1 || port > 65535) {
            throw bad("Port must be a number between 1 and 65535.");
        }
        return new HostPort(host, port);
    }

    private static ApiException bad(String message) {
        return ApiException.validation("bootstrapServers", message);
    }
}
