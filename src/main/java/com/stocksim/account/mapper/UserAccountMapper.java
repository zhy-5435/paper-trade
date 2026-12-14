package com.stocksim.account.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.account.entity.UserAccount;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

@Mapper
public interface UserAccountMapper extends BaseMapper<UserAccount> {

    @Update("UPDATE user_account SET frozen_amount = frozen_amount + #{amount}, version = version + 1, "
            + "update_time = NOW(3) WHERE user_id = #{userId} AND deleted = 0 AND status = 1 "
            + "AND balance - frozen_amount >= #{amount}")
    int freezeForOrder(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @Select("SELECT * FROM user_account WHERE user_id = #{userId} AND deleted = 0 FOR UPDATE")
    UserAccount selectByUserIdForUpdate(@Param("userId") Long userId);

    @Update("UPDATE user_account SET balance = balance - #{amount}, "
            + "frozen_amount = frozen_amount - #{unfreezeAmount}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND deleted = 0 AND balance >= #{amount} AND frozen_amount >= #{unfreezeAmount}")
    int deductForBooking(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                         @Param("unfreezeAmount") BigDecimal unfreezeAmount);

    @Update("UPDATE user_account SET balance = balance + #{amount}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND deleted = 0")
    int creditForBooking(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @Update("UPDATE user_account SET balance = balance - #{amount}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND deleted = 0 AND balance - frozen_amount >= #{amount}")
    int feeForBooking(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    /**
     * 买入一次条件更新完成「扣成交金额 + 解冻 + 扣佣金」。
     * 与顺序 deduct→fee 等价：balance-amount>=0、frozen>=unfreeze、扣款后可用>=fee
     * 合并后即 balance>=amount+fee 且 frozen>=unfreeze。
     */
    @Update("UPDATE user_account SET balance = balance - #{amount} - #{fee}, "
            + "frozen_amount = frozen_amount - #{unfreezeAmount}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND deleted = 0 AND balance >= #{amount} + #{fee} "
            + "AND frozen_amount >= #{unfreezeAmount}")
    int settleBuyForBooking(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                            @Param("unfreezeAmount") BigDecimal unfreezeAmount,
                            @Param("fee") BigDecimal fee);

    /** 卖出一次条件更新完成「入账 + 扣费用」：等价于 credit→fee 后的可用资金校验。 */
    @Update("UPDATE user_account SET balance = balance + #{amount} - #{fee}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND deleted = 0 AND balance + #{amount} - frozen_amount >= #{fee}")
    int settleSellForBooking(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                             @Param("fee") BigDecimal fee);
}