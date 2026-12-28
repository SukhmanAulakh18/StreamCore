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

    /**
     * Whether the password is on the list or is only a dressed-up version of something guessable. Almost every entry of
     * the list is shorter than the 12 characters a password needs, so an exact match alone rejects next to nothing:
     * {@code password1234} passes it. Ignoring case, this also matches a listed word with digits or symbols around it,
     * a short unit or listed word repeated, and a plain run of letters or digits.
     */
    public boolean contains(String password) {
        String p = password.toLowerCase(Locale.ROOT);
        return entries.contains(p) || listedWordDressedUp(p) || repeated(p) || run(p);
    }

    private boolean listedWordDressedUp(String p) {
        int start = 0;
        int end = p.length();
        while (start < end && !Character.isLetter(p.charAt(start))) {
            start++;
        }
        while (end > start && !Character.isLetter(p.charAt(end - 1))) {
            end--;
        }
        if (end - start < 4) {
            return false;
        }
        String word = p.substring(start, end);
        // The usual look-alikes: p@ssw0rd is password.
        return entries.contains(word) || entries.contains(word.replace('@', 'a').replace('0', 'o').replace('$', 's'));
    }

    private boolean repeated(String p) {
        for (int length = 1; length <= p.length() / 2; length++) {
            String unit = p.substring(0, length);
            if (p.length() % length == 0 && (length <= 4 || entries.contains(unit))
                    && unit.repeat(p.length() / length).equals(p)) {
                return true;
            }
        }
        return false;
    }

    /** Each character one up (or each one down) from the one before; digits wrap, so 7890 continues. */
    private static boolean run(String p) {
        boolean up = true;
        boolean down = true;
        for (int i = 1; i < p.length(); i++) {
            char a = p.charAt(i - 1);
            char b = p.charAt(i);
            boolean digits = a >= '0' && a <= '9' && b >= '0' && b <= '9';
            up &= digits ? b - '0' == (a - '0' + 1) % 10 : b - a == 1;
            down &= digits ? a - '0' == (b - '0' + 1) % 10 : a - b == 1;
        }
        return p.length() > 1 && (up || down);
    }

    public int size() {
        return entries.size();
    }
}
