package com.stocksim.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.stock.entity.StockQuote;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDate;

@Mapper
public interface StockQuoteMapper extends BaseMapper<StockQuote> {

    /** 未日切的最早交易日（SET-01：行情表可能停在不同日期，收盘日取最小值收敛） */
    @Select("SELECT MIN(trade_date) FROM stock_quote")
    LocalDate selectMinTradeDate();

    /** 成交量额原子累加（QUT-01：不动 version，避免与行情刷新 CAS 撞行导致成交事实回滚） */
    @Update("UPDATE stock_quote SET total_volume = total_volume + #{qty}, "
            + "total_amount = total_amount + #{amount} WHERE stock_code = #{stockCode}")
    int accumulateDeal(@Param("stockCode") String stockCode, @Param("qty") long qty,
                       @Param("amount") BigDecimal amount);
}