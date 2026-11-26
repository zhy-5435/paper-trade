package com.stocksim.settlement.dto;

import java.math.BigDecimal;

/** deal_order_daily 按 (user_id, order_no) 汇总 */
public class OrderDailySum {

    private String orderNo;
    private Long qtySum;
    private BigDecimal amountSum;
    private BigDecimal feeSum;

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getQtySum() {
        return qtySum;
    }

    public void setQtySum(Long qtySum) {
        this.qtySum = qtySum;
    }

    public BigDecimal getAmountSum() {
        return amountSum;
    }

    public void setAmountSum(BigDecimal amountSum) {
        this.amountSum = amountSum;
    }

    public BigDecimal getFeeSum() {
        return feeSum;
    }

    public void setFeeSum(BigDecimal feeSum) {
        this.feeSum = feeSum;
    }
}