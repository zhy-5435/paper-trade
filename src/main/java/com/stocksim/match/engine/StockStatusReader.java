package com.stocksim.match.engine;

import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 撮合状态内存表：DB 只用于启动重建与周期校准，热路径不访问 Redis/DB。 */
@Component
public class StockStatusReader {

    private final StockInfoMapper stockInfoMapper;
    private volatile Map<String, Integer> statuses = Map.of();

    public StockStatusReader(StockInfoMapper stockInfoMapper) {
        this.stockInfoMapper = stockInfoMapper;
    }

    public boolean isTradable(String stockCode) {
        return Integer.valueOf(1).equals(statuses.get(stockCode));
    }

    public synchronized void update(String stockCode, Integer status) {
        Map<String, Integer> next = new LinkedHashMap<>(statuses);
        if (status == null) {
            next.remove(stockCode);
        } else {
            next.put(stockCode, status);
        }
        statuses = Map.copyOf(next);
    }

    public Map<String, Integer> snapshot() {
        return statuses;
    }

    public synchronized Map<String, Integer> refresh() {
        Map<String, Integer> latest = new LinkedHashMap<>();
        for (StockInfo stock : stockInfoMapper.selectAllStatuses()) {
            if (stock.getStockCode() != null && stock.getStatus() != null) {
                latest.put(stock.getStockCode(), stock.getStatus());
            }
        }
        Map<String, Integer> changed = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : latest.entrySet()) {
            if (!entry.getValue().equals(statuses.get(entry.getKey()))) {
                changed.put(entry.getKey(), entry.getValue());
            }
        }
        for (String stockCode : statuses.keySet()) {
            if (!latest.containsKey(stockCode)) {
                changed.put(stockCode, null);
            }
        }
        statuses = Map.copyOf(latest);
        return changed;
    }
}
