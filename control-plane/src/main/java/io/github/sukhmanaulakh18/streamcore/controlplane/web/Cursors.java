package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** Opaque pagination cursors: unpadded base64url of a small payload. Garbage is rejected with 400. */
public final class Cursors {

    public record Keyset(Instant createdAt, UUID id) {}

    private Cursors() {}

    public static String encodeText(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeText(String cursor) {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(cursor);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (IllegalArgumentException | CharacterCodingException e) {
            throw invalid();
        }
    }

    public static String encodeKeyset(Instant createdAt, UUID id) {
        return encodeText(createdAt.getEpochSecond() + "." + createdAt.getNano() + "|" + id);
    }

    public static Keyset decodeKeyset(String cursor) {
        String text = decodeText(cursor);
        int bar = text.indexOf('|');
        int dot = text.indexOf('.');
        if (bar < 0 || dot < 0 || dot > bar) {
            throw invalid();
        }
        try {
            long seconds = Long.parseLong(text.substring(0, dot));
            long nanos = Long.parseLong(text.substring(dot + 1, bar));
            return new Keyset(Instant.ofEpochSecond(seconds, nanos), UUID.fromString(text.substring(bar + 1)));
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return ApiException.validation("cursor", "Cursor is not valid.");
    }
}
