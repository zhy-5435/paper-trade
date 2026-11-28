package com.stocksim.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.order.entity.TradeOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface TradeOrderMapper extends BaseMapper<TradeOrder> {

    /** 撤单/过期必须在事务内用当前读锁定订单，避免 RR 快照漏掉并发提交的成交事实 */
    @Select("SELECT * FROM trade_order WHERE order_no = #{orderNo} FOR UPDATE")
    TradeOrder selectByOrderNoForUpdate(@Param("orderNo") String orderNo);

    /** 成交事实落库前锁定开放订单；任一订单已终态则返回 0，成交事务整体回滚 */
    @Update("UPDATE trade_order SET update_time = NOW(3) "
            + "WHERE order_no = #{orderNo} AND status IN (1, 2)")
    int touchOpenOrder(@Param("orderNo") String orderNo);
}
