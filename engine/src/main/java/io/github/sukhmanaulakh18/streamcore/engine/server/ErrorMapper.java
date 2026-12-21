package io.github.sukhmanaulakh18.streamcore.engine.server;

import io.github.sukhmanaulakh18.streamcore.engine.replication.FencedLeaderEpochException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderNotAvailableException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.NotEnoughReplicasException;
import io.github.sukhmanaulakh18.streamcore.engine.replication.NotLeaderException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.BrokerOverloadedException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.InvalidNameException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.InvalidPartitionException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.PartitionUnavailableException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicExistsException;
import io.github.sukhmanaulakh18.streamcore.engine.broker.UnknownTopicException;
import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptLogException;
import io.github.sukhmanaulakh18.streamcore.engine.log.CorruptRecordException;
import io.github.sukhmanaulakh18.streamcore.engine.log.OffsetOutOfRangeException;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordTooLargeException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FrameTooLargeException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MalformedFrameException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.UnknownApiException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.UnsupportedVersionException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** Maps exceptions to wire error codes. Subclasses are checked before their superclasses. */
final class ErrorMapper {
    private ErrorMapper() {}

    static ErrorCode map(Throwable t) {
        Throwable e = unwrap(t);
        if (e instanceof NotLeaderException) return ErrorCode.NOT_LEADER;
        if (e instanceof FencedLeaderEpochException) return ErrorCode.FENCED_LEADER_EPOCH;
        if (e instanceof NotEnoughReplicasException) return ErrorCode.NOT_ENOUGH_REPLICAS;
        if (e instanceof LeaderNotAvailableException) return ErrorCode.LEADER_NOT_AVAILABLE;
        if (e instanceof UnknownTopicException) return ErrorCode.UNKNOWN_TOPIC;
        if (e instanceof InvalidPartitionException) return ErrorCode.INVALID_PARTITION;
        if (e instanceof TopicExistsException) return ErrorCode.TOPIC_EXISTS;
        if (e instanceof InvalidNameException) return ErrorCode.INVALID_NAME;
        if (e instanceof OffsetOutOfRangeException) return ErrorCode.OFFSET_OUT_OF_RANGE;
        if (e instanceof RecordTooLargeException) return ErrorCode.RECORD_TOO_LARGE;
        if (e instanceof BrokerOverloadedException) return ErrorCode.OVERLOADED;
        if (e instanceof PartitionUnavailableException) return ErrorCode.PARTITION_UNAVAILABLE;
        if (e instanceof CorruptRecordException || e instanceof CorruptLogException) return ErrorCode.CORRUPT_RECORD;
        if (e instanceof MalformedFrameException) return ErrorCode.INVALID_REQUEST;
        if (e instanceof UnknownApiException) return ErrorCode.UNKNOWN_API;
        if (e instanceof UnsupportedVersionException) return ErrorCode.UNSUPPORTED_VERSION;
        if (e instanceof FrameTooLargeException) return ErrorCode.FRAME_TOO_LARGE;
        if (e instanceof StreamCoreServer.InvalidOffset) return ErrorCode.INVALID_OFFSET;
        if (e instanceof TimeoutException) return ErrorCode.OVERLOADED;
        if (e instanceof IllegalStateException) return ErrorCode.SHUTTING_DOWN;
        if (e instanceof IllegalArgumentException) return ErrorCode.INVALID_REQUEST;
        return ErrorCode.UNKNOWN_SERVER_ERROR;
    }

    /** The text sent to clients. Internal errors never leak details. */
    static String clientMessage(Throwable t, ErrorCode code) {
        if (code == ErrorCode.UNKNOWN_SERVER_ERROR) return "internal error";
        String m = unwrap(t).getMessage();
        return m == null ? code.name() : m;
    }

    private static Throwable unwrap(Throwable t) {
        Throwable e = t;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null) {
            e = e.getCause();
        }
        return e;
    }
}
