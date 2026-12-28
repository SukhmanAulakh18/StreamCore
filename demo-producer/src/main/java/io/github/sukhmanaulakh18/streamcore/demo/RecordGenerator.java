package io.github.sukhmanaulakh18.streamcore.demo;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Builds the demo records. Everything is derived from the seeded {@link Random} and counters (no wall clock), so the
 * same seed always yields the same sequence. Not thread-safe: use one instance per thread.
 */
public final class RecordGenerator {

    public static final String ORDERS = "orders";
    public static final String PAYMENTS = "payments";
    public static final String CUSTOMER_EVENTS = "customer-events";

    /** Orders that "failed", as a Spring Kafka dead letter publisher would write them. */
    public static final String ORDERS_DLQ = "orders.dlq";

    public static final String XSS_NAME = "<img src=x onerror=alert(1)><script>alert(2)</script>";

    /** A record to send. Headers keep insertion order. */
    public record Rec(String topic, String key, byte[] value, Map<String, String> headers) {}

    private static final Instant EPOCH = Instant.parse("2026-01-01T00:00:00Z");
    private static final String[] STATUSES = {"PLACED", "PAID", "PACKED", "SHIPPED", "CANCELLED"};

    private final Random rnd;
    private long orderSeq;
    private long paymentSeq;
    private long eventSeq;
    private long failureSeq;

    public RecordGenerator(long seed) {
        this.rnd = new Random(seed);
    }

    public Rec next(String topic) {
        String key;
        String json;
        switch (topic) {
            case ORDERS -> {
                long n = ++orderSeq;
                key = "order-" + n;
                json = order(n);
            }
            case PAYMENTS -> {
                long n = ++paymentSeq;
                key = "order-" + (1 + rnd.nextLong(Math.max(1, orderSeq)));
                json = payment(n, key);
            }
            case CUSTOMER_EVENTS -> {
                long n = ++eventSeq;
                key = "customer-" + (1 + rnd.nextInt(500));
                json = customerEvent(n, key, pick("signup", "login", "login", "login", "profile-update"),
                        "Customer " + key.substring(9));
            }
            default -> throw new IllegalArgumentException("Unknown topic " + topic);
        }
        return new Rec(topic, key, value(json), headers());
    }

    /** The record that exercises the console's XSS handling: a display name made of markup. */
    public Rec xssEvent() {
        long n = ++eventSeq;
        String key = "customer-" + (1 + rnd.nextInt(500));
        return new Rec(CUSTOMER_EVENTS, key,
                customerEvent(n, key, "profile-update", XSS_NAME).getBytes(StandardCharsets.UTF_8), headers());
    }

    /**
     * An invented failed order with the standard dead letter headers. The address and number are fake (example.com,
     * 555-01xx) and there so that the masking of failure reasons can be seen. Draws nothing from the random source, so
     * the other records stay as they are for a seed.
     */
    public Rec failedOrder() {
        long n = ++failureSeq;
        String json = "{\"orderId\":\"order-" + n + "\",\"status\":\"PLACED\",\"customer\":{\"id\":\"customer-" + n
                + "\",\"email\":\"customer" + n + "@example.com\"}}";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("kafka_dlt-exception-fqcn", "com.example.shop.PaymentDeclinedException");
        headers.put("kafka_dlt-exception-message",
                "Card declined for customer" + n + "@example.com, phone +1 415 555 0134");
        headers.put("kafka_dlt-original-topic", ORDERS);
        headers.put("kafka_dlt-original-partition", "0");
        headers.put("kafka_dlt-original-offset", Long.toString(n));
        return new Rec(ORDERS_DLQ, "order-" + n, json.getBytes(StandardCharsets.UTF_8), headers);
    }

    private String order(long n) {
        int items = 1 + rnd.nextInt(3);
        StringBuilder sb = new StringBuilder("[");
        long cents = 0;
        for (int i = 0; i < items; i++) {
            int qty = 1 + rnd.nextInt(4);
            long price = 500 + rnd.nextInt(9500);
            cents += qty * price;
            sb.append(i == 0 ? "" : ",").append("{\"sku\":\"SKU-").append(100 + rnd.nextInt(900))
                    .append("\",\"qty\":").append(qty).append(",\"price\":").append(money(price)).append('}');
        }
        sb.append(']');
        int customer = 1 + rnd.nextInt(500);
        return "{\"orderId\":\"order-" + n + "\",\"status\":\"" + STATUSES[rnd.nextInt(STATUSES.length)]
                + "\",\"total\":" + money(cents) + ",\"currency\":\"USD\",\"items\":" + sb
                + ",\"customer\":{\"id\":\"customer-" + customer + "\",\"email\":\"customer" + customer
                + "@example.com\"},\"createdAt\":\"" + EPOCH.plusSeconds(n) + "\"}";
    }

    private String payment(long n, String orderId) {
        return "{\"paymentId\":\"pay-" + n + "\",\"orderId\":\"" + orderId + "\",\"amount\":"
                + money(500 + rnd.nextInt(50000)) + ",\"currency\":\"USD\",\"method\":\"card\","
                + "\"cardNumber\":\"4111111111111111\",\"cvv\":\"" + (100 + rnd.nextInt(900))
                + "\",\"status\":\"" + pick("AUTHORIZED", "CAPTURED", "DECLINED") + "\",\"createdAt\":\""
                + EPOCH.plusSeconds(n) + "\"}";
    }

    private String customerEvent(long n, String customerId, String type, String displayName) {
        StringBuilder sb = new StringBuilder("{\"eventId\":\"evt-").append(n).append("\",\"type\":\"").append(type)
                .append("\",\"customerId\":\"").append(customerId).append("\",\"email\":\"")
                .append(customerId).append("@example.com\",\"displayName\":\"").append(escape(displayName))
                .append('"');
        if (type.equals("signup")) {
            sb.append(",\"password\":\"hunter2-").append(rnd.nextInt(10000)).append("\",\"apiKey\":\"sk_test_")
                    .append(Long.toHexString(rnd.nextLong())).append('"');
        }
        return sb.append(",\"at\":\"").append(EPOCH.plusSeconds(n)).append("\"}").toString();
    }

    /** About 1 in 200 values is plain text and 1 in 500 is binary; the rest are the JSON given. */
    private byte[] value(String json) {
        if (rnd.nextInt(200) == 0) {
            return "manual correction applied by support".getBytes(StandardCharsets.UTF_8);
        }
        if (rnd.nextInt(500) == 0) {
            byte[] bytes = new byte[16 + rnd.nextInt(48)];
            rnd.nextBytes(bytes);
            bytes[0] = (byte) 0xff; // never valid UTF-8
            return bytes;
        }
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        if (rnd.nextInt(10) != 0) {
            h.put("x-trace-id", Long.toHexString(rnd.nextLong()));
        }
        if (rnd.nextInt(10) == 0) {
            h.put("authorization", "Bearer demo-" + Long.toHexString(rnd.nextLong()));
        }
        return h;
    }

    private String pick(String... options) {
        return options[rnd.nextInt(options.length)];
    }

    private static String money(long cents) {
        return cents / 100 + "." + String.format("%02d", cents % 100);
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
