package com.stocksim.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.order.entity.TradeOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

@Mapper
public interface TradeOrderMapper extends BaseMapper<TradeOrder> {

    /** 撤单/过期必须在事务内用当前读锁定订单，避免 RR 快照漏掉并发提交的成交事实 */
    @Select("SELECT * FROM trade_order WHERE order_no = #{orderNo} FOR UPDATE")
    TradeOrder selectByOrderNoForUpdate(@Param("orderNo") String orderNo);

    /** 成交事实落库前锁定开放订单；任一订单已终态则返回 0，成交事务整体回滚 */
    @Update("UPDATE trade_order SET update_time = NOW(3) "
            + "WHERE order_no = #{orderNo} AND deleted = 0 AND status IN (1, 2)")
    int touchOpenOrder(@Param("orderNo") String orderNo);

    /**
     * 成交批次一次性锁定批次内全部开放订单（当前读，不更新 update_time）。
     * 返回行数须与去重后的订单数一致；少行说明存在终态订单，调用方放弃整批落库。
     */
    @Select("<script>SELECT order_no FROM trade_order WHERE order_no IN "
            + "<foreach collection='orderNos' item='orderNo' open='(' separator=',' close=')'>#{orderNo}</foreach> "
            + "AND status IN (1, 2) AND deleted = 0 ORDER BY order_no FOR UPDATE</script>")
    List<String> lockOpenOrders(@Param("orderNos") Collection<String> orderNos);

    @Select("SELECT * FROM trade_order WHERE order_no = #{orderNo} AND user_id = #{userId} "
            + "AND deleted = 0 FOR UPDATE")
    TradeOrder selectByOrderNoAndUserIdForUpdate(@Param("orderNo") String orderNo, @Param("userId") Long userId);

    /** 批量受理内幂等冲突时当前读回已存在订单，避免 RR 快照看不到并发提交 */
    @Select("SELECT * FROM trade_order WHERE user_id = #{userId} AND request_id = #{requestId} "
            + "AND deleted = 0 FOR UPDATE")
    TradeOrder selectByRequestIdForUpdate(@Param("userId") Long userId, @Param("requestId") String requestId);

    @Update("UPDATE trade_order SET status = CASE WHEN matched_qty + #{qty} = entrust_qty THEN 3 ELSE 2 END, "
            + "matched_qty = matched_qty + #{qty}, matched_amount = matched_amount + #{amount}, "
            + "fee_amount = fee_amount + #{fee}, frozen_amount = frozen_amount - #{unfreeze}, version = version + 1, "
            + "update_time = NOW(3) "
            + "WHERE order_no = #{orderNo} AND user_id = #{userId} AND deleted = 0 AND status IN (1, 2) "
            + "AND matched_qty + #{qty} <= entrust_qty AND frozen_amount >= #{unfreeze}")
    int bookBuy(@Param("orderNo") String orderNo, @Param("userId") Long userId, @Param("qty") long qty,
                @Param("amount") BigDecimal amount, @Param("fee") BigDecimal fee,
                @Param("unfreeze") BigDecimal unfreeze);

    @Update("UPDATE trade_order SET status = CASE WHEN matched_qty + #{qty} = entrust_qty THEN 3 ELSE 2 END, "
            + "matched_qty = matched_qty + #{qty}, matched_amount = matched_amount + #{amount}, "
            + "fee_amount = fee_amount + #{fee}, frozen_qty = frozen_qty - #{qty}, version = version + 1, "
            + "update_time = NOW(3) "
            + "WHERE order_no = #{orderNo} AND user_id = #{userId} AND deleted = 0 AND status IN (1, 2) "
            + "AND matched_qty + #{qty} <= entrust_qty AND frozen_qty >= #{qty}")
    int bookSell(@Param("orderNo") String orderNo, @Param("userId") Long userId, @Param("qty") long qty,
                 @Param("amount") BigDecimal amount, @Param("fee") BigDecimal fee);

    /** 未成交列表：只取待成交/部分成交，按时间倒序限制条数，不执行 COUNT */
    @Select("SELECT * FROM trade_order WHERE user_id = #{userId} AND status IN (1, 2) AND deleted = 0 "
            + "ORDER BY create_time DESC, id DESC LIMIT #{limit}")
    List<TradeOrder> selectOpenOrders(@Param("userId") Long userId, @Param("limit") int limit);

    /** Q10：Sweeper 按交易日 + 主键游标扫描未完结订单 */
    @Select("SELECT * FROM trade_order "
            + "WHERE trade_date = #{tradeDate} AND status IN (1, 2) AND deleted = 0 AND id > #{cursor} "
            + "ORDER BY id LIMIT #{limit}")
    List<TradeOrder> selectOpenByTradeDateAfterCursor(@Param("tradeDate") LocalDate tradeDate,
                                                      @Param("cursor") long cursor,
                                                      @Param("limit") int limit);
}
