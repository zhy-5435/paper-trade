package com.stocksim.match.engine;

public record DealDraft(DealContext context, int sourceStripe, String traceId) {
}
