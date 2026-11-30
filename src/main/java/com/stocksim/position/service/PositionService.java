package com.stocksim.position.service;

import com.stocksim.common.PageResult;
import com.stocksim.position.dto.PositionFlowResponse;
import com.stocksim.position.dto.PositionResponse;
import com.stocksim.position.entity.PositionFlow;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface PositionService {

    List<PositionResponse> listPositions(Long userId);

    /** 单持仓查询（含实时市值口径），无持仓返回 null；供下单校验使用 */
    PositionResponse getPosition(Long userId, String stockCode);

    PageResult<PositionFlowResponse> listFlows(Long userId, long page, long size, String stockCode);

    /** 实时市值合计（查询时计算不落库），供账户总资产口径使用 */
    BigDecimal totalMarketValue(Long userId);

    /**
     * 内部记账（供 order/match/settlement 在调用方事务内调用）。
     * 冻结走条件 UPDATE（可卖不足/T+1 0 行回读归因），流水同事务写入；流水号按 03§六.3 派生传入。
     */
    void freeze(Long userId, String stockCode, long qty, LocalDate tradeDate, String flowNo, String bizNo);

    void unfreeze(Long userId, String stockCode, long qty, String flowNo, String bizNo);

    /**
     * 买入成交增仓：成本加权平均（含费用）、today_buy_qty 按成交归属交易日累计（B1）。
     * SET-02：today_buy 带日期归属，迟到的旧交易日成交不计入当日 T+1 冻结。
     */
    void addOnBuy(Long userId, String stockCode, long qty, LocalDate tradeDate, BigDecimal dealAmount,
                  BigDecimal fee, BigDecimal dealPrice, String flowNo, String bizNo);

    /** 卖出成交减仓：同步解冻、按均价结转成本、清仓归零（S2） */
    void reduceOnSell(Long userId, String stockCode, long qty, BigDecimal dealPrice, String flowNo, String bizNo);

    /** N2 合并记账：持仓流水先收集到 sink，由调用方在多值 INSERT 中统一落库 */
    void addOnBuy(Long userId, String stockCode, long qty, LocalDate tradeDate, BigDecimal dealAmount,
                  BigDecimal fee, BigDecimal dealPrice, String flowNo, String bizNo, List<PositionFlow> sink);

    void reduceOnSell(Long userId, String stockCode, long qty, BigDecimal dealPrice, String flowNo, String bizNo,
                      List<PositionFlow> sink);
}