package com.stocksim.match.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.stock.dto.CreateStockRequest;
import com.stocksim.stock.service.StockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "stocksim.deal.notify=sync",
        "stocksim.match.engine=striped",
        "stocksim.match.test-mode=true",
        "stocksim.mq.test-mode=false",
        "stocksim.quote.refresh-interval-ms=3600000",
        "stocksim.match.sweeper-interval-ms=3600000",
        "stocksim.rate-limit.enabled=false",
        "stocksim.reconcile.enabled=false"
})
@EnabledIfSystemProperty(named = "stocksim.n2.it", matches = "true")
class N2MergedBookingIntegrationTest {

    private static final String RUN = java.util.UUID.randomUUID().toString();

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("stocksim.mq.topic", () -> "STOCKSIM_N2_" + RUN);
    }

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StockService stockService;
    @Autowired
    private RedisCacheClient cacheClient;
    @Autowired
    private DealFactService dealFactService;
    @Autowired
    private DealBookingMergedService mergedService;

    private Long buyer;
    private Long seller;
    private String stock;
    private String buyOrderNo;
    private String sellOrderNo;
    private LocalDate tradeDate;

    @BeforeEach
    void setUp() {
        buyer = IdWorker.getId();
        seller = IdWorker.getId();
        stock = String.valueOf(980000 + (int) (System.nanoTime() % 9000));
        tradeDate = TradeCalendar.currentTradingDay();
        stockService.createStock(new CreateStockRequest(stock, "N2集成测试", 1, 1,
                new BigDecimal("10.00"), new BigDecimal("0.10"), 100, tradeDate.minusYears(1)));
        seedAccount(buyer, "2000.00", "1005.00", 7);
        seedAccount(seller, "0.00", "0.00", 4);
        seedPosition(buyer, 1000, 0, 0, "10000.00", "10.0000", 3);
        seedPosition(seller, 1000, 100, 0, "10000.00", "10.0000", 5);
        buyOrderNo = orderNo("B");
        sellOrderNo = orderNo("S");
        seedOrder(buyOrderNo, buyer, 1, 100, 0, BigDecimal.ZERO, new BigDecimal("1005.00"), 0, 1, 6);
        seedOrder(sellOrderNo, seller, 2, 100, 0, BigDecimal.ZERO, BigDecimal.ZERO, 100, 1, 8);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM order_status_log WHERE order_no IN (?,?)", buyOrderNo, sellOrderNo);
        for (String table : List.of("deal_order_daily", "fund_flow", "position_flow", "deal_booking_task",
                "trade_order", "user_position", "user_account")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id IN (?,?)", buyer, seller);
        }
        jdbc.update("DELETE FROM deal_record WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_quote WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_info WHERE stock_code=?", stock);
        cacheClient.delete(CacheKeys.stock(stock));
        cacheClient.delete(CacheKeys.quote(stock));
    }

    @Test
    void booksBothSidesInOneTransactionAndPersistsFlowsByBatch() {
        DealContext ctx = deal("9.90");

        mergedService.bookBoth(ctx);

        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(3);
        assertThat(orderStatus(sellOrderNo)).isEqualTo(3);
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "B%")).isEqualTo(2);
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "S%")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM position_flow WHERE biz_no=?", Long.class,
                ctx.dealNo())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT balance FROM user_account WHERE user_id=?", BigDecimal.class, buyer))
                .isEqualByComparingTo("1005.00");
        assertThat(jdbc.queryForObject("SELECT frozen_amount FROM user_account WHERE user_id=?", BigDecimal.class,
                buyer)).isEqualByComparingTo("0.00");
        assertThat(jdbc.queryForObject("SELECT balance FROM user_account WHERE user_id=?", BigDecimal.class, seller))
                .isEqualByComparingTo("984.50");
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, buyer, stock)).isEqualTo(1100L);
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, seller, stock)).isEqualTo(900L);
    }

    @Test
    void redeliveryIsIdempotentPerSide() {
        DealContext ctx = deal("9.90");
        mergedService.bookBoth(ctx);
        BigDecimal buyerBalance = balance(buyer);
        int buyerVersion = version(buyer);

        mergedService.bookBoth(ctx);

        assertThat(balance(buyer)).isEqualByComparingTo(buyerBalance);
        assertThat(version(buyer)).isEqualTo(buyerVersion);
        assertThat(fundFlowCount(ctx.dealNo(), "%")).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_booking_task WHERE deal_no=? AND attempt_count>0",
                Long.class, ctx.dealNo())).isZero();
    }

    @Test
    void failedSideIsSkippedAndOtherSideStillBooked() {
        DealContext ctx = deal("9.90");
        dealFactService.recordDealFact(ctx);
        jdbc.update("UPDATE deal_booking_task SET status=3 WHERE deal_no=? AND side=1", ctx.dealNo());

        mergedService.bookBoth(ctx);

        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "B%")).isZero();
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "S%")).isEqualTo(2);
        assertThat(version(buyer)).isEqualTo(7);
    }

    @Test
    void deterministicBuyFailureMarksBuyManualAndCommitsSell() {
        jdbc.update("UPDATE user_account SET balance=0.00,frozen_amount=0.00,total_asset=0.00 WHERE user_id=?", buyer);
        DealContext ctx = deal("9.90");
        dealFactService.recordDealFact(ctx);

        mergedService.bookBoth(ctx);

        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "B%")).isZero();
        assertThat(fundFlowCount(ctx.dealNo(), ctx.dealNo() + "S%")).isEqualTo(2);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(1);
        assertThat(orderStatus(sellOrderNo)).isEqualTo(3);
    }

    @Test
    void crossUserOppositeDealsDoNotDeadlock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                jdbc.update("UPDATE user_account SET balance=100000.00,frozen_amount=1005.00,total_asset=100000.00 "
                        + "WHERE user_id IN (?,?)", buyer, seller);
                jdbc.update("UPDATE user_position SET total_qty=100000,frozen_qty=100,today_buy_qty=0,"
                        + "cost_amount=1000000.00,avg_cost_price=10.0000 WHERE user_id IN (?,?) AND stock_code=?",
                        buyer, seller, stock);
                String buy1 = orderNo("B");
                String sell1 = orderNo("S");
                String buy2 = orderNo("B");
                String sell2 = orderNo("S");
                seedOrder(buy1, buyer, 1, 100, 0, BigDecimal.ZERO, new BigDecimal("1005.00"), 0, 1, 0);
                seedOrder(sell1, seller, 2, 100, 0, BigDecimal.ZERO, BigDecimal.ZERO, 100, 1, 0);
                seedOrder(buy2, seller, 1, 100, 0, BigDecimal.ZERO, new BigDecimal("1005.00"), 0, 1, 0);
                seedOrder(sell2, buyer, 2, 100, 0, BigDecimal.ZERO, BigDecimal.ZERO, 100, 1, 0);

                DealContext first = new DealContext(dealNo(), System.nanoTime(), stock, new BigDecimal("9.90"), 100,
                        buy1, sell1, buyer, seller);
                DealContext second = new DealContext(dealNo(), System.nanoTime(), stock, new BigDecimal("9.90"), 100,
                        buy2, sell2, seller, buyer);
                dealFactService.recordDealFact(first);
                dealFactService.recordDealFact(second);

                CountDownLatch start = new CountDownLatch(1);
                List<Future<Void>> futures = new ArrayList<>(2);
                for (DealContext ctx : List.of(first, second)) {
                    Callable<Void> task = () -> {
                        start.await();
                        mergedService.bookBoth(ctx);
                        return null;
                    };
                    futures.add(pool.submit(task));
                }
                start.countDown();
                for (Future<Void> future : futures) {
                    future.get(20, TimeUnit.SECONDS);
                }
                assertBothBooked(first.dealNo(), second.dealNo());
                assertBothBooked(second.dealNo(), first.dealNo());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertBothBooked(String dealNo, String otherDealNo) {
        Integer buy = taskStatus(dealNo, DealBookingTask.SIDE_BUY);
        Integer sell = taskStatus(dealNo, DealBookingTask.SIDE_SELL);
        if (Integer.valueOf(DealBookingTask.STATUS_BOOKED).equals(buy)
                && Integer.valueOf(DealBookingTask.STATUS_BOOKED).equals(sell)) {
            return;
        }
        throw new AssertionError("双侧未记账 dealNo=" + dealNo + " buy=" + buy + " sell=" + sell
                + "\ntasks=" + jdbc.queryForList("SELECT deal_no,side,status,attempt_count,last_error"
                        + " FROM deal_booking_task WHERE deal_no IN (?,?)", dealNo, otherDealNo)
                + "\nflows=" + jdbc.queryForList("SELECT biz_no,flow_no,user_id,change_balance"
                        + " FROM fund_flow WHERE biz_no IN (?,?)", dealNo, otherDealNo)
                + "\naccounts=" + jdbc.queryForList("SELECT user_id,balance,frozen_amount,version"
                        + " FROM user_account WHERE user_id IN (?,?)", buyer, seller)
                + "\npositions=" + jdbc.queryForList("SELECT user_id,total_qty,frozen_qty,version"
                        + " FROM user_position WHERE user_id IN (?,?) AND stock_code=?", buyer, seller, stock)
                + "\norders=" + jdbc.queryForList("SELECT order_no,user_id,direction,status,matched_qty,"
                        + "frozen_amount,frozen_qty,version FROM trade_order WHERE user_id IN (?,?) AND stock_code=?",
                        buyer, seller, stock));
    }

    @Test
    void concurrentDuplicateDeliveryBooksOnceAndStaysIdempotent() throws Exception {
        DealContext ctx = deal("9.90");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>(2);
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    mergedService.bookBoth(ctx);
                    return null;
                }));
            }
            start.countDown();
            for (Future<Void> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(ctx.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(fundFlowCount(ctx.dealNo(), "%")).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM position_flow WHERE biz_no=?", Long.class,
                ctx.dealNo())).isEqualTo(2);
    }

    private DealContext deal(String price) {
        DealContext ctx = new DealContext(dealNo(), System.nanoTime(), stock, new BigDecimal(price), 100,
                buyOrderNo, sellOrderNo, buyer, seller);
        dealFactService.recordDealFact(ctx);
        return ctx;
    }

    private String dealNo() {
        return "N2D" + IdWorker.getId();
    }

    private String orderNo(String side) {
        return "N2" + side + IdWorker.getId();
    }

    private long fundFlowCount(String dealNo, String flowPattern) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=? AND flow_no LIKE ?",
                Long.class, dealNo, flowPattern);
    }

    private BigDecimal balance(Long userId) {
        return jdbc.queryForObject("SELECT balance FROM user_account WHERE user_id=?", BigDecimal.class, userId);
    }

    private int version(Long userId) {
        return jdbc.queryForObject("SELECT version FROM user_account WHERE user_id=?", Integer.class, userId);
    }

    private int orderStatus(String orderNo) {
        return jdbc.queryForObject("SELECT status FROM trade_order WHERE order_no=?", Integer.class, orderNo);
    }

    private Integer taskStatus(String dealNo, int side) {
        return jdbc.queryForObject("SELECT status FROM deal_booking_task WHERE deal_no=? AND side=?",
                Integer.class, dealNo, side);
    }

    private void seedAccount(Long userId, String balance, String frozen, int version) {
        jdbc.update("INSERT INTO user_account (id,user_id,account_no,currency,balance,frozen_amount,total_asset,"
                        + "status,version,create_time,update_time,deleted) VALUES (?,?,?,?,?,?,?,?,?,NOW(3),NOW(3),0)",
                IdWorker.getId(), userId, "N2A" + userId, "CNY", balance, frozen, balance, 1, version);
    }

    private void seedPosition(Long userId, long total, long frozen, long todayBuy,
                              String cost, String avgCost, int version) {
        jdbc.update("INSERT INTO user_position (id,user_id,stock_code,total_qty,frozen_qty,today_buy_qty,"
                        + "today_buy_date,cost_amount,avg_cost_price,version,create_time,update_time,deleted) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,NOW(3),NOW(3),0)",
                IdWorker.getId(), userId, stock, total, frozen, todayBuy, tradeDate, cost, avgCost, version);
    }

    private void seedOrder(String orderNo, Long userId, int direction, long qty, long matched,
                           BigDecimal matchedAmount, BigDecimal frozenAmount, long frozenQty,
                           int status, int version) {
        jdbc.update("INSERT INTO trade_order (id,order_no,user_id,request_id,trade_date,stock_code,direction,"
                        + "order_type,entrust_price,entrust_qty,matched_qty,matched_amount,frozen_amount,frozen_qty,"
                        + "fee_amount,status,expire_time,source,version,create_time,update_time,deleted) "
                        + "VALUES (?,?,?,?,?,?,?,1,10.0000,?,?,?,?,?,0.00,?,?,1,?,NOW(3),NOW(3),0)",
                IdWorker.getId(), orderNo, userId, "N2R" + IdWorker.getId(), tradeDate, stock, direction,
                qty, matched, matchedAmount, frozenAmount, frozenQty, status,
                tradeDate.atTime(15, 0), version);
    }
}
