package com.stocksim.match.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.util.OrderStateMachine;
import org.springframework.stereotype.Component;

/** 单写者线程内权威回读挂单：Sweeper 快照可能早于成交提交，只有 DB 状态与 Σdeal_qty 才可信 */
@Component
public class OpenOrderReader {

    private final TradeOrderMapper tradeOrderMapper;
    private final DealRecordMapper dealRecordMapper;

    public OpenOrderReader(TradeOrderMapper tradeOrderMapper, DealRecordMapper dealRecordMapper) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.dealRecordMapper = dealRecordMapper;
    }

    public BookOrder load(String orderNo) {
        TradeOrder order = tradeOrderMapper.selectOne(
                new LambdaQueryWrapper<TradeOrder>().eq(TradeOrder::getOrderNo, orderNo));
        if (order == null || (order.getStatus() != OrderStateMachine.PENDING
                && order.getStatus() != OrderStateMachine.PARTIAL_FILLED)) {
            return null;
        }
        long remain = order.getEntrustQty() - dealRecordMapper.sumDealQtyByOrderNo(orderNo);
        if (remain <= 0) {
            return null;
        }
        return new BookOrder(order.getId(), order.getOrderNo(), order.getUserId(), order.getStockCode(),
                order.getDirection(), order.getEntrustPrice(), remain, order.getCreateTime());
    }
}
