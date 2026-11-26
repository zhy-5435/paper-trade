package com.stocksim.match.engine;

import com.stocksim.match.entity.DealRecord;

import java.math.BigDecimal;

/** 一笔成交的上下文（一笔成交一次通知，第二轮拆买/卖两条消息不改上层） */
public record DealContext(String dealNo, long dealSeq, String stockCode, BigDecimal dealPrice, long dealQty,
                          String buyerOrderNo, String sellerOrderNo, Long buyerUserId, Long sellerUserId) {

    /** 由成交事实重建（补偿补发/人工重试） */
    public static DealContext from(DealRecord r) {
        return new DealContext(r.getDealNo(), r.getDealSeq(), r.getStockCode(), r.getDealPrice(), r.getDealQty(),
                r.getBuyerOrderNo(), r.getSellerOrderNo(), r.getBuyerUserId(), r.getSellerUserId());
    }
}