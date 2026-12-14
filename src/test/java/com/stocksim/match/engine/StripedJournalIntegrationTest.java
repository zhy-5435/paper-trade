package com.stocksim.match.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.account.service.AccountService;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealBookingTaskMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.mq.MqTestHooks;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.service.impl.OrderCancelService;
import com.stocksim.position.service.PositionService;
import com.stocksim.stock.dto.CreateStockRequest;
import com.stocksim.stock.service.StockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

final class M5TestConfig {
    static final String RUN = java.util.UUID.randomUUID().toString();

    private M5TestConfig() {
    }
}

@SpringBootTest(properties = {
        "stocksim.match.engine=striped",
        "stocksim.match.test-mode=true",
        "stocksim.match.queue-capacity=64",
        "stocksim.match.journal.batch-size=16",
        "stocksim.mq.test-mode=true",
        "stocksim.mq.compensate-interval-ms=5000",
        "stocksim.quote.refresh-interval-ms=3600000",
        "stocksim.rate-limit.enabled=false",
        "stocksim.reconcile.enabled=false"
})
@EnabledIfSystemProperty(named = "stocksim.m3.it", matches = "true")
// 该上下文会启动 MQ 消费者、Sweeper 与补偿任务；类结束后必须关闭，否则会持续消费库内挂单和待记账任务，干扰后续门控用例
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StripedJournalIntegrationTest {

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("stocksim.mq.topic", () -> "STOCKSIM_M5_" + M5TestConfig.RUN);
        registry.add("stocksim.mq.buy-consumer-group", () -> "stocksim-m5-buy-" + M5TestConfig.RUN);
        registry.add("stocksim.mq.sell-consumer-group", () -> "stocksim-m5-sell-" + M5TestConfig.RUN);
    }

    private static final long INITIAL_BALANCE = 100_000L;
    private static final long INITIAL_POSITION = 1_000L;

    @Autowired
    private OrderService orderService;
    @Autowired
    private OrderCancelService cancelService;
    @Autowired
    private AccountService accountService;
    @Autowired
    private PositionService positionService;
    @Autowired
    private StockService stockService;
    @Autowired
    private RedisCacheClient cacheClient;
    @Autowired
    private DealRecordMapper dealRecordMapper;
    @Autowired
    private DealBookingTaskMapper bookingTaskMapper;
    @Autowired
    private FundFlowMapper fundFlowMapper;
    @Autowired
    private StripedDispatcher dispatcher;
    @Autowired
    private StockStatusReader stockStatusReader;
    @Autowired
    private MatchTestHooks matchHooks;
    @Autowired
    private MqTestHooks mqHooks;
    @Autowired
    private JdbcTemplate jdbc;

    private Long buyer;
    private Long seller;
    private String stock;

    @BeforeAll
    void warmUpMqConsumers() throws Exception {
        buyer = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        seller = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        stock = nextStockCode();
        try {
            stockService.createStock(new CreateStockRequest(stock, "M3消费预热", 1, 1,
                    new BigDecimal("10.00"), new BigDecimal("0.10"), 100,
                    TradeCalendar.currentTradingDay().minusYears(1)));
            seedAccount(buyer);
            seedAccount(seller);
            seedPosition(seller);
            OrderResponse sell = create(seller, 2, "9.90", 100);
            awaitResting(sell.orderNo());
            OrderResponse buy = create(buyer, 1, "10.10", 100);
            // RocketMQ 首次重平衡约需 20 秒，预热完成后再开始各用例的性能计时。
            awaitBooked(buy.orderNo(), 45_000);
        } finally {
            cleanFixture(buyer, seller, stock);
        }
    }

    @BeforeEach
    void setUp() {
        buyer = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        seller = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        stock = nextStockCode();
        LocalDate tradeDate = TradeCalendar.currentTradingDay();
        stockService.createStock(new CreateStockRequest(stock, "M3集成测试", 1, 1,
                new BigDecimal("10.00"), new BigDecimal("0.10"), 100, tradeDate.minusYears(1)));
        seedAccount(buyer);
        seedAccount(seller);
        seedPosition(seller);
    }

    @AfterEach
    void cleanUp() {
        matchHooks.resumeJournal();
        matchHooks.resumeDispatch();
        matchHooks.resumeWorker();
        mqHooks.resumeConsume();
        mqHooks.resumeNotify();
        matchHooks.resumeAck();
        cleanFixture(buyer, seller, stock);
        if (dispatcher.isFailStopped() || dispatcher.isSuspended()) {
            dispatcher.resume();
        }
    }

    private void cleanFixture(Long buyer, Long seller, String stock) {
        jdbc.update("DELETE FROM order_status_log WHERE order_no IN "
                + "(SELECT order_no FROM trade_order WHERE user_id IN (?,?))", buyer, seller);
        for (String table : List.of("deal_order_daily", "fund_flow", "position_flow", "deal_booking_task",
                "reconcile_diff", "trade_order", "user_position", "user_account")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id IN (?,?)", buyer, seller);
        }
        jdbc.update("DELETE FROM deal_record WHERE buyer_user_id IN (?,?) OR seller_user_id IN (?,?)",
                buyer, seller, buyer, seller);
        jdbc.update("DELETE FROM stock_quote WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_info WHERE stock_code=?", stock);
        cacheClient.delete(CacheKeys.stock(stock));
        cacheClient.delete(CacheKeys.quote(stock));
    }

    @Test
    void p12SuspensionStopsMatchingWithinOneSecondAndResumeRestoresIt() throws Exception {
        OrderResponse sell = create(seller, 2, "9.90", 100);
        awaitResting(sell.orderNo());
        long started = System.nanoTime();

        stockService.updateStatus(stock, 0);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000);
        assertThat(stockStatusReader.isTradable(stock)).isFalse();
        Throwable rejected = catchThrowable(() -> create(buyer, 1, "10.10", 100));
        assertThat(rejected).isInstanceOf(BizException.class);

        stockService.updateStatus(stock, 1);
        assertThat(stockStatusReader.isTradable(stock)).isTrue();
        OrderResponse buy = create(buyer, 1, "10.10", 100);
        DealRecord deal = awaitBooked(buy.orderNo());
        assertThat(deal.getDealQty()).isEqualTo(100);
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p13SettlementBarrierDrainsInFlightAndDefersOrdersUntilResume() throws Exception {
        matchHooks.pauseJournal();
        OrderResponse firstSell = create(seller, 2, "9.90", 100);
        awaitResting(firstSell.orderNo());
        OrderResponse firstBuy = create(buyer, 1, "10.10", 100);
        awaitPendingDraft(firstBuy.orderNo());

        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var barrier = executor.submit(dispatcher::drainAndHalt);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!dispatcher.isSuspended() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(dispatcher.isSuspended()).isTrue();
            assertThat(barrier.isDone()).isFalse();

            OrderResponse deferredSell = create(seller, 2, "9.80", 100);
            OrderResponse deferredBuy = create(buyer, 1, "10.00", 100);
            matchHooks.resumeJournal();
            barrier.get(5, TimeUnit.SECONDS);
            assertThat(dispatcher.pending()).isZero();
            assertThat(dealRecordMapper.sumDealQtyByOrderNo(deferredBuy.orderNo())).isZero();

            dispatcher.resume();
            DealRecord deferredDeal = awaitBooked(deferredBuy.orderNo());
            assertThat(deferredDeal.getSellerOrderNo()).isEqualTo(deferredSell.orderNo());
            assertThat(deferredDeal.getDealQty()).isEqualTo(100);
            assertThat(overTradeCount()).isZero();
        } finally {
            matchHooks.resumeJournal();
            executor.shutdownNow();
            if (dispatcher.isSuspended()) {
                dispatcher.resume();
            }
        }
    }

    @Test
    void p2AcceptanceReturnsPendingBeforeAsynchronousDispatch() throws Exception {
        OrderResponse sell = create(seller, 2, "9.90", 100);
        awaitResting(sell.orderNo());
        matchHooks.pauseDispatch();
        OrderResponse accepted;
        try {
            long started = System.nanoTime();
            accepted = create(buyer, 1, "10.10", 100);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000);
            assertThat(accepted.status()).isEqualTo(1);
            assertThat(accepted.matchedQty()).isZero();
            assertThat(matchHooks.awaitDispatchPaused(2_000)).isTrue();
            assertThat(dealRecordMapper.sumDealQtyByOrderNo(accepted.orderNo())).isZero();
        } finally {
            matchHooks.resumeDispatch();
        }
        DealRecord deal = awaitBooked(accepted.orderNo());
        assertThat(deal.getSellerOrderNo()).isEqualTo(sell.orderNo());
        assertThat(orderService.getOrder(buyer, accepted.orderNo()).status()).isEqualTo(3);
    }

    @Test
    void p4PartialFillCancelUnfreezesExactRemainderAndAcceptsNewOrder() throws Exception {
        OrderResponse sell = create(seller, 2, "9.90", 100);
        awaitResting(sell.orderNo());
        OrderResponse partial = create(buyer, 1, "10.10", 200);
        awaitStatus(buyer, partial.orderNo(), 2);
        awaitBooked(partial.orderNo());
        assertThat(dealRecordMapper.sumDealQtyByOrderNo(partial.orderNo())).isEqualTo(100);

        assertThat(orderService.getOrder(buyer, partial.orderNo()).frozenAmount())
                .isEqualByComparingTo("1012.50");
        OrderResponse cancelled = cancelService.cancelByUser(buyer, partial.orderNo());
        assertThat(cancelled.status()).isEqualTo(5);
        assertThat(cancelled.frozenAmount()).isZero();
        assertThat(accountService.getAccount(buyer).availableAmount()).isEqualByComparingTo("99009.75");
        assertThat(accountService.getAccount(buyer).frozenAmount()).isZero();

        OrderResponse accepted = create(buyer, 1, "9.80", 100);
        assertThat(accepted.status()).isEqualTo(1);
        awaitStatus(buyer, accepted.orderNo(), 1);
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p9BurstBeyondQueueCapacityEventuallyMatchesWithoutOverTrade() throws Exception {
        jdbc.update("UPDATE user_position SET total_qty=8000,cost_amount=80000.00,avg_cost_price=10.0000 "
                + "WHERE user_id=? AND stock_code=?", seller, stock);
        matchHooks.pauseWorker();
        OrderResponse sell;
        List<OrderResponse> buys = new java.util.ArrayList<>();
        try {
            sell = create(seller, 2, "9.90", 8_000);
            assertThat(matchHooks.awaitWorkerPaused(2_000)).isTrue();
            for (int i = 0; i < 80; i++) {
                buys.add(create(buyer, 1, "10.10", 100));
            }
            int maxDepth = dispatcher.statsSnapshot().entrySet().stream()
                    .filter(e -> e.getKey().equals("stripes"))
                    .map(e -> (List<?>) e.getValue()).findFirst().orElseThrow().stream()
                    .map(e -> (java.util.Map<?, ?>) e)
                    .mapToInt(e -> ((Number) e.get("queueDepth")).intValue()).sum();
            assertThat(maxDepth).isPositive();
            assertThat(dispatcher.pending()).isGreaterThanOrEqualTo(64);
        } finally {
            matchHooks.resumeWorker();
        }
        for (OrderResponse buy : buys) {
            awaitStatus(buyer, buy.orderNo(), 3);
        }
        awaitStatus(seller, sell.orderNo(), 3);
        assertThat(dealRecordMapper.sumDealQtyByOrderNo(buys.get(0).orderNo())).isEqualTo(100);
        assertThat(dealRecordMapper.sumDealQtyByOrderNo(sell.orderNo())).isEqualTo(8_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_booking_task t "
                + "JOIN deal_record d ON d.deal_no=t.deal_no WHERE d.seller_order_no=? AND t.side=2 AND t.status=2",
                Integer.class, sell.orderNo())).isEqualTo(80);
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, seller, stock)).isZero();
        assertThat(jdbc.queryForObject("SELECT frozen_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, seller, stock)).isZero();
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p10RestartRebuildsCommittedUnackedBatchWithoutDuplicateFacts() throws Exception {
        OrderResponse buy;
        DealRecord before;
        matchHooks.pauseAck();
        try {
            OrderResponse sell = create(seller, 2, "9.90", 100);
            awaitResting(sell.orderNo());
            buy = create(buyer, 1, "10.10", 100);
            before = awaitRecordedDeal(buy.orderNo());
            assertThat(matchHooks.awaitAckPaused(2_000)).isTrue();
            assertThat(((Number) dispatcher.statsSnapshot().get("dealSeqCommitted")).longValue())
                    .isLessThan(before.getDealSeq());
            assertThat(pendingFactQty()).isPositive();

            dispatcher.stop();
        } finally {
            matchHooks.resumeAck();
        }

        dispatcher.start();
        assertThat(pendingFactQty()).isZero();
        DealRecord recovered = awaitBooked(buy.orderNo());
        assertThat(recovered.getDealNo()).isEqualTo(before.getDealNo());
        assertThat(dealRecordMapper.countByDealNo(before.getDealNo())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_booking_task WHERE deal_no=?",
                Integer.class, before.getDealNo())).isEqualTo(2);
        assertThat(flowCount(BizNoGenerator.buyDealFund(before.getDealNo()))).isEqualTo(1);
        assertThat(flowCount(BizNoGenerator.sellDealFund(before.getDealNo()))).isEqualTo(1);

        OrderResponse restingSell = create(seller, 2, "9.90", 100);
        awaitResting(restingSell.orderNo());
        OrderResponse restingBuy = create(buyer, 1, "10.10", 100);
        DealRecord after = awaitBooked(restingBuy.orderNo());
        assertThat(after.getDealSeq()).isGreaterThan(before.getDealSeq());
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p3GroupCommitBooksBothSidesWithExactValues() throws Exception {
        OrderResponse sell = create(seller, 2, "9.90", 100);
        OrderResponse buy = create(buyer, 1, "10.10", 100);

        DealRecord deal = awaitBooked(buy.orderNo());
        assertThat(deal.getDealPrice()).isEqualByComparingTo("9.90");
        assertThat(deal.getDealQty()).isEqualTo(100);
        assertThat(deal.getDealAmount()).isEqualByComparingTo("990.00");
        assertThat(deal.getSellerOrderNo()).isEqualTo(sell.orderNo());
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(orderService.getOrder(buyer, buy.orderNo()).status()).isEqualTo(3);
        assertThat(orderService.getOrder(seller, sell.orderNo()).status()).isEqualTo(3);
        assertThat(accountService.getAccount(buyer).balance()).isEqualByComparingTo("99005.00");
        assertThat(accountService.getAccount(seller).balance()).isEqualByComparingTo("100984.50");
        assertThat(positionService.getPosition(buyer, stock).totalQty()).isEqualTo(100);
        assertThat(positionService.getPosition(buyer, stock).todayBuyQty()).isEqualTo(100);
        assertThat(positionService.getPosition(seller, stock).totalQty()).isEqualTo(INITIAL_POSITION - 100);
        assertThat(flowCount(BizNoGenerator.buyDealFund(deal.getDealNo()))).isEqualTo(1);
        assertThat(flowCount(BizNoGenerator.buyFeeFund(deal.getDealNo()))).isEqualTo(1);
        assertThat(flowCount(BizNoGenerator.sellDealFund(deal.getDealNo()))).isEqualTo(1);
        assertThat(flowCount(BizNoGenerator.sellFeeFund(deal.getDealNo()))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT total_volume FROM stock_quote WHERE stock_code=?", Long.class, stock))
                .isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT total_amount FROM stock_quote WHERE stock_code=?", BigDecimal.class, stock))
                .isEqualByComparingTo("990.00");
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p5PendingDraftRejectsCancelThenExactUnfreezeSucceeds() throws Exception {
        matchHooks.pauseJournal();
        OrderResponse sell = create(seller, 2, "9.90", 100);
        OrderResponse buy = create(buyer, 1, "10.10", 200);
        awaitPendingDraft(buy.orderNo());

        Throwable rejected = catchThrowable(() -> cancelService.cancelByUser(buyer, buy.orderNo()));
        assertThat(rejected).isInstanceOf(BizException.class);
        assertThat(((BizException) rejected).getErrorCode()).isEqualTo(ErrorCode.MATCH_CONFLICT);
        assertThat(orderService.getOrder(buyer, buy.orderNo()).frozenAmount()).isEqualByComparingTo("2025.00");
        assertThat(dealRecordMapper.sumDealQtyByOrderNo(buy.orderNo())).isZero();

        matchHooks.resumeJournal();
        awaitBooked(buy.orderNo());
        assertThat(orderService.getOrder(buyer, buy.orderNo()).matchedQty()).isEqualTo(100);
        assertThat(orderService.getOrder(buyer, buy.orderNo()).frozenAmount()).isEqualByComparingTo("1012.50");
        OrderResponse canceled = cancelService.cancelByUser(buyer, buy.orderNo());
        assertThat(canceled.status()).isEqualTo(5);
        assertThat(canceled.frozenAmount()).isEqualByComparingTo("0.00");
        assertThat(accountService.getAccount(buyer).frozenAmount()).isEqualByComparingTo("0.00");
        assertThat(orderService.getOrder(seller, sell.orderNo()).status()).isEqualTo(3);
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p6PendingBookingRejectsCancelUntilConsumptionFinishes() throws Exception {
        mqHooks.pauseConsume();
        OrderResponse sell = create(seller, 2, "9.90", 100);
        OrderResponse buy = create(buyer, 1, "10.10", 200);
        awaitRecordedDeal(buy.orderNo());

        Throwable rejected = catchThrowable(() -> cancelService.cancelByUser(buyer, buy.orderNo()));
        assertThat(rejected).isInstanceOf(BizException.class);
        assertThat(((BizException) rejected).getErrorCode()).isEqualTo(ErrorCode.MATCH_CONFLICT);
        assertThat(orderService.getOrder(buyer, buy.orderNo()).matchedQty()).isZero();

        mqHooks.resumeConsume();
        awaitBooked(buy.orderNo());
        OrderResponse canceled = cancelService.cancelByUser(buyer, buy.orderNo());
        assertThat(canceled.status()).isEqualTo(5);
        assertThat(canceled.frozenAmount()).isZero();
        assertThat(orderService.getOrder(seller, sell.orderNo()).status()).isEqualTo(3);
    }

    @Test
    void p7RetryExhaustionFailsStopAndResumeRebuildsWithoutPhantomDeal() throws Exception {
        matchHooks.armRetryExhaustion(1);
        OrderResponse sell = create(seller, 2, "9.90", 100);
        OrderResponse buy = create(buyer, 1, "10.10", 100);
        awaitFailStop();

        assertThat(dispatcher.isRunning()).isFalse();
        assertThat(dispatcher.isFailStopped()).isTrue();
        assertThat(dealRecordMapper.sumDealQtyByOrderNo(buy.orderNo())).isZero();
        assertThat(orderService.getOrder(buyer, buy.orderNo()).status()).isEqualTo(1);
        assertThat(orderService.getOrder(seller, sell.orderNo()).status()).isEqualTo(1);

        dispatcher.resume();
        assertThat(dispatcher.isRunning()).isTrue();
        assertThat(dispatcher.isFailStopped()).isFalse();
        DealRecord deal = awaitBooked(buy.orderNo());
        assertThat(deal.getDealQty()).isEqualTo(100);
        assertThat(dealRecordMapper.countByDealNo(deal.getDealNo())).isEqualTo(1);
        assertThat(orderService.getOrder(buyer, buy.orderNo()).matchedQty()).isEqualTo(100);
        assertThat(orderService.getOrder(seller, sell.orderNo()).matchedQty()).isEqualTo(100);
        assertThat(overTradeCount()).isZero();
    }

    @Test
    void p11DisabledNotificationIsCompensatedWithinFiveSeconds() throws Exception {
        mqHooks.armNotifyDisabledOnce();
        OrderResponse sell = create(seller, 2, "9.90", 100);
        OrderResponse buy = create(buyer, 1, "10.10", 100);
        DealRecord deal = awaitRecordedDeal(buy.orderNo());
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_PENDING);
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_PENDING);

        long started = System.nanoTime();
        awaitBooked(buy.orderNo());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsedMs).isLessThan(5_000);
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(deal.getDealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(flowCount(BizNoGenerator.buyDealFund(deal.getDealNo()))).isEqualTo(1);
        assertThat(flowCount(BizNoGenerator.sellDealFund(deal.getDealNo()))).isEqualTo(1);
    }

    private OrderResponse create(Long userId, int direction, String price, long qty) {
        String requestId = "M3-" + userId + "-" + System.nanoTime();
        return orderService.createOrder(userId,
                new CreateOrderRequest(requestId, stock, direction, new BigDecimal(price), qty));
    }

    private DealRecord awaitRecordedDeal(String buyerOrderNo) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            List<DealRecord> deals = dealRecordMapper.selectList(new LambdaQueryWrapper<DealRecord>()
                    .eq(DealRecord::getBuyerOrderNo, buyerOrderNo));
            if (deals.size() == 1) {
                return deals.get(0);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("成交事实未在10秒内落库");
    }

    private DealRecord awaitBooked(String buyerOrderNo) throws InterruptedException {
        return awaitBooked(buyerOrderNo, 20_000);
    }

    private DealRecord awaitBooked(String buyerOrderNo, long timeoutMs) throws InterruptedException {
        DealRecord deal = awaitRecordedDeal(buyerOrderNo);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (taskStatus(deal.getDealNo(), DealBookingTask.SIDE_BUY) == DealBookingTask.STATUS_BOOKED
                    && taskStatus(deal.getDealNo(), DealBookingTask.SIDE_SELL) == DealBookingTask.STATUS_BOOKED
                    && flowCount(BizNoGenerator.buyDealFund(deal.getDealNo())) == 1
                    && flowCount(BizNoGenerator.sellDealFund(deal.getDealNo())) == 1) {
                return deal;
            }
            Thread.sleep(50);
        }
        var orders = jdbc.queryForList("SELECT order_no,status,matched_qty,frozen_amount,frozen_qty "
                + "FROM trade_order WHERE order_no IN (?,?)", deal.getBuyerOrderNo(), deal.getSellerOrderNo());
        var tasks = jdbc.queryForList("SELECT side,status,attempt_count FROM deal_booking_task WHERE deal_no=?",
                deal.getDealNo());
        long flows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=?", Long.class,
                deal.getDealNo());
        throw new AssertionError("双侧记账未在20秒内完成: dealNo=" + deal.getDealNo()
                + ", orders=" + orders + ", tasks=" + tasks + ", flows=" + flows);
    }

    private void awaitStatus(Long userId, String orderNo, int status) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (orderService.getOrder(userId, orderNo).status() != status && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(orderService.getOrder(userId, orderNo).status()).isEqualTo(status);
    }

    private void awaitResting(String orderNo) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((!dispatcher.contains(stock, orderNo) || dispatcher.pending() != 0)
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(dispatcher.contains(stock, orderNo)).as("挂单应已进入盘口").isTrue();
        assertThat(dispatcher.pending()).isZero();
    }

    private void awaitPendingDraft(String orderNo) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pendingFactQty() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(pendingFactQty()).as("Journal 暂停时应存在内存在途成交").isPositive();
        assertThat(orderService.getOrder(buyer, orderNo).status()).isEqualTo(1);
    }

    private long pendingFactQty() {
        return ((List<?>) dispatcher.statsSnapshot().get("stripes")).stream()
                .map(e -> (java.util.Map<?, ?>) e)
                .mapToLong(e -> ((Number) e.get("pendingFactQty")).longValue()).sum();
    }

    private void awaitFailStop() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!dispatcher.isFailStopped() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(dispatcher.isFailStopped()).isTrue();
    }

    private Integer taskStatus(String dealNo, int side) {
        DealBookingTask task = bookingTaskMapper.selectOne(new LambdaQueryWrapper<DealBookingTask>()
                .eq(DealBookingTask::getDealNo, dealNo).eq(DealBookingTask::getSide, side));
        return task == null ? null : task.getStatus();
    }

    private long flowCount(String flowNo) {
        return fundFlowMapper.selectCount(new LambdaQueryWrapper<FundFlow>().eq(FundFlow::getFlowNo, flowNo));
    }

    private int overTradeCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                  SELECT order_no, SUM(deal_qty) AS deal_qty FROM (
                    SELECT buyer_order_no AS order_no, deal_qty FROM deal_record
                    UNION ALL SELECT seller_order_no, deal_qty FROM deal_record
                  ) legs GROUP BY order_no
                ) totals JOIN trade_order o ON o.order_no=totals.order_no
                WHERE totals.deal_qty > o.entrust_qty
                """, Integer.class);
    }

    private void seedAccount(Long userId) {
        long accountId = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        jdbc.update("INSERT INTO user_account "
                        + "(id,user_id,account_no,currency,balance,frozen_amount,total_asset,status,version,"
                        + "create_time,update_time,deleted) VALUES (?,?,?,'CNY',?,0.00,?,1,0,NOW(3),NOW(3),0)",
                accountId, userId, "M3-A-" + userId, BigDecimal.valueOf(INITIAL_BALANCE),
                BigDecimal.valueOf(INITIAL_BALANCE));
        jdbc.update("INSERT INTO fund_flow "
                        + "(id,flow_no,user_id,account_id,flow_type,change_balance,change_frozen,balance_before,"
                        + "balance_after,frozen_before,frozen_after,biz_type,biz_no,remark,create_time) "
                        + "VALUES (?,?,?,?,1,?,0.00,0.00,?,0.00,0.00,4,NULL,'M3 seed',NOW(3))",
                com.baomidou.mybatisplus.core.toolkit.IdWorker.getId(), "M3-F-" + userId, userId, accountId,
                BigDecimal.valueOf(INITIAL_BALANCE), BigDecimal.valueOf(INITIAL_BALANCE));
    }

    private void seedPosition(Long userId) {
        jdbc.update("INSERT INTO user_position "
                        + "(id,user_id,stock_code,total_qty,frozen_qty,today_buy_qty,cost_amount,avg_cost_price,"
                        + "market_value,floating_pnl,pnl_ratio,version,create_time,update_time,deleted) "
                        + "VALUES (?,?,?,?,0,0,?,10.0000,0.00,0.00,0.0000,0,NOW(3),NOW(3),0)",
                com.baomidou.mybatisplus.core.toolkit.IdWorker.getId(), userId, stock, INITIAL_POSITION,
                BigDecimal.valueOf(INITIAL_POSITION * 10));
        jdbc.update("INSERT INTO position_flow "
                        + "(id,flow_no,user_id,stock_code,change_type,change_qty,change_frozen,deal_price,"
                        + "total_qty_before,total_qty_after,frozen_qty_before,frozen_qty_after,cost_before,cost_after,"
                        + "biz_no,create_time) VALUES (?,?,?,?,3,?,0,10.00,0,?,0,0,0.00,?,'M3-SEED',NOW(3))",
                com.baomidou.mybatisplus.core.toolkit.IdWorker.getId(), "M3-P-" + userId, userId, stock,
                INITIAL_POSITION, INITIAL_POSITION, BigDecimal.valueOf(INITIAL_POSITION * 10));
    }

    private String nextStockCode() {
        for (int code = 990000; code <= 999999; code++) {
            String candidate = String.valueOf(code);
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM stock_info WHERE stock_code=?",
                    Integer.class, candidate);
            if (count == 0) {
                return candidate;
            }
        }
        throw new IllegalStateException("无可用M3集成测试股票代码");
    }
}
