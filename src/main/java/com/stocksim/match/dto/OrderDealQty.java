package com.stocksim.match.dto;

/** rebuild 批量聚合行：订单号 → Σdeal_qty */
public class OrderDealQty {

    private String orderNo;
    private Long dealQty;

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getDealQty() {
        return dealQty;
    }

    public void setDealQty(Long dealQty) {
        this.dealQty = dealQty;
    }
}
