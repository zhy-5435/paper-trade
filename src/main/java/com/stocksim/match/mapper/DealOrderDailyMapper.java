package com.stocksim.match.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.match.entity.DealOrderDaily;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DealOrderDailyMapper extends BaseMapper<DealOrderDaily> {

    /**
     * 原子累加（FUN-03）：按 uk_user_date_order 插入或增量累加，消除读-改-写，
     * 并发消费不再依赖订单 CAS 行锁的隐式串行化，也不会丢失更新。
     */
    @Insert("INSERT INTO deal_order_daily (id, trade_date, user_id, order_no, deal_qty, deal_amount, fee_amount) "
            + "VALUES (#{id}, #{tradeDate}, #{userId}, #{orderNo}, #{dealQty}, #{dealAmount}, #{feeAmount}) "
            + "ON DUPLICATE KEY UPDATE deal_qty = deal_qty + VALUES(deal_qty), "
            + "deal_amount = deal_amount + VALUES(deal_amount), "
            + "fee_amount = fee_amount + VALUES(fee_amount)")
    int accumulate(DealOrderDaily daily);

    /** 批次 B：同批已按 (order_no,user_id,trade_date) 聚合，一次多值 UPSERT */
    @Insert("<script>INSERT INTO deal_order_daily "
            + "(id, trade_date, user_id, order_no, deal_qty, deal_amount, fee_amount) VALUES "
            + "<foreach collection='dailies' item='d' separator=','>"
            + "(#{d.id}, #{d.tradeDate}, #{d.userId}, #{d.orderNo}, #{d.dealQty}, #{d.dealAmount}, #{d.feeAmount})"
            + "</foreach> "
            + "ON DUPLICATE KEY UPDATE deal_qty = deal_qty + VALUES(deal_qty), "
            + "deal_amount = deal_amount + VALUES(deal_amount), "
            + "fee_amount = fee_amount + VALUES(fee_amount)</script>")
    int accumulateBatch(@Param("dailies") List<DealOrderDaily> dailies);
}