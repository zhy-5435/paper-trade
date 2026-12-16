package com.stocksim.order.service.impl;

import com.stocksim.account.service.AccountService;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.PageResult;
import com.stocksim.common.TradeCalendar;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.engine.OrderSnapshot;
import com.stocksim.order.dto.BatchOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.service.PositionService;
import com.stocksim.stock.dto.QuoteResponse;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.Ordered;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

@Service
public class OrderServiceImpl implements OrderService {

    private static final int DIRECTION_BUY = 1;

    private final TradeOrderMapper tradeOrderMapper;
    private final AccountService accountService;
    private final PositionService positionService;
    private final BizNoGenerator bizNoGenerator;
    private final OrderAcceptanceValidator validator;
    private final OrderQueryService queryService;
    private final OrderLifecycleService lifecycleService;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final MatchStats stats;

    public OrderServiceImpl(TradeOrderMapper tradeOrderMapper, AccountService accountService,
                            PositionService positionService, BizNoGenerator bizNoGenerator,
                            OrderAcceptanceValidator validator, OrderQueryService queryService,
                            OrderLifecycleService lifecycleService, TransactionTemplate transactionTemplate,
                            ApplicationEventPublisher eventPublisher, MatchStats stats) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.accountService = accountService;
        this.positionService = positionService;
        this.bizNoGenerator = bizNoGenerator;
        this.validator = validator;
        this.queryService = queryService;
        this.lifecycleService = lifecycleService;
        this.transactionTemplate = transactionTemplate;
        this.eventPublisher = eventPublisher;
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
            validator.requireTradingSession();
            OrderAcceptanceValidator.PreparedOrder prepared = validator.prepare(userId, request);
            QuoteResponse quote = prepared.quote();
            BigDecimal freezeAmount = prepared.freezeAmount();
            stopValidate(validate, validateDone, true);

            account = stats.startAcceptAccount();
            accountStarted.set(true);
            Timer.Sample accountSample = account;
            Lock lock = validator.tryAccountLock(userId);
            try {
                OrderResponse response = transactionTemplate.execute(status -> {
                    stopAtCommit(pure, pureDone, accountSample, accountDone);
                    return doCreateOrder(userId, request, quote, freezeAmount);
                });
                accepted = true;
                return response;
            } catch (DuplicateKeyException e) {
                accepted = true;
                return queryService.requireByRequest(userId, request.requestId());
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
        validator.requireTradingSession();
        Lock lock = validator.tryAccountLock(userId);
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
                OrderAcceptanceValidator.PreparedOrder prepared = validator.prepare(userId, request);
                OrderResponse response = doCreateOrder(userId, request, prepared.quote(), prepared.freezeAmount());
                status.releaseSavepoint(savepoint);
                results.add(BatchOrderResult.accepted(request.requestId(), response));
            } catch (DuplicateKeyException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                OrderResponse existing = queryService.findByRequestForUpdate(userId, request.requestId());
                results.add(existing != null
                        ? BatchOrderResult.accepted(request.requestId(), existing)
                        : BatchOrderResult.rejected(request.requestId(), ErrorCode.SYSTEM_BUSY, "幂等订单丢失"));
            } catch (BizException e) {
                status.rollbackToSavepoint(savepoint);
                status.releaseSavepoint(savepoint);
                results.add(BatchOrderResult.rejected(request.requestId(), e.getErrorCode(), e.getMessage()));
            }
        }
        return results;
    }

    private void stopValidate(Timer.Sample validate, AtomicBoolean validateDone, boolean success) {
        if (validateDone.compareAndSet(false, true)) {
            stats.recordAcceptValidate(validate, success);
        }
    }

    /** 受理段在事务提交瞬间结束，排除 AFTER_COMMIT 异步撮合派发（纯受理口径） */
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
        return queryService.listOrders(userId, page, size, status, startTime, endTime);
    }

    @Override
    public List<OrderResponse> listOpenOrders(Long userId, int limit) {
        return queryService.listOpenOrders(userId, limit);
    }

    @Override
    public OrderResponse getOrder(Long userId, String orderNo) {
        return queryService.getOrder(userId, orderNo);
    }

    @Override
    public boolean casTransit(TradeOrder current, int toStatus, TradeOrder update, int changeType, Long operatorId) {
        return lifecycleService.casTransit(current, toStatus, update, changeType, operatorId);
    }

    @Override
    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy) {
        return lifecycleService.bookTransit(current, qty, amount, fee, unfreeze, buy);
    }

    @Override
    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy, List<OrderStatusLog> statusLogSink) {
        return lifecycleService.bookTransit(current, qty, amount, fee, unfreeze, buy, statusLogSink);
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
        return queryService.toResponse(order);
    }
}
