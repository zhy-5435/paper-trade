package com.stocksim.position.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.position.entity.UserPosition;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDate;

@Mapper
public interface UserPositionMapper extends BaseMapper<UserPosition> {

    /** 下单冻结：可卖=总量-冻结-当日买入（today_buy_date 不早于当前行情日才计 T+1） */
    @Update("UPDATE user_position SET frozen_qty = frozen_qty + #{qty}, version = version + 1, "
            + "update_time = NOW(3) WHERE user_id = #{userId} AND stock_code = #{stockCode} AND deleted = 0 "
            + "AND total_qty - frozen_qty - (CASE WHEN today_buy_qty > 0 "
            + "AND (today_buy_date IS NULL OR today_buy_date >= #{tradeDate}) THEN today_buy_qty ELSE 0 END) "
            + ">= #{qty}")
    int freezeForOrder(@Param("userId") Long userId, @Param("stockCode") String stockCode,
                       @Param("qty") long qty, @Param("tradeDate") LocalDate tradeDate);

    @Select("SELECT * FROM user_position WHERE user_id = #{userId} AND stock_code = #{stockCode} "
            + "AND deleted = 0 FOR UPDATE")
    UserPosition selectByUserStockForUpdate(@Param("userId") Long userId, @Param("stockCode") String stockCode);

    @Update("UPDATE user_position SET total_qty = total_qty + #{qty}, today_buy_qty = #{todayBuyQty}, "
            + "today_buy_date = #{todayBuyDate}, cost_amount = cost_amount + #{dealAmount} + #{fee}, "
            + "avg_cost_price = #{avgCostPrice}, version = version + 1, update_time = NOW(3) "
            + "WHERE user_id = #{userId} AND stock_code = #{stockCode} AND deleted = 0 AND total_qty >= 0")
    int addOnBuyForBooking(@Param("userId") Long userId, @Param("stockCode") String stockCode,
                           @Param("qty") long qty, @Param("todayBuyQty") long todayBuyQty,
                           @Param("todayBuyDate") LocalDate todayBuyDate, @Param("dealAmount") BigDecimal dealAmount,
                           @Param("fee") BigDecimal fee, @Param("avgCostPrice") BigDecimal avgCostPrice);

    @Update("UPDATE user_position SET total_qty = total_qty - #{qty}, frozen_qty = frozen_qty - #{qty}, "
            + "cost_amount = #{costAmount}, avg_cost_price = #{avgCostPrice}, version = version + 1, "
            + "update_time = NOW(3) WHERE user_id = #{userId} AND stock_code = #{stockCode} AND deleted = 0 "
            + "AND total_qty >= #{qty} AND frozen_qty >= #{qty}")
    int reduceOnSellForBooking(@Param("userId") Long userId, @Param("stockCode") String stockCode,
                               @Param("qty") long qty, @Param("costAmount") BigDecimal costAmount,
                               @Param("avgCostPrice") BigDecimal avgCostPrice);
}