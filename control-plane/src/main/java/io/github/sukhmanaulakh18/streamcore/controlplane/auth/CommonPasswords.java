package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** The bundled list of 10,000 common passwords (SecLists, MIT; see auth/common-passwords.LICENSE). */
@Component
public class CommonPasswords {

    private final Set<String> entries = new HashSet<>();

    public CommonPasswords() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new ClassPathResource("auth/common-passwords.txt").getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                String entry = line.strip().toLowerCase(Locale.ROOT);
                if (!entry.isEmpty()) {
                    entries.add(entry);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read auth/common-passwords.txt", e);
        }
    }

    /** Case-insensitive match. */
    public boolean contains(String password) {
        return entries.contains(password.toLowerCase(Locale.ROOT));
    }

    public int size() {
        return entries.size();
    }
}
