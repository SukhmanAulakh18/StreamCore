package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Key-encryption keys (KEKs), in priority order: the first is the primary and is used for new writes, the others stay
 * readable so keys can be rotated (ADR-0017). Key material never appears in {@code toString()} or in error messages.
 */
public final class Keyring {

    public static final int KEY_BYTES = 32;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, byte[]> keys;
    private final String primaryId;

    private Keyring(Map<String, byte[]> keys) {
        this.keys = keys;
        this.primaryId = keys.isEmpty() ? null : keys.keySet().iterator().next();
    }

    public static Keyring empty() {
        return new Keyring(new LinkedHashMap<>());
    }

    /** Parses {@code id:base64key[,id:base64key...]}. The first entry is the primary. */
    public static Keyring parse(String spec) {
        List<String> entries = new ArrayList<>();
        for (String part : spec.split(",")) {
            if (!part.isBlank()) {
                entries.add(part.strip());
            }
        }
        return fromEntries(entries);
    }

    /** One {@code id:base64key} per line; blank lines and lines starting with {@code #} are ignored. */
    public static Keyring parseFile(Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new CredentialCryptoException("Cannot read the keyring file " + file + ".", e);
        }
        List<String> entries = new ArrayList<>();
        for (String line : lines) {
            String t = line.strip();
            if (!t.isEmpty() && !t.startsWith("#")) {
                entries.add(t);
            }
        }
        return fromEntries(entries);
    }

    /** A random in-memory key, for local development only. The caller must warn loudly. */
    public static Keyring generatedDevKey() {
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        byte[] idBytes = new byte[4];
        RANDOM.nextBytes(idBytes);
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put("dev-" + HexFormat.of().formatHex(idBytes), key);
        return new Keyring(m);
    }

    private static Keyring fromEntries(List<String> entries) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            String entry = entries.get(i);
            int colon = entry.indexOf(':');
            if (colon < 0) {
                throw new CredentialCryptoException("Keyring entry " + (i + 1) + " must look like id:base64key.");
            }
            String id = entry.substring(0, colon);
            String b64 = entry.substring(colon + 1).strip();
            if (!ID.matcher(id).matches()) {
                throw new CredentialCryptoException(
                        "Keyring entry " + (i + 1) + ": the key id must be 1 to 32 characters of A-Z a-z 0-9 _ -.");
            }
            byte[] key;
            try {
                key = Base64.getDecoder().decode(b64);
            } catch (IllegalArgumentException e) {
                throw new CredentialCryptoException("Keyring key '" + id + "' is not valid base64.");
            }
            if (key.length != KEY_BYTES) {
                throw new CredentialCryptoException(
                        "Keyring key '" + id + "' must be exactly " + KEY_BYTES + " bytes (generate one with: openssl rand -base64 32).");
            }
            if (m.put(id, key) != null) {
                throw new CredentialCryptoException("Keyring key id '" + id + "' appears more than once.");
            }
        }
        return new Keyring(m);
    }

    public boolean isEmpty() {
        return keys.isEmpty();
    }

    /** The id of the key used for new writes, or null for an empty keyring. */
    public String primaryId() {
        return primaryId;
    }

    public boolean contains(String id) {
        return keys.containsKey(id);
    }

    /** Whether any entry has exactly these key bytes (used to refuse published example keys). */
    public boolean containsKey(String base64Key) {
        byte[] wanted = Base64.getDecoder().decode(base64Key);
        return keys.values().stream().anyMatch(k -> java.security.MessageDigest.isEqual(k, wanted));
    }

    public List<String> ids() {
        return List.copyOf(keys.keySet());
    }

    /** A copy of the key bytes; callers should zero it after use. */
    byte[] key(String id) {
        byte[] k = keys.get(id);
        if (k == null) {
            throw new CredentialCryptoException("Unknown key id '" + id + "': it is not in the keyring.");
        }
        return k.clone();
    }

    @Override
    public String toString() {
        return "Keyring[ids=" + ids() + ", keys=***]";
    }
}
