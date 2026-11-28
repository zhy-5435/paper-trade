package com.stocksim.match.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.lock.LockProvider;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.book.InMemoryOrderBook;
import com.stocksim.match.book.OrderBook;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.notify.DealNotify;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.stock.dto.StockResponse;
import com.stocksim.stock.service.StockService;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

/**
 * 撮合引擎：每股分布式锁串行 + 内存盘口（R1规划§6.6，M2 接入 LockProvider）。
 * 下单 T1 提交后 AFTER_COMMIT 触发；每笔成交一个 T2，记账成功才扣减盘口、推进 deal_seq。
 */
@Component
public class MatchEngine {

    private static final Logger log = LoggerFactory.getLogger(MatchEngine.class);
    private static final int MAX_CAS_RETRY = 3;

    private final ConcurrentHashMap<String, OrderBook> books = new ConcurrentHashMap<>();
    /** 重建时按股票记录首笔挂单，等应用就绪（MQ 事务监听已注册）后再触发撮合 */
    private final Map<String, String> pendingRebuildTriggers = new LinkedHashMap<>();

    private final TradeOrderMapper tradeOrderMapper;
    private final DealRecordMapper dealRecordMapper;
    private final StockService stockService;
    private final DealNotify dealNotify;
    private final BizNoGenerator bizNoGenerator;
    private final DealSeq dealSeq;
    private final LockProvider lockProvider;
    private final MatchStats stats;

