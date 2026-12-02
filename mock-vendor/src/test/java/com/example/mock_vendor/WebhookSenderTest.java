package com.example.mock_vendor;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.vendor.api.VendorPaths;
import com.example.vendor.api.WebhookSignature;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** WireMock plays the payment app's webhook endpoint. */
@SpringBootTest
@AutoConfigureMockMvc
class WebhookSenderTest {

    private static final String SECRET = "test-webhook-secret";

    @RegisterExtension
    static WireMockExtension paymentApp = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void webhookConfig(DynamicPropertyRegistry registry) {
        registry.add("vendor.webhook.url", paymentApp::baseUrl);
        registry.add("vendor.webhook.secret", () -> SECRET);
    }

    @Autowired MockMvc mvc;

    @BeforeEach
    void reset() throws Exception {
        mvc.perform(post("/admin/reset"));
    }

    @Test
    void adminDepositSendsOneSignedWebhook() throws Exception {
        paymentApp.stubFor(WireMock.post(urlPathEqualTo(VendorPaths.WEBHOOK)).willReturn(aResponse().withStatus(202)));
        long before = Instant.now().getEpochSecond();

        String vendorPaymentId = createDeposit();

        List<LoggedRequest> requests = paymentApp.findAll(postRequestedFor(urlPathEqualTo(VendorPaths.WEBHOOK)));
        assertThat(requests).hasSize(1);
        LoggedRequest webhook = requests.getFirst();

        String body = webhook.getBodyAsString();
        assertThat(JsonPath.<String>read(body, "$.type")).isEqualTo("payin.completed");
        assertThat(JsonPath.<String>read(body, "$.vendorPaymentId")).isEqualTo(vendorPaymentId);
        assertThat(webhook.getHeader("Content-Type")).startsWith(MediaType.APPLICATION_JSON_VALUE);

        String id = webhook.getHeader(WebhookSignature.HEADER_ID);
        long timestamp = Long.parseLong(webhook.getHeader(WebhookSignature.HEADER_TIMESTAMP));
        assertThat(id).startsWith("evt_");
        assertThat(timestamp).isBetween(before, Instant.now().getEpochSecond());
        assertThat(WebhookSignature.verify(SECRET.getBytes(StandardCharsets.UTF_8), id, timestamp,
                webhook.getBody(), webhook.getHeader(WebhookSignature.HEADER_SIGNATURE))).isTrue();
    }

    @Test
    void failedDeliveryIsNotRetriedAndDoesNotFailTheDeposit() throws Exception {
        paymentApp.stubFor(WireMock.post(urlPathEqualTo(VendorPaths.WEBHOOK)).willReturn(serverError()));

        createDeposit();   // still 201

        paymentApp.verify(1, postRequestedFor(urlPathEqualTo(VendorPaths.WEBHOOK)));
    }

    @Test
    void eachEventHasItsOwnId() throws Exception {
        paymentApp.stubFor(WireMock.post(urlPathEqualTo(VendorPaths.WEBHOOK)).willReturn(aResponse().withStatus(202)));

        createDeposit();
        createDeposit();

        List<String> ids = paymentApp.findAll(postRequestedFor(urlPathEqualTo(VendorPaths.WEBHOOK))).stream()
                .map(r -> r.getHeader(WebhookSignature.HEADER_ID))
                .toList();
        assertThat(ids).hasSize(2).doesNotHaveDuplicates();
    }

    private String createDeposit() throws Exception {
        String response = mvc.perform(post("/admin/deposits").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount":1000,"currency":"USD"}"""))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.id");
    }
}
