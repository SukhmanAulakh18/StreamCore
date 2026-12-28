package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCryptoException;
import io.github.sukhmanaulakh18.streamcore.controlplane.kafka.ClusterConnection;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Cursors;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.Paging;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class ClusterService {

    private static final String PLAINTEXT = "PLAINTEXT";
    private static final java.util.Set<String> PROTOCOLS = java.util.Set.of("PLAINTEXT", "SSL", "SASL_PLAINTEXT", "SASL_SSL");
    private static final String PROTOCOL_MESSAGE = "Must be one of PLAINTEXT, SSL, SASL_PLAINTEXT, SASL_SSL.";

    private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

    private final ClusterRepository repository;
    private final StreamcoreProperties properties;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final CredentialStore store;
    private final List<ClusterDeletionHook> deletionHooks;

    public ClusterService(ClusterRepository repository, StreamcoreProperties properties, WorkspaceTx tx, AuditLog audit,
            CredentialStore store, List<ClusterDeletionHook> deletionHooks) {
        this.deletionHooks = deletionHooks;
        this.store = store;
        this.repository = repository;
        this.properties = properties;
        this.tx = tx;
        this.audit = audit;
    }

    public Paging.Page<Cluster> list(UUID ws, Integer limitParam, String cursor) {
        int limit = Paging.limit(limitParam);
        Cursors.Keyset after = cursor == null ? null : Cursors.decodeKeyset(cursor);
        List<Cluster> rows = tx.inWorkspace(ws, () -> repository.page(
                ws, after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1));
        if (rows.size() <= limit) {
            return new Paging.Page<>(rows, null);
        }
        List<Cluster> items = new ArrayList<>(rows.subList(0, limit));
        Cluster last = items.get(limit - 1);
        return new Paging.Page<>(items, Cursors.encodeKeyset(last.createdAt(), last.id()));
    }

    public Cluster create(UUID ws, ClusterCreate request) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        String name = validName(request.name(), true, errors);
        if (request.bootstrapServers() == null) {
            errors.add(new ApiException.FieldError("bootstrapServers", "Is required."));
        }
        String protocol = request.securityProtocol() == null ? PLAINTEXT : request.securityProtocol();
        if (!PROTOCOLS.contains(protocol)) {
            errors.add(new ApiException.FieldError("securityProtocol", PROTOCOL_MESSAGE));
        } else {
            CredentialValidator.validate(protocol, request.credentials(), errors);
        }
        String bootstrap = request.bootstrapServers() == null ? null : validBootstrap(request.bootstrapServers(), errors);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        requireAllowed(bootstrap);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID id = UUID.randomUUID();
        ClusterCredentials creds = request.credentials();
        boolean sandbox = Boolean.TRUE.equals(request.isSandbox());
        CredentialSummary summary = creds == null ? null : CredentialSummary.of(creds);
        StoredCredentials sealed = creds == null ? null : seal(ws, id, creds);
        try {
            Cluster created = tx.inWorkspace(ws, () -> {
                Cluster c = repository.insert(ws, new Cluster(id, name, bootstrap, protocol, summary, sandbox, now, now), sealed);
                audit.append(ws, "cluster.created", c.id().toString(), Map.of("name", c.name(), "bootstrapServers", c.bootstrapServers()));
                if (sandbox) {
                    audit.append(ws, "cluster.sandbox_changed", c.id().toString(), Map.of("from", false, "to", true));
                }
                if (summary != null) {
                    audit.append(ws, "cluster.credentials_changed", c.id().toString(), summaryDetails(summary));
                }
                return c;
            });
            log.info("Registered cluster {}", ref(created));
            return created;
        } catch (DuplicateKeyException e) {
            throw nameTaken();
        }
    }

    public Cluster get(UUID ws, String clusterId) {
        UUID id = parseId(clusterId);
        return tx.inWorkspace(ws, () -> repository.find(ws, id)).orElseThrow(() -> ApiException.notFound("Cluster"));
    }

    /**
     * What a Kafka client needs, with credentials decrypted in memory. The only caller path to decrypted credentials;
     * the result must go straight to the Kafka gateway and never be logged.
     */
    public ClusterConnection connection(UUID ws, String clusterId) {
        UUID id = parseId(clusterId);
        return tx.inWorkspace(ws, () -> {
            Cluster c = repository.find(ws, id).orElseThrow(() -> ApiException.notFound("Cluster"));
            ClusterCredentials creds = repository.findCredentials(ws, id)
                    .map(stored -> store.open(ws, id, stored)).orElse(null);
            return new ClusterConnection(c.bootstrapServers(), c.securityProtocol(), creds);
        });
    }

    public Cluster update(UUID ws, String clusterId, ClusterUpdate request) {
        UUID id = parseId(clusterId);
        if (request.name() == null && request.bootstrapServers() == null && request.securityProtocol() == null
                && request.credentials() == null && request.clearCredentials() == null && request.isSandbox() == null) {
            throw ApiException.validation("body", "At least one field is required.");
        }
        List<ApiException.FieldError> errors = new ArrayList<>();
        boolean clear = Boolean.TRUE.equals(request.clearCredentials());
        if (clear && request.credentials() != null) {
            errors.add(new ApiException.FieldError("clearCredentials", "Cannot be combined with credentials."));
        }
        if (request.securityProtocol() != null && !PROTOCOLS.contains(request.securityProtocol())) {
            errors.add(new ApiException.FieldError("securityProtocol", PROTOCOL_MESSAGE));
        }
        String name = request.name() == null ? null : validName(request.name(), false, errors);
        String bootstrap = request.bootstrapServers() == null ? null : validBootstrap(request.bootstrapServers(), errors);
        if (errors.isEmpty() && request.credentials() != null) {
            // Content checks that do not depend on the stored row; the protocol fit is checked below.
            CredentialValidator.validateContent(request.credentials(), errors);
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (bootstrap != null) {
            requireAllowed(bootstrap);
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        try {
            Cluster updated = tx.inWorkspace(ws, () -> {
                Cluster before = repository.find(ws, id).orElseThrow(() -> ApiException.notFound("Cluster"));
                String protocol = request.securityProtocol() == null ? before.securityProtocol() : request.securityProtocol();
                checkFit(protocol, before.credentialSummary(), request.credentials(), clear);
                Cluster c = repository.update(ws, id, name, bootstrap, request.securityProtocol(), request.isSandbox(), now)
                        .orElseThrow(() -> ApiException.notFound("Cluster"));
                Map<String, Object> details = new LinkedHashMap<>();
                if (name != null) {
                    details.put("name", c.name());
                }
                if (bootstrap != null) {
                    details.put("bootstrapServers", c.bootstrapServers());
                }
                if (request.securityProtocol() != null) {
                    details.put("securityProtocol", c.securityProtocol());
                }
                if (!details.isEmpty()) {
                    audit.append(ws, "cluster.updated", c.id().toString(), details);
                }
                if (c.isSandbox() != before.isSandbox()) {
                    audit.append(ws, "cluster.sandbox_changed", c.id().toString(),
                            Map.of("from", before.isSandbox(), "to", c.isSandbox()));
                }
                if (request.credentials() != null) {
                    CredentialSummary summary = CredentialSummary.of(request.credentials());
                    repository.setCredentials(ws, id, seal(ws, id, request.credentials()), summary);
                    audit.append(ws, "cluster.credentials_changed", id.toString(), summaryDetails(summary));
                    return c.withSummary(summary);
                }
                if (clear) {
                    repository.clearCredentials(ws, id);
                    if (before.credentialSummary() != null) {
                        audit.append(ws, "cluster.credentials_cleared", id.toString(), Map.of());
                    }
                    return c.withSummary(null);
                }
                return c;
            });
            log.info("Updated cluster {}", ref(updated));
            return updated;
        } catch (DuplicateKeyException e) {
            throw nameTaken();
        }
    }

    /** The effective protocol and credentials after the change must fit each other. */
    private static void checkFit(String protocol, CredentialSummary stored, ClusterCredentials replacement, boolean clear) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (replacement != null) {
            CredentialValidator.fits(protocol, replacement.sasl() != null, replacement.tls() != null, errors, "credentials");
        } else if (clear) {
            CredentialValidator.fits(protocol, false, false, errors, "credentials");
        } else {
            boolean sasl = stored != null && stored.hasSasl();
            boolean tls = stored != null && stored.hasTls();
            CredentialValidator.fits(protocol, sasl, tls, errors, "securityProtocol");
            if (!errors.isEmpty()) {
                errors = List.of(new ApiException.FieldError("securityProtocol",
                        "Does not fit the stored credentials; send new credentials or clearCredentials in the same request."));
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
    }

    private StoredCredentials seal(UUID ws, UUID id, ClusterCredentials creds) {
        try {
            return store.seal(ws, id, creds);
        } catch (CredentialCryptoException e) {
            throw ApiException.unavailable(e.getMessage());
        }
    }

    private static Map<String, Object> summaryDetails(CredentialSummary s) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("saslMechanism", s.saslMechanism());
        d.put("saslUsername", s.saslUsername());
        d.put("tlsCa", s.tlsCa());
        d.put("tlsClientCert", s.tlsClientCert());
        return d;
    }

    public void delete(UUID ws, String clusterId) {
        UUID id = parseId(clusterId);
        tx.inWorkspace(ws, () -> {
            if (!repository.lock(ws, id)) {
                throw ApiException.notFound("Cluster");
            }
            Cluster c = repository.find(ws, id).orElseThrow(() -> ApiException.notFound("Cluster"));
            deletionHooks.forEach(hook -> hook.beforeDelete(ws, id, c.name()));
            repository.delete(ws, id);
            audit.append(ws, "cluster.deleted", id.toString(), Map.of("name", c.name()));
        });
        log.info("Deleted cluster {}", id);
    }

    /** The single place that renders a cluster reference for logs. It prints no credentials and must never be given any. */
    static String ref(Cluster c) {
        return c.id() + " (" + c.name() + ")";
    }

    private static UUID parseId(String clusterId) {
        try {
            return UUID.fromString(clusterId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Cluster");
        }
    }

    private static ApiException nameTaken() {
        return ApiException.conflict("A cluster with this name already exists in the workspace.");
    }

    private static String validName(String name, boolean required, List<ApiException.FieldError> errors) {
        if (name == null) {
            if (required) {
                errors.add(new ApiException.FieldError("name", "Is required."));
            }
            return null;
        }
        String trimmed = name.strip();
        if (trimmed.isEmpty() || trimmed.length() > 100) {
            errors.add(new ApiException.FieldError("name", "Must be 1 to 100 characters."));
            return null;
        }
        return trimmed;
    }

    private static String validBootstrap(String value, List<ApiException.FieldError> errors) {
        if (value.length() < 3 || value.length() > 1000) {
            errors.add(new ApiException.FieldError("bootstrapServers", "Must be 3 to 1000 characters."));
            return null;
        }
        try {
            return BootstrapServers.normalize(BootstrapServers.parse(value));
        } catch (ApiException e) {
            errors.addAll(e.errors());
            return null;
        }
    }

    private void requireAllowed(String normalizedBootstrap) {
        BootstrapServers.requireAllowed(BootstrapServers.parse(normalizedBootstrap), properties.clusters().allowedHosts());
    }
}
