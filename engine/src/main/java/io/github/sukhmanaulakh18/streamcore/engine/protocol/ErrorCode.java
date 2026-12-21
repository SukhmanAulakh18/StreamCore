package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** Error codes carried in response frames. */
public enum ErrorCode {
    NONE(0, false),
    UNKNOWN_SERVER_ERROR(1, false),
    INVALID_REQUEST(2, false),
    UNSUPPORTED_VERSION(3, false),
    UNKNOWN_API(4, false),
    UNKNOWN_TOPIC(5, false),
    INVALID_PARTITION(6, false),
    TOPIC_EXISTS(7, false),
    INVALID_NAME(8, false),
    OFFSET_OUT_OF_RANGE(9, false),
    RECORD_TOO_LARGE(10, false),
    OVERLOADED(11, true),
    PARTITION_UNAVAILABLE(12, false),
    CORRUPT_RECORD(13, false),
    INVALID_OFFSET(14, false),
    SHUTTING_DOWN(15, true),
    FRAME_TOO_LARGE(16, false),
    NOT_LEADER(17, false),
    FENCED_LEADER_EPOCH(18, false),
    NOT_ENOUGH_REPLICAS(19, true),
    LEADER_NOT_AVAILABLE(20, true);

    private final short code;
    private final boolean retriable;

    ErrorCode(int code, boolean retriable) {
        this.code = (short) code;
        this.retriable = retriable;
    }

    public short code() {
        return code;
    }

    public boolean retriable() {
        return retriable;
    }

    /** Returns the error for a wire code; unknown codes map to UNKNOWN_SERVER_ERROR. */
    public static ErrorCode fromCode(short code) {
        for (ErrorCode e : values()) {
            if (e.code == code) {
                return e;
            }
        }
        return UNKNOWN_SERVER_ERROR;
    }
}
