package com.stocksim.settlement.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 运行时对账（OBS-01）：按 user_id 游标分批核对三方口径——
 * 资金 Σfund_flow = user_account、持仓 Σposition_flow = user_position、
 * 订单 matched_* = Σdeal_order_daily（03§九.6，全部按用户本库闭环）。
 * 差异按 (batch_no, user_id, diff_type, biz_no) 幂等 upsert 进 reconcile_diff，
 * 只刷新期望/实际值，不重置已处理状态；有新差异时告警。
 */
@Service
public class ReconcileService {

    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);
    private static final DateTimeFormatter BASIC_DATE = DateTimeFormatter.BASIC_ISO_DATE;

    public static final int DIFF_FUND = 1;
    public static final int DIFF_POSITION = 2;
    public static final int DIFF_ORDER = 3;

    private final ReconcileQueryMapper queryMapper;
    private final ReconcileDiffMapper diffMapper;
    private final UserAccountMapper accountMapper;
    private final UserPositionMapper positionMapper;
    private final TradeOrderMapper orderMapper;
    private final AlertNotifier alertNotifier;
    private final ReconcileProperties properties;
    private final AtomicLong cursor = new AtomicLong(0);

    public ReconcileService(ReconcileQueryMapper queryMapper, ReconcileDiffMapper diffMapper,
                            UserAccountMapper accountMapper, UserPositionMapper positionMapper,
                            TradeOrderMapper orderMapper, AlertNotifier alertNotifier,
                            ReconcileProperties properties) {
        this.queryMapper = queryMapper;
        this.diffMapper = diffMapper;
        this.accountMapper = accountMapper;
        this.positionMapper = positionMapper;
        this.orderMapper = orderMapper;
        this.alertNotifier = alertNotifier;
        this.properties = properties;
    }

    public ReconcileResult reconcileBatch() {
        List<Long> userIds = queryMapper.selectActiveUserIds(cursor.get(), properties.getBatchSize());
        if (userIds.isEmpty() && cursor.get() > 0) {
            // 追到尾部后回到开头，全量用户分多轮轮转覆盖
            cursor.set(0);
            userIds = queryMapper.selectActiveUserIds(0, properties.getBatchSize());
        }
        if (userIds.isEmpty()) {
            return new ReconcileResult(0, 0);
        }
        cursor.set(userIds.size() < properties.getBatchSize() ? 0 : userIds.get(userIds.size() - 1));

        LocalDate tradeDate = TradeCalendar.currentTradingDay();
        String batchNo = "RC" + tradeDate.format(BASIC_DATE);
        int diffs = 0;
        for (Long userId : userIds) {
            diffs += reconcileUser(batchNo, tradeDate, userId);
        }
        if (diffs > 0) {
            log.error("[对账告警] batchNo={} 核对 {} 个用户发现 {} 条差异，已写入 reconcile_diff 待处理",
                    batchNo, userIds.size(), diffs);
            alertNotifier.send("运行时对账差异",
                    "batchNo=" + batchNo + ", users=" + userIds.size() + ", diffs=" + diffs);
        } else {
            log.debug("对账完成: batchNo={} 核对 {} 个用户无差异", batchNo, userIds.size());
        }
        return new ReconcileResult(userIds.size(), diffs);
    }

    private int reconcileUser(String batchNo, LocalDate tradeDate, Long userId) {
        return reconcileFund(batchNo, tradeDate, userId)
                + reconcilePositions(batchNo, tradeDate, userId)
                + reconcileOrders(batchNo, tradeDate, userId);
    }

    private int reconcileFund(String batchNo, LocalDate tradeDate, Long userId) {
        UserAccount account = accountMapper.selectOne(
                new LambdaQueryWrapper<UserAccount>().eq(UserAccount::getUserId, userId));
        if (account == null) {
            return 0;
        }
        FundFlowSum sum = queryMapper.selectFundSum(userId);
        BigDecimal flowBalance = sum == null ? BigDecimal.ZERO : nz(sum.getBalanceSum());
        BigDecimal flowFrozen = sum == null ? BigDecimal.ZERO : nz(sum.getFrozenSum());
        if (!neq(account.getBalance(), flowBalance) && !neq(account.getFrozenAmount(), flowFrozen)) {
            return 0;
        }
        return saveDiff(batchNo, tradeDate, userId, DIFF_FUND, "",
                "balance=" + text(account.getBalance()) + ",frozen=" + text(account.getFrozenAmount()),
                "flow_balance=" + text(flowBalance) + ",flow_frozen=" + text(flowFrozen));
    }

    private int reconcilePositions(String batchNo, LocalDate tradeDate, Long userId) {
        Map<String, PositionFlowSum> sums = new HashMap<>();
        for (PositionFlowSum sum : queryMapper.selectPositionSums(userId)) {
            sums.put(sum.getStockCode(), sum);
        }
        int diffs = 0;
        List<UserPosition> positions = positionMapper.selectList(
                new LambdaQueryWrapper<UserPosition>().eq(UserPosition::getUserId, userId));
        for (UserPosition position : positions) {
            PositionFlowSum sum = sums.remove(position.getStockCode());
            long flowQty = sum == null ? 0 : nz(sum.getQtySum());
            long flowFrozen = sum == null ? 0 : nz(sum.getFrozenSum());
            if (nz(position.getTotalQty()) != flowQty || nz(position.getFrozenQty()) != flowFrozen) {
                diffs += saveDiff(batchNo, tradeDate, userId, DIFF_POSITION, position.getStockCode(),
                        "total=" + nz(position.getTotalQty()) + ",frozen=" + nz(position.getFrozenQty()),
                        "flow_total=" + flowQty + ",flow_frozen=" + flowFrozen);
            }
        }
        // 反向：有流水无持仓行（持仓行丢失）
        for (Map.Entry<String, PositionFlowSum> rest : sums.entrySet()) {
            long flowQty = nz(rest.getValue().getQtySum());
            long flowFrozen = nz(rest.getValue().getFrozenSum());
            if (flowQty != 0 || flowFrozen != 0) {
                diffs += saveDiff(batchNo, tradeDate, userId, DIFF_POSITION, rest.getKey(),
                        "total=0,frozen=0", "flow_total=" + flowQty + ",flow_frozen=" + flowFrozen);
            }
        }
        return diffs;
    }

    private int reconcileOrders(String batchNo, LocalDate tradeDate, Long userId) {
        Map<String, OrderDailySum> dailySums = new HashMap<>();
        for (OrderDailySum sum : queryMapper.selectOrderDailySums(userId)) {
            dailySums.put(sum.getOrderNo(), sum);
        }
        int diffs = 0;
        List<TradeOrder> orders = orderMapper.selectList(
                new LambdaQueryWrapper<TradeOrder>().eq(TradeOrder::getUserId, userId));
        for (TradeOrder order : orders) {
            OrderDailySum daily = dailySums.remove(order.getOrderNo());
            long dailyQty = daily == null ? 0 : nz(daily.getQtySum());
            BigDecimal dailyAmount = daily == null ? BigDecimal.ZERO : nz(daily.getAmountSum());
            BigDecimal dailyFee = daily == null ? BigDecimal.ZERO : nz(daily.getFeeSum());
            if (nz(order.getMatchedQty()) != dailyQty
                    || neq(order.getMatchedAmount(), dailyAmount) || neq(order.getFeeAmount(), dailyFee)) {
                diffs += saveDiff(batchNo, tradeDate, userId, DIFF_ORDER, order.getOrderNo(),
                        "matched_qty=" + nz(order.getMatchedQty()) + ",matched_amount="
                                + text(order.getMatchedAmount()) + ",fee=" + text(order.getFeeAmount()),
                        "daily_qty=" + dailyQty + ",daily_amount=" + text(dailyAmount)
                                + ",daily_fee=" + text(dailyFee));
            }
        }
        // 反向：有日汇总无订单行（订单丢失）
        for (Map.Entry<String, OrderDailySum> rest : dailySums.entrySet()) {
            OrderDailySum daily = rest.getValue();
            long dailyQty = nz(daily.getQtySum());
            BigDecimal dailyAmount = nz(daily.getAmountSum());
            BigDecimal dailyFee = nz(daily.getFeeSum());
            if (dailyQty != 0 || dailyAmount.signum() != 0 || dailyFee.signum() != 0) {
                diffs += saveDiff(batchNo, tradeDate, userId, DIFF_ORDER, rest.getKey(),
                        "matched_qty=0,matched_amount=0.00,fee=0.00",
                        "daily_qty=" + dailyQty + ",daily_amount=" + text(dailyAmount)
                                + ",daily_fee=" + text(dailyFee));
            }
        }
        return diffs;
    }

    private int saveDiff(String batchNo, LocalDate tradeDate, Long userId, int diffType,
                         String bizNo, String expect, String actual) {
        ReconcileDiff diff = new ReconcileDiff();
        diff.setId(IdWorker.getId());
        diff.setBatchNo(batchNo);
        diff.setTradeDate(tradeDate);
        diff.setUserId(userId);
        diff.setDiffType(diffType);
        diff.setBizNo(bizNo);
        diff.setExpectValue(expect);
        diff.setActualValue(actual);
        // upsert 影响行数在 MySQL 中为 1/2/0，不能直接当差异条数；一条记录即一处差异
        diffMapper.upsert(diff);
        return 1;
    }

    private static boolean neq(BigDecimal left, BigDecimal right) {
        return left == null ? right != null && right.signum() != 0
                : right == null ? left.signum() != 0 : left.compareTo(right) != 0;
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static long nz(Long value) {
        return value == null ? 0L : value;
    }

    private static String text(BigDecimal value) {
        return nz(value).toPlainString();
    }
}