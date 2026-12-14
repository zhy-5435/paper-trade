package com.stocksim.common.ratelimit;

/** 请求实际消耗的限流额度；未实现按 1 计。批量下单按订单笔数扣减。 */
public interface RateLimitCost {

    int rateLimitCost();
}
