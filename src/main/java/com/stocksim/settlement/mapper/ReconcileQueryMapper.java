package com.stocksim.settlement.mapper;

import com.stocksim.settlement.dto.FundFlowSum;
import com.stocksim.settlement.dto.OrderDailySum;
import com.stocksim.settlement.dto.PositionFlowSum;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 运行时对账只读查询（OBS-01）：全部按 user_id 限定，分片后本地闭环 */
@Mapper
public interface ReconcileQueryMapper {

    /** 活跃用户按 user_id 游标分页，单轮核对 batch 个，多轮轮转覆盖全量 */
    @Select("SELECT user_id FROM user_account WHERE status <> 2 AND deleted = 0 AND user_id > #{cursor} "
            + "ORDER BY user_id LIMIT #{limit}")
    List<Long> selectActiveUserIds(@Param("cursor") long cursor, @Param("limit") int limit);

    @Select("SELECT COALESCE(SUM(change_balance), 0) AS balance_sum, "
            + "COALESCE(SUM(change_frozen), 0) AS frozen_sum FROM fund_flow WHERE user_id = #{userId}")
    FundFlowSum selectFundSum(@Param("userId") Long userId);

    @Select("SELECT stock_code, SUM(change_qty) AS qty_sum, SUM(change_frozen) AS frozen_sum "
            + "FROM position_flow WHERE user_id = #{userId} GROUP BY stock_code")
    List<PositionFlowSum> selectPositionSums(@Param("userId") Long userId);

    @Select("SELECT order_no, SUM(deal_qty) AS qty_sum, SUM(deal_amount) AS amount_sum, "
            + "SUM(fee_amount) AS fee_sum FROM deal_order_daily WHERE user_id = #{userId} GROUP BY order_no")
    List<OrderDailySum> selectOrderDailySums(@Param("userId") Long userId);
}