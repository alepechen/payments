package com.example.vendor.api;

/**
 * Body of a vendor webhook. A thin event: it only says "go look"; the receiver fetches the real state
 * from the vendor API and never trusts this body for amounts.
 */
public record WebhookEvent(String type, String vendorPaymentId) {

    public static final String PAYIN_COMPLETED = "payin.completed";
}
