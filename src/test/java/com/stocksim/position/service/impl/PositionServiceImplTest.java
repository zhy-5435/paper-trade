package com.stocksim.position.service.impl;

import com.stocksim.common.BizException;
import com.stocksim.position.dto.PositionResponse;
import com.stocksim.position.entity.PositionFlow;
import com.stocksim.position.entity.UserPosition;
import com.stocksim.position.mapper.PositionFlowMapper;
import com.stocksim.position.mapper.UserPositionMapper;
import com.stocksim.stock.dto.QuoteResponse;
import com.stocksim.stock.service.QuoteService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class PositionServiceImplTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 17);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 18);

    @Mock
    private UserPositionMapper userPositionMapper;
    @Mock
    private PositionFlowMapper positionFlowMapper;
    @Mock
    private QuoteService quoteService;
    @InjectMocks
    private PositionServiceImpl positionService;

    private UserPosition position(long total, long frozen, long today, String cost, String avg) {
        UserPosition p = new UserPosition();
        p.setId(10L);
        p.setUserId(3L);
        p.setStockCode("600000");
        p.setTotalQty(total);
        p.setFrozenQty(frozen);
        p.setTodayBuyQty(today);
        p.setCostAmount(new BigDecimal(cost));
        p.setAvgCostPrice(new BigDecimal(avg));
        p.setVersion(0);
        return p;
    }

    private QuoteResponse quote(String code, String latest) {
        return new QuoteResponse(code, null, null, null, new BigDecimal(latest),
                null, null, null, null, null, null, null, null);
    }

    private QuoteResponse quote(String code, String latest, LocalDate tradeDate) {
        return new QuoteResponse(code, tradeDate, null, null, new BigDecimal(latest),
                null, null, null, null, null, null, null, null);
    }

    @Test
    void 买入新建持仓_成本含费用加权() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(null);
        when(userPositionMapper.insert(any(UserPosition.class))).thenReturn(1);

        positionService.addOnBuy(3L, "600000", 100, LocalDate.of(2026, 11, 17),
                new BigDecimal("980.00"), new BigDecimal("5.00"), new BigDecimal("9.80"), "D1B1", "D1");

        ArgumentCaptor<UserPosition> insertCaptor = ArgumentCaptor.forClass(UserPosition.class);
        verify(userPositionMapper).insert(insertCaptor.capture());
        UserPosition inserted = insertCaptor.getValue();
        assertThat(inserted.getTotalQty()).isEqualTo(100);
        assertThat(inserted.getTodayBuyQty()).isEqualTo(100);
        assertThat(inserted.getTodayBuyDate()).isEqualTo(LocalDate.of(2026, 11, 17));
        assertThat(inserted.getCostAmount()).isEqualByComparingTo("985.00");
        assertThat(inserted.getAvgCostPrice()).isEqualByComparingTo("9.8500");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PositionFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(positionFlowMapper).insertBatch(flowCaptor.capture());
        PositionFlow flow = flowCaptor.getValue().get(0);
        assertThat(flow.getChangeType()).isEqualTo(1);
        assertThat(flow.getChangeQty()).isEqualTo(100);
        assertThat(flow.getChangeFrozen()).isEqualTo(0);
        assertThat(flow.getTotalQtyBefore()).isEqualTo(0);
        assertThat(flow.getTotalQtyAfter()).isEqualTo(100);
        assertThat(flow.getCostBefore()).isEqualByComparingTo("0.00");
        assertThat(flow.getCostAfter()).isEqualByComparingTo("985.00");
        assertThat(flow.getDealPrice()).isEqualByComparingTo("9.80");
    }

    @Test
    void 买入加仓_加权平均成本() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(100, 0, 100, "985.00", "9.8500"));
        when(userPositionMapper.addOnBuyForBooking(eq(3L), eq("600000"), eq(100L), eq(200L), any(), any(), any(), any()))
                .thenReturn(1);

        positionService.addOnBuy(3L, "600000", 100, LocalDate.of(2026, 11, 17),
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("10.00"), "D2B1", "D2");

        verify(userPositionMapper).addOnBuyForBooking(3L, "600000", 100L, 200L,
                LocalDate.of(2026, 11, 17), new BigDecimal("1000.00"), new BigDecimal("5.00"),
                new BigDecimal("9.9500"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PositionFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(positionFlowMapper).insertBatch(flowCaptor.capture());
        assertThat(flowCaptor.getValue().get(0).getTotalQtyAfter()).isEqualTo(200);
        assertThat(flowCaptor.getValue().get(0).getCostAfter()).isEqualByComparingTo("1990.00");
    }

    @Test
    void 卖出部分_均价结转并同步解冻() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(200, 100, 0, "1990.00", "9.9500"));
        when(userPositionMapper.reduceOnSellForBooking(eq(3L), eq("600000"), eq(100L), any(), any())).thenReturn(1);

        positionService.reduceOnSell(3L, "600000", 100, new BigDecimal("9.90"), "D1S2", "D1");

        verify(userPositionMapper).reduceOnSellForBooking(3L, "600000", 100L,
                new BigDecimal("995.00"), new BigDecimal("9.9500"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PositionFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(positionFlowMapper).insertBatch(flowCaptor.capture());
        PositionFlow flow = flowCaptor.getValue().get(0);
        assertThat(flow.getChangeType()).isEqualTo(2);
        assertThat(flow.getChangeQty()).isEqualTo(-100);
        assertThat(flow.getChangeFrozen()).isEqualTo(-100);
        assertThat(flow.getCostAfter()).isEqualByComparingTo("995.00");
    }

    @Test
    void 卖出清仓_成本归零防残留() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(100, 100, 0, "995.00", "9.9500"));
        when(userPositionMapper.reduceOnSellForBooking(eq(3L), eq("600000"), eq(100L), any(), any())).thenReturn(1);

        positionService.reduceOnSell(3L, "600000", 100, new BigDecimal("10.00"), "D1S2", "D1");

        verify(userPositionMapper).reduceOnSellForBooking(3L, "600000", 100L,
                BigDecimal.ZERO, BigDecimal.ZERO);
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PositionFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(positionFlowMapper).insertBatch(flowCaptor.capture());
        assertThat(flowCaptor.getValue().get(0).getCostAfter()).isEqualByComparingTo("0.00");
    }

    @Test
    void 冻结_条件更新增加冻结并写流水() {
        when(userPositionMapper.freezeForOrder(3L, "600000", 200, D1)).thenReturn(1);
        when(positionFlowMapper.insertFreezeFlow(anyLong(), eq("O1P4"), eq(3L), eq("600000"), eq(200L), eq("O1")))
                .thenReturn(1);

        positionService.freeze(3L, "600000", 200, D1, "O1P4", "O1");

        verify(userPositionMapper).freezeForOrder(3L, "600000", 200, D1);
        verify(positionFlowMapper).insertFreezeFlow(anyLong(), eq("O1P4"), eq(3L), eq("600000"), eq(200L), eq("O1"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
        verify(userPositionMapper, never()).selectOne(any());
    }

    @Test
    void 冻结_T1当日买入不可卖_3003() {
        UserPosition p = position(100, 0, 100, "1000.00", "10.0000");
        p.setTodayBuyDate(D1);
        when(userPositionMapper.freezeForOrder(3L, "600000", 1, D1)).thenReturn(0);
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(p);

        assertThatThrownBy(() -> positionService.freeze(3L, "600000", 1, D1, "O1P4", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(3003);
        verify(positionFlowMapper, never()).insertFreezeFlow(anyLong(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void 同一交易日加仓_今日买入累计() {
        UserPosition p = position(100, 0, 100, "985.00", "9.8500");
        p.setTodayBuyDate(D1);
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(p);
        when(userPositionMapper.addOnBuyForBooking(eq(3L), eq("600000"), eq(100L), anyLong(), any(), any(), any(), any()))
                .thenReturn(1);

        positionService.addOnBuy(3L, "600000", 100, D1, new BigDecimal("1000.00"),
                new BigDecimal("5.00"), new BigDecimal("10.00"), "D1B2", "D1");

        verify(userPositionMapper).addOnBuyForBooking(3L, "600000", 100L, 200L, D1,
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("9.9500"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
    }

    @Test
    void 新交易日首笔_今日桶重置() {
        UserPosition p = position(100, 0, 100, "985.00", "9.8500");
        p.setTodayBuyDate(D1);
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(p);
        when(userPositionMapper.addOnBuyForBooking(eq(3L), eq("600000"), eq(100L), anyLong(), any(), any(), any(), any()))
                .thenReturn(1);

        positionService.addOnBuy(3L, "600000", 100, D2, new BigDecimal("1000.00"),
                new BigDecimal("5.00"), new BigDecimal("10.00"), "D2B1", "D2");

        verify(userPositionMapper).addOnBuyForBooking(3L, "600000", 100L, 100L, D2,
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("9.9500"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
    }

    @Test
    void 旧交易日晚到记账_不复活当日冻结() {
        UserPosition p = position(100, 0, 100, "985.00", "9.8500");
        p.setTodayBuyDate(D2);
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(p);
        when(userPositionMapper.addOnBuyForBooking(eq(3L), eq("600000"), eq(100L), anyLong(), any(), any(), any(), any()))
                .thenReturn(1);

        positionService.addOnBuy(3L, "600000", 100, D1, new BigDecimal("1000.00"),
                new BigDecimal("5.00"), new BigDecimal("10.00"), "D1B1", "D1");

        verify(userPositionMapper).addOnBuyForBooking(3L, "600000", 100L, 100L, D2,
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("9.9500"));
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
    }

    @Test
    void 日切后昨日买入可卖_T1放行() {
        when(userPositionMapper.freezeForOrder(3L, "600000", 300, D2)).thenReturn(1);
        when(positionFlowMapper.insertFreezeFlow(anyLong(), eq("O2P4"), eq(3L), eq("600000"), eq(300L), eq("O2")))
                .thenReturn(1);

        positionService.freeze(3L, "600000", 300, D2, "O2P4", "O2");

        verify(userPositionMapper).freezeForOrder(3L, "600000", 300, D2);
    }

    @Test
    void 冻结_已冻结部分排除_2003() {
        when(userPositionMapper.freezeForOrder(3L, "600000", 300, D1)).thenReturn(0);
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(1000, 800, 0, "10000.00", "10.0000"));

        assertThatThrownBy(() -> positionService.freeze(3L, "600000", 300, D1, "O1P4", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(2003);
    }

    @Test
    void 解冻_冻结减少流水勾稽() {
        when(userPositionMapper.selectOne(any())).thenReturn(position(1000, 200, 0, "10000.00", "10.0000"));
        when(userPositionMapper.updateById(any(UserPosition.class))).thenReturn(1);

        positionService.unfreeze(3L, "600000", 200, "O1C5", "O1");

        ArgumentCaptor<PositionFlow> flowCaptor = ArgumentCaptor.forClass(PositionFlow.class);
        verify(positionFlowMapper).insert(flowCaptor.capture());
        PositionFlow flow = flowCaptor.getValue();
        assertThat(flow.getChangeType()).isEqualTo(5);
        assertThat(flow.getChangeFrozen()).isEqualTo(-200);
        assertThat(flow.getFrozenQtyBefore()).isEqualTo(200);
        assertThat(flow.getFrozenQtyAfter()).isEqualTo(0);
    }

    @Test
    void 卖出条件更新0行_冻结不足5001且仅失败回读一次() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(100, 0, 0, "995.00", "9.9500"));
        when(userPositionMapper.reduceOnSellForBooking(eq(3L), eq("600000"), eq(100L), any(), any())).thenReturn(0);
        when(userPositionMapper.selectOne(any())).thenReturn(position(100, 0, 0, "995.00", "9.9500"));

        assertThatThrownBy(() -> positionService.reduceOnSell(3L, "600000", 100, new BigDecimal("10.00"), "D1S2", "D1"))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        verify(userPositionMapper).selectOne(any());
        verify(positionFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 买入条件更新0行_5001且不写流水() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000"))
                .thenReturn(position(100, 0, 0, "995.00", "9.9500"));
        when(userPositionMapper.addOnBuyForBooking(eq(3L), eq("600000"), eq(100L), anyLong(), any(), any(), any(), any()))
                .thenReturn(0);
        when(userPositionMapper.selectOne(any())).thenReturn(position(100, 0, 0, "995.00", "9.9500"));

        assertThatThrownBy(() -> positionService.addOnBuy(3L, "600000", 100, D1, new BigDecimal("1000.00"),
                new BigDecimal("5.00"), new BigDecimal("10.00"), "D1B1", "D1"))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        verify(userPositionMapper).selectOne(any());
        verify(positionFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 买入tradeDate为空_抛1001() {
        assertThatThrownBy(() -> positionService.addOnBuy(3L, "600000", 100, null,
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("10.00"), "D1B1", "D1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1001);
        verify(positionFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 冻结流水写入0行_单次即抛5001() {
        when(userPositionMapper.freezeForOrder(3L, "600000", 200, D1)).thenReturn(1);
        when(positionFlowMapper.insertFreezeFlow(anyLong(), eq("O1P4"), eq(3L), eq("600000"), eq(200L), eq("O1")))
                .thenReturn(0);

        assertThatThrownBy(() -> positionService.freeze(3L, "600000", 200, D1, "O1P4", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(userPositionMapper, never()).updateById(any(UserPosition.class));
        verify(userPositionMapper, never()).selectByUserStockForUpdate(any(), any());
    }

    @Test
    void 新建持仓唯一键冲突_抛5001由调用方重试() {
        when(userPositionMapper.selectByUserStockForUpdate(3L, "600000")).thenReturn(null);
        when(userPositionMapper.insert(any(UserPosition.class))).thenThrow(new DuplicateKeyException("uk_user_stock"));

        assertThatThrownBy(() -> positionService.addOnBuy(3L, "600000", 100, LocalDate.of(2026, 11, 17),
                new BigDecimal("980.00"), new BigDecimal("5.00"), new BigDecimal("9.80"), "D1B1", "D1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(positionFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 持仓查询_实时市值浮盈盈亏比() {
        when(userPositionMapper.selectList(any())).thenReturn(List.of(position(1000, 0, 0, "10000.00", "10.0000")));
        when(quoteService.batchQuotes(any())).thenReturn(List.of(quote("600000", "10.50")));

        List<PositionResponse> result = positionService.listPositions(3L);

        assertThat(result).hasSize(1);
        PositionResponse resp = result.get(0);
        assertThat(resp.marketValue()).isEqualByComparingTo("10500.00");
        assertThat(resp.floatingPnl()).isEqualByComparingTo("500.00");
        assertThat(resp.pnlRatio()).isEqualByComparingTo("0.0500");
        assertThat(resp.availableQty()).isEqualTo(1000);
        assertThat(resp.latestPrice()).isEqualByComparingTo("10.50");
    }

    @Test
    void 持仓查询_可卖数量扣冻结与T1() {
        when(userPositionMapper.selectList(any())).thenReturn(List.of(position(1000, 200, 300, "10000.00", "10.0000")));
        when(quoteService.batchQuotes(any())).thenReturn(List.of(quote("600000", "10.00")));

        List<PositionResponse> result = positionService.listPositions(3L);

        assertThat(result.get(0).availableQty()).isEqualTo(500);
    }

    @Test
    void 列表_行情已推进_昨日今日买入不再冻结() {
        UserPosition p = position(1000, 0, 300, "10000.00", "10.0000");
        p.setTodayBuyDate(D1);
        when(userPositionMapper.selectList(any())).thenReturn(List.of(p));
        when(quoteService.batchQuotes(any())).thenReturn(List.of(quote("600000", "10.00", D2)));

        List<PositionResponse> result = positionService.listPositions(3L);

        assertThat(result.get(0).todayBuyQty()).isZero();
        assertThat(result.get(0).availableQty()).isEqualTo(1000);
    }

    @Test
    void 总市值_多持仓求和() {
        UserPosition p1 = position(1000, 0, 0, "10000.00", "10.0000");
        UserPosition p2 = position(100, 0, 0, "500.00", "5.0000");
        p2.setStockCode("000007");
        when(userPositionMapper.selectList(any())).thenReturn(List.of(p1, p2));
        when(quoteService.batchQuotes(any())).thenReturn(List.of(quote("600000", "10.50"), quote("000007", "5.25")));

        BigDecimal total = positionService.totalMarketValue(3L);

        assertThat(total).isEqualByComparingTo("11025.00");
    }

    @Test
    void 非法股数拒绝() {
        assertThatThrownBy(() -> positionService.freeze(3L, "600000", 0, D1, "O1P4", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1001);
    }
}