package com.stocksim.match.engine;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.settlement.mapper.SettlementBatchMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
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
    private DealRecordMapper dealRecordMapper;
    @Mock
    private MatchDispatcher dispatcher;
    @Mock
    private MatchStats stats;

    private MatchProperties properties;
    private MatchSweeper sweeper;

    @BeforeEach
    void setUp() {
        properties = new MatchProperties();
        properties.setSweeperBatchSize(500);
        sweeper = new MatchSweeper(tradeOrderMapper, stockQuoteMapper, settlementBatchMapper,
                dealRecordMapper, dispatcher, properties, stats);
    }

    private TradeOrder order(long id, String orderNo, String stockCode) {
        TradeOrder o = new TradeOrder();
        o.setId(id);
        o.setOrderNo(orderNo);
        o.setStockCode(stockCode);
        return o;
    }

    private TradeOrder fullOrder(long id, String orderNo, long entrustQty) {
        TradeOrder o = order(id, orderNo, "600000");
        o.setUserId(2L);
        o.setDirection(1);
        o.setEntrustPrice(new BigDecimal("10.00"));
        o.setEntrustQty(entrustQty);
        o.setCreateTime(LocalDateTime.of(2026, 11, 13, 9, 30));
        return o;
    }

    private OrderDealQty dealQty(String orderNo, long qty) {
        OrderDealQty row = new OrderDealQty();
        row.setOrderNo(orderNo);
        row.setDealQty(qty);
        return row;
    }

    @Test
    void scansUnionOfQuoteAndUnfinishedSettlementDates() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of(D2));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(fullOrder(1, "O1", 100)));
        TradeOrder second = fullOrder(2, "O2", 100);
        second.setStockCode("600001");
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D2), eq(0L), anyInt()))
                .thenReturn(List.of(second));
        when(dispatcher.contains("600000", "O1")).thenReturn(false);
        when(dispatcher.contains("600001", "O2")).thenReturn(false);
        when(dealRecordMapper.selectDealQtyByOrderNos(any())).thenReturn(List.of());

        sweeper.sweepOnce();

        ArgumentCaptor<OrderSnapshot> captor = ArgumentCaptor.forClass(OrderSnapshot.class);
        verify(dispatcher, times(2)).dispatchSweep(captor.capture());
        assertThat(captor.getAllValues()).extracting(OrderSnapshot::orderNo)
                .containsExactly("O1", "O2");
        verify(dispatcher).tick("600000");
        verify(dispatcher).tick("600001");
    }

    @Test
    void cursorAdvancesAndWrapsWhenDateExhausted() {
        properties.setSweeperBatchSize(2);
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(D1, 0L, 2))
                .thenReturn(List.of(fullOrder(10, "O1", 100), fullOrder(20, "O2", 100)));
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(D1, 20L, 2))
                .thenReturn(List.of(fullOrder(30, "O3", 100)));
        when(dispatcher.contains("600000", "O1")).thenReturn(true);
        when(dispatcher.contains("600000", "O2")).thenReturn(true);
        when(dispatcher.contains("600000", "O3")).thenReturn(true);

        sweeper.sweepOnce();
        sweeper.sweepOnce();
        sweeper.sweepOnce();

        verify(dispatcher, times(3)).tick("600000");
        verify(dispatcher, never()).dispatchSweep(any(OrderSnapshot.class));
        verify(tradeOrderMapper).selectOpenByTradeDateAfterCursor(D1, 20L, 2);
        verify(tradeOrderMapper, times(2)).selectOpenByTradeDateAfterCursor(D1, 0L, 2);
    }

    @Test
    void triggersOncePerStock() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(fullOrder(1, "O1", 100), fullOrder(2, "O2", 100)));
        when(dispatcher.contains("600000", "O1")).thenReturn(true);
        when(dispatcher.contains("600000", "O2")).thenReturn(true);

        sweeper.sweepOnce();

        verify(dispatcher, times(1)).tick("600000");
    }

    @Test
    void aggregatesOnlyMissingOrdersAndDispatchesEveryPositiveRemain() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(fullOrder(1, "O1", 100), fullOrder(2, "O2", 200),
                        fullOrder(3, "O3", 100)));
        when(dispatcher.contains("600000", "O1")).thenReturn(true);
        when(dispatcher.contains("600000", "O2")).thenReturn(false);
        when(dispatcher.contains("600000", "O3")).thenReturn(false);
        when(dealRecordMapper.selectDealQtyByOrderNos(List.of("O2", "O3")))
                .thenReturn(List.of(dealQty("O2", 50), dealQty("O3", 100)));

        sweeper.sweepOnce();

        ArgumentCaptor<OrderSnapshot> captor = ArgumentCaptor.forClass(OrderSnapshot.class);
        verify(dispatcher).dispatchSweep(captor.capture());
        assertThat(captor.getValue().orderNo()).isEqualTo("O2");
        assertThat(captor.getValue().qty()).isEqualTo(150);
        verify(dispatcher).tick("600000");
        verify(dealRecordMapper).selectDealQtyByOrderNos(List.of("O2", "O3"));
    }

    @Test
    void ticksRegisteredStockWithoutAggregation() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of(D1));
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());
        when(tradeOrderMapper.selectOpenByTradeDateAfterCursor(eq(D1), eq(0L), anyInt()))
                .thenReturn(List.of(fullOrder(1, "O1", 100)));
        when(dispatcher.contains("600000", "O1")).thenReturn(true);

        sweeper.sweepOnce();

        verifyNoInteractions(dealRecordMapper);
        verify(dispatcher).tick("600000");
        verify(dispatcher, never()).dispatchSweep(any(OrderSnapshot.class));
    }

    @Test
    void noDatesNoOrderScan() {
        when(stockQuoteMapper.selectTradeDates()).thenReturn(List.of());
        when(settlementBatchMapper.selectUnfinishedTradeDates()).thenReturn(List.of());

        sweeper.sweepOnce();

        verifyNoInteractions(tradeOrderMapper, dispatcher);
    }
}
