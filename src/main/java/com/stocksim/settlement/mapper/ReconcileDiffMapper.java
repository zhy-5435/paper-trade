package com.stocksim.settlement.mapper;

import com.stocksim.settlement.dto.ReconcileDiff;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ReconcileDiffMapper {

    /** 按 uk_batch_user_type_biz 幂等 upsert：只刷新 expect/actual，不重置已处理状态（03§四.12） */
    @Insert("INSERT INTO reconcile_diff (id, batch_no, trade_date, user_id, diff_type, biz_no, "
            + "expect_value, actual_value, status) VALUES (#{id}, #{batchNo}, #{tradeDate}, #{userId}, "
            + "#{diffType}, #{bizNo}, #{expectValue}, #{actualValue}, 1) "
            + "ON DUPLICATE KEY UPDATE expect_value = VALUES(expect_value), actual_value = VALUES(actual_value)")
    int upsert(ReconcileDiff diff);
}