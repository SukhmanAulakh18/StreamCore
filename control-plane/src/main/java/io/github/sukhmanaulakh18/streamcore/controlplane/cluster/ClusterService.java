package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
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
    private static final String CREDENTIALS_UNSUPPORTED = "credentials are not supported yet";

    private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

    private final ClusterRepository repository;
    private final StreamcoreProperties properties;
    private final WorkspaceTx tx;
    private final AuditLog audit;

    public ClusterService(ClusterRepository repository, StreamcoreProperties properties, WorkspaceTx tx, AuditLog audit) {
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
            errors.add(new ApiException.FieldError("securityProtocol", "Must be one of PLAINTEXT, SSL, SASL_PLAINTEXT, SASL_SSL."));
        } else if (!PLAINTEXT.equals(protocol)) {
            errors.add(new ApiException.FieldError("securityProtocol", "Only PLAINTEXT is supported until credentials are supported."));
        }
        if (request.credentials() != null) {
            errors.add(new ApiException.FieldError("credentials", CREDENTIALS_UNSUPPORTED));
        }
        String bootstrap = request.bootstrapServers() == null ? null : validBootstrap(request.bootstrapServers(), errors);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        requireAllowed(bootstrap);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        try {
            Cluster created = tx.inWorkspace(ws, () -> {
                Cluster c = repository.insert(ws, new Cluster(UUID.randomUUID(), name, bootstrap, protocol, null, now, now));
                audit.append(ws, "cluster.created", c.id().toString(), Map.of("name", c.name(), "bootstrapServers", c.bootstrapServers()));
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

    public Cluster update(UUID ws, String clusterId, ClusterUpdate request) {
        UUID id = parseId(clusterId);
        if (request.name() == null && request.bootstrapServers() == null && request.securityProtocol() == null
                && request.credentials() == null && request.clearCredentials() == null) {
            throw ApiException.validation("body", "At least one of name or bootstrapServers is required.");
        }
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (request.securityProtocol() != null && !PLAINTEXT.equals(request.securityProtocol())) {
            errors.add(new ApiException.FieldError("securityProtocol", PROTOCOLS.contains(request.securityProtocol())
                    ? "Only PLAINTEXT is supported until credentials are supported."
                    : "Must be one of PLAINTEXT, SSL, SASL_PLAINTEXT, SASL_SSL."));
        }
        if (request.credentials() != null) {
            errors.add(new ApiException.FieldError("credentials", CREDENTIALS_UNSUPPORTED));
        }
        if (request.clearCredentials() != null) {
            errors.add(new ApiException.FieldError("clearCredentials", CREDENTIALS_UNSUPPORTED));
        }
        String name = request.name() == null ? null : validName(request.name(), false, errors);
        String bootstrap = request.bootstrapServers() == null ? null : validBootstrap(request.bootstrapServers(), errors);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (bootstrap != null) {
            requireAllowed(bootstrap);
        }
        try {
            Cluster updated = tx.inWorkspace(ws, () -> {
                Cluster c = repository.update(ws, id, name, bootstrap, Instant.now().truncatedTo(ChronoUnit.MICROS))
                        .orElseThrow(() -> ApiException.notFound("Cluster"));
                Map<String, Object> details = new LinkedHashMap<>();
                if (name != null) {
                    details.put("name", c.name());
                }
                if (bootstrap != null) {
                    details.put("bootstrapServers", c.bootstrapServers());
                }
                audit.append(ws, "cluster.updated", c.id().toString(), details);
                return c;
            });
            log.info("Updated cluster {}", ref(updated));
            return updated;
        } catch (DuplicateKeyException e) {
            throw nameTaken();
        }
    }

    public void delete(UUID ws, String clusterId) {
        UUID id = parseId(clusterId);
        tx.inWorkspace(ws, () -> {
            Cluster c = repository.find(ws, id).orElseThrow(() -> ApiException.notFound("Cluster"));
            repository.delete(ws, id);
            audit.append(ws, "cluster.deleted", id.toString(), Map.of("name", c.name()));
        });
        log.info("Deleted cluster {}", id);
    }

    /** The single place that renders a cluster reference for logs. No credentials exist yet; keep it that way. */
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
