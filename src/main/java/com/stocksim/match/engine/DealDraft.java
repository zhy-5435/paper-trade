package com.stocksim.match.engine;

public record DealDraft(DealContext context, int sourceStripe, long createdAtNanos, String traceId) {
}
