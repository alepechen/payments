package com.example.payment.controller;

import com.example.payment.domain.LedgerEntry;
import com.example.payment.domain.LedgerEntryType;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.repository.LedgerEntryRepository;
import com.example.payment.repository.PaymentRepository;
import com.example.payment.dto.CreateWithdrawalRequest;
import com.example.payment.service.AccountQueryService;
import com.example.payment.service.WithdrawalService;
import com.example.payment.vendor.FakeVendorGateway;
import com.example.payment.worker.PaymentWorker;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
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
    @Autowired WithdrawalService withdrawals;
    @Autowired TransactionTemplate tx;
    @Autowired PaymentWorker worker;

    private static final Set<PaymentStatus> IN_FLIGHT =
            Set.of(PaymentStatus.PENDING, PaymentStatus.CREATED, PaymentStatus.HELD, PaymentStatus.INITIATED);

    String vendorId;

    @BeforeEach
    void setUp() {
        vendor.reset();
        drainDuePayments();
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
    void webhookAndManualReportOfTheSamePaymentGiveOneDeposit() throws Exception {
        registerManually().andExpect(status().isAccepted());
        UUID id = payments.findByVendorPaymentId(vendorId).orElseThrow().getId();

        send(payinCompleted(vendorId)).andExpect(status().isAccepted());
        registerManually().andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(id.toString()));

        assertThat(payments.findByVendorPaymentId(vendorId).orElseThrow().getId()).isEqualTo(id);
        assertThat(vendor.getCalls()).isEmpty();
    }

    @Test
    void webhookForAWithdrawalsVendorIdIsAcceptedAndIgnored() throws Exception {
        String payoutId = "payout-" + UUID.randomUUID();
        UUID withdrawal = withdrawals.create(
                new CreateWithdrawalRequest("key-" + UUID.randomUUID(), 1, "USD")).payment().getId();
        tx.executeWithoutResult(s -> {
            Payment p = payments.findById(withdrawal).orElseThrow();
            p.transitionTo(PaymentStatus.HELD);
            p.markInitiated(payoutId);
            p.transitionTo(PaymentStatus.DECLINED);            // terminal, so no worker test picks it up
        });

        send(payinCompleted(payoutId)).andExpect(status().isAccepted());

        Payment unchanged = payments.findByVendorPaymentId(payoutId).orElseThrow();
        assertThat(unchanged.getId()).isEqualTo(withdrawal);
        assertThat(unchanged.getType()).isEqualTo(PaymentType.WITHDRAWAL);
    }

    @Test
    void webhookThenWorkerTickCreditsTheDepositOnce() throws Exception {
        vendor.givenPayin(vendorId, 700, "USD");
        long before = balance();

        send(payinCompleted(vendorId)).andExpect(status().isAccepted());
        worker.tick();

        Payment deposit = payments.findByVendorPaymentId(vendorId).orElseThrow();
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(deposit.getAmount()).isEqualTo(700);
        assertThat(balance()).isEqualTo(before + 700);
        assertThat(ledger.findByPaymentId(deposit.getId()))
                .extracting(LedgerEntry::getEntryType).containsExactly(LedgerEntryType.DEPOSIT);

        worker.tick();                                  // terminal: not credited again
        assertThat(balance()).isEqualTo(before + 700);
    }

    // --- helpers ---

    /** Runs leftovers from other test classes to a terminal state, so a tick reaches our payment. */
    private void drainDuePayments() {
        for (int i = 0; i < 100 && !due().isEmpty(); i++) {
            worker.tick();
        }
        assertThat(due()).as("payments left over by other tests").isEmpty();
    }

    private List<Payment> due() {
        return payments.findTop10ByStatusInAndNextAttemptAtBeforeOrderByNextAttemptAt(IN_FLIGHT, Instant.now());
    }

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
