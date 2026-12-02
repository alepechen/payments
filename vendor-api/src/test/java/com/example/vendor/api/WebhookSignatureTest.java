package com.example.vendor.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhookSignatureTest {

    private static final byte[] SECRET = "test-secret".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BODY = """
            {"type":"payin.completed","vendorPaymentId":"pay_1"}""".getBytes(StandardCharsets.UTF_8);

    @Test
    void matchesAnIndependentlyComputedValue() {
        // printf 'evt_1.1700000000.{"type":"payin.completed","vendorPaymentId":"pay_1"}' \
        //   | openssl dgst -sha256 -hmac test-secret -binary | base64
        assertEquals("v1,fXzWRZsHDQlpJ1DlfkK96yjTupG8FGgMCBT0aH/OAac=",
                WebhookSignature.sign(SECRET, "evt_1", 1_700_000_000L, BODY));
    }

    @Test
    void verifiesItsOwnSignature() {
        String header = WebhookSignature.sign(SECRET, "evt_1", 1_700_000_000L, BODY);
        assertTrue(WebhookSignature.verify(SECRET, "evt_1", 1_700_000_000L, BODY, header));
    }

    @Test
    void rejectsAnyChangedInput() {
        String header = WebhookSignature.sign(SECRET, "evt_1", 1_700_000_000L, BODY);
        byte[] tampered = new String(BODY, StandardCharsets.UTF_8).replace("pay_1", "pay_2").getBytes(StandardCharsets.UTF_8);

        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1_700_000_000L, tampered, header));
        assertFalse(WebhookSignature.verify(SECRET, "evt_2", 1_700_000_000L, BODY, header));
        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1_700_000_001L, BODY, header));
        assertFalse(WebhookSignature.verify("other".getBytes(StandardCharsets.UTF_8), "evt_1", 1_700_000_000L, BODY, header));
    }

    @Test
    void rejectsMalformedHeaders() {
        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1L, BODY, null));
        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1L, BODY, ""));
        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1L, BODY, "v1,not base64!"));
        String valid = WebhookSignature.sign(SECRET, "evt_1", 1L, BODY);
        assertFalse(WebhookSignature.verify(SECRET, "evt_1", 1L, BODY, "v2," + valid.substring(3)));
    }

    @Test
    void acceptsAnyOfSeveralSignatures() {
        String current = WebhookSignature.sign(SECRET, "evt_1", 1L, BODY);
        String old = WebhookSignature.sign("old".getBytes(StandardCharsets.UTF_8), "evt_1", 1L, BODY);
        assertTrue(WebhookSignature.verify(SECRET, "evt_1", 1L, BODY, old + " " + current));
    }
}
