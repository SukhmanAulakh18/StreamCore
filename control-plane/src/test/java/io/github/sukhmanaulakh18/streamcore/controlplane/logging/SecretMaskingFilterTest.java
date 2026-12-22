package io.github.sukhmanaulakh18.streamcore.controlplane.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class SecretMaskingFilterTest {

    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        SecretMaskingFilter.install();
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void detach() {
        root.detachAppender(appender);
    }

    private List<String> lines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void masksAWholeAccessTokenButKeepsItsDisplayPrefix() {
        LoggerFactory.getLogger("test.masking").warn("bad header Bearer sct_{}", "A".repeat(43));
        LoggerFactory.getLogger("test.masking").info("token sct_abcd1234 revoked");
        String all = String.join("\n", lines());
        assertThat(all).doesNotContain("A".repeat(20)).contains("sct_***").contains("sct_abcd1234");
    }

    @Test
    void masksKnownSecretKeysInAnyMessage() {
        var log = LoggerFactory.getLogger("test.masking");
        log.info("config sasl.jaas.config = org.apache.kafka.common.security.scram.ScramLoginModule required username=\"u\" password=\"p\\\"w\";");
        log.info("ssl.key.password = {} and ssl.keystore.key = [KEYDATA]", "kp-secret");
        log.warn("login failed password=hunter2, user=alice");
        log.error("pem -----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkq\n-----END PRIVATE KEY----- done");
        log.info("nothing secret here {}", 42);
        String all = String.join("\n", lines());
        assertThat(all).doesNotContain("hunter2").doesNotContain("kp-secret").doesNotContain("KEYDATA")
                .doesNotContain("MIIEvQIBADANBgkq").doesNotContain("p\\\"w").contains("***").contains("user=alice")
                .contains("nothing secret here 42");
        assertThat(lines()).hasSize(5);
        assertThat(appender.list.get(0).getLevel().toString()).isEqualTo("INFO");
        assertThat(appender.list.get(2).getLevel().toString()).isEqualTo("WARN");
    }

    @Test
    void kafkaConfigDumpLoggersAreSilenced() {
        for (String name : List.of("org.apache.kafka.clients.admin.AdminClientConfig",
                "org.apache.kafka.clients.consumer.ConsumerConfig", "org.apache.kafka.common.config.AbstractConfig")) {
            assertThat(((Logger) LoggerFactory.getLogger(name)).getLevel().toString()).isEqualTo("WARN");
        }
    }
}
