package com.stocksim.account.service;

import com.stocksim.account.dto.AccountResponse;
import com.stocksim.account.dto.FlowResponse;
import com.stocksim.account.dto.MoneyRequest;
import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.entity.UserAccount;
import com.stocksim.common.PageResult;

import java.math.BigDecimal;
import java.util.List;

public interface AccountService {

    UserAccount openAccount(Long userId);

    AccountResponse getAccount(Long userId);

    FlowResponse deposit(Long userId, MoneyRequest request);

    FlowResponse withdraw(Long userId, MoneyRequest request);

    PageResult<FlowResponse> listFlows(Long userId, long page, long size, Integer flowType);

    /**
     * 内部记账（供 order/match/settlement 在调用方事务内调用）。
     * 冻结走条件 UPDATE（可用不足/账户冻结 0 行回读归因），流水同事务写入；流水号按 03§六.3 派生传入。
     */
    void freeze(Long userId, BigDecimal amount, String flowNo, String bizNo);

    void unfreeze(Long userId, BigDecimal amount, String flowNo, String bizNo);

    /** 买入扣款：余额扣成交金额，同时按比例解冻（B5 复合流水） */
    void deduct(Long userId, BigDecimal amount, BigDecimal unfreezeAmount, String flowNo, String bizNo);

    void credit(Long userId, BigDecimal amount, String flowNo, String bizNo);

    void fee(Long userId, BigDecimal amount, String flowNo, String bizNo);

    /** N2 合并记账：流水先收集到 sink，由调用方在多值 INSERT 中统一落库 */
    void deduct(Long userId, BigDecimal amount, BigDecimal unfreezeAmount, String flowNo, String bizNo,
                List<FundFlow> sink);

    void credit(Long userId, BigDecimal amount, String flowNo, String bizNo, List<FundFlow> sink);

    void fee(Long userId, BigDecimal amount, String flowNo, String bizNo, List<FundFlow> sink);

    /** A2 合并结算：一次当前读 + 一次条件 UPDATE 完成买入扣款/解冻/佣金，流水口径与分步一致 */
    void settleBuy(Long userId, BigDecimal amount, BigDecimal unfreezeAmount, BigDecimal fee,
                   String flowNo, String feeFlowNo, String bizNo, List<FundFlow> sink);

    /** A2 合并结算：一次当前读 + 一次条件 UPDATE 完成卖出入账/费用，流水口径与分步一致 */
    void settleSell(Long userId, BigDecimal amount, BigDecimal fee,
                    String flowNo, String feeFlowNo, String bizNo, List<FundFlow> sink);
}