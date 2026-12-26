package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/health")
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcClient jdbc;

    private final String version;

    public HealthController(JdbcClient jdbc, ObjectProvider<BuildProperties> build) {
        this.jdbc = jdbc;
        // Gradle generates the build info; a run without it (an IDE build) still starts.
        BuildProperties info = build.getIfAvailable();
        this.version = info == null ? "unknown" : info.getVersion();
    }

    @GetMapping("/live")
    public Map<String, String> live() {
        return status("UP");
    }

    /** Ready when the database answers; Flyway has already migrated before the server accepts requests. */
    @GetMapping("/ready")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            jdbc.sql("select 1").query(Integer.class).single();
            return ResponseEntity.ok(status("UP"));
        } catch (RuntimeException e) {
            log.warn("Readiness check failed: {}", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(status("DOWN"));
        }
    }

    private Map<String, String> status(String status) {
        return Map.of("status", status, "version", version);
    }
}
