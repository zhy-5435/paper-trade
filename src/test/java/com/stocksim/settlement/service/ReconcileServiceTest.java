package com.stocksim.settlement.service;

import com.stocksim.account.entity.UserAccount;
import com.stocksim.account.mapper.UserAccountMapper;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.common.properties.ReconcileProperties;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.position.entity.UserPosition;
import com.stocksim.position.mapper.UserPositionMapper;
import com.stocksim.settlement.dto.FundFlowSum;
import com.stocksim.settlement.dto.OrderDailySum;
import com.stocksim.settlement.dto.PositionFlowSum;
import com.stocksim.settlement.dto.ReconcileDiff;
import com.stocksim.settlement.dto.ReconcileResult;
import com.stocksim.settlement.mapper.ReconcileDiffMapper;
import com.stocksim.settlement.mapper.ReconcileQueryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReconcileServiceTest {

    private static final Long USER = 3L;

    @Mock
    private ReconcileQueryMapper queryMapper;
    @Mock
    private ReconcileDiffMapper diffMapper;
    @Mock
    private UserAccountMapper accountMapper;
    @Mock
    private UserPositionMapper positionMapper;
    @Mock
    private TradeOrderMapper orderMapper;
    @Mock
    private AlertNotifier alertNotifier;

    private ReconcileService service;

    @BeforeEach
    void setUp() {
        ReconcileProperties properties = new ReconcileProperties();
        properties.setBatchSize(2);
        service = new ReconcileService(queryMapper, diffMapper, accountMapper, positionMapper,
                orderMapper, alertNotifier, properties);
        lenient().when(diffMapper.upsert(any(ReconcileDiff.class))).thenReturn(1);
    }

    private UserAccount account(String balance, String frozen) {
        UserAccount account = new UserAccount();
        account.setUserId(USER);
        account.setBalance(new BigDecimal(balance));
        account.setFrozenAmount(new BigDecimal(frozen));
        return account;
    }

    private FundFlowSum fundSum(String balance, String frozen) {
        FundFlowSum sum = new FundFlowSum();
        sum.setBalanceSum(new BigDecimal(balance));
        sum.setFrozenSum(new BigDecimal(frozen));
        return sum;
    }

    private UserPosition position(String stock, long total, long frozen) {
        UserPosition position = new UserPosition();
        position.setUserId(USER);
        position.setStockCode(stock);
        position.setTotalQty(total);
        position.setFrozenQty(frozen);
        return position;
    }

    private PositionFlowSum positionSum(String stock, long qty, long frozen) {
        PositionFlowSum sum = new PositionFlowSum();
        sum.setStockCode(stock);
        sum.setQtySum(qty);
        sum.setFrozenSum(frozen);
        return sum;
    }

    private TradeOrder order(String orderNo, long matchedQty, String matchedAmount, String fee) {
        TradeOrder order = new TradeOrder();
        order.setUserId(USER);
        order.setOrderNo(orderNo);
        order.setMatchedQty(matchedQty);
        order.setMatchedAmount(new BigDecimal(matchedAmount));
        order.setFeeAmount(new BigDecimal(fee));
        return order;
    }

    private OrderDailySum dailySum(String orderNo, long qty, String amount, String fee) {
        OrderDailySum sum = new OrderDailySum();
        sum.setOrderNo(orderNo);
        sum.setQtySum(qty);
        sum.setAmountSum(new BigDecimal(amount));
        sum.setFeeSum(new BigDecimal(fee));
        return sum;
    }

    private void oneUser() {
        when(queryMapper.selectActiveUserIds(0L, 2)).thenReturn(List.of(USER));
    }

    @Test
    void 三方一致_不写差异不告警() {
        oneUser();
        when(accountMapper.selectOne(any())).thenReturn(account("1000.00", "500.00"));
        when(queryMapper.selectFundSum(USER)).thenReturn(fundSum("1000.00", "500.00"));
        when(positionMapper.selectList(any())).thenReturn(List.of(position("600000", 100, 0)));
        when(queryMapper.selectPositionSums(USER)).thenReturn(List.of(positionSum("600000", 100, 0)));
        when(orderMapper.selectList(any())).thenReturn(List.of(order("B1", 100, "990.00", "5.00")));
        when(queryMapper.selectOrderDailySums(USER)).thenReturn(List.of(dailySum("B1", 100, "990.0000", "5.00")));

        ReconcileResult result = service.reconcileBatch();

        assertThat(result.users()).isEqualTo(1);
        assertThat(result.diffs()).isZero();
        verify(diffMapper, never()).upsert(any());
        verify(alertNotifier, never()).send(anyString(), anyString());
    }

    @Test
    void 资金差异_写账户级差异并告警() {
        oneUser();
        when(accountMapper.selectOne(any())).thenReturn(account("1000.00", "500.00"));
        when(queryMapper.selectFundSum(USER)).thenReturn(fundSum("900.00", "500.00"));
        when(positionMapper.selectList(any())).thenReturn(List.of());
        when(queryMapper.selectPositionSums(USER)).thenReturn(List.of());
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(queryMapper.selectOrderDailySums(USER)).thenReturn(List.of());

        ReconcileResult result = service.reconcileBatch();

        assertThat(result.diffs()).isEqualTo(1);
        ArgumentCaptor<ReconcileDiff> diff = ArgumentCaptor.forClass(ReconcileDiff.class);
        verify(diffMapper).upsert(diff.capture());
        assertThat(diff.getValue().getDiffType()).isEqualTo(ReconcileService.DIFF_FUND);
        assertThat(diff.getValue().getBizNo()).isEmpty();
        assertThat(diff.getValue().getUserId()).isEqualTo(USER);
        assertThat(diff.getValue().getBatchNo()).startsWith("RC");
        assertThat(diff.getValue().getTradeDate()).isEqualTo(TradeCalendar.currentTradingDay());
        assertThat(diff.getValue().getExpectValue()).isEqualTo("balance=1000.00,frozen=500.00");
        assertThat(diff.getValue().getActualValue()).isEqualTo("flow_balance=900.00,flow_frozen=500.00");
        verify(alertNotifier).send(eq("运行时对账差异"), anyString());
    }

    @Test
    void 持仓差异_含反向流水无持仓行() {
        oneUser();
        when(accountMapper.selectOne(any())).thenReturn(account("1000.00", "0.00"));
        when(queryMapper.selectFundSum(USER)).thenReturn(fundSum("1000.00", "0.00"));
        when(positionMapper.selectList(any())).thenReturn(List.of(position("600000", 100, 0)));
        when(queryMapper.selectPositionSums(USER)).thenReturn(List.of(
                positionSum("600000", 80, 0), positionSum("000007", 200, 0)));
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(queryMapper.selectOrderDailySums(USER)).thenReturn(List.of());

        ReconcileResult result = service.reconcileBatch();

        assertThat(result.diffs()).isEqualTo(2);
        ArgumentCaptor<ReconcileDiff> diffs = ArgumentCaptor.forClass(ReconcileDiff.class);
        verify(diffMapper, times(2)).upsert(diffs.capture());
        assertThat(diffs.getAllValues().get(0).getDiffType()).isEqualTo(ReconcileService.DIFF_POSITION);
        assertThat(diffs.getAllValues().get(0).getBizNo()).isEqualTo("600000");
        assertThat(diffs.getAllValues().get(0).getActualValue()).isEqualTo("flow_total=80,flow_frozen=0");
        assertThat(diffs.getAllValues().get(1).getBizNo()).isEqualTo("000007");
        assertThat(diffs.getAllValues().get(1).getExpectValue()).isEqualTo("total=0,frozen=0");
    }

    @Test
    void 订单差异_日汇总缺失() {
        oneUser();
        when(accountMapper.selectOne(any())).thenReturn(account("1000.00", "0.00"));
        when(queryMapper.selectFundSum(USER)).thenReturn(fundSum("1000.00", "0.00"));
        when(positionMapper.selectList(any())).thenReturn(List.of());
        when(queryMapper.selectPositionSums(USER)).thenReturn(List.of());
        when(orderMapper.selectList(any())).thenReturn(List.of(order("B1", 100, "990.00", "5.00")));
        when(queryMapper.selectOrderDailySums(USER)).thenReturn(List.of());

        ReconcileResult result = service.reconcileBatch();

        assertThat(result.diffs()).isEqualTo(1);
        ArgumentCaptor<ReconcileDiff> diff = ArgumentCaptor.forClass(ReconcileDiff.class);
        verify(diffMapper).upsert(diff.capture());
        assertThat(diff.getValue().getDiffType()).isEqualTo(ReconcileService.DIFF_ORDER);
        assertThat(diff.getValue().getBizNo()).isEqualTo("B1");
        assertThat(diff.getValue().getExpectValue())
                .isEqualTo("matched_qty=100,matched_amount=990.00,fee=5.00");
        assertThat(diff.getValue().getActualValue())
                .isEqualTo("daily_qty=0,daily_amount=0,daily_fee=0");
    }

    @Test
    void 游标到尾回绕重新扫描() {
        when(accountMapper.selectOne(any())).thenReturn(null);
        when(queryMapper.selectActiveUserIds(0L, 2)).thenReturn(List.of(1L, 2L), List.of(1L));
        when(queryMapper.selectActiveUserIds(2L, 2)).thenReturn(List.of());

        ReconcileResult first = service.reconcileBatch();
        ReconcileResult second = service.reconcileBatch();

        assertThat(first.users()).isEqualTo(2);
        assertThat(second.users()).isEqualTo(1);
        verify(queryMapper).selectActiveUserIds(2L, 2);
        verify(queryMapper, times(2)).selectActiveUserIds(0L, 2);
    }

    @Test
    void 空用户集直接返回() {
        when(queryMapper.selectActiveUserIds(0L, 2)).thenReturn(List.of());

        ReconcileResult result = service.reconcileBatch();

        assertThat(result.users()).isZero();
        assertThat(result.diffs()).isZero();
        verify(diffMapper, never()).upsert(any());
        verify(alertNotifier, never()).send(anyString(), anyString());
    }
}