package com.example.vendor.api;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Webhook signing, following the Standard Webhooks spec:
 * {@code webhook-signature: v1,<base64(HMAC-SHA256(secret, id + "." + timestamp + "." + rawBody))>}.
 * The sender signs the exact bytes it sends; the receiver verifies the exact bytes it received, before parsing.
 */
public final class WebhookSignature {

    public static final String HEADER_ID = "webhook-id";
    public static final String HEADER_TIMESTAMP = "webhook-timestamp";
    public static final String HEADER_SIGNATURE = "webhook-signature";

    private static final String VERSION_PREFIX = "v1,";
    private static final String ALGORITHM = "HmacSHA256";

    private WebhookSignature() {}

    /** Returns the full header value, {@code v1,<base64>}. */
    public static String sign(byte[] secret, String id, long timestampSeconds, byte[] body) {
        return VERSION_PREFIX + Base64.getEncoder().encodeToString(hmac(secret, id, timestampSeconds, body));
    }

    /**
     * Constant-time check of a {@code webhook-signature} header value. The header may hold several
     * space-separated signatures (secret rotation); any valid {@code v1} one is accepted.
     */
    public static boolean verify(byte[] secret, String id, long timestampSeconds, byte[] body, String header) {
        if (header == null) {
            return false;
        }
        byte[] expected = hmac(secret, id, timestampSeconds, body);
        boolean valid = false;
        for (String candidate : header.trim().split(" +")) {
            if (!candidate.startsWith(VERSION_PREFIX)) {
                continue;
            }
            byte[] actual;
            try {
                actual = Base64.getDecoder().decode(candidate.substring(VERSION_PREFIX.length()));
            } catch (IllegalArgumentException e) {
                continue;
            }
            valid |= MessageDigest.isEqual(expected, actual);
        }
        return valid;
    }

    private static byte[] hmac(byte[] secret, String id, long timestampSeconds, byte[] body) {
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException("webhook secret must not be empty");
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            mac.update((id + "." + timestampSeconds + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 not available", e);
        }
    }
}
