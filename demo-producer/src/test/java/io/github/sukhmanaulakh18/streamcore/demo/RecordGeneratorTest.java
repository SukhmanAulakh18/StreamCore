package io.github.sukhmanaulakh18.streamcore.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RecordGeneratorTest {

    private static String text(RecordGenerator.Rec r) {
        return new String(r.value(), StandardCharsets.UTF_8);
    }

    private static List<RecordGenerator.Rec> many(RecordGenerator gen, String topic, int n) {
        List<RecordGenerator.Rec> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(gen.next(topic));
        }
        return out;
    }

    private static boolean isJson(RecordGenerator.Rec r) {
        return text(r).startsWith("{") && r.value()[0] != (byte) 0xff;
    }

    @Test
    void sameSeedGivesSameRecords() {
        var a = many(new RecordGenerator(7), RecordGenerator.ORDERS, 50);
        var b = many(new RecordGenerator(7), RecordGenerator.ORDERS, 50);
        for (int i = 0; i < a.size(); i++) {
            assertThat(a.get(i).key()).isEqualTo(b.get(i).key());
            assertThat(a.get(i).value()).isEqualTo(b.get(i).value());
            assertThat(a.get(i).headers()).isEqualTo(b.get(i).headers());
        }
        var c = many(new RecordGenerator(8), RecordGenerator.ORDERS, 50);
        assertThat(c.get(10).value()).isNotEqualTo(a.get(10).value());
    }

    @Test
    void ordersHaveRequiredFieldsAndSequentialKeys() {
        var recs = many(new RecordGenerator(1), RecordGenerator.ORDERS, 20);
        for (int i = 0; i < recs.size(); i++) {
            assertThat(recs.get(i).key()).isEqualTo("order-" + (i + 1));
            if (isJson(recs.get(i))) {
                assertThat(text(recs.get(i))).contains("\"status\":", "\"total\":", "\"items\":[",
                        "\"customer\":{\"id\":\"customer-", "\"email\":");
            }
        }
    }

    @Test
    void paymentsCarryFakeCardData() {
        var gen = new RecordGenerator(1);
        many(gen, RecordGenerator.ORDERS, 10);
        var jsonPayments = many(gen, RecordGenerator.PAYMENTS, 100).stream().filter(RecordGeneratorTest::isJson).toList();
        assertThat(jsonPayments).isNotEmpty().allSatisfy(r -> {
            assertThat(text(r)).contains("\"cardNumber\":\"4111111111111111\"", "\"cvv\":\"");
            assertThat(r.key()).startsWith("order-");
        });
    }

    @Test
    void signupsCarryPasswordAndApiKey() {
        var signups = many(new RecordGenerator(3), RecordGenerator.CUSTOMER_EVENTS, 300).stream()
                .filter(RecordGeneratorTest::isJson).filter(r -> text(r).contains("\"type\":\"signup\"")).toList();
        assertThat(signups).isNotEmpty().allSatisfy(r -> assertThat(text(r)).contains("\"password\":\"", "\"apiKey\":\""));
    }

    @Test
    void failedOrdersCarryDeadLetterHeadersWithFakePersonalDataAndLeaveTheSeededSequenceAlone() {
        var gen = new RecordGenerator(1);
        var rec = gen.failedOrder();

        assertThat(rec.topic()).isEqualTo("orders.dlq");
        assertThat(rec.headers())
                .containsEntry("kafka_dlt-exception-fqcn", "com.example.shop.PaymentDeclinedException")
                .containsEntry("kafka_dlt-original-topic", "orders")
                .containsEntry("kafka_dlt-exception-message",
                        "Card declined for customer1@example.com, phone +1 415 555 0134");
        assertThat(gen.next(RecordGenerator.ORDERS).value())
                .isEqualTo(new RecordGenerator(1).next(RecordGenerator.ORDERS).value());
    }

    @Test
    void xssEventCarriesTheMarkupInDisplayName() {
        var rec = new RecordGenerator(1).xssEvent();
        assertThat(rec.topic()).isEqualTo(RecordGenerator.CUSTOMER_EVENTS);
        assertThat(text(rec)).contains("\"displayName\":\"" + RecordGenerator.XSS_NAME + "\"");
    }

    @Test
    void mixesInPlainTextBinaryAndHeaders() {
        var recs = many(new RecordGenerator(5), RecordGenerator.PAYMENTS, 5000);
        assertThat(recs).anyMatch(r -> text(r).startsWith("manual correction"));
        assertThat(recs).anyMatch(r -> r.value()[0] == (byte) 0xff);
        long traced = recs.stream().filter(r -> r.headers().containsKey("x-trace-id")).count();
        assertThat(traced).isGreaterThan(4000).isLessThan(5000);
        assertThat(recs).anyMatch(r -> r.headers().containsKey("authorization"));
    }
}
