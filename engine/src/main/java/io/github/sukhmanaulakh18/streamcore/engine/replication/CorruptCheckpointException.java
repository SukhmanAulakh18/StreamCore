package io.github.sukhmanaulakh18.streamcore.engine.replication;

import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;

/** A checkpoint file failed its magic, version, length or CRC32C check. It is never reset silently. */
public class CorruptCheckpointException extends CorruptLogException {
    public CorruptCheckpointException(String message) {
        super(message);
    }
}
