package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** API identifiers of wire protocol v2. */
public enum ApiKey {
    HEALTH(0), METADATA(1), CREATE_TOPIC(2), PRODUCE(3), FETCH(4), COMMIT_OFFSET(5), FETCH_OFFSET(6),
    REPLICA_FETCH(7), OFFSET_FOR_LEADER_EPOCH(8);

    private final short code;

    ApiKey(int code) {
        this.code = (short) code;
    }

    public short code() {
        return code;
    }

    /** Returns the api for a wire code, or null if unknown. */
    public static ApiKey fromCode(short code) {
        for (ApiKey k : values()) {
            if (k.code == code) {
                return k;
            }
        }
        return null;
    }
}
