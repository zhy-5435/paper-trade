package com.stocksim.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.stock.entity.StockQuote;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

@Mapper
public interface StockQuoteMapper extends BaseMapper<StockQuote> {

    /** 未日切的最早交易日（SET-01：行情表可能停在不同日期，收盘日取最小值收敛） */
    @Select("SELECT MIN(trade_date) FROM stock_quote")
    LocalDate selectMinTradeDate();

    /** Q10：Sweeper 日期集合的行情侧来源（日切过程中可能同时存在多个日期） */
    @Select("SELECT DISTINCT trade_date FROM stock_quote")
    List<LocalDate> selectTradeDates();

    /** 成交量额原子累加（QUT-01：不动 version，避免与行情刷新 CAS 撞行导致成交事实回滚） */
    @Update("UPDATE stock_quote SET total_volume = total_volume + #{qty}, "
            + "total_amount = total_amount + #{amount} WHERE stock_code = #{stockCode}")
    int accumulateDeal(@Param("stockCode") String stockCode, @Param("qty") long qty,
                       @Param("amount") BigDecimal amount);
}