package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

/** An error answered in the SCIM format (RFC 7644 section 3.12). The message must be safe to show to clients. */
final class ScimException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String scimType;

    ScimException(int status, String scimType, String detail) {
        super(detail);
        this.status = status;
        this.scimType = scimType;
    }

    static ScimException invalidValue(String detail) {
        return new ScimException(400, "invalidValue", detail);
    }

    static ScimException invalidSyntax(String detail) {
        return new ScimException(400, "invalidSyntax", detail);
    }

    static ScimException notFound(String what) {
        return new ScimException(404, null, what + " not found.");
    }

    static ScimException uniqueness(String detail) {
        return new ScimException(409, "uniqueness", detail);
    }

    static ScimException ownerImmutable() {
        return new ScimException(409, "mutability", "SCIM cannot change or remove the membership of a workspace owner.");
    }

    int status() {
        return status;
    }

    String scimType() {
        return scimType;
    }
}
