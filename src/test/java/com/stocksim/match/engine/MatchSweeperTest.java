package com.stocksim.match.engine;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.settlement.mapper.SettlementBatchMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MatchSweeperTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 13);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 14);

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private StockQuoteMapper stockQuoteMapper;
    @Mock
    private SettlementBatchMapper settlementBatchMapper;
    @Mock
    private MatchDispatcher dispatcher;

    private MatchProperties properties;
    private MatchSweeper sweeper;

    @BeforeEach
    void setUp() {
        properties = new MatchProperties();
        properties.setSweeperBatchSize(500);
        sweeper = new MatchSweeper(tradeOrderMapper, stockQuoteMapper, settlementBatchMapper,
                dispatcher, properties);
    }

    private TradeOrder order(long id, String orderNo, String stockCode) {
        TradeOrder o = new TradeOrder();
        o.setId(id);
        o.setOrderNo(orderNo);
        o.setStockCode(stockCode);
        return o;
    }

    @Test
    void scansUnionOfQuoteAndUnfinishedSettlementDates() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of(D2));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(order(1, "O1", "600000")));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D2), eq(0L), anyInt()))
                .thenReturn(List.of(order(2, "O2", "600001")));

        sweeper.sweepOnce();

        verify(dispatcher).dispatchSweep("600000", "O1");
        verify(dispatcher).dispatchSweep("600001", "O2");
    }

    @Test
    void cursorAdvancesAndWrapsWhenDateExhausted() {
        properties.setSweeperBatchSize(2);
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(D1, 0L, 2))
                .thenReturn(List.of(order(10, "O1", "600000"), order(20, "O2", "600000")));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(D1, 20L, 2))
                .thenReturn(List.of(order(30, "O3", "600000")));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(D1, 0L, 2))
                .thenReturn(List.of(order(10, "O1", "600000"), order(20, "O2", "600000")));

        sweeper.sweepOnce();
        sweeper.sweepOnce();
        sweeper.sweepOnce();

        verify(dispatcher, times(3)).dispatchSweep(eq("600000"), any());
        verify(tradeOrderMapper).selectOpenByTradeDateAfterCursor(D1, 20L, 2);
        verify(tradeOrderMapper, times(2)).selectOpenByTradeDateAfterCursor(D1, 0L, 2);
    }

    @Test
    void triggersOncePerStock() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(order(1, "O1", "600000"), order(2, "O2", "600000")));

        sweeper.sweepOnce();

        verify(dispatcher, times(1)).dispatchSweep("600000", "O1");
    }

    @Test
    void noDatesNoOrderScan() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of());
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());

        sweeper.sweepOnce();

        verifyNoInteractions(tradeOrderMapper, dispatcher);
    }
}
