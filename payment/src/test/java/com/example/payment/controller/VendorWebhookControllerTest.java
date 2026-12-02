package com.example.payment.controller;

import com.example.payment.domain.LedgerEntry;
import com.example.payment.domain.LedgerEntryType;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.repository.LedgerEntryRepository;
import com.example.payment.repository.PaymentRepository;
import com.example.payment.service.AccountQueryService;
import com.example.payment.vendor.FakeVendorGateway;
import com.example.vendor.api.VendorPaths;
import com.example.vendor.api.WebhookSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Not @Transactional: the service commits for real. Unique vendor ids instead of cleanup. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(FakeVendorGateway.Config.class)
class VendorWebhookControllerTest {

    /** Same value as payment.webhook.secret in src/test/resources/application.yml. */
    private static final byte[] SECRET = "test-webhook-secret".getBytes(StandardCharsets.UTF_8);

    @Autowired MockMvc mvc;
    @Autowired FakeVendorGateway vendor;
    @Autowired PaymentRepository payments;
    @Autowired LedgerEntryRepository ledger;
    @Autowired AccountQueryService accounts;

    String vendorId;

    @BeforeEach
    void setUp() {
        vendor.reset();
        vendorId = "payin-" + UUID.randomUUID();
    }

    @Test
    void validWebhookInsertsPendingDepositWithoutCallingTheVendorOrMovingMoney() throws Exception {
        long before = balance();

        send(payinCompleted(vendorId)).andExpect(status().isAccepted());

        Payment deposit = payments.findByVendorPaymentId(vendorId).orElseThrow();
        assertThat(deposit.getType()).isEqualTo(PaymentType.DEPOSIT);
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(deposit.getAmount()).isNull();
        assertThat(ledger.findByPaymentId(deposit.getId())).isEmpty();
        assertThat(balance()).isEqualTo(before);
        assertThat(vendor.getCalls()).isEmpty();
    }

    @Test
    void tamperedBodyIsUnauthorizedAndStoresNothing() throws Exception {
        String id = "evt_" + UUID.randomUUID();
        long ts = now();
        String signature = sign(id, ts, payinCompleted(vendorId));
        String tampered = payinCompleted("payin-" + UUID.randomUUID());

        send(request(id, ts, signature, tampered)).andExpect(status().isUnauthorized());

        assertThat(payments.findByVendorPaymentId(vendorId)).isEmpty();
    }

    @Test
    void timestampMoreThanFiveMinutesOffIsUnauthorizedInBothDirections() throws Exception {
        String body = payinCompleted(vendorId);
        sendAt(now() - 6 * 60, body).andExpect(status().isUnauthorized());
        sendAt(now() + 6 * 60, body).andExpect(status().isUnauthorized());
        sendAt(Long.MIN_VALUE, body).andExpect(status().isUnauthorized());
        sendAt(Long.MAX_VALUE, body).andExpect(status().isUnauthorized());
        assertThat(payments.findByVendorPaymentId(vendorId)).isEmpty();
    }

    @Test
    void timestampWithinFiveMinutesIsAccepted() throws Exception {
        sendAt(now() - 4 * 60, payinCompleted(vendorId)).andExpect(status().isAccepted());
    }

