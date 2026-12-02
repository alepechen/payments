package com.example.payment.webhook;

import com.example.vendor.api.WebhookSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Checks a vendor webhook before anything reads its body: headers present, timestamp within
 * {@link #TOLERANCE} in either direction (replay protection), and a valid HMAC over the raw bytes.
 */
@Component
public class WebhookVerifier {

    private static final Logger log = LoggerFactory.getLogger(WebhookVerifier.class);
    static final Duration TOLERANCE = Duration.ofMinutes(5);

    /** Why a webhook was refused, and the status to answer with. */
    public enum Failure {
        NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "webhooks are not configured"),
        MISSING_HEADERS(HttpStatus.BAD_REQUEST, "missing webhook headers"),
        MALFORMED_TIMESTAMP(HttpStatus.BAD_REQUEST, "malformed webhook-timestamp"),
        STALE_TIMESTAMP(HttpStatus.UNAUTHORIZED, "webhook-timestamp outside the allowed window"),
        BAD_SIGNATURE(HttpStatus.UNAUTHORIZED, "invalid webhook signature");

        public final HttpStatus status;
        public final String detail;

        Failure(HttpStatus status, String detail) {
            this.status = status;
            this.detail = detail;
        }
    }

    private final byte[] secret;

    WebhookVerifier(@Value("${payment.webhook.secret:}") String secret) {
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
        if (this.secret.length == 0) {
            log.warn("payment.webhook.secret (WEBHOOK_SECRET) is empty: every webhook will be refused with 503");
        }
    }

    /** Empty when the webhook is authentic and fresh. */
    public Optional<Failure> verify(String id, String timestamp, String signature, byte[] body) {
        if (secret.length == 0) {
            return Optional.of(Failure.NOT_CONFIGURED);
        }
        if (isBlank(id) || isBlank(timestamp) || isBlank(signature) || body == null) {
            return Optional.of(Failure.MISSING_HEADERS);
        }
        long seconds;
        try {
            seconds = Long.parseLong(timestamp.strip());
        } catch (NumberFormatException e) {
            return Optional.of(Failure.MALFORMED_TIMESTAMP);
        }
        // compare against the window's ends rather than abs(now - seconds), which overflows for extreme values
        long now = Instant.now().getEpochSecond();
        if (seconds < now - TOLERANCE.toSeconds() || seconds > now + TOLERANCE.toSeconds()) {
            return Optional.of(Failure.STALE_TIMESTAMP);
        }
        if (!WebhookSignature.verify(secret, id, seconds, body, signature)) {
            return Optional.of(Failure.BAD_SIGNATURE);
        }
        return Optional.empty();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
