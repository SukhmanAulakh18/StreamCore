# ADR-0034: Personal data is masked by value as well as by field name

Status: Accepted

## Context

Redaction matched whole field names only. A walkthrough found an email address and a phone number readable in a dead
letter queue's failure reason and headers, and in fields named `mobileNumber` and `note`.

## Decision

All record content becomes text in one class (`PayloadDecoder`), which every path that shows it goes through: event
browsing, the DLQ views and event drawer, replay samples and content filters.

1. **Names.** Compared in lower case without separators. Besides the configured whole names, a name is redacted when it
   contains `email`, `phone`, `mobile`, `address`, `password`, `secret`, `token`, `creditcard`, `debitcard` or
   `cardnumber`, or has `ssn`, `card` or `iban` as a whole word (`userSSN`, `payment-card`). The short three are not
   substring matches: that would hide `className` and `discardReason`.
2. **Values.** In every text (keys, values, header values, DLQ fields, JSON field names) email addresses become
   `[email]`, phone numbers `[phone]` and payment card numbers `[card]`. Only the match is replaced.
   - A phone number needs a leading `+` (7 to 15 digits), the North American 3-3-4 shape, or a leading `0` in spaced or
     dotted groups (at least 9 digits). A bare run of digits is never one, so IDs, timestamps and amounts stay.
   - A card number has 13 to 19 digits, starts with 2 to 6, passes the Luhn check, and is unbroken or grouped as cards
     are printed. A JSON integer that qualifies is masked too.
3. Bytes that are not UTF-8 are shown as `[REDACTED]`, not base64, when an address, phone or card number is found in them.
4. Masking is the same for every role. `payloadMinRole` still decides who sees content at all (ADR-0026).
5. Replay copies the original bytes to the target topic: masking is about what people and programs read from
   StreamCore, and a replay that rewrote records would break them.

## Consequences

- Pattern masking is best effort: names, postal addresses in free text, national formats without a `+` or a leading `0`,
  obfuscated or encoded values and Avro or Protobuf strings that are valid UTF-8 pass partly or wholly.
- False positives are possible: a digit group that looks like a phone number is hidden, and a name such as
  `tokenCount` or `emailVerified` is redacted.
- A content filter no longer matches what is masked, including in a replay planned before the upgrade.
