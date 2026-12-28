package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SCIM 2.0 (RFC 7643, 7644) for one workspace, the one of the bearer token (docs/auth/scim.md). */
@RestController
@RequestMapping("/scim/v2")
class ScimController {

    static final int MAX_REQUEST_BYTES = 256 * 1024;
    static final int DEFAULT_COUNT = 100;
    static final int MAX_COUNT = 200;

    static final String USER_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:User";
    static final String GROUP_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Group";
    private static final String LIST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:ListResponse";
    private static final Pattern FILTER =
            Pattern.compile("(?i)^\\s*([A-Za-z]+)\\s+eq\\s+\"((?:[^\"\\\\]|\\\\.)*)\"\\s*$");

    private static final Logger log = LoggerFactory.getLogger(ScimController.class);

    private record Filter(String attribute, String value) {}

    private final ScimProvisioning provisioning;
    private final ScimResponses responses;
    private final JsonMapper json;

    ScimController(ScimProvisioning provisioning, ScimResponses responses, JsonMapper json) {
        this.provisioning = provisioning;
        this.responses = responses;
        this.json = json;
    }

    // ---- discovery --------------------------------------------------------------------------------------------

    @GetMapping("/ServiceProviderConfig")
    ResponseEntity<byte[]> serviceProviderConfig() {
        Map<String, Object> no = Map.of("supported", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemas", List.of("urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"));
        body.put("patch", Map.of("supported", true));
        body.put("bulk", Map.of("supported", false, "maxOperations", 0, "maxPayloadSize", 0));
        body.put("filter", Map.of("supported", true, "maxResults", MAX_COUNT));
        body.put("changePassword", no);
        body.put("sort", no);
        body.put("etag", no);
        body.put("authenticationSchemes", List.of(Map.of("type", "oauthbearertoken", "name", "Bearer token",
                "description", "A SCIM token created in the StreamCore console.")));
        return responses.of(200, body);
    }

    @GetMapping("/ResourceTypes")
    ResponseEntity<byte[]> resourceTypes() {
        return responses.of(200, list(List.of(resourceType("User", "/Users", USER_SCHEMA),
                resourceType("Group", "/Groups", GROUP_SCHEMA)), 2, 1));
    }

    @GetMapping("/ResourceTypes/{name}")
    ResponseEntity<byte[]> resourceType(@PathVariable String name) {
        return switch (name) {
            case "User" -> responses.of(200, resourceType("User", "/Users", USER_SCHEMA));
            case "Group" -> responses.of(200, resourceType("Group", "/Groups", GROUP_SCHEMA));
            default -> throw ScimException.notFound("Resource type");
        };
    }

    @GetMapping("/Schemas")
    ResponseEntity<byte[]> schemas() {
        return responses.of(200, list(List.of(userSchema(), groupSchema()), 2, 1));
    }

    @GetMapping("/Schemas/{id}")
    ResponseEntity<byte[]> schema(@PathVariable String id) {
        return switch (id) {
            case USER_SCHEMA -> responses.of(200, userSchema());
            case GROUP_SCHEMA -> responses.of(200, groupSchema());
            default -> throw ScimException.notFound("Schema");
        };
    }

    // ---- users ------------------------------------------------------------------------------------------------

    @GetMapping("/Users")
    ResponseEntity<byte[]> users(@AuthenticationPrincipal ScimPrincipal p,
            @RequestParam(required = false) String filter, @RequestParam(required = false) String startIndex,
            @RequestParam(required = false) String count) {
        Filter f = filter(filter, "userName", "externalId");
        int start = startIndex(startIndex);
        var page = provisioning.users(p, f != null && f.attribute().equals("userName") ? f.value() : null,
                f != null && f.attribute().equals("externalId") ? f.value() : null, start - 1, count(count));
        return responses.of(200, list(page.items().stream().map(u -> user(p, u)).toList(), page.total(), start));
    }

    @GetMapping("/Users/{id}")
    ResponseEntity<byte[]> getUser(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id) {
        return responses.of(200, user(p, provisioning.user(p, resourceId(id, "User"))));
    }

    @PostMapping("/Users")
    ResponseEntity<byte[]> createUser(@AuthenticationPrincipal ScimPrincipal p, HttpServletRequest request)
            throws IOException {
        var draft = new ScimProvisioning.UserDraft();
        ScimRequests.replaceUser(body(request), draft);
        return responses.of(201, user(p, provisioning.createUser(p, draft)));
    }

    @PutMapping("/Users/{id}")
    ResponseEntity<byte[]> replaceUser(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id,
            HttpServletRequest request) throws IOException {
        JsonNode body = body(request);
        return responses.of(200, user(p, provisioning.updateUser(p, resourceId(id, "User"),
                draft -> ScimRequests.replaceUser(body, draft))));
    }

    @PatchMapping("/Users/{id}")
    ResponseEntity<byte[]> patchUser(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id,
            HttpServletRequest request) throws IOException {
        JsonNode body = body(request);
        return responses.of(200, user(p, provisioning.updateUser(p, resourceId(id, "User"),
                draft -> ScimRequests.patchUser(body, draft))));
    }

    @DeleteMapping("/Users/{id}")
    ResponseEntity<Void> deleteUser(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id) {
        provisioning.deleteUser(p, resourceId(id, "User"));
        return ResponseEntity.noContent().build();
    }

    // ---- groups -----------------------------------------------------------------------------------------------

    @GetMapping("/Groups")
    ResponseEntity<byte[]> groups(@AuthenticationPrincipal ScimPrincipal p,
            @RequestParam(required = false) String filter, @RequestParam(required = false) String startIndex,
            @RequestParam(required = false) String count,
            @RequestParam(required = false) String excludedAttributes) {
        Filter f = filter(filter, "displayName");
        int start = startIndex(startIndex);
        var page = provisioning.groups(p, f == null ? null : f.value(), start - 1, count(count));
        boolean members = withMembers(excludedAttributes);
        return responses.of(200, list(page.items().stream().map(g -> group(g, members)).toList(), page.total(), start));
    }

    @GetMapping("/Groups/{id}")
    ResponseEntity<byte[]> getGroup(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id,
            @RequestParam(required = false) String excludedAttributes) {
        return responses.of(200, group(provisioning.group(p, resourceId(id, "Group")), withMembers(excludedAttributes)));
    }

    @PostMapping("/Groups")
    ResponseEntity<byte[]> createGroup(@AuthenticationPrincipal ScimPrincipal p, HttpServletRequest request)
            throws IOException {
        var draft = new ScimProvisioning.GroupDraft();
        ScimRequests.replaceGroup(body(request), draft);
        return responses.of(201, group(provisioning.createGroup(p, draft), true));
    }

    @PutMapping("/Groups/{id}")
    ResponseEntity<byte[]> replaceGroup(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id,
            HttpServletRequest request) throws IOException {
        JsonNode body = body(request);
        return responses.of(200, group(provisioning.updateGroup(p, resourceId(id, "Group"),
                draft -> ScimRequests.replaceGroup(body, draft)), true));
    }

    @PatchMapping("/Groups/{id}")
    ResponseEntity<byte[]> patchGroup(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id,
            HttpServletRequest request) throws IOException {
        JsonNode body = body(request);
        return responses.of(200, group(provisioning.updateGroup(p, resourceId(id, "Group"),
                draft -> ScimRequests.patchGroup(body, draft)), true));
    }

    @DeleteMapping("/Groups/{id}")
    ResponseEntity<Void> deleteGroup(@AuthenticationPrincipal ScimPrincipal p, @PathVariable String id) {
        provisioning.deleteGroup(p, resourceId(id, "Group"));
        return ResponseEntity.noContent().build();
    }

    // ---- errors -----------------------------------------------------------------------------------------------

    @ExceptionHandler(ScimException.class)
    ResponseEntity<byte[]> scim(ScimException e) {
        return error(e.status(), e.scimType(), e.getMessage());
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<byte[]> api(ApiException e) {
        return error(e.status().value(), null, e.getMessage());
    }

    /** Two requests that raced past the uniqueness checks. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<byte[]> integrity() {
        return error(409, "uniqueness", "The resource already exists.");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<byte[]> unknown(Exception e, HttpServletRequest request) {
        log.error("Unhandled error on {} {}", request.getMethod(), request.getRequestURI(), e);
        return error(500, null, "internal error");
    }

    private ResponseEntity<byte[]> error(int status, String scimType, String detail) {
        return responses.of(status, ScimResponses.error(status, scimType, detail));
    }

    // ---- requests ---------------------------------------------------------------------------------------------

    /** Read by hand, so that the size cap holds and any content type a provider sends is accepted. */
    private JsonNode body(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new ScimException(413, "tooLarge", "The request is larger than " + MAX_REQUEST_BYTES + " bytes.");
        }
        try {
            JsonNode body = json.readTree(bytes);
            if (body == null || !body.isObject()) {
                throw ScimException.invalidSyntax("The body must be a JSON object.");
            }
            return body;
        } catch (JacksonException e) {
            throw ScimException.invalidSyntax("The body is not valid JSON.");
        }
    }

    private static UUID resourceId(String value, String what) {
        UUID id = ScimRequests.id(value);
        if (id == null) {
            throw ScimException.notFound(what);
        }
        return id;
    }

    /** Only {@code <attribute> eq "value"} on the listed attributes; attribute names ignore case. */
    private static Filter filter(String filter, String... attributes) {
        if (filter == null) {
            return null;
        }
        Matcher m = FILTER.matcher(filter);
        if (m.matches() && filter.length() <= 1024 && filter.codePoints().noneMatch(Character::isISOControl)) {
            for (String attribute : attributes) {
                if (attribute.equalsIgnoreCase(m.group(1))) {
                    return new Filter(attribute, m.group(2).replaceAll("\\\\(.)", "$1"));
                }
            }
        }
        throw new ScimException(400, "invalidFilter",
                "The only supported filter is <attribute> eq \"value\" on " + String.join(" or ", attributes) + ".");
    }

    private static int startIndex(String value) {
        return Math.max(1, number(value, 1));
    }

    private static int count(String value) {
        return Math.clamp(number(value, DEFAULT_COUNT), 0, MAX_COUNT);
    }

    private static int number(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw ScimException.invalidValue("startIndex and count must be integers.");
        }
    }

