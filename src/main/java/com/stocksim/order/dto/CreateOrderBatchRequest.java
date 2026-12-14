package com.stocksim.order.dto;

import com.stocksim.common.ratelimit.RateLimitCost;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateOrderBatchRequest(
        @NotNull @Size(min = 1, max = 20) List<@Valid CreateOrderRequest> orders) implements RateLimitCost {

    @Override
    public int rateLimitCost() {
        return orders.size();
    }
}
