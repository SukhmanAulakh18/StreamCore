package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.util.Locale;

/** Workspace roles, ordered {@code viewer < operator < admin < owner}. */
public enum Role {
    VIEWER, OPERATOR, ADMIN, OWNER;

    /** The lower-case name used in the API and the database. */
    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean atLeast(Role minimum) {
        return compareTo(minimum) >= 0;
    }

    /** Parses an API or database value; null if it is not a role. */
    public static Role parse(String value) {
        if (value == null) {
            return null;
        }
        for (Role r : values()) {
            if (r.value().equals(value)) {
                return r;
            }
        }
        return null;
    }
}
