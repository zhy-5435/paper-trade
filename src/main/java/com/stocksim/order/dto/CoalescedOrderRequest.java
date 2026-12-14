package com.stocksim.order.dto;

/** H2 跨用户组批受理的一条请求：userId 在控制器线程取出后随请求传递（协调线程无 UserContext）。 */
public record CoalescedOrderRequest(Long userId, CreateOrderRequest request) {
}