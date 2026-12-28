package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Value-pattern masking and name matching (ADR-0034, T-35). */
class ValueMaskerTest {

    private final PayloadDecoder decoder = new PayloadDecoder(4096, List.of("authorization", "pin"));

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Card declined for jane.doe@example.com phone +1 415 555 0134 | Card declined for [email] phone [phone]",
        "mail JOHN_o+tag@mail.co.uk. | mail [email].",
        "<anna@example.org>, bob@example.org | <[email]>, [email]",
        "call +14155550134 | call [phone]",
        "call +44 (0)20 7946 0958 now | call [phone] now",
        "call +91-98765-43210 | call [phone]",
        "call (415) 555-0134 | call [phone]",
        "call 415-555-0134. | call [phone].",
        "call 1 415.555.0134 | call [phone]",
        "call 020 7946 0958 | call [phone]",
        "tel:01.23.45.67.89 | tel:[phone]",
        "tel:+4930123456 | tel:[phone]",
        "+1 415 555 0134 1700000000 | [phone] 1700000000",
        "card 4111111111111111 refused | card [card] refused",
        "card 5555 5555 5555 4444. | card [card].",
        "amex 3782-822463-10005 | amex [card]",
    })
    void masksOnlyThePersonalPart(String in, String expected) {
        assertThat(ValueMasker.mask(in)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "order-1234567890", "orderId 9876543210", "4155550134", "pay-4155550134",
        "1767225600", "1767225600000", "1767225600000000000",
        "2026-01-01T00:00:00Z", "2026-01-01 12:30:45.123+01:00", "2026-01-01T00:00:00+0100", "01.01.2026",
        "amount 1234567.89", "total 100 200 3000", "offset +12345", "10.20.30.40", "0.4111111111111111",
        "3f2b8c1e-9a4d-4f6b-8c2e-415555013400", "41111111-1111-4111-8111-111111111111",
        "00000000-0000-0000-0000-000000000000",
        // Passes Luhn but starts like no card; starts like a card but fails Luhn.
        "1234567812345670", "4111111111111112",
        "SKU-123", "v1.2.3", "@Component", "user@localhost",
    })
    void leavesIdentifiersTimestampsAndAmountsAlone(String text) {
        assertThat(ValueMasker.mask(text)).isEqualTo(text);
    }

    @Test
    void masksJsonValuesFieldNamesAndCardNumbersButKeepsOtherNumbers() {
        Payload p = decode("{\"note\":\"mail a@b.test or +1 415 555 0134\",\"a@b.test\":1,\"c@d.test\":2,"
                + "\"ref\":4111111111111111,\"createdAtNanos\":1767225600000000000,\"qty\":[4155550134]}");

        assertThat(p.text()).isEqualTo("{\"note\":\"mail [email] or [phone]\",\"[email]\":1,\"[email] 2\":2,"
                + "\"ref\":\"[card]\",\"createdAtNanos\":1767225600000000000,\"qty\":[4155550134]}");
        assertThat(p.redacted()).isTrue();
    }

    @Test
    void masksBeforeTruncatingAndInTheTextFiltersSee() {
        var d = new PayloadDecoder(12, List.of()).decode("to jane@example.com".getBytes(UTF_8), true);

        assertThat(d.payload().text()).isEqualTo("to [email]");
        assertThat(d.searchText()).isEqualTo("to [email]");
        assertThat(d.payload().redacted()).isTrue();
    }

    @Test
    void bytesThatAreNotUtf8AreHiddenWholeWhenTheyHoldPersonalData() {
        Payload hidden = decode("José jane@example.com".getBytes(ISO_8859_1));
        Payload binary = decode(new byte[] {(byte) 0xff, 0, 1, 2});

        assertThat(hidden.text()).isEqualTo("[REDACTED]");
        assertThat(hidden.encoding()).isEqualTo("utf8");
        assertThat(binary.encoding()).isEqualTo("base64");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "mobileNumber", "MobileNo", "customer_email", "E-Mail", "contact.phone", "billingAddress", "ipaddress",
        "userSSN", "ssn", "creditCard", "card", "cards", "card_number", "payment-card", "IBAN", "payerIban",
        "newPassword", "client_secret", "authToken", "PIN", "Authorization",
    })
    void redactsByName(String name) {
        assertThat(decoder.isDenied(name)).isTrue();
    }

    /** The demo data's field names, and names that only happen to contain a short token. */
    @ParameterizedTest
    @ValueSource(strings = {
        "orderId", "status", "total", "currency", "items", "sku", "qty", "price", "customer", "id", "createdAt",
        "paymentId", "amount", "method", "eventId", "type", "customerId", "name", "at", "className", "businessName",
        "discardReason", "scorecard", "cardinality", "shipping", "pinned", "user-name",
    })
    void keepsHarmlessNames(String name) {
        assertThat(decoder.isDenied(name)).isFalse();
    }

    @Test
    void staysFastOnHostileText() {
        for (String unit : List.of("1 ", "+1 ", "a", "a@", "a.", "0 1 ", "4111 ", "+(1)")) {
            String text = unit.repeat(1_000_000 / unit.length()) + "@";
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                ValueMasker.mask(text);
            });
        }
    }

    private Payload decode(String text) {
        return decode(text.getBytes(UTF_8));
    }

    private Payload decode(byte[] bytes) {
        return decoder.decode(bytes, false).payload();
    }
}
