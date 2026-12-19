package io.github.sukhmanaulakh18.streamcore.engine.broker;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class NamesTest {
    private static void check(Consumer<String> validator) {
        for (String ok : new String[] {"orders", "orders.v1", "a_b-c", "a".repeat(200)}) {
            assertThatCode(() -> validator.accept(ok)).doesNotThrowAnyException();
        }
        String[] bad = {null, "", ".", "..", "a/b", "a\\b", "a b", "a".repeat(201), "__internal", "ünicode"};
        for (String b : bad) {
            assertThatThrownBy(() -> validator.accept(b)).isInstanceOf(InvalidNameException.class);
        }
    }

    @Test
    void topics() {
        check(Names::validateTopic);
    }

    @Test
    void groups() {
        check(Names::validateGroup);
    }
}
