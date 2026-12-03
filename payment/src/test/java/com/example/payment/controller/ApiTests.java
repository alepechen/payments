package com.example.payment.controller;

import com.example.payment.vendor.FakeVendorGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(FakeVendorGateway.Config.class)
class ApiTests {

    @Autowired
    MockMvc mvc;

    @Autowired
    FakeVendorGateway vendor;

    @BeforeEach
    void resetVendor() {
        vendor.reset();
    }

    static final String WITHDRAWAL = """
            {"idempotencyKey":"key-12345","amount":100,"currency":"USD"}""";

    @Test
    void createdWithdrawalCanBeFetched() throws Exception {
        String body = mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content(WITHDRAWAL.replace("key-12345", "key-" + UUID.randomUUID())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("WITHDRAWAL"))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.amount").value(100))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");

        mvc.perform(get("/withdrawals/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void replayedWithdrawalReturnsOkWithSameId() throws Exception {
        String key = "key-" + UUID.randomUUID();
        String body = WITHDRAWAL.replace("key-12345", key);
        String first = mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(first, "$.id");

        mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void sameKeyDifferentAmountIsConflict() throws Exception {
        String key = "key-" + UUID.randomUUID();
        mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content(WITHDRAWAL.replace("key-12345", key)))
                .andExpect(status().isCreated());

        mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content(WITHDRAWAL.replace("key-12345", key).replace("100", "200")))
                .andExpect(status().isConflict());
    }

    @Test
    void wrongCurrencyIsBadRequest() throws Exception {
        mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content(WITHDRAWAL.replace("USD", "EUR")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void negativeAmountIsBadRequest() throws Exception {
        mvc.perform(post("/withdrawals").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"idempotencyKey":"key-12345","amount":-5,"currency":"USD"}"""))
                .andExpect(status().isBadRequest());
    }

    @Test
    void blankVendorPaymentIdIsBadRequest() throws Exception {
        mvc.perform(post("/deposits").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"vendorPaymentId":""}"""))
                .andExpect(status().isBadRequest());
    }

    @Test
    void depositIsAcceptedAsPendingThenReplayed() throws Exception {
        String vendorId = "payin-" + UUID.randomUUID();
        String body = """
                {"vendorPaymentId":"%s"}""".formatted(vendorId);

        String first = mvc.perform(post("/deposits").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.amount").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(first, "$.id");

        mvc.perform(post("/deposits").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/deposits/" + id))
                .andExpect(jsonPath("$.id").value(id));
        assertThat(vendor.getCalls()).isEmpty();                       // the worker reads the vendor, not the API

        mvc.perform(get("/deposits/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void depositCanBeFoundByVendorPaymentId() throws Exception {
        String vendorId = "payin-" + UUID.randomUUID();
        String created = mvc.perform(post("/deposits").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"vendorPaymentId":"%s"}""".formatted(vendorId)))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(created, "$.id");

        mvc.perform(get("/deposits").param("vendorPaymentId", vendorId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void unknownDepositIsNotFound() throws Exception {
        mvc.perform(get("/deposits/" + UUID.randomUUID())).andExpect(status().isNotFound());
        mvc.perform(get("/deposits").param("vendorPaymentId", "payin-" + UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    @Test
    void unknownWithdrawalIsNotFound() throws Exception {
        mvc.perform(get("/withdrawals/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void accountShowsAvailableAsBalanceMinusHeld() throws Exception {
        String body = mvc.perform(get("/accounts/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("USD"))
                .andReturn().getResponse().getContentAsString();
        // Independent of whatever other tests left on the shared in-memory account
        long balance = ((Number) JsonPath.read(body, "$.balance")).longValue();
        long held = ((Number) JsonPath.read(body, "$.held")).longValue();
        long available = ((Number) JsonPath.read(body, "$.available")).longValue();
        org.assertj.core.api.Assertions.assertThat(available).isEqualTo(balance - held);
    }

    @Test
    void insufficientFundsMapsToUnprocessableEntity() {
        var problem = new ApiExceptionHandler()
                .insufficientFunds(new com.example.payment.exception.InsufficientFundsException(1L, 200, 100));

        org.assertj.core.api.Assertions.assertThat(problem.getStatus()).isEqualTo(422);
        org.assertj.core.api.Assertions.assertThat(problem.getDetail()).contains("requested 200", "available 100");
    }

    @Test
    void healthIsUp() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }
}
