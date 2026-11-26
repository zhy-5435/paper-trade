package com.stocksim.settlement.dto;

import java.time.LocalDate;

public record SettlementResult(int expiredOrders, int cutQuotes, int clearedPositions,
                               LocalDate closeDate, LocalDate nextDate,
                               String batchNo, String message) {

    public static SettlementResult skipped(String message) {
        return new SettlementResult(0, 0, 0, null, null, null, message);
    }
}