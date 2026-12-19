package io.github.sukhmanaulakh18.streamcore.engine.log;

/** An append was rejected because the encoded record exceeds {@link LogConfig#maxRecordBytes()}. */
public class RecordTooLargeException extends IllegalArgumentException {
    public RecordTooLargeException(String message) {
        super(message);
    }
}
