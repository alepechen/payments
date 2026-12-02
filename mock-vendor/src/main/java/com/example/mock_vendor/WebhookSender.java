package com.example.mock_vendor;

import com.example.vendor.api.VendorPaths;
import com.example.vendor.api.WebhookEvent;
import com.example.vendor.api.WebhookSignature;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plays the vendor's webhook delivery: one signed {@code POST /webhooks/vendor} per event, no retries.
 * A failed delivery is logged and dropped; {@code POST /deposits} on the payment app is the fallback.
 * Disabled when {@code PAYMENT_WEBHOOK_URL} is not set.
 */
@Component
class WebhookSender {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);

    private final String baseUrl;
    private final byte[] secret;
    private final JsonMapper json;
    private final Clock clock;
    private final RestClient http;

    @Autowired
    WebhookSender(@Value("${vendor.webhook.url:}") String baseUrl,
                  @Value("${vendor.webhook.secret:}") String secret,
                  JsonMapper json) {
        this(baseUrl, secret, json, Clock.systemUTC());
    }

    WebhookSender(String baseUrl, String secret, JsonMapper json, Clock clock) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
        this.json = json;
        this.clock = clock;
        if (enabled() && this.secret.length == 0) {
            throw new IllegalStateException("vendor.webhook.url is set, but vendor.webhook.secret (WEBHOOK_SECRET) is empty");
        }
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.http = RestClient.builder().requestFactory(factory).build();
        log.info(enabled() ? "webhooks go to {}" : "webhooks disabled: PAYMENT_WEBHOOK_URL not set", this.baseUrl);
    }

    boolean enabled() {
        return !baseUrl.isEmpty();
    }

    /** Sends one {@code payin.completed} event. Never throws: delivery is best effort. */
    void payinCompleted(String vendorPaymentId) {
        send(new WebhookEvent(WebhookEvent.PAYIN_COMPLETED, vendorPaymentId));
    }

    private void send(WebhookEvent event) {
        if (!enabled()) {
            return;
        }
        String id = "evt_" + UUID.randomUUID();
        try {
            // sign the exact bytes that go on the wire
            byte[] body = json.writeValueAsBytes(event);
            long timestamp = clock.instant().getEpochSecond();
            http.post()
                    .uri(baseUrl + VendorPaths.WEBHOOK)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(WebhookSignature.HEADER_ID, id)
                    .header(WebhookSignature.HEADER_TIMESTAMP, Long.toString(timestamp))
                    .header(WebhookSignature.HEADER_SIGNATURE, WebhookSignature.sign(secret, id, timestamp, body))
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("webhook {} {} for {} delivered", id, event.type(), event.vendorPaymentId());
        } catch (Exception e) {
            log.warn("webhook {} {} for {} failed, not retrying: {}", id, event.type(), event.vendorPaymentId(), e.toString());
        }
    }
}
