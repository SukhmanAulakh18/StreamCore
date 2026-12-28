package io.github.sukhmanaulakh18.streamcore.controlplane;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.json.JsonMapper;

/**
 * A small OpenID provider on loopback: discovery, JWKS, an authorization endpoint that approves at once, and a token
 * endpoint that checks the client secret and PKCE and returns an RS256 ID token. {@link #person} is who signs in next;
 * {@link #fault} spoils the next ID token.
 */
final class TestIdp {

    static final String CLIENT_ID = "streamcore-test";
    static final String CLIENT_SECRET = "test-client-secret-value";

    enum Fault { NONE, NONCE, AUDIENCE, ISSUER, EXPIRED, SIGNATURE }

    record Person(String sub, String email, boolean emailVerified, String name) {}

    private record Grant(String nonce, String challenge, Person person, Fault fault) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();

    volatile Person person;
    volatile Fault fault = Fault.NONE;
    /** The parameters of the latest authorization request. */
    volatile Map<String, String> lastAuthorization;
    final String issuer;

    private final RSAKey key;
    private final RSAKey otherKey;
    private final Map<String, Grant> codes = new ConcurrentHashMap<>();
    private final HttpServer server;

    TestIdp() {
        try {
            key = new RSAKeyGenerator(2048).keyID("test").generate();
            otherKey = new RSAKeyGenerator(2048).keyID("test").generate();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            switch (exchange.getRequestURI().getPath()) {
                case "/.well-known/openid-configuration" -> json(exchange, 200, Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token",
                        "jwks_uri", issuer + "/jwks",
                        "response_types_supported", new String[] {"code"},
                        "subject_types_supported", new String[] {"public"},
                        "id_token_signing_alg_values_supported", new String[] {"RS256"},
                        "token_endpoint_auth_methods_supported", new String[] {"client_secret_basic"},
                        "code_challenge_methods_supported", new String[] {"S256"}));
                case "/jwks" -> json(exchange, 200, new JWKSet(key.toPublicJWK()).toJSONObject());
                case "/authorize" -> authorize(exchange);
                case "/token" -> token(exchange);
                default -> json(exchange, 404, Map.of());
            }
        }
    }

    private void authorize(HttpExchange exchange) throws IOException {
        Map<String, String> query = form(exchange.getRequestURI().getRawQuery());
        lastAuthorization = query;
        String code = UUID.randomUUID().toString();
        codes.put(code, new Grant(query.get("nonce"), query.get("code_challenge"), person, fault));
        exchange.getResponseHeaders().add("Location", query.get("redirect_uri") + "?code=" + code + "&state="
                + URLEncoder.encode(query.get("state"), StandardCharsets.UTF_8));
        exchange.sendResponseHeaders(302, -1);
    }

    private void token(HttpExchange exchange) throws IOException {
        Map<String, String> form = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String basic = "Basic " + Base64.getEncoder()
                .encodeToString((CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
        Grant grant = codes.remove(form.getOrDefault("code", ""));
        if (!basic.equals(exchange.getRequestHeaders().getFirst("Authorization")) || grant == null
                || grant.challenge() == null || !grant.challenge().equals(s256(form.get("code_verifier")))) {
            json(exchange, 400, Map.of("error", "invalid_grant"));
            return;
        }
        json(exchange, 200, Map.of("access_token", "test-access-" + UUID.randomUUID(), "token_type", "Bearer",
                "expires_in", 300, "id_token", idToken(grant), "scope", "openid email profile"));
    }

    private String idToken(Grant grant) {
        Instant now = Instant.now();
        boolean expired = grant.fault() == Fault.EXPIRED;
        var claims = new JWTClaimsSet.Builder()
                .issuer(grant.fault() == Fault.ISSUER ? issuer + "/other" : issuer)
                .subject(grant.person().sub())
                .audience(grant.fault() == Fault.AUDIENCE ? "someone-else" : CLIENT_ID)
                .issueTime(Date.from(expired ? now.minusSeconds(900) : now))
                .expirationTime(Date.from(expired ? now.minusSeconds(600) : now.plusSeconds(300)))
                .claim("nonce", grant.fault() == Fault.NONCE ? "not-the-nonce" : grant.nonce())
                .claim("email", grant.person().email())
                .claim("email_verified", grant.person().emailVerified())
                .claim("name", grant.person().name())
                .build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), claims);
        try {
            jwt.sign(new RSASSASigner(grant.fault() == Fault.SIGNATURE ? otherKey : key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private static String s256(String verifier) {
        if (verifier == null) {
            return "";
        }
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, String> form(String encoded) {
        Map<String, String> out = new HashMap<>();
        for (String pair : encoded == null ? new String[0] : encoded.split("&")) {
            String[] kv = pair.split("=", 2);
            out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    kv.length == 2 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return new LinkedHashMap<>(out);
    }

    private static void json(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
