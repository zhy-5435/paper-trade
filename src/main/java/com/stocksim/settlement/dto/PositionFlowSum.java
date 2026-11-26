package com.stocksim.settlement.dto;

/** position_flow 按 (user_id, stock_code) 汇总 */
public class PositionFlowSum {

    private String stockCode;
    private Long qtySum;
    private Long frozenSum;

    public String getStockCode() {
        return stockCode;
    }

    public void setStockCode(String stockCode) {
        this.stockCode = stockCode;
    }

    public Long getQtySum() {
        return qtySum;
    }

    public void setQtySum(Long qtySum) {
        this.qtySum = qtySum;
    }

    public Long getFrozenSum() {
        return frozenSum;
    }

    public void setFrozenSum(Long frozenSum) {
        this.frozenSum = frozenSum;
    }
}