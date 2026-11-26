package com.stocksim.settlement.dto;

/** 单轮运行时对账结果：核对用户数 / 差异条数 */
public record ReconcileResult(int users, int diffs) {
}