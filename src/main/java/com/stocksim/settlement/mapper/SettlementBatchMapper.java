package com.stocksim.settlement.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.settlement.entity.SettlementBatch;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface SettlementBatchMapper extends BaseMapper<SettlementBatch> {

    @Select("SELECT * FROM settlement_batch WHERE status = 1 ORDER BY trade_date LIMIT 1")
    SettlementBatch selectOpenBatch();

    /** Q10：Sweeper 日期集合的清算侧来源（成功=2，其余均视为未完成） */
    @Select("SELECT trade_date FROM settlement_batch WHERE status <> 2")
    List<LocalDate> selectUnfinishedTradeDates();

    @Select("SELECT * FROM settlement_batch WHERE trade_date = #{tradeDate}")
    SettlementBatch selectByTradeDate(@Param("tradeDate") LocalDate tradeDate);

    /** 只前进不回退：续跑时重复推进同一步不生效 */
    @Update("UPDATE settlement_batch SET settle_step = #{step} WHERE id = #{id} AND settle_step < #{step}")
    int advanceStep(@Param("id") long id, @Param("step") int step);

    @Update("UPDATE settlement_batch SET status = 2, settle_step = #{step}, end_time = NOW(3), remark = #{remark} "
            + "WHERE id = #{id} AND status <> 2")
    int finish(@Param("id") long id, @Param("step") int step, @Param("remark") String remark);

    /** 中断保留 status=1，备注最后错误，下次调用从 settle_step 下一步续做 */
    @Update("UPDATE settlement_batch SET remark = #{remark} WHERE id = #{id} AND status = 1")
    int markInterrupted(@Param("id") long id, @Param("remark") String remark);
}