    private static boolean withMembers(String excludedAttributes) {
        return excludedAttributes == null || !List.of(excludedAttributes.split(",")).contains("members");
    }

    // ---- representations --------------------------------------------------------------------------------------

    private static Map<String, Object> list(List<?> resources, long total, int startIndex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemas", List.of(LIST_SCHEMA));
        body.put("totalResults", total);
        body.put("startIndex", startIndex);
        body.put("itemsPerPage", resources.size());
        body.put("Resources", resources);
        return body;
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static String location(String path) {
        return ServletUriComponentsBuilder.fromCurrentContextPath().path("/scim/v2").path(path).toUriString();
    }

    private Map<String, Object> user(ScimPrincipal p, ScimRepository.User u) {
        Map<String, Object> name = new LinkedHashMap<>();
        putIfPresent(name, "givenName", u.givenName());
        putIfPresent(name, "familyName", u.familyName());
        putIfPresent(name, "formatted", u.formattedName());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemas", List.of(USER_SCHEMA));
        body.put("id", u.userId().toString());
        putIfPresent(body, "externalId", u.externalId());
        body.put("userName", u.userName());
        if (!name.isEmpty()) {
            body.put("name", name);
        }
        putIfPresent(body, "displayName", u.displayName());
        body.put("emails", List.of(Map.of("value", u.email(), "type", "work", "primary", true)));
        body.put("active", u.active());
        List<Map<String, Object>> groups = new ArrayList<>();
        for (ScimRepository.Group g : provisioning.groupsOf(p, u.userId())) {
            groups.add(Map.of("value", g.id().toString(), "display", g.displayName()));
        }
        body.put("groups", groups);
        body.put("meta", meta("User", u.createdAt().toString(), u.updatedAt().toString(), "/Users/" + u.userId()));
        return body;
    }

    private static Map<String, Object> group(ScimProvisioning.GroupWithMembers g, boolean members) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemas", List.of(GROUP_SCHEMA));
        body.put("id", g.group().id().toString());
        putIfPresent(body, "externalId", g.group().externalId());
        body.put("displayName", g.group().displayName());
        if (members) {
            body.put("members", g.members().stream()
                    .map(m -> Map.of("value", m.userId().toString(), "display", m.display())).toList());
        }
        body.put("meta", meta("Group", g.group().createdAt().toString(), g.group().updatedAt().toString(),
                "/Groups/" + g.group().id()));
        return body;
    }

    private static Map<String, Object> meta(String type, String created, String modified, String path) {
        return Map.of("resourceType", type, "created", created, "lastModified", modified, "location", location(path));
    }

    private static Map<String, Object> resourceType(String name, String endpoint, String schema) {
        return Map.of("schemas", List.of("urn:ietf:params:scim:schemas:core:2.0:ResourceType"), "id", name,
                "name", name, "endpoint", endpoint, "schema", schema,
                "meta", Map.of("resourceType", "ResourceType", "location", location("/ResourceTypes/" + name)));
    }

    private static Map<String, Object> attribute(String name, String type, boolean multiValued, boolean required) {
        return Map.of("name", name, "type", type, "multiValued", multiValued, "required", required,
                "mutability", "readWrite", "returned", "default");
    }

    private static Map<String, Object> schema(String id, String name, List<Map<String, Object>> attributes) {
        return Map.of("schemas", List.of("urn:ietf:params:scim:schemas:core:2.0:Schema"), "id", id, "name", name,
                "attributes", attributes,
                "meta", Map.of("resourceType", "Schema", "location", location("/Schemas/" + id)));
    }

    private static Map<String, Object> userSchema() {
        return schema(USER_SCHEMA, "User", List.of(attribute("userName", "string", false, true),
                attribute("name", "complex", false, false), attribute("displayName", "string", false, false),
                attribute("emails", "complex", true, false), attribute("active", "boolean", false, false),
                attribute("externalId", "string", false, false)));
    }

    private static Map<String, Object> groupSchema() {
        return schema(GROUP_SCHEMA, "Group", List.of(attribute("displayName", "string", false, true),
                attribute("members", "complex", true, false)));
    }
}
