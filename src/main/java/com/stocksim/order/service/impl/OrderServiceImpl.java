package com.stocksim.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.stocksim.account.service.AccountService;
import com.stocksim.common.Amounts;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.PageResult;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.TradingSession;
import com.stocksim.common.lock.LockProvider;
import com.stocksim.common.properties.TradeProperties;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.engine.OrderSnapshot;
import com.stocksim.order.dto.BatchOrderResult;
import com.stocksim.order.dto.CoalescedOrderRequest;
import com.stocksim.order.dto.CoalescedOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.OrderStatusLogMapper;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.util.FeeCalculator;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.dto.PositionResponse;
import com.stocksim.position.service.PositionService;
import com.stocksim.stock.dto.QuoteResponse;
import com.stocksim.stock.dto.StockResponse;
import com.stocksim.stock.service.QuoteService;
import com.stocksim.stock.service.StockService;
import io.micrometer.core.instrument.Timer;
import org.springframework.core.Ordered;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

@Service
public class OrderServiceImpl implements OrderService {

    private static final int DIRECTION_BUY = 1;

    private final TradeOrderMapper tradeOrderMapper;
    private final StockService stockService;
    private final QuoteService quoteService;
    private final AccountService accountService;
    private final PositionService positionService;
    private final FeeCalculator feeCalculator;
    private final BizNoGenerator bizNoGenerator;
    private final TradeProperties tradeProperties;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final LockProvider lockProvider;
    private final OrderStatusLogMapper orderStatusLogMapper;
    private final MatchStats stats;

