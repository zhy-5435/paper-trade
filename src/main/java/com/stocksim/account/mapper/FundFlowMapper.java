package com.stocksim.account.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.account.entity.FundFlow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface FundFlowMapper extends BaseMapper<FundFlow> {

    /** N2：真正的多值 INSERT（一条语句写多笔流水），create_time 走库默认值 */
    @Insert("<script>INSERT INTO fund_flow "
            + "(id, flow_no, user_id, account_id, request_id, flow_type, change_balance, change_frozen, "
            + "balance_before, balance_after, frozen_before, frozen_after, biz_type, biz_no, remark) VALUES "
            + "<foreach collection='flows' item='f' separator=','>"
            + "(#{f.id}, #{f.flowNo}, #{f.userId}, #{f.accountId}, #{f.requestId}, #{f.flowType}, "
            + "#{f.changeBalance}, #{f.changeFrozen}, #{f.balanceBefore}, #{f.balanceAfter}, "
            + "#{f.frozenBefore}, #{f.frozenAfter}, #{f.bizType}, #{f.bizNo}, #{f.remark})"
            + "</foreach></script>")
    int insertBatch(@Param("flows") List<FundFlow> flows);
}
