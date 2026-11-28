package com.stocksim.match.engine;

import com.stocksim.stock.mapper.StockInfoMapper;
import org.springframework.stereotype.Component;

/** 撮合状态直读 DB：不经过 Redis 缓存，避免缓存故障阻塞单写者线程。 */
@Component
public class StockStatusReader {

    private final StockInfoMapper stockInfoMapper;

    public StockStatusReader(StockInfoMapper stockInfoMapper) {
        this.stockInfoMapper = stockInfoMapper;
    }

    public boolean isTradable(String stockCode) {
        Integer status = stockInfoMapper.selectStatusByCode(stockCode);
        return status != null && status == 1;
    }
}