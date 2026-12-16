package com.stocksim.position.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.stocksim.common.Amounts;
import com.stocksim.common.BizException;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.PageResult;
import com.stocksim.common.Pages;
import com.stocksim.position.dto.PositionFlowResponse;
import com.stocksim.position.dto.PositionResponse;
import com.stocksim.position.entity.PositionFlow;
import com.stocksim.position.entity.UserPosition;
import com.stocksim.position.mapper.PositionFlowMapper;
import com.stocksim.position.mapper.UserPositionMapper;
import com.stocksim.position.service.PositionService;
import com.stocksim.stock.dto.QuoteResponse;
import com.stocksim.stock.service.QuoteService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class PositionServiceImpl implements PositionService {

    private final UserPositionMapper userPositionMapper;
    private final PositionFlowMapper positionFlowMapper;
    private final QuoteService quoteService;

    public PositionServiceImpl(UserPositionMapper userPositionMapper, PositionFlowMapper positionFlowMapper,
                               QuoteService quoteService) {
        this.userPositionMapper = userPositionMapper;
        this.positionFlowMapper = positionFlowMapper;
        this.quoteService = quoteService;
    }

    @Override
    public List<PositionResponse> listPositions(Long userId) {
        return computePositions(userId);
    }

    @Override
    public PositionResponse getPosition(Long userId, String stockCode) {
        UserPosition position = findByUserStock(userId, stockCode);
        if (position == null) {
            return null;
        }
        List<QuoteResponse> quotes = quoteService.batchQuotes(List.of(stockCode));
        return toResponse(position, quotes.isEmpty() ? null : quotes.get(0));
    }

    @Override
    public PageResult<PositionFlowResponse> listFlows(Long userId, long page, long size, String stockCode) {
        Page<PositionFlow> result = positionFlowMapper.selectPage(
                Pages.normalize(page, size),
                new LambdaQueryWrapper<PositionFlow>()
                        .eq(PositionFlow::getUserId, userId)
                        .eq(stockCode != null && !stockCode.isBlank(), PositionFlow::getStockCode, stockCode)
                        .orderByDesc(PositionFlow::getCreateTime)
                        .orderByDesc(PositionFlow::getId));
        List<PositionFlowResponse> records = result.getRecords().stream().map(this::toFlowResponse).toList();
        return PageResult.of(records, result.getTotal(), result.getCurrent(), result.getSize());
    }

    @Override
    public BigDecimal totalMarketValue(Long userId) {
        return computePositions(userId).stream()
                .map(PositionResponse::marketValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Override
    @Transactional
    public void freeze(Long userId, String stockCode, long qty, LocalDate tradeDate, String flowNo, String bizNo) {
        requirePositiveQty(qty);
        if (tradeDate == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "行情交易日缺失");
        }
        if (userPositionMapper.freezeForOrder(userId, stockCode, qty, tradeDate) == 0) {
            throw freezeFailure(userId, stockCode, qty, tradeDate);
        }
        if (positionFlowMapper.insertFreezeFlow(IdWorker.getId(), flowNo, userId, stockCode, qty, bizNo) == 0) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "持仓冻结流水写入失败");
        }
    }

    /** 条件 UPDATE 0 行才回读最新行归因；T+1 与可卖不足语义与受理前校验一致 */
    private BizException freezeFailure(Long userId, String stockCode, long qty, LocalDate tradeDate) {
        UserPosition current = userPositionMapper.selectByUserStockForUpdate(userId, stockCode);
        if (current == null) {
            return new BizException(ErrorCode.POSITION_NOT_ENOUGH, "持仓不存在");
        }
        if (availableQty(current, tradeDate) < qty) {
            if (current.getTotalQty() - current.getFrozenQty() >= qty) {
                return new BizException(ErrorCode.T_PLUS_ONE, "当日买入股份当日不可卖");
            }
            return new BizException(ErrorCode.POSITION_NOT_ENOUGH, "可卖持仓不足");
        }
        return new BizException(ErrorCode.SYSTEM_BUSY, "持仓冻结失败");
    }

    @Override
    @Transactional
    public void unfreeze(Long userId, String stockCode, long qty, String flowNo, String bizNo) {
        requirePositiveQty(qty);
        UserPosition position = requirePosition(userId, stockCode);
        UserPosition update = new UserPosition();
        update.setId(position.getId());
        update.setVersion(position.getVersion());
        update.setFrozenQty(position.getFrozenQty() - qty);
        casUpdate(update);
        positionFlowMapper.insert(buildFlow(position, 5, 0L, -qty, null, position.getCostAmount(), flowNo, bizNo));
    }

    @Override
    @Transactional(noRollbackFor = {BookingInvariantException.class, DataIntegrityViolationException.class})
    public void addOnBuy(Long userId, String stockCode, long qty, LocalDate tradeDate, BigDecimal dealAmount,
                         BigDecimal fee, BigDecimal dealPrice, String flowNo, String bizNo) {
        List<PositionFlow> flows = new ArrayList<>(1);
        addOnBuy(userId, stockCode, qty, tradeDate, dealAmount, fee, dealPrice, flowNo, bizNo, flows);
        flush(flows);
    }

    @Override
    @Transactional(noRollbackFor = {BookingInvariantException.class, DataIntegrityViolationException.class})
    public void addOnBuy(Long userId, String stockCode, long qty, LocalDate tradeDate, BigDecimal dealAmount,
                         BigDecimal fee, BigDecimal dealPrice, String flowNo, String bizNo,
                         List<PositionFlow> sink) {
        requirePositiveQty(qty);
        if (tradeDate == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "行情交易日缺失");
        }
        if (dealAmount == null || dealAmount.signum() < 0 || fee == null || fee.signum() < 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "成交金额或费用非法");
        }
        UserPosition before = userPositionMapper.selectByUserStockForUpdate(userId, stockCode);
        boolean isNew = before == null;
        if (isNew) {
            before = zeroPosition(userId, stockCode);
        }
        long newTotal = before.getTotalQty() + qty;
        BigDecimal newCost = before.getCostAmount().add(dealAmount).add(fee);
        BigDecimal newAvg = newCost.divide(BigDecimal.valueOf(newTotal), 4, RoundingMode.HALF_UP);
        TodayBucket today = rollTodayBucket(before, tradeDate, qty);
        long newToday = today.qty();
        if (isNew) {
            UserPosition insert = new UserPosition();
            insert.setUserId(userId);
            insert.setStockCode(stockCode);
            insert.setTotalQty(newTotal);
            insert.setFrozenQty(0L);
            insert.setTodayBuyQty(newToday);
            insert.setTodayBuyDate(today.date());
            insert.setCostAmount(newCost);
            insert.setAvgCostPrice(newAvg);
            try {
                userPositionMapper.insert(insert);
            } catch (DuplicateKeyException e) {
                throw new BizException(ErrorCode.SYSTEM_BUSY, "持仓并发冲突，请重试");
            }
        } else if (userPositionMapper.addOnBuyForBooking(userId, stockCode, qty, newToday, today.date(),
                dealAmount, fee, newAvg) == 0) {
            throw positionBookingFailure(userId, stockCode, "买入增仓失败：持仓状态异常");
        }
        sink.add(buildFlow(before, 1, qty, 0L, dealPrice, newCost, flowNo, bizNo));
    }

    @Override
    @Transactional(noRollbackFor = {BookingInvariantException.class, DataIntegrityViolationException.class})
    public void reduceOnSell(Long userId, String stockCode, long qty, BigDecimal dealPrice, String flowNo, String bizNo) {
        List<PositionFlow> flows = new ArrayList<>(1);
        reduceOnSell(userId, stockCode, qty, dealPrice, flowNo, bizNo, flows);
        flush(flows);
    }

    @Override
    @Transactional(noRollbackFor = {BookingInvariantException.class, DataIntegrityViolationException.class})
    public void reduceOnSell(Long userId, String stockCode, long qty, BigDecimal dealPrice, String flowNo, String bizNo,
                             List<PositionFlow> sink) {
        requirePositiveQty(qty);
        UserPosition before = requirePositionForUpdate(userId, stockCode);
        long newTotal = before.getTotalQty() - qty;
        BigDecimal newCost;
        BigDecimal newAvg;
        if (newTotal == 0) {
            // 清仓归零，避免均价舍入残留成本
            newCost = BigDecimal.ZERO;
            newAvg = BigDecimal.ZERO;
        } else {
            newCost = Amounts.round2(before.getCostAmount()
                    .subtract(before.getAvgCostPrice().multiply(BigDecimal.valueOf(qty))));
            newAvg = before.getAvgCostPrice();
        }
        if (userPositionMapper.reduceOnSellForBooking(userId, stockCode, qty, newCost, newAvg) == 0) {
            throw positionBookingFailure(userId, stockCode, "卖出减仓失败：总持仓或冻结数量不足");
        }
        sink.add(buildFlow(before, 2, -qty, -qty, dealPrice, newCost, flowNo, bizNo));
    }

    private void flush(List<PositionFlow> flows) {
        if (!flows.isEmpty()) {
            positionFlowMapper.insertBatch(flows);
        }
    }

    private List<PositionResponse> computePositions(Long userId) {
        List<UserPosition> positions = userPositionMapper.selectList(
                new LambdaQueryWrapper<UserPosition>()
                        .eq(UserPosition::getUserId, userId)
                        .orderByAsc(UserPosition::getStockCode));
        if (positions.isEmpty()) {
            return List.of();
        }
        List<String> codes = positions.stream().map(UserPosition::getStockCode).toList();
        Map<String, QuoteResponse> quotes = quoteService.batchQuotes(codes).stream()
                .collect(Collectors.toMap(QuoteResponse::stockCode, Function.identity()));
        return positions.stream().map(p -> toResponse(p, quotes.get(p.getStockCode()))).toList();
    }

    private PositionResponse toResponse(UserPosition position, QuoteResponse quote) {
        BigDecimal latest = quote != null ? quote.latestPrice() : position.getAvgCostPrice();
        BigDecimal marketValue = Amounts.round2(latest.multiply(BigDecimal.valueOf(position.getTotalQty())));
        BigDecimal floatingPnl = marketValue.subtract(position.getCostAmount());
        BigDecimal pnlRatio = position.getCostAmount().signum() == 0 ? BigDecimal.ZERO
                : floatingPnl.divide(position.getCostAmount(), 4, RoundingMode.HALF_UP);
        LocalDate quoteDate = quote != null ? quote.tradeDate() : null;
        long todayQty = effectiveTodayBuy(position, quoteDate);
        return new PositionResponse(position.getStockCode(), position.getTotalQty(), position.getFrozenQty(),
                todayQty, availableQty(position, quoteDate), position.getCostAmount(),
                position.getAvgCostPrice(), latest, marketValue, floatingPnl, pnlRatio);
    }

    /**
     * SET-02：today_buy 只在“归属交易日不早于当前行情交易日”时冻结；
     * 早于行情日的今日买入已过 T+1，即使日切清零尚未执行/迟到记账复活也不再冻结。
     */
    private static long effectiveTodayBuy(UserPosition position, LocalDate currentTradeDate) {
        long today = position.getTodayBuyQty() == null ? 0L : position.getTodayBuyQty();
        if (today == 0) {
            return 0L;
        }
        LocalDate buyDate = position.getTodayBuyDate();
        if (buyDate == null || currentTradeDate == null) {
            return today;
        }
        return buyDate.isBefore(currentTradeDate) ? 0L : today;
    }

    /** 按成交归属交易日累积 today_buy：同日累加、新交易日重置、旧交易日迟到记账不计入当日冻结 */
    private static TodayBucket rollTodayBucket(UserPosition before, LocalDate tradeDate, long qty) {
        long beforeQty = before.getTodayBuyQty() == null ? 0L : before.getTodayBuyQty();
        LocalDate beforeDate = before.getTodayBuyDate();
        if (beforeDate == null) {
            return new TodayBucket(beforeQty + qty, tradeDate);
        }
        int cmp = tradeDate.compareTo(beforeDate);
        if (cmp < 0) {
            return new TodayBucket(beforeQty, beforeDate);
        }
        if (cmp == 0) {
            return new TodayBucket(beforeQty + qty, beforeDate);
        }
        return new TodayBucket(qty, tradeDate);
    }

    private record TodayBucket(long qty, LocalDate date) {
    }

    private void casUpdate(UserPosition update) {
        if (userPositionMapper.updateById(update) == 0) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "持仓并发冲突，请重试");
        }
    }

    private PositionFlow buildFlow(UserPosition before, int changeType, long changeQty, long changeFrozen,
                                   BigDecimal dealPrice, BigDecimal costAfter, String flowNo, String bizNo) {
        PositionFlow flow = new PositionFlow();
        flow.setId(IdWorker.getId());
        flow.setFlowNo(flowNo);
        flow.setUserId(before.getUserId());
        flow.setStockCode(before.getStockCode());
        flow.setChangeType(changeType);
        flow.setChangeQty(changeQty);
        flow.setChangeFrozen(changeFrozen);
        flow.setDealPrice(dealPrice);
        flow.setTotalQtyBefore(before.getTotalQty());
        flow.setTotalQtyAfter(before.getTotalQty() + changeQty);
        flow.setFrozenQtyBefore(before.getFrozenQty());
        flow.setFrozenQtyAfter(before.getFrozenQty() + changeFrozen);
        flow.setCostBefore(before.getCostAmount());
        flow.setCostAfter(costAfter);
        flow.setBizNo(bizNo);
        return flow;
    }

    private UserPosition requirePosition(Long userId, String stockCode) {
        UserPosition position = findByUserStock(userId, stockCode);
        if (position == null) {
            throw new BizException(ErrorCode.POSITION_NOT_ENOUGH, "持仓不存在");
        }
        return position;
    }

    private UserPosition requirePositionForUpdate(Long userId, String stockCode) {
        UserPosition position = userPositionMapper.selectByUserStockForUpdate(userId, stockCode);
        if (position == null) {
            throw new BookingInvariantException("记账失败：持仓不存在或已删除, userId=" + userId
                    + ", stockCode=" + stockCode);
        }
        return position;
    }

    private BookingInvariantException positionBookingFailure(Long userId, String stockCode, String reason) {
        UserPosition current = userPositionMapper.selectOne(
                new LambdaQueryWrapper<UserPosition>().eq(UserPosition::getUserId, userId)
                        .eq(UserPosition::getStockCode, stockCode));
        if (current == null) {
            return new BookingInvariantException(reason + "，持仓不存在或已删除, userId=" + userId
                    + ", stockCode=" + stockCode);
        }
        return new BookingInvariantException(reason + "，totalQty=" + current.getTotalQty()
                + ", frozenQty=" + current.getFrozenQty() + ", userId=" + userId + ", stockCode=" + stockCode);
    }

    private UserPosition findByUserStock(Long userId, String stockCode) {
        return userPositionMapper.selectOne(
                new LambdaQueryWrapper<UserPosition>()
                        .eq(UserPosition::getUserId, userId)
                        .eq(UserPosition::getStockCode, stockCode));
    }

    private static UserPosition zeroPosition(Long userId, String stockCode) {
        UserPosition position = new UserPosition();
        position.setUserId(userId);
        position.setStockCode(stockCode);
        position.setTotalQty(0L);
        position.setFrozenQty(0L);
        position.setTodayBuyQty(0L);
        position.setCostAmount(BigDecimal.ZERO);
        position.setAvgCostPrice(BigDecimal.ZERO);
        return position;
    }

    private static long availableQty(UserPosition position, LocalDate currentTradeDate) {
        return position.getTotalQty() - position.getFrozenQty() - effectiveTodayBuy(position, currentTradeDate);
    }

    private static void requirePositiveQty(long qty) {
        if (qty <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "股数必须大于0");
        }
    }

    private PositionFlowResponse toFlowResponse(PositionFlow flow) {
        return new PositionFlowResponse(flow.getFlowNo(), flow.getStockCode(), flow.getChangeType(),
                flow.getChangeQty(), flow.getChangeFrozen(), flow.getDealPrice(), flow.getTotalQtyBefore(),
                flow.getTotalQtyAfter(), flow.getFrozenQtyBefore(), flow.getFrozenQtyAfter(),
                flow.getCostBefore(), flow.getCostAfter(), flow.getBizNo(), flow.getCreateTime());
    }
}