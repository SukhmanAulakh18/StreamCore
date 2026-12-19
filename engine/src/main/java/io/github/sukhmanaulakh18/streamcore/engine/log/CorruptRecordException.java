package io.github.sukhmanaulakh18.streamcore.engine.log;

/** A stored record failed validation: bad checksum, unknown version or impossible lengths. */
public class CorruptRecordException extends RuntimeException {
    public CorruptRecordException(String message) {
        super(message);
    }
}
