package com.stocksim.settlement.dto;

import java.math.BigDecimal;

/** fund_flow 按用户汇总；COALESCE 保证无流水时为零而非 null */
public class FundFlowSum {

    private BigDecimal balanceSum;
    private BigDecimal frozenSum;

    public BigDecimal getBalanceSum() {
        return balanceSum;
    }

    public void setBalanceSum(BigDecimal balanceSum) {
        this.balanceSum = balanceSum;
    }

    public BigDecimal getFrozenSum() {
        return frozenSum;
    }

    public void setFrozenSum(BigDecimal frozenSum) {
        this.frozenSum = frozenSum;
    }
}