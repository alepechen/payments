package com.example.payment.controller;

import com.example.payment.dto.CreateResult;
import com.example.payment.exception.InvalidDepositException;
import com.example.payment.service.DepositService;
import com.example.payment.webhook.WebhookVerifier;
import com.example.vendor.api.VendorPaths;
import com.example.vendor.api.WebhookEvent;
import com.example.vendor.api.WebhookSignature;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

/**
 * Vendor webhook: verify, insert a PENDING deposit, ack with 202. No business logic and no vendor call here:
 * a vendor call would share the rate limiter and circuit breaker, so a burst of webhooks would get throttled.
 * The body is only parsed after the signature over its raw bytes checks out, and is never trusted for amounts.
 */
@RestController
class VendorWebhookController {

    private static final Logger log = LoggerFactory.getLogger(VendorWebhookController.class);

    private final WebhookVerifier verifier;
    private final DepositService deposits;
    private final JsonMapper json;

    VendorWebhookController(WebhookVerifier verifier, DepositService deposits, JsonMapper json) {
        this.verifier = verifier;
        this.deposits = deposits;
        this.json = json;
    }

    @PostMapping(VendorPaths.WEBHOOK)
    ResponseEntity<ProblemDetail> receive(
            @RequestHeader(name = WebhookSignature.HEADER_ID, required = false) String id,
            @RequestHeader(name = WebhookSignature.HEADER_TIMESTAMP, required = false) String timestamp,
            @RequestHeader(name = WebhookSignature.HEADER_SIGNATURE, required = false) String signature,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest request) {

        Optional<WebhookVerifier.Failure> failure = verifier.verify(id, timestamp, signature, body);
        if (failure.isPresent()) {
            WebhookVerifier.Failure f = failure.get();
            log.warn("webhook {} refused from {}: {}", id, request.getRemoteAddr(), f.detail);
            return problem(f.status, f.detail);
        }

        WebhookEvent event;
        try {
            event = json.readValue(body, WebhookEvent.class);
        } catch (JacksonException e) {
            log.warn("webhook {} from {} has a valid signature but an unreadable body: {}",
                    id, request.getRemoteAddr(), e.getOriginalMessage());
            return problem(HttpStatus.BAD_REQUEST, "unreadable webhook body");
        }

        if (!WebhookEvent.PAYIN_COMPLETED.equals(event.type())) {
            log.info("webhook {} of type {} ignored", id, event.type());
            return ResponseEntity.accepted().build();
        }
        if (event.vendorPaymentId() == null || event.vendorPaymentId().isBlank()) {
            log.warn("webhook {} from {} has no vendorPaymentId", id, request.getRemoteAddr());
            return problem(HttpStatus.BAD_REQUEST, "vendorPaymentId is required");
        }

        CreateResult result;
        try {
            result = deposits.registerPending(event.vendorPaymentId());
        } catch (InvalidDepositException e) {
            log.warn("webhook {} ignored: {}", id, e.getMessage());                    // e.g. a payout's id
            return ResponseEntity.accepted().build();
        }
        log.info("webhook {} {} for {}: payment={} {}", id, event.type(), event.vendorPaymentId(),
                result.payment().getId(), result.created() ? "created" : "duplicate");
        return ResponseEntity.accepted().build();
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail));
    }
}