    public MatchEngine(TradeOrderMapper tradeOrderMapper, DealRecordMapper dealRecordMapper,
                       StockService stockService, DealNotify dealNotify,
                       BizNoGenerator bizNoGenerator, DealSeq dealSeq, LockProvider lockProvider,
                       MatchStats stats) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.dealRecordMapper = dealRecordMapper;
        this.stockService = stockService;
        this.dealNotify = dealNotify;
        this.bizNoGenerator = bizNoGenerator;
        this.dealSeq = dealSeq;
        this.lockProvider = lockProvider;
        this.stats = stats;
    }

    /** 启动重建（R1规划§6.7、R2 Q6）：deal_seq 取 DB MAX，未成交完的挂单按 create_time 入盘，不重放记账。
     *  剩余数量 = entrust_qty − Σdeal_record.deal_qty（权威），异步下已落库未记账的成交不二次入盘。 */
    @PostConstruct
    public void rebuild() {
        Long max = dealRecordMapper.selectMaxDealSeq();
        dealSeq.init(max == null ? 0L : max);
        List<TradeOrder> openOrders = tradeOrderMapper.selectList(
                new LambdaQueryWrapper<TradeOrder>()
                        .in(TradeOrder::getStatus, OrderStateMachine.PENDING, OrderStateMachine.PARTIAL_FILLED)
                        .orderByAsc(TradeOrder::getStockCode, TradeOrder::getCreateTime, TradeOrder::getId));
        Map<String, Long> dealQtyByOrder = new HashMap<>();
        for (OrderDealQty row : dealRecordMapper.selectOpenOrderDealQty()) {
            dealQtyByOrder.put(row.getOrderNo(), row.getDealQty() == null ? 0L : row.getDealQty());
        }
        int restored = 0;
        for (TradeOrder order : openOrders) {
            BookOrder bookOrder = toBookOrder(order, dealQtyByOrder);
            if (bookOrder != null) {
                bookOf(order.getStockCode()).add(bookOrder);
                pendingRebuildTriggers.putIfAbsent(order.getStockCode(), order.getOrderNo());
                restored++;
            }
        }
        log.info("盘口重建完成: 挂单 {} 笔, dealSeq={}", restored, dealSeq.current());
    }

    /** Q11：应用就绪后再触发，避免 Bean 初始化期 BUY 事务消息因 TransactionListener 未注册而误判 F1 */
    @EventListener(ApplicationReadyEvent.class)
    public void triggerRebuildMatches() {
        if (pendingRebuildTriggers.isEmpty()) {
            return;
        }
        Map<String, String> triggers = new LinkedHashMap<>(pendingRebuildTriggers);
        pendingRebuildTriggers.clear();
        triggers.forEach(this::onNewOrder);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderCreated(OrderCreatedEvent event) {
        Timer.Sample sample = stats.startAcceptDispatch();
        boolean success = false;
        try {
            onNewOrder(event.order().stockCode(), event.order().orderNo(), event.order());
            success = true;
        } catch (Exception e) {
            log.error("下单提交后撮合异常, orderNo={}", event.orderNo(), e);
        } finally {
            stats.recordAcceptDispatch(sample, success);
        }
    }

    /** 事件快照路径：新单 remain=qty，直接入盘，免 order 回读与 Σdeal_qty 查询 */
    public void onNewOrder(OrderSnapshot snapshot) {
        onNewOrder(snapshot.stockCode(), snapshot.orderNo(), snapshot);
    }

    /** DB 权威路径：Sweeper/重启触发时回读订单并重算 remain */
    public void onNewOrder(String stockCode, String orderNo) {
        onNewOrder(stockCode, orderNo, null);
    }

    private void onNewOrder(String stockCode, String orderNo, OrderSnapshot snapshot) {
        Lock lock = lockOf(stockCode);
        boolean acquired;
        try {
            acquired = lock.tryLock(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("撮合加锁被中断, 留单待下次触发, stockCode={}, orderNo={}", stockCode, orderNo);
            return;
        }
        if (!acquired) {
            log.warn("撮合加锁超时, 留单待下次触发, stockCode={}, orderNo={}", stockCode, orderNo);
            return;
        }
        try {
            OrderBook book = bookOf(stockCode);
            if (!book.contains(orderNo)) {
                if (snapshot != null) {
                    BookOrder bookOrder = toBookOrder(snapshot);
                    if (bookOrder != null) {
                        book.add(bookOrder);
                    }
                } else {
                    TradeOrder order = tradeOrderMapper.selectOne(
                            new LambdaQueryWrapper<TradeOrder>().eq(TradeOrder::getOrderNo, orderNo));
                    if (order != null && isOpen(order)) {
                        BookOrder bookOrder = toBookOrder(order);
                        if (bookOrder != null) {
                            book.add(bookOrder);
                        }
                    }
                }
            }
            matchLoop(stockCode, book);
        } finally {
            lock.unlock();
        }
    }

    private void matchLoop(String stockCode, OrderBook book) {
        Timer.Sample sample = stats.startLoop();
        try {
            StockResponse stock = stockService.getStock(stockCode);
            while (true) {
                BookOrder bid = book.bestBid();
                BookOrder ask = book.bestAsk();
                if (bid == null || ask == null) {
                    break;
                }
                if (bid.getPrice().compareTo(ask.getPrice()) < 0) {
                    break;
                }
                // P3 自成交防护：同用户买卖不互撮
                if (bid.getUserId().equals(ask.getUserId())) {
                    break;
                }
                // P9 停牌股不撮合，挂单保留
                if (stock.status() == null || stock.status() != 1) {
                    break;
                }
                BookOrder resting = earlier(bid, ask);
                BigDecimal price = resting.getPrice();
                long qty = Math.min(bid.getRemainQty(), ask.getRemainQty());
                if (!executeWithRetry(stockCode, price, qty, bid, ask)) {
                    break;
                }
                book.reduce(bid, qty);
                book.reduce(ask, qty);
            }
        } finally {
            stats.recordLoop(sample);
        }
    }

    /** 每笔成交 ≤3 次重试，每次换新 dealNo/dealSeq；仅 CAS 类冲突可重试，其余异常留单待下次触发 */
    private boolean executeWithRetry(String stockCode, BigDecimal price, long qty,
                                     BookOrder bid, BookOrder ask) {
        for (int attempt = 0; attempt < MAX_CAS_RETRY; attempt++) {
            String dealNo = bizNoGenerator.dealNo();
            long seq = dealSeq.next();
            DealContext ctx = new DealContext(dealNo, seq, stockCode, price, qty,
                    bid.getOrderNo(), ask.getOrderNo(), bid.getUserId(), ask.getUserId());
            try {
                dealNotify.onDeal(ctx);
                dealSeq.commit(seq);
                return true;
            } catch (BizException e) {
                if (e.getErrorCode() == ErrorCode.SYSTEM_BUSY || e.getErrorCode() == ErrorCode.MATCH_CONFLICT) {
                    log.warn("成交记账CAS冲突重试, dealNo={}, attempt={}, code={}", dealNo, attempt, e.getErrorCode());
                    continue;
                }
                log.error("成交记账失败(不可重试), dealNo={}", dealNo, e);
                return false;
            } catch (Exception e) {
                log.error("成交记账异常, dealNo={}", dealNo, e);
                return false;
            }
        }
        log.error("成交CAS重试耗尽, stockCode={}, qty={}", stockCode, qty);
        return false;
    }

    private static BookOrder earlier(BookOrder bid, BookOrder ask) {
        int cmp = bid.getCreateTime().compareTo(ask.getCreateTime());
        if (cmp != 0) {
            return cmp < 0 ? bid : ask;
        }
        return bid.getOrderId() <= ask.getOrderId() ? bid : ask;
    }

    private static boolean isOpen(TradeOrder order) {
        return order.getStatus() == OrderStateMachine.PENDING
                || order.getStatus() == OrderStateMachine.PARTIAL_FILLED;
    }

    /** Q6：剩余数量以 deal_record 为权威（entrust_qty − Σdeal_qty），剩余=0 不入盘（返回 null） */
    private BookOrder toBookOrder(TradeOrder order) {
        long remain = order.getEntrustQty() - dealRecordMapper.sumDealQtyByOrderNo(order.getOrderNo());
        if (remain <= 0) {
            return null;
        }
        return new BookOrder(order.getId(), order.getOrderNo(), order.getUserId(), order.getStockCode(),
                order.getDirection(), order.getEntrustPrice(), remain, order.getCreateTime());
    }

    private BookOrder toBookOrder(TradeOrder order, Map<String, Long> dealQtyByOrder) {
        long remain = order.getEntrustQty() - dealQtyByOrder.getOrDefault(order.getOrderNo(), 0L);
        if (remain <= 0) {
            return null;
        }
        return new BookOrder(order.getId(), order.getOrderNo(), order.getUserId(), order.getStockCode(),
                order.getDirection(), order.getEntrustPrice(), remain, order.getCreateTime());
    }

    private BookOrder toBookOrder(OrderSnapshot snapshot) {
        if (snapshot.qty() <= 0) {
            return null;
        }
        return new BookOrder(snapshot.orderId(), snapshot.orderNo(), snapshot.userId(), snapshot.stockCode(),
                snapshot.direction(), snapshot.price(), snapshot.qty(), snapshot.createTime());
    }

    public Lock lockOf(String stockCode) {
        return lockProvider.stockLock(stockCode);
    }

    public OrderBook bookOf(String stockCode) {
        return books.computeIfAbsent(stockCode, k -> new InMemoryOrderBook());
    }
}