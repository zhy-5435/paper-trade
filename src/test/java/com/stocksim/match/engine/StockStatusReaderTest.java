package com.stocksim.match.engine;

import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StockStatusReaderTest {

    @Test
    void refreshLoadsMemoryTableAndReturnsOnlyChanges() {
        StockInfoMapper mapper = mock(StockInfoMapper.class);
        StockStatusReader reader = new StockStatusReader(mapper);
        when(mapper.selectAllStatuses()).thenReturn(List.of(stock("600000", 1), stock("000001", 0)));

        Map<String, Integer> first = reader.refresh();
        assertThat(first).containsEntry("600000", 1).containsEntry("000001", 0);
        assertThat(reader.isTradable("600000")).isTrue();
        assertThat(reader.isTradable("000001")).isFalse();
        assertThat(reader.refresh()).isEmpty();

        reader.update("600000", 0);
        assertThat(reader.isTradable("600000")).isFalse();
        when(mapper.selectAllStatuses()).thenReturn(List.of(stock("600000", 1)));
        assertThat(reader.refresh()).containsEntry("600000", 1).containsEntry("000001", null);
    }

    private static StockInfo stock(String code, int status) {
        StockInfo stock = new StockInfo();
        stock.setStockCode(code);
        stock.setStatus(status);
        return stock;
    }
}
