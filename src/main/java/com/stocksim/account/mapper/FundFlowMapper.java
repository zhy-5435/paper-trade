package com.stocksim.account.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.account.entity.FundFlow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

@Mapper
public interface FundFlowMapper extends BaseMapper<FundFlow> {

    /** 订单冻结流水：UPDATE 后同事务 INSERT SELECT，成功热路径不回读账户 */
    @Insert("INSERT INTO fund_flow "
            + "(id, flow_no, user_id, account_id, flow_type, change_balance, change_frozen, "
            + "balance_before, balance_after, frozen_before, frozen_after, biz_type, biz_no, remark) "
            + "SELECT #{id}, #{flowNo}, user_id, id, 3, 0.00, #{amount}, balance, balance, "
            + "frozen_amount - #{amount}, frozen_amount, 1, #{bizNo}, '订单冻结' "
            + "FROM user_account WHERE user_id = #{userId} AND deleted = 0")
    int insertFreezeFlow(@Param("id") Long id, @Param("flowNo") String flowNo,
                         @Param("userId") Long userId, @Param("amount") BigDecimal amount,
                         @Param("bizNo") String bizNo);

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
