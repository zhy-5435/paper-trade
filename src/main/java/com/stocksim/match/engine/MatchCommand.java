package com.stocksim.match.engine;

import com.stocksim.order.dto.OrderResponse;

import java.util.concurrent.CompletableFuture;

public sealed interface MatchCommand permits MatchCommand.NewOrderCmd, MatchCommand.SweepOrderCmd,
        MatchCommand.CancelCmd, MatchCommand.ExpireCmd, MatchCommand.TickCmd, MatchCommand.HaltCmd,
        MatchCommand.ResumeCmd, JournalAckCmd {

    String stockCode();

    String traceId();

    record NewOrderCmd(OrderSnapshot order, String traceId) implements MatchCommand {
        @Override
        public String stockCode() {
            return order.stockCode();
        }
    }

    /** 只携带定位信息，worker 内回读 DB 重算 remain，避免陈旧快照复活已成交订单 */
    record SweepOrderCmd(String stockCode, String orderNo, String traceId) implements MatchCommand {
    }

    record CancelCmd(String orderNo, String stockCode, Long userId, String traceId,
                     CompletableFuture<OrderResponse> future) implements MatchCommand {
    }

    record ExpireCmd(String orderNo, String stockCode, String traceId,
                     CompletableFuture<Boolean> future) implements MatchCommand {
    }

    record TickCmd(String stockCode, String traceId) implements MatchCommand {
    }

    record HaltCmd(String traceId) implements MatchCommand {
        @Override
        public String stockCode() {
            return null;
        }
    }

    record ResumeCmd(String traceId) implements MatchCommand {
        @Override
        public String stockCode() {
            return null;
        }
    }
}
