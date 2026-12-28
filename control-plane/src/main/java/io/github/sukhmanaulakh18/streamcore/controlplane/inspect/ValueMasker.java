package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort masking of personal data found inside text, whatever the field or header is called (ADR-0034, T-35):
 * email addresses, phone numbers written as phone numbers, and payment card numbers that pass the Luhn check. Only the
 * matched part is replaced. It errs towards leaving identifiers, timestamps and amounts alone: a run of digits with no
 * phone punctuation or leading {@code +} is never a phone number. Every pattern is linear in the input, which is
 * untrusted and may be large.
 */
final class ValueMasker {

    static final String EMAIL = "[email]";
    static final String PHONE = "[phone]";
    static final String CARD = "[card]";

    private static final Pattern EMAIL_ADDRESS = Pattern.compile(
            "(?<![\\p{L}\\p{N}._%+-])[\\p{L}\\p{N}._%+-]++@(?:[\\p{L}\\p{N}-]++\\.){1,10}\\p{L}{2,}+");

    /** 13 to 19 digits, unbroken or grouped the way cards are printed (so a UUID's digit groups do not qualify). */
    private static final Pattern CARD_NUMBER = Pattern.compile(
            "(?<![\\p{L}\\p{N}]|\\d\\.)(?:\\d{13,19}|\\d{4}([ -])\\d{4}\\1\\d{4}\\1\\d{4}(?:\\1\\d{1,3})?"
                    + "|\\d{4}([ -])\\d{6}\\2\\d{4,5})(?![\\p{L}\\p{N}])");

    /** {@code +} then digits with the usual separators; the digit count is checked in code. */
    private static final Pattern INTERNATIONAL = Pattern.compile(
            "(?<![\\p{L}\\p{N}+])\\+(?:\\d|\\(\\d{1,4}\\))(?:(?:[ .-]|[ .-]?\\(\\d{1,4}\\)[ .-]?)?\\d){0,40}+");

    /** {@code (415) 555-0134}, {@code 415-555-0134}, {@code 1 415 555 0134}. */
    private static final Pattern NORTH_AMERICAN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_+.-])(?:1[ .-])?(?:\\([2-9]\\d{2}\\) ?\\d{3}[ .-]|[2-9]\\d{2}([ .-])\\d{3}\\1)\\d{4}"
                    + "(?![\\p{L}\\p{N}_]|[.-]\\d)");

    /** A national number with a leading 0 in spaced or dotted groups: {@code 020 7946 0958}, {@code 01.23.45.67.89}. */
    private static final Pattern TRUNK_ZERO = Pattern.compile(
            "(?<![\\p{L}\\p{N}_+.-]|\\d:)0\\d{1,4}([ .])\\d{2,8}(?:\\1\\d{2,8}){0,4}+(?![\\p{L}\\p{N}_:-]|\\.\\d)");

    private static final int MIN_PHONE_DIGITS = 7;
    private static final int MIN_TRUNK_DIGITS = 9;
    private static final int MAX_PHONE_DIGITS = 15;

    private ValueMasker() {}

    /** The same instance when nothing matched. */
    static String mask(String text) {
        String out = text;
        if (out.indexOf('@') >= 0) {
            out = EMAIL_ADDRESS.matcher(out).replaceAll(EMAIL);
        }
        out = replace(CARD_NUMBER, out, ValueMasker::card);
        out = replace(INTERNATIONAL, out, ValueMasker::international);
        out = replace(NORTH_AMERICAN, out, match -> PHONE);
        return replace(TRUNK_ZERO, out, ValueMasker::trunk);
    }

    /** {@code rewrite} returns null to leave a match as it is. */
    private static String replace(Pattern pattern, String text, java.util.function.Function<String, String> rewrite) {
        Matcher m = pattern.matcher(text);
        StringBuilder out = null;
        int done = 0;
        while (m.find()) {
            String replacement = rewrite.apply(m.group());
            if (replacement != null) {
                if (out == null) {
                    out = new StringBuilder(text.length());
                }
                out.append(text, done, m.start()).append(replacement);
                done = m.end();
            }
        }
        return out == null ? text : out.append(text, done, text.length()).toString();
    }

    /** Card network prefix and Luhn: an epoch timestamp or a long ID rarely has both. */
    private static String card(String match) {
        String digits = match.replace(" ", "").replace("-", "");
        if (digits.length() < 13 || digits.length() > 19 || !cardPrefix(digits)) {
            return null;
        }
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int d = digits.charAt(digits.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                d = d > 4 ? d * 2 - 9 : d * 2;
            }
            sum += d;
        }
        return sum % 10 == 0 ? CARD : null;
    }

    /** Visa, Mastercard, American Express, Diners, JCB, Discover, UnionPay and Maestro start with 2 to 6. */
    private static boolean cardPrefix(String digits) {
        char first = digits.charAt(0);
        return first >= '2' && first <= '6';
    }

    /** At most 15 digits (E.164): whole digit groups beyond that are left in place, for they are something else. */
    private static String international(String match) {
        int digits = 0;
        int end = 0;
        int counted = 0;
        for (int i = 0; i < match.length(); i++) {
            if (isDigit(match.charAt(i))) {
                digits++;
                boolean groupEnds = i + 1 == match.length() || !isDigit(match.charAt(i + 1));
                if (groupEnds && digits <= MAX_PHONE_DIGITS) {
                    end = i + 1;
                    counted = digits;
                }
            }
        }
        if (digits < MIN_PHONE_DIGITS) {
            return null;
        }
        // One unbroken run that is too long is hidden whole rather than shown.
        return counted < MIN_PHONE_DIGITS ? PHONE : PHONE + match.substring(end);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static String trunk(String match) {
        long digits = match.chars().filter(c -> c >= '0' && c <= '9').count();
        return digits >= MIN_TRUNK_DIGITS && digits <= MAX_PHONE_DIGITS ? PHONE : null;
    }
}
