package com.example.payment.controller;

import com.example.payment.dto.CreateResult;
import com.example.payment.dto.PaymentResponse;
import com.example.payment.dto.RegisterDepositRequest;
import com.example.payment.service.DepositService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

/**
 * Manual fallback for a lost webhook: same logic as the webhook, minus the signature (single-user app).
 * Records a PENDING deposit and answers 202, new or repeat; the worker credits it, and the client polls
 * {@code GET /deposits/{id}}, or {@code GET /deposits?vendorPaymentId=...} if it only knows the vendor id.
 */
@RestController
@RequestMapping("/deposits")
class DepositController {

    private final DepositService deposits;

    DepositController(DepositService deposits) {
        this.deposits = deposits;
    }

    @PostMapping
    ResponseEntity<PaymentResponse> register(@Valid @RequestBody RegisterDepositRequest req) {
        CreateResult result = deposits.registerPending(req.vendorPaymentId());
        PaymentResponse body = PaymentResponse.from(result.payment());
        return ResponseEntity.accepted().location(URI.create("/deposits/" + body.id())).body(body);
    }

    @GetMapping("/{id}")
    PaymentResponse get(@PathVariable UUID id) {
        return PaymentResponse.from(deposits.get(id));
    }

    @GetMapping(params = "vendorPaymentId")
    PaymentResponse getByVendorPaymentId(@RequestParam String vendorPaymentId) {
        return PaymentResponse.from(deposits.getByVendorPaymentId(vendorPaymentId));
    }
}
