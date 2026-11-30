package com.stocksim.position.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.position.entity.PositionFlow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface PositionFlowMapper extends BaseMapper<PositionFlow> {

    /** 订单冻结流水：UPDATE 后同事务 INSERT SELECT，成功热路径不回读持仓 */
    @Insert("INSERT INTO position_flow "
            + "(id, flow_no, user_id, stock_code, change_type, change_qty, change_frozen, deal_price, "
            + "total_qty_before, total_qty_after, frozen_qty_before, frozen_qty_after, cost_before, cost_after, biz_no) "
            + "SELECT #{id}, #{flowNo}, user_id, stock_code, 4, 0, #{qty}, NULL, total_qty, total_qty, "
            + "frozen_qty - #{qty}, frozen_qty, cost_amount, cost_amount, #{bizNo} "
            + "FROM user_position WHERE user_id = #{userId} AND stock_code = #{stockCode} AND deleted = 0")
    int insertFreezeFlow(@Param("id") Long id, @Param("flowNo") String flowNo,
                         @Param("userId") Long userId, @Param("stockCode") String stockCode,
                         @Param("qty") long qty, @Param("bizNo") String bizNo);

    /** N2：真正的多值 INSERT（一条语句写多笔流水），create_time 走库默认值 */
    @Insert("<script>INSERT INTO position_flow "
            + "(id, flow_no, user_id, stock_code, change_type, change_qty, change_frozen, deal_price, "
            + "total_qty_before, total_qty_after, frozen_qty_before, frozen_qty_after, cost_before, cost_after, biz_no) "
            + "VALUES "
            + "<foreach collection='flows' item='f' separator=','>"
            + "(#{f.id}, #{f.flowNo}, #{f.userId}, #{f.stockCode}, #{f.changeType}, #{f.changeQty}, "
            + "#{f.changeFrozen}, #{f.dealPrice}, #{f.totalQtyBefore}, #{f.totalQtyAfter}, "
            + "#{f.frozenQtyBefore}, #{f.frozenQtyAfter}, #{f.costBefore}, #{f.costAfter}, #{f.bizNo})"
            + "</foreach></script>")
    int insertBatch(@Param("flows") List<PositionFlow> flows);
}
