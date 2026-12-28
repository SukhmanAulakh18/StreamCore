package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Turns SCIM request bodies into changes of a draft. It is lenient about the shapes identity providers vary (operation
 * names in any
 * case, booleans as the strings "True" and "False", values with and without a path). Attributes StreamCore does not
 * keep are ignored, so that a sync does not fail on them.
 */
final class ScimRequests {

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@\\p{Cntrl}]+@[^\\s@\\p{Cntrl}]+\\.[^\\s@\\p{Cntrl}]+$");
    private static final Pattern MEMBER_FILTER =
            Pattern.compile("(?i)^members\\[\\s*value\\s+eq\\s+\"([^\"]*)\"\\s*]$");
    private static final String USER_URN = "urn:ietf:params:scim:schemas:core:2.0:user:";
    private static final String GROUP_URN = "urn:ietf:params:scim:schemas:core:2.0:group:";

    private ScimRequests() {}

    // ---- users ------------------------------------------------------------------------------------------------

    /** A POST body, or a PUT body applied over {@code draft}: what a PUT leaves out of name and externalId is cleared. */
    static void replaceUser(JsonNode body, ScimProvisioning.UserDraft draft) {
        draft.userName = text(body.get("userName"), "userName", 254);
        draft.externalId = text(body.get("externalId"), "externalId", 255);
        draft.displayName = text(body.get("displayName"), "displayName", 200);
        draft.givenName = null;
        draft.familyName = null;
        draft.formattedName = null;
        name(body.get("name"), draft);
        String email = primaryEmail(body.get("emails"));
        if (email != null) {
            draft.email = email;
        } else if (draft.email == null) {
            draft.email = asEmail(draft.userName);
        }
        JsonNode active = body.get("active");
        draft.active = active == null || active.isNull() ? null : bool(active);
    }

    static void patchUser(JsonNode body, ScimProvisioning.UserDraft draft) {
        for (JsonNode operation : operations(body)) {
            String op = op(operation);
            JsonNode value = operation.get("value");
            String path = text(operation.get("path"), "path", 512);
            if (path != null) {
                user(draft, op, path, value);
            } else if (value != null && value.isObject()) {
                for (Map.Entry<String, JsonNode> e : value.properties()) {
                    user(draft, op, e.getKey(), e.getValue());
                }
            } else {
                throw ScimException.invalidValue("An operation without a path needs an object value.");
            }
        }
    }

    private static void user(ScimProvisioning.UserDraft draft, String op, String path, JsonNode value) {
        String attribute = path.toLowerCase(Locale.ROOT);
        if (attribute.startsWith(USER_URN)) {
            attribute = attribute.substring(USER_URN.length());
        }
        boolean remove = op.equals("remove");
        JsonNode v = remove ? null : value;
        switch (attribute) {
            case "active" -> {
                if (v == null) {
                    throw ScimException.invalidValue("active needs a value.");
                }
                draft.active = bool(v);
            }
            case "username" -> draft.userName = text(v, "userName", 254);
            case "externalid" -> draft.externalId = text(v, "externalId", 255);
            case "displayname" -> draft.displayName = text(v, "displayName", 200);
            case "name" -> {
                if (remove) {
                    draft.givenName = null;
                    draft.familyName = null;
                    draft.formattedName = null;
                } else {
                    name(v, draft);
                }
            }
            case "name.givenname" -> draft.givenName = text(v, "name.givenName", 200);
            case "name.familyname" -> draft.familyName = text(v, "name.familyName", 200);
            case "name.formatted" -> draft.formattedName = text(v, "name.formatted", 200);
            case "emails" -> {
                String email = primaryEmail(v);
                if (email != null) {
                    draft.email = email;
                }
            }
            default -> {
                boolean workEmail = attribute.startsWith("emails[") && attribute.endsWith("].value")
                        && (attribute.contains("\"work\"") || attribute.contains("primary"));
                if (workEmail && v != null) {
                    draft.email = email(text(v, "emails.value", 254));
                }
            }
        }
    }

    private static void name(JsonNode name, ScimProvisioning.UserDraft draft) {
        if (name == null || name.isNull()) {
            return;
        }
        if (!name.isObject()) {
            throw ScimException.invalidValue("name must be an object.");
        }
        if (name.has("givenName")) {
            draft.givenName = text(name.get("givenName"), "name.givenName", 200);
        }
        if (name.has("familyName")) {
            draft.familyName = text(name.get("familyName"), "name.familyName", 200);
        }
        if (name.has("formatted")) {
            draft.formattedName = text(name.get("formatted"), "name.formatted", 200);
        }
    }

    /** The primary email, else the work one, else the first; null if the list is absent or empty. */
    private static String primaryEmail(JsonNode emails) {
        if (emails == null || emails.isNull() || !emails.isArray() || emails.isEmpty()) {
            return null;
        }
        JsonNode chosen = null;
        for (JsonNode e : emails) {
            JsonNode primary = e.get("primary");
            if (primary != null && !primary.isNull() && bool(primary)) {
                chosen = e;
                break;
            }
            if (chosen == null && e.get("type") != null && "work".equalsIgnoreCase(e.get("type").asString(""))) {
                chosen = e;
            }
        }
        if (chosen == null) {
            chosen = emails.get(0);
        }
        return email(text(chosen.get("value"), "emails.value", 254));
    }

    private static String email(String value) {
        if (value == null) {
            return null;
        }
        String email = asEmail(value);
        if (email == null) {
            throw ScimException.invalidValue("emails.value is not an email address.");
        }
        return email;
    }

    /** The normalised address, as registration stores it, or null if the value is not one. */
    private static String asEmail(String value) {
        if (value == null) {
            return null;
        }
        String email = value.strip().toLowerCase(Locale.ROOT);
        return email.length() <= 254 && EMAIL.matcher(email).matches() ? email : null;
    }

    // ---- groups -----------------------------------------------------------------------------------------------

    static void replaceGroup(JsonNode body, ScimProvisioning.GroupDraft draft) {
        draft.displayName = text(body.get("displayName"), "displayName", 200);
        draft.externalId = text(body.get("externalId"), "externalId", 255);
        // Members a PUT does not mention are kept; an empty list removes them all.
        if (body.has("members")) {
            draft.members = ids(body.get("members"), true);
        }
    }

    static void patchGroup(JsonNode body, ScimProvisioning.GroupDraft draft) {
        for (JsonNode operation : operations(body)) {
            String op = op(operation);
            JsonNode value = operation.get("value");
            String path = text(operation.get("path"), "path", 512);
            if (path != null) {
                group(draft, op, path, value);
            } else if (value != null && value.isObject()) {
                for (Map.Entry<String, JsonNode> e : value.properties()) {
                    group(draft, op, e.getKey(), e.getValue());
                }
            } else {
                throw ScimException.invalidValue("An operation without a path needs an object value.");
            }
        }
    }

    private static void group(ScimProvisioning.GroupDraft draft, String op, String path, JsonNode value) {
        String attribute = path.toLowerCase(Locale.ROOT).startsWith(GROUP_URN) ? path.substring(GROUP_URN.length()) : path;
        Matcher one = MEMBER_FILTER.matcher(attribute);
        if (one.matches()) {
            if (op.equals("remove")) {
                UUID id = id(one.group(1));
                if (id != null) {
                    draft.members.remove(id);
                }
            }
            return;
        }
        switch (attribute.toLowerCase(Locale.ROOT)) {
            case "members" -> {
                switch (op) {
                    case "add" -> draft.members.addAll(ids(value, true));
                    case "replace" -> draft.members = ids(value, true);
                    default -> {
                        if (value == null || value.isNull()) {
                            draft.members.clear();
                        } else {
                            draft.members.removeAll(ids(value, false));
                        }
                    }
                }
            }
            case "displayname" -> draft.displayName = op.equals("remove") ? null : text(value, "displayName", 200);
            case "externalid" -> draft.externalId = op.equals("remove") ? null : text(value, "externalId", 255);
            default -> { }
        }
    }

    /** Member ids of {@code [{"value": id}]} or one such object. With {@code strict}, an unknown id shape is refused. */
    private static Set<UUID> ids(JsonNode value, boolean strict) {
        Set<UUID> out = new LinkedHashSet<>();
        if (value == null || value.isNull()) {
            return out;
        }
        for (JsonNode member : value.isArray() ? value : (Iterable<JsonNode>) java.util.List.of(value)) {
            UUID id = member.get("value") == null ? null : id(member.get("value").asString(""));
            if (id != null) {
                out.add(id);
            } else if (strict) {
                throw ScimException.invalidValue("A group member is not a provisioned user.");
            }
        }
        return out;
    }

    static UUID id(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---- values -----------------------------------------------------------------------------------------------

    private static Iterable<JsonNode> operations(JsonNode body) {
        JsonNode operations = body.get("Operations");
        if (operations == null || !operations.isArray() || operations.isEmpty()) {
            throw ScimException.invalidSyntax("A PATCH needs a non-empty Operations array.");
        }
        return operations;
    }

    private static String op(JsonNode operation) {
        String op = operation.get("op") == null ? "" : operation.get("op").asString("").toLowerCase(Locale.ROOT);
        if (!op.equals("add") && !op.equals("replace") && !op.equals("remove")) {
            throw ScimException.invalidSyntax("op must be add, replace or remove.");
        }
        return op;
    }

    private static boolean bool(JsonNode value) {
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = value.isString() ? value.asString() : "";
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(text);
        }
        throw ScimException.invalidValue("Expected true or false.");
    }

    /** Plain text of bounded length; null when absent or empty. */
    static String text(JsonNode value, String field, int max) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw ScimException.invalidValue(field + " must be a string.");
        }
        String text = value.asString().strip();
        if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl)) {
            throw ScimException.invalidValue(field + " must be plain text of at most " + max + " characters.");
        }
        return text.isEmpty() ? null : text;
    }
}