    @Test
    void missingOrMalformedHeadersAreBadRequest() throws Exception {
        String body = payinCompleted(vendorId);
        long ts = now();
        String id = "evt_" + UUID.randomUUID();
        String signature = sign(id, ts, body);

        mvc.perform(post(VendorPaths.WEBHOOK).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(WebhookSignature.HEADER_ID, id)
                        .header(WebhookSignature.HEADER_TIMESTAMP, ts))
                .andExpect(status().isBadRequest());
        mvc.perform(request(id, ts, signature, body).header(WebhookSignature.HEADER_TIMESTAMP, "yesterday"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(VendorPaths.WEBHOOK).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        assertThat(payments.findByVendorPaymentId(vendorId)).isEmpty();
    }

    @Test
    void sameWebhookTwiceGivesOnePayment() throws Exception {
        String id = "evt_" + UUID.randomUUID();
        long ts = now();
        String body = payinCompleted(vendorId);
        String signature = sign(id, ts, body);

        send(request(id, ts, signature, body)).andExpect(status().isAccepted());
        UUID first = payments.findByVendorPaymentId(vendorId).orElseThrow().getId();
        send(request(id, ts, signature, body)).andExpect(status().isAccepted());
        send(payinCompleted(vendorId)).andExpect(status().isAccepted());   // a new delivery of the same event

        assertThat(payments.findByVendorPaymentId(vendorId).orElseThrow().getId()).isEqualTo(first);
    }

    @Test
    void unknownEventTypeIsAcceptedAndIgnored() throws Exception {
        send("""
                {"type":"payout.completed","vendorPaymentId":"%s"}""".formatted(vendorId))
                .andExpect(status().isAccepted());
        assertThat(payments.findByVendorPaymentId(vendorId)).isEmpty();
    }

    @Test
    void signedButUnusableBodyIsBadRequest() throws Exception {
        send("not json").andExpect(status().isBadRequest());
        send("""
                {"type":"payin.completed"}""").andExpect(status().isBadRequest());
    }

    @Test
    void webhookAfterManualRegistrationKeepsTheCompletedDeposit() throws Exception {
        vendor.givenPayin(vendorId, 700, "USD");
        registerManually().andExpect(status().isCreated());
        long before = balance();

        send(payinCompleted(vendorId)).andExpect(status().isAccepted());

        Payment deposit = payments.findByVendorPaymentId(vendorId).orElseThrow();
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(balance()).isEqualTo(before);
    }

    @Test
    void manualRegistrationCompletesAPendingDepositOnce() throws Exception {
        vendor.givenPayin(vendorId, 700, "USD");
        send(payinCompleted(vendorId)).andExpect(status().isAccepted());
        UUID id = payments.findByVendorPaymentId(vendorId).orElseThrow().getId();
        long before = balance();

        registerManually().andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.amount").value(700));
        registerManually().andExpect(status().isOk());

        assertThat(balance()).isEqualTo(before + 700);
        assertThat(ledger.findByPaymentId(id)).extracting(LedgerEntry::getEntryType)
                .containsExactly(LedgerEntryType.DEPOSIT);
    }

    // --- helpers ---

    private ResultActions registerManually() throws Exception {
        return mvc.perform(post("/deposits").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"vendorPaymentId":"%s"}""".formatted(vendorId)));
    }

    private static String payinCompleted(String vendorPaymentId) {
        return """
                {"type":"payin.completed","vendorPaymentId":"%s"}""".formatted(vendorPaymentId);
    }

    /** Sends {@code body} as a correctly signed, current webhook. */
    private ResultActions send(String body) throws Exception {
        return sendAt(now(), body);
    }

    private ResultActions sendAt(long ts, String body) throws Exception {
        String id = "evt_" + UUID.randomUUID();
        return mvc.perform(request(id, ts, sign(id, ts, body), body));
    }

    private ResultActions send(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request);
    }

    private static MockHttpServletRequestBuilder request(String id, long ts, String signature, String body) {
        return post(VendorPaths.WEBHOOK).contentType(MediaType.APPLICATION_JSON).content(body)
                .header(WebhookSignature.HEADER_ID, id)
                .header(WebhookSignature.HEADER_TIMESTAMP, Long.toString(ts))
                .header(WebhookSignature.HEADER_SIGNATURE, signature);
    }

    private static String sign(String id, long ts, String body) {
        return WebhookSignature.sign(SECRET, id, ts, body.getBytes(StandardCharsets.UTF_8));
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private long balance() {
        return accounts.current().getBalance();
    }
}
