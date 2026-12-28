package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Writes {@code application/scim+json}. */
@Component
class ScimResponses {

    static final String MEDIA_TYPE = "application/scim+json";

    private final JsonMapper json;

    ScimResponses(JsonMapper json) {
        this.json = json;
    }

    ResponseEntity<byte[]> of(int status, Object body) {
        return ResponseEntity.status(status).header("Content-Type", MEDIA_TYPE).body(json.writeValueAsBytes(body));
    }

    static Map<String, Object> error(int status, String scimType, String detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemas", List.of("urn:ietf:params:scim:api:messages:2.0:Error"));
        body.put("status", Integer.toString(status));
        if (scimType != null) {
            body.put("scimType", scimType);
        }
        body.put("detail", detail);
        return body;
    }

    void write(HttpServletResponse response, int status, String scimType, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType(MEDIA_TYPE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(json.writeValueAsBytes(error(status, scimType, detail)));
    }
}
