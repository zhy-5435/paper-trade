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
}