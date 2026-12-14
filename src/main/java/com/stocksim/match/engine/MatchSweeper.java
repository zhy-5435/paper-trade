package com.stocksim.match.engine;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.settlement.mapper.SettlementBatchMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 撮合兜底扫描（Q10）：日期集合 = stock_quote 当前 trade_date ∪ settlement_batch 未完成日期，
 * 按 idx_trade_date_status + 主键游标扫描未完结单，每股补触发一次（legacy 内部回读并重算 remain，幂等）。
 * 覆盖派发丢失、队列满背压、重建后首轮撮合三类窗口。
 */
@Component
public class MatchSweeper implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(MatchSweeper.class);

    private final TradeOrderMapper tradeOrderMapper;
    private final StockQuoteMapper stockQuoteMapper;
    private final SettlementBatchMapper settlementBatchMapper;
    private final DealRecordMapper dealRecordMapper;
    private final MatchDispatcher dispatcher;
    private final MatchProperties properties;
    private final MatchStats stats;
    private final Map<LocalDate, Long> cursors = new HashMap<>();
    private int dateIndex;
    private volatile boolean ready;

    public MatchSweeper(TradeOrderMapper tradeOrderMapper, StockQuoteMapper stockQuoteMapper,
                        SettlementBatchMapper settlementBatchMapper, DealRecordMapper dealRecordMapper,
                        MatchDispatcher dispatcher, MatchProperties properties, MatchStats stats) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.stockQuoteMapper = stockQuoteMapper;
        this.settlementBatchMapper = settlementBatchMapper;
        this.dealRecordMapper = dealRecordMapper;
        this.dispatcher = dispatcher;
        this.properties = properties;
        this.stats = stats;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        ready = true;
    }

    @Scheduled(fixedDelayString = "${stocksim.match.sweeper-interval-ms:1000}")
    public void sweep() {
        if (!ready) {
            return;
        }
        try {
            dispatcher.calibrateStockStatuses();
            sweepOnce();
        } catch (Exception e) {
            log.error("撮合兜底扫描异常", e);
        }
    }

    void sweepOnce() {
        List<LocalDate> dates = activeDates();
        cursors.keySet().retainAll(dates);
        if (dates.isEmpty()) {
            dateIndex = 0;
            return;
        }
        if (dateIndex >= dates.size()) {
            dateIndex = 0;
        }
        int remaining = properties.getSweeperBatchSize();
        int scanned = 0;
        int triggered = 0;
        int examined = 0;
        for (int offset = 0; offset < dates.size() && remaining > 0; offset++) {
            int index = (dateIndex + offset) % dates.size();
            LocalDate date = dates.get(index);
            long cursor = cursors.getOrDefault(date, 0L);
            int queryLimit = remaining;
            List<TradeOrder> candidates =
                    tradeOrderMapper.selectOpenByTradeDateAfterCursor(date, cursor, queryLimit);
            examined++;
            if (candidates.isEmpty()) {
                cursors.remove(date);
                continue;
            }
            scanned += candidates.size();
            remaining -= candidates.size();
            if (candidates.size() < queryLimit) {
                cursors.remove(date);
            } else {
                cursors.put(date, candidates.get(candidates.size() - 1).getId());
            }
            triggered += dispatchByStock(candidates);
        }
        dateIndex = (dateIndex + Math.max(examined, 1)) % dates.size();
        stats.sweeperTriggered(triggered);
        if (scanned > 0) {
            log.debug("撮合兜底完成: 扫描 {} 笔, 触发 {} 条命令, 游标日期数 {}", scanned, triggered, cursors.size());
        }
    }

    private int dispatchByStock(List<TradeOrder> candidates) {
        if (dispatcher.usesRegistry()) {
            return dispatchRegistryAware(candidates);
        }
        Map<String, TradeOrder> firstByStock = new LinkedHashMap<>();
        for (TradeOrder order : candidates) {
            firstByStock.putIfAbsent(order.getStockCode(), order);
        }
        int triggered = 0;
        for (TradeOrder pick : firstByStock.values()) {
            try {
                // legacy 内部在股票锁下回读 order + 重算 remain，簿内重复触发幂等
                dispatcher.dispatchSweep(pick.getStockCode(), pick.getOrderNo());
            } catch (Exception e) {
                log.warn("Sweeper 补触发失败, stockCode={}, orderNo={}", pick.getStockCode(), pick.getOrderNo(), e);
                continue;
            }
            triggered++;
        }
        return triggered;
    }

    private int dispatchRegistryAware(List<TradeOrder> candidates) {
        Set<String> stockCodes = new TreeSet<>();
        List<TradeOrder> missing = new ArrayList<>();
        for (TradeOrder order : candidates) {
            stockCodes.add(order.getStockCode());
            if (!dispatcher.contains(order.getStockCode(), order.getOrderNo())) {
                missing.add(order);
            }
        }
        Map<String, Long> dealQtyByOrder = new HashMap<>();
        if (!missing.isEmpty()) {
            List<String> orderNos = missing.stream().map(TradeOrder::getOrderNo).toList();
            for (OrderDealQty row : dealRecordMapper.selectDealQtyByOrderNos(orderNos)) {
                dealQtyByOrder.put(row.getOrderNo(), row.getDealQty() == null ? 0L : row.getDealQty());
            }
        }
        int triggered = 0;
        for (TradeOrder order : missing) {
            long remain = order.getEntrustQty() - dealQtyByOrder.getOrDefault(order.getOrderNo(), 0L);
            if (remain <= 0) {
                continue;
            }
            try {
                dispatcher.dispatchSweep(OrderSnapshot.from(order, remain));
                triggered++;
            } catch (Exception e) {
                log.warn("Sweeper 快照补触发失败, stockCode={}, orderNo={}",
                        order.getStockCode(), order.getOrderNo(), e);
            }
        }
        for (String stockCode : stockCodes) {
            try {
                dispatcher.tick(stockCode);
            } catch (Exception e) {
                log.warn("Sweeper Tick 失败, stockCode={}", stockCode, e);
            }
        }
        return triggered;
    }

    private List<LocalDate> activeDates() {
        Set<LocalDate> dates = new TreeSet<>();
        addAll(dates, stockQuoteMapper.selectTradeDates());
        addAll(dates, settlementBatchMapper.selectUnfinishedTradeDates());
        return new ArrayList<>(dates);
    }

    private static void addAll(Set<LocalDate> dates, List<LocalDate> candidates) {
        if (candidates == null) {
            return;
        }
        for (LocalDate date : candidates) {
            if (date != null) {
                dates.add(date);
            }
        }
    }
}
