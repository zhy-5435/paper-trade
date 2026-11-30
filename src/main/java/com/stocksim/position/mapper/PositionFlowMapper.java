package com.stocksim.position.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.position.entity.PositionFlow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface PositionFlowMapper extends BaseMapper<PositionFlow> {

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
