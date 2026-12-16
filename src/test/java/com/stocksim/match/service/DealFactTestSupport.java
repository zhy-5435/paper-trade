package com.stocksim.match.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.Amounts;
import com.stocksim.common.TradeCalendar;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;

final class DealFactTestSupport {

    private DealFactTestSupport() {
    }

    static void record(JdbcTemplate jdbc, DealContext ctx) {
        String dealNo = ctx.dealNo();
        if (Integer.valueOf(1).equals(jdbc.queryForObject(
                "SELECT COUNT(*) FROM deal_record WHERE deal_no=?", Integer.class, dealNo))) {
            return;
        }
        BigDecimal amount = Amounts.round2(ctx.dealPrice().multiply(BigDecimal.valueOf(ctx.dealQty())));
        LocalDateTime now = LocalDateTime.now(TradeCalendar.ZONE);
        jdbc.update("INSERT INTO deal_record (id,deal_no,stock_code,deal_price,deal_qty,deal_amount,"
                        + "buyer_order_no,seller_order_no,buyer_user_id,seller_user_id,deal_seq,deal_time) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                IdWorker.getId(), dealNo, ctx.stockCode(), ctx.dealPrice(), ctx.dealQty(), amount,
                ctx.buyerOrderNo(), ctx.sellerOrderNo(), ctx.buyerUserId(), ctx.sellerUserId(),
                ctx.dealSeq(), now);
        insertTask(jdbc, dealNo, DealBookingTask.SIDE_BUY, ctx.buyerOrderNo(), ctx.buyerUserId(), now);
        insertTask(jdbc, dealNo, DealBookingTask.SIDE_SELL, ctx.sellerOrderNo(), ctx.sellerUserId(), now);
    }

    private static void insertTask(JdbcTemplate jdbc, String dealNo, int side, String orderNo,
                                   Long userId, LocalDateTime now) {
        jdbc.update("INSERT INTO deal_booking_task (id,deal_no,side,order_no,user_id,status,attempt_count,"
                        + "create_time,update_time) VALUES (?,?,?,?,?,?,0,?,?)",
                IdWorker.getId(), dealNo, side, orderNo, userId, DealBookingTask.STATUS_PENDING, now, now);
    }
}
