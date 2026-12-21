package io.github.sukhmanaulakh18.streamcore.engine.server;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ErrorMapperTest {
    @Test
    void mapsEveryKnownException() {
        assertThat(ErrorMapper.map(new UnknownTopicException("x"))).isEqualTo(ErrorCode.UNKNOWN_TOPIC);
        assertThat(ErrorMapper.map(new InvalidPartitionException("x"))).isEqualTo(ErrorCode.INVALID_PARTITION);
        assertThat(ErrorMapper.map(new TopicExistsException("x"))).isEqualTo(ErrorCode.TOPIC_EXISTS);
        assertThat(ErrorMapper.map(new InvalidNameException("x"))).isEqualTo(ErrorCode.INVALID_NAME);
        assertThat(ErrorMapper.map(new OffsetOutOfRangeException("x"))).isEqualTo(ErrorCode.OFFSET_OUT_OF_RANGE);
        assertThat(ErrorMapper.map(new RecordTooLargeException("x"))).isEqualTo(ErrorCode.RECORD_TOO_LARGE);
        assertThat(ErrorMapper.map(new BrokerOverloadedException("t-0"))).isEqualTo(ErrorCode.OVERLOADED);
        assertThat(ErrorMapper.map(new PartitionUnavailableException("t-0", new IOException())))
                .isEqualTo(ErrorCode.PARTITION_UNAVAILABLE);
        assertThat(ErrorMapper.map(new CorruptRecordException("x"))).isEqualTo(ErrorCode.CORRUPT_RECORD);
        assertThat(ErrorMapper.map(new CorruptLogException("x"))).isEqualTo(ErrorCode.CORRUPT_RECORD);
        assertThat(ErrorMapper.map(new MalformedFrameException("x"))).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(ErrorMapper.map(new UnknownApiException((short) 99, 1))).isEqualTo(ErrorCode.UNKNOWN_API);
        assertThat(ErrorMapper.map(new UnsupportedVersionException((short) 2, 1)))
                .isEqualTo(ErrorCode.UNSUPPORTED_VERSION);
        assertThat(ErrorMapper.map(new FrameTooLargeException("x"))).isEqualTo(ErrorCode.FRAME_TOO_LARGE);
        assertThat(ErrorMapper.map(new TimeoutException())).isEqualTo(ErrorCode.OVERLOADED);
        assertThat(ErrorMapper.map(new IllegalStateException("closed"))).isEqualTo(ErrorCode.SHUTTING_DOWN);
        assertThat(ErrorMapper.map(new IllegalArgumentException("x"))).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(ErrorMapper.map(new io.github.sukhmanaulakh18.streamcore.engine.replication.NotLeaderException("x")))
                .isEqualTo(ErrorCode.NOT_LEADER);
        assertThat(ErrorMapper.map(new io.github.sukhmanaulakh18.streamcore.engine.replication.FencedLeaderEpochException("x")))
                .isEqualTo(ErrorCode.FENCED_LEADER_EPOCH);
        assertThat(ErrorMapper.map(new io.github.sukhmanaulakh18.streamcore.engine.replication.NotEnoughReplicasException("x")))
                .isEqualTo(ErrorCode.NOT_ENOUGH_REPLICAS);
        assertThat(ErrorMapper.map(new io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderNotAvailableException("x")))
                .isEqualTo(ErrorCode.LEADER_NOT_AVAILABLE);
        assertThat(ErrorMapper.map(new RuntimeException("x"))).isEqualTo(ErrorCode.UNKNOWN_SERVER_ERROR);
        assertThat(ErrorMapper.map(new IOException("x"))).isEqualTo(ErrorCode.UNKNOWN_SERVER_ERROR);
    }

    @Test
    void unwrapsCompletionAndExecutionExceptions() {
        assertThat(ErrorMapper.map(new CompletionException(new BrokerOverloadedException("t-0"))))
                .isEqualTo(ErrorCode.OVERLOADED);
        assertThat(ErrorMapper.map(new ExecutionException(new PartitionUnavailableException("t-0", null))))
                .isEqualTo(ErrorCode.PARTITION_UNAVAILABLE);
        assertThat(ErrorMapper.map(new CompletionException(new ExecutionException(new UnknownTopicException("x")))))
                .isEqualTo(ErrorCode.UNKNOWN_TOPIC);
    }

    @Test
    void subclassesAreCheckedBeforeIllegalArgumentException() {
        IllegalArgumentException tooLarge = new RecordTooLargeException("x");
        IllegalArgumentException badName = new InvalidNameException("x");
        IllegalArgumentException badPartition = new InvalidPartitionException("x");
        assertThat(ErrorMapper.map(tooLarge)).isEqualTo(ErrorCode.RECORD_TOO_LARGE);
        assertThat(ErrorMapper.map(badName)).isEqualTo(ErrorCode.INVALID_NAME);
        assertThat(ErrorMapper.map(badPartition)).isEqualTo(ErrorCode.INVALID_PARTITION);
    }

    @Test
    void clientMessageHidesInternalDetails() {
        RuntimeException secret = new RuntimeException("/var/data/secret/path failed");
        assertThat(ErrorMapper.clientMessage(secret, ErrorCode.UNKNOWN_SERVER_ERROR)).isEqualTo("internal error");
        assertThat(ErrorMapper.clientMessage(new CompletionException(secret), ErrorCode.UNKNOWN_SERVER_ERROR))
                .isEqualTo("internal error");
        assertThat(ErrorMapper.clientMessage(new UnknownTopicException("unknown topic: x"), ErrorCode.UNKNOWN_TOPIC))
                .isEqualTo("unknown topic: x");
    }
}
