package io.github.sukhmanaulakh18.streamcore.engine.broker;

import java.util.regex.Pattern;

/**
 * Name rules for topics and consumer groups. Names become directory names, so these rules are also
 * path-traversal protection: no separators, no dot segments, ASCII only.
 */
public final class Names {
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,200}");

    private Names() {}

    public static void validateTopic(String name) {
        validate("topic", name);
    }

    public static void validateGroup(String name) {
        validate("group", name);
    }

    private static void validate(String kind, String name) {
        if (name == null) throw new InvalidNameException(kind + " name must not be null");
        if (!VALID.matcher(name).matches()) {
            throw new InvalidNameException(kind + " name must match [A-Za-z0-9._-]{1,200}");
        }
        if (name.equals(".") || name.equals("..")) {
            throw new InvalidNameException(kind + " name must not be \".\" or \"..\"");
        }
        if (name.startsWith("__")) {
            throw new InvalidNameException(kind + " name must not start with \"__\" (reserved for internal use)");
        }
    }
}