    public OrderServiceImpl(TradeOrderMapper tradeOrderMapper, StockService stockService, QuoteService quoteService,
                            AccountService accountService, PositionService positionService,
                            FeeCalculator feeCalculator, BizNoGenerator bizNoGenerator,
                            TradeProperties tradeProperties, TransactionTemplate transactionTemplate,
                            ApplicationEventPublisher eventPublisher, LockProvider lockProvider,
                            OrderStatusLogMapper orderStatusLogMapper, MatchStats stats) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.stockService = stockService;
        this.quoteService = quoteService;
        this.accountService = accountService;
        this.positionService = positionService;
        this.feeCalculator = feeCalculator;
        this.bizNoGenerator = bizNoGenerator;
        this.tradeProperties = tradeProperties;
        this.transactionTemplate = transactionTemplate;
        this.eventPublisher = eventPublisher;
        this.lockProvider = lockProvider;
        this.orderStatusLogMapper = orderStatusLogMapper;
        this.stats = stats;
    }

    @Override
    public OrderResponse createOrder(Long userId, CreateOrderRequest request) {
        Timer.Sample pure = stats.startAcceptPure();
        Timer.Sample validate = stats.startAcceptValidate();
        AtomicBoolean validateDone = new AtomicBoolean();
        AtomicBoolean pureDone = new AtomicBoolean();
        AtomicBoolean accountStarted = new AtomicBoolean();
        AtomicBoolean accountDone = new AtomicBoolean();
        Timer.Sample account = null;
        boolean accepted = false;
        try {
            if (tradeProperties.isSessionCheckEnabled()
                    && !TradingSession.inSession(LocalDateTime.now(TradeCalendar.ZONE))) {
                throw new BizException(ErrorCode.NOT_TRADING_SESSION, "非交易时段");
            }
            PreparedOrder prepared = validateAndPrepare(userId, request);
            QuoteResponse quote = prepared.quote();
            BigDecimal freezeAmount = prepared.freezeAmount();
            stopValidate(validate, validateDone, true);

            account = stats.startAcceptAccount();
            accountStarted.set(true);
            Timer.Sample accountSample = account;
            Lock lock = tryAccountLock(userId);
            try {
                OrderResponse response = transactionTemplate.execute(status -> {
                    stopAtCommit(pure, pureDone, accountSample, accountDone);
                    return doCreateOrder(userId, request, quote, freezeAmount);
                });
                accepted = true;
                return response;
            } catch (DuplicateKeyException e) {
                accepted = true;
                return toResponse(requireByRequest(userId, request.requestId()));
            } finally {
                lock.unlock();
            }
        } finally {
            if (!validateDone.get()) {
                stats.recordAcceptValidate(validate, false);
            }
            if (!pureDone.get()) {
                stats.recordAcceptPure(pure, accepted);
            }
            if (accountStarted.get() && !accountDone.get()) {
                stats.recordAcceptAccount(account, accepted);
            }
        }
    }

    /**
     * 批量受理：整批共用一个数据库事务与一次 COMMIT，逐笔保存点隔离失败，成功后统一在提交后派发撮合。
     * 请求内 requestId 重复按幂等返回已存在订单；其余业务失败只影响该笔。
     */
    @Override
    public List<BatchOrderResult> createOrders(Long userId, List<CreateOrderRequest> requests) {
        if (tradeProperties.isSessionCheckEnabled()
                && !TradingSession.inSession(LocalDateTime.now(TradeCalendar.ZONE))) {
            throw new BizException(ErrorCode.NOT_TRADING_SESSION, "非交易时段");
        }
        Lock lock = tryAccountLock(userId);
        try {
            List<BatchOrderResult> results = transactionTemplate.execute(
                    status -> doCreateOrders(userId, requests, status));
            return results == null ? List.of() : results;
        } finally {
            lock.unlock();
        }
    }

    private List<BatchOrderResult> doCreateOrders(Long userId, List<CreateOrderRequest> requests,
                                                  TransactionStatus status) {
        List<BatchOrderResult> results = new ArrayList<>(requests.size());
        for (CreateOrderRequest request : requests) {
            Object savepoint = status.createSavepoint();
            try {
                PreparedOrder prepared = validateAndPrepare(userId, request);
                OrderResponse response = doCreateOrder(userId, request, prepared.quote(), prepared.freezeAmount());
                status.releaseSavepoint(savepoint);
                results.add(BatchOrderResult.accepted(request.requestId(), response));
            } catch (DuplicateKeyException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                TradeOrder existing = tradeOrderMapper.selectByRequestIdForUpdate(userId, request.requestId());
                results.add(existing != null
                        ? BatchOrderResult.accepted(request.requestId(), toResponse(existing))
                        : BatchOrderResult.rejected(request.requestId(), ErrorCode.SYSTEM_BUSY, "幂等订单丢失"));
            } catch (BizException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                results.add(BatchOrderResult.rejected(request.requestId(), e.getErrorCode(), e.getMessage()));
            }
        }
        return results;
    }

    /**
     * H2 跨用户组批：账户锁按 userId 升序获取（与单笔/批量/撤单的全局一致加锁序兼容），
     * 整批一次 COMMIT，逐单保存点；成功单的受理指标在 AFTER_COMMIT 结算，与单笔 pure 口径一致。
     */
    @Override
    public List<CoalescedOrderResult> createCoalesced(List<CoalescedOrderRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }
        if (tradeProperties.isSessionCheckEnabled()
                && !TradingSession.inSession(LocalDateTime.now(TradeCalendar.ZONE))) {
            throw new BizException(ErrorCode.NOT_TRADING_SESSION, "非交易时段");
        }
        List<Long> userIds = requests.stream().map(CoalescedOrderRequest::userId).distinct().sorted().toList();
        Deque<Lock> locks = new ArrayDeque<>();
        try {
            for (Long userId : userIds) {
                locks.push(tryAccountLock(userId));
            }
            List<CoalescedOrderResult> results = transactionTemplate.execute(
                    status -> doCreateCoalesced(requests, status));
            return results == null ? List.of() : results;
        } finally {
            while (!locks.isEmpty()) {
                locks.pop().unlock();
            }
        }
    }

    private List<CoalescedOrderResult> doCreateCoalesced(List<CoalescedOrderRequest> requests,
                                                        TransactionStatus status) {
        List<CoalescedOrderResult> results = new ArrayList<>(requests.size());
        for (CoalescedOrderRequest entry : requests) {
            Long userId = entry.userId();
            CreateOrderRequest request = entry.request();
            Timer.Sample accept = stats.startAccept();
            Timer.Sample pure = stats.startAcceptPure();
            Timer.Sample account = stats.startAcceptAccount();
            AtomicBoolean settled = new AtomicBoolean();
            Object savepoint = status.createSavepoint();
            try {
                PreparedOrder prepared = validateCoalesced(userId, request);
                OrderResponse response = doCreateOrder(userId, request, prepared.quote(), prepared.freezeAmount());
                status.releaseSavepoint(savepoint);
                settleCoalescedAtCommit(pure, account, accept, settled);
                results.add(CoalescedOrderResult.accepted(request.requestId(), response));
            } catch (DuplicateKeyException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                TradeOrder existing = tradeOrderMapper.selectByRequestIdForUpdate(userId, request.requestId());
                if (existing != null) {
                    settleCoalescedAtCommit(pure, account, accept, settled);
                    results.add(CoalescedOrderResult.accepted(request.requestId(), toResponse(existing)));
                } else {
                    settleCoalesced(pure, account, accept, settled, false);
                    results.add(CoalescedOrderResult.rejected(request.requestId(),
                            new BizException(ErrorCode.SYSTEM_BUSY, "幂等订单丢失")));
                }
            } catch (BizException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                settleCoalesced(pure, account, accept, settled, false);
                results.add(CoalescedOrderResult.rejected(request.requestId(), e));
            }
        }
        return results;
    }

    private PreparedOrder validateCoalesced(Long userId, CreateOrderRequest request) {
        Timer.Sample validate = stats.startAcceptValidate();
        try {
            PreparedOrder prepared = validateAndPrepare(userId, request);
            stats.recordAcceptValidate(validate, true);
            return prepared;
        } catch (BizException e) {
            stats.recordAcceptValidate(validate, false);
            throw e;
        }
    }

    /** 成功单与单笔一致：受理/pure/account 计时在事务提交瞬间结束（不含 AFTER_COMMIT 撮合） */
    private void settleCoalescedAtCommit(Timer.Sample pure, Timer.Sample account, Timer.Sample accept,
                                         AtomicBoolean settled) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            settleCoalesced(pure, account, accept, settled, true);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }

            @Override
            public void afterCommit() {
                settleCoalesced(pure, account, accept, settled, true);
            }
        });
    }

    private void settleCoalesced(Timer.Sample pure, Timer.Sample account, Timer.Sample accept,
                                 AtomicBoolean settled, boolean success) {
        if (settled.compareAndSet(false, true)) {
            stats.recordAcceptPure(pure, success);
            stats.recordAcceptAccount(account, success);
            stats.recordAccept(accept, success);
        }
    }

    private Lock tryAccountLock(Long userId) {        Lock lock = lockProvider.accountLock(userId);
        boolean acquired;
        try {
            acquired = lock.tryLock(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.SYSTEM_BUSY, "账户繁忙，请重试");
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "账户繁忙，请重试");
        }
        if (!acquired) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "账户繁忙，请重试");
        }
        return lock;
    }

    private PreparedOrder validateAndPrepare(Long userId, CreateOrderRequest request) {
        StockResponse stock = stockService.getStock(request.stockCode());
        if (stock.status() == null || stock.status() != 1) {
            throw new BizException(ErrorCode.STOCK_SUSPENDED, "股票停牌或退市");
        }
        // CAC-03：涨跌停与 trade_date 是下单硬约束，读进程内权威行情（DB 回源 + 失效推送）
        QuoteResponse quote = quoteService.getQuoteAuthoritative(request.stockCode());
        if (request.price().compareTo(quote.limitUpPrice()) > 0
                || request.price().compareTo(quote.limitDownPrice()) < 0) {
            throw new BizException(ErrorCode.PRICE_LIMIT, "委托价超出涨跌停范围");
        }
        boolean buy = request.direction() == DIRECTION_BUY;
        // 零股卖出须一次性清仓，仅该冷路径回读持仓；整手卖出交给冻结条件 UPDATE
        PositionResponse oddLotPosition = !buy && request.quantity() % stock.lotSize() != 0
                ? positionService.getPosition(userId, request.stockCode()) : null;
        validateLot(request, stock, oddLotPosition);
        BigDecimal amount = Amounts.round2(request.price().multiply(BigDecimal.valueOf(request.quantity())));
        BigDecimal freezeAmount = buy ? amount.add(feeCalculator.buyFeeEstimate(amount)) : BigDecimal.ZERO;
        return new PreparedOrder(quote, freezeAmount);
    }

    private record PreparedOrder(QuoteResponse quote, BigDecimal freezeAmount) {
    }

    private void stopValidate(Timer.Sample validate, AtomicBoolean validateDone, boolean success) {        if (validateDone.compareAndSet(false, true)) {
            stats.recordAcceptValidate(validate, success);
        }
    }

    /** 受理段在事务提交瞬间结束，排除 AFTER_COMMIT 同步撮合（纯受理口径） */
    private void stopAtCommit(Timer.Sample pure, AtomicBoolean pureDone,
                              Timer.Sample account, AtomicBoolean accountDone) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }

            @Override
            public void afterCommit() {
                if (pureDone.compareAndSet(false, true)) {
                    stats.recordAcceptPure(pure, true);
                }
                if (accountDone.compareAndSet(false, true)) {
                    stats.recordAcceptAccount(account, true);
                }
            }
        });
    }

    @Override
    public PageResult<OrderResponse> listOrders(Long userId, long page, long size, Integer status,
                                                LocalDateTime startTime, LocalDateTime endTime) {
        Page<TradeOrder> result = tradeOrderMapper.selectPage(
                new Page<>(Math.max(page, 1), Math.max(1, Math.min(size, 100))),
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(status != null, TradeOrder::getStatus, status)
                        .ge(startTime != null, TradeOrder::getCreateTime, startTime)
                        .le(endTime != null, TradeOrder::getCreateTime, endTime)
                        .orderByDesc(TradeOrder::getCreateTime)
                        .orderByDesc(TradeOrder::getId));
        List<OrderResponse> records = result.getRecords().stream().map(this::toResponse).toList();
        return PageResult.of(records, result.getTotal(), result.getCurrent(), result.getSize());
    }

    @Override
    public List<OrderResponse> listOpenOrders(Long userId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return tradeOrderMapper.selectOpenOrders(userId, bounded).stream().map(this::toResponse).toList();
    }

    @Override
    public OrderResponse getOrder(Long userId, String orderNo) {
        TradeOrder order = tradeOrderMapper.selectOne(
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(TradeOrder::getOrderNo, orderNo));
        if (order == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "订单不存在");
        }
        return toResponse(order);
    }

    @Override
    public boolean casTransit(TradeOrder current, int toStatus, TradeOrder update, int changeType, Long operatorId) {
        // 多笔部分成交保持 PARTIAL_FILLED，但成交数量仍需通过版本 CAS 推进。
        if (current.getStatus() != toStatus) {
            OrderStateMachine.assertTransit(current.getStatus(), toStatus);
        }
        update.setId(current.getId());
        update.setVersion(current.getVersion());
        update.setStatus(toStatus);
        boolean ok = tradeOrderMapper.updateById(update) > 0;
        if (ok) {
            OrderStatusLog statusLog = new OrderStatusLog();
            statusLog.setOrderNo(current.getOrderNo());
            statusLog.setFromStatus(current.getStatus());
            statusLog.setToStatus(toStatus);
            statusLog.setChangeType(changeType);
            statusLog.setOperatorId(operatorId);
            orderStatusLogMapper.insert(statusLog);
        }
        return ok;
    }

    @Override
    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy) {
        return bookTransit(current, qty, amount, fee, unfreeze, buy, null);
    }

    @Override
    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy, List<OrderStatusLog> statusLogSink) {
        int updated = buy
                ? tradeOrderMapper.bookBuy(current.getOrderNo(), current.getUserId(), qty, amount, fee, unfreeze)
                : tradeOrderMapper.bookSell(current.getOrderNo(), current.getUserId(), qty, amount, fee);
        if (updated == 0) {
            throw orderBookingFailure(current, "订单记账失败：终态、超撮或冻结不足");
        }
        long newMatchedQty = current.getMatchedQty() + qty;
        int fromStatus = current.getStatus();
        int toStatus = newMatchedQty == current.getEntrustQty()
                ? OrderStateMachine.FILLED : OrderStateMachine.PARTIAL_FILLED;
        if (fromStatus != toStatus) {
            OrderStateMachine.assertTransit(fromStatus, toStatus);
            OrderStatusLog statusLog = new OrderStatusLog();
            statusLog.setOrderNo(current.getOrderNo());
            statusLog.setFromStatus(fromStatus);
            statusLog.setToStatus(toStatus);
            statusLog.setChangeType(1);
            if (statusLogSink != null) {
                statusLog.setId(IdWorker.getId());
                statusLogSink.add(statusLog);
            } else {
                orderStatusLogMapper.insert(statusLog);
            }
        }
        applyBookedState(current, qty, amount, fee, unfreeze, buy, toStatus, newMatchedQty);
        return current;
    }

    /** 条件更新成功后按同一算式回写内存态，省去再次 SELECT 当前读 */
    private static void applyBookedState(TradeOrder order, long qty, BigDecimal amount, BigDecimal fee,
                                         BigDecimal unfreeze, boolean buy, int status, long matchedQty) {
        order.setStatus(status);
        order.setMatchedQty(matchedQty);
        order.setMatchedAmount(order.getMatchedAmount().add(amount));
        order.setFeeAmount(order.getFeeAmount().add(fee));
        if (buy) {
            order.setFrozenAmount(order.getFrozenAmount().subtract(unfreeze));
        } else {
            order.setFrozenQty(order.getFrozenQty() - qty);
        }
        order.setVersion(order.getVersion() + 1);
    }

    private BookingInvariantException orderBookingFailure(TradeOrder current, String reason) {
        return new BookingInvariantException(reason + "，orderNo=" + current.getOrderNo()
                + ", userId=" + current.getUserId() + ", matchedQty=" + current.getMatchedQty()
                + ", entrustQty=" + current.getEntrustQty() + ", status=" + current.getStatus());
    }

    private OrderResponse doCreateOrder(Long userId, CreateOrderRequest request, QuoteResponse quote,
                                        BigDecimal freezeAmount) {
        boolean buy = request.direction() == DIRECTION_BUY;
        String orderNo = bizNoGenerator.orderNo();
        TradeOrder order = new TradeOrder();
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setRequestId(request.requestId());
        order.setTradeDate(quote.tradeDate());
        order.setStockCode(request.stockCode());
        order.setDirection(request.direction());
        order.setOrderType(1);
        order.setEntrustPrice(request.price());
        order.setEntrustQty(request.quantity());
        order.setMatchedQty(0L);
        order.setMatchedAmount(BigDecimal.ZERO);
        order.setFrozenAmount(buy ? freezeAmount : BigDecimal.ZERO);
        order.setFrozenQty(buy ? 0L : request.quantity());
        order.setFeeAmount(BigDecimal.ZERO);
        order.setStatus(OrderStateMachine.PENDING);
        order.setExpireTime(quote.tradeDate().atTime(15, 0));
        order.setSource(1);
        order.setCreateTime(LocalDateTime.now(TradeCalendar.ZONE));
        // T1：订单 INSERT + 冻结条件 UPDATE + 流水 INSERT SELECT，一次 COMMIT
        tradeOrderMapper.insert(order);
        if (buy) {
            accountService.freeze(userId, freezeAmount, BizNoGenerator.orderFreezeFund(orderNo), orderNo);
        } else {
            positionService.freeze(userId, request.stockCode(), request.quantity(), quote.tradeDate(),
                    BizNoGenerator.orderFreezePosition(orderNo), orderNo);
        }
        eventPublisher.publishEvent(new OrderCreatedEvent(OrderSnapshot.from(order)));
        return toResponse(order);
    }

    private void validateLot(CreateOrderRequest request, StockResponse stock, PositionResponse position) {
        long qty = request.quantity();
        int lotSize = stock.lotSize();
        if (request.direction() == DIRECTION_BUY) {
            if (qty % lotSize != 0) {
                throw new BizException(ErrorCode.NOT_LOT_SIZE, "买入数量必须为整手");
            }
        } else if (qty % lotSize != 0 && (position == null || qty != position.availableQty())) {
            // 卖出零股须一次性委托全部可卖持仓
            throw new BizException(ErrorCode.NOT_LOT_SIZE, "零股卖出须一次性委托");
        }
    }

    private TradeOrder findByRequest(Long userId, String requestId) {
        return tradeOrderMapper.selectOne(
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(TradeOrder::getRequestId, requestId));
    }

    private TradeOrder requireByRequest(Long userId, String requestId) {
        TradeOrder order = findByRequest(userId, requestId);
        if (order == null) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "幂等订单丢失");
        }
        return order;
    }

    private OrderResponse toResponse(TradeOrder order) {
        return new OrderResponse(order.getOrderNo(), order.getStockCode(), order.getDirection(),
                order.getOrderType(), order.getEntrustPrice(), order.getEntrustQty(), order.getMatchedQty(),
                order.getMatchedAmount(), order.getFrozenAmount(), order.getFrozenQty(), order.getFeeAmount(),
                order.getStatus(), order.getTradeDate(), order.getExpireTime(), order.getRejectReason(),
                order.getCreateTime());
    }
}