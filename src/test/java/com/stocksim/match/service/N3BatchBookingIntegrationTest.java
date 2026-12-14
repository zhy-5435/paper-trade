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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 B 微批记账集成验收：多笔成交共用一个事务，批量流水/状态日志/日汇总/任务置 2 与账务同提交。
 */
@SpringBootTest(properties = {
        "stocksim.deal.notify=sync",
        "stocksim.match.engine=striped",
        "stocksim.match.test-mode=true",
        "stocksim.mq.test-mode=false",
        "stocksim.quote.refresh-interval-ms=3600000",
        "stocksim.match.sweeper-interval-ms=3600000",
        "stocksim.rate-limit.enabled=false",
        "stocksim.reconcile.enabled=false",
        "stocksim.booking.batch.enabled=true"
})
@EnabledIfSystemProperty(named = "stocksim.n3.it", matches = "true")
class N3BatchBookingIntegrationTest {

    private static final String RUN = java.util.UUID.randomUUID().toString();
    private static final long QTY = 200L;

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("stocksim.mq.topic", () -> "STOCKSIM_N3_" + RUN);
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
    private DealBookingBatchService batchService;

    private Long buyer;
    private Long seller;
    private String stock;
    private String buyOrderNo;
    private String sellOrderNo;
    private LocalDate tradeDate;
    private long seqBase;

    @BeforeEach
    void setUp() {
        seqBase = System.nanoTime();
        buyer = IdWorker.getId();
        seller = IdWorker.getId();
        stock = String.valueOf(970000 + (int) (System.nanoTime() % 9000));
        tradeDate = TradeCalendar.currentTradingDay();
        stockService.createStock(new CreateStockRequest(stock, "N3集成测试", 1, 1,
                new BigDecimal("10.00"), new BigDecimal("0.10"), 100, tradeDate.minusYears(1)));
        seedAccount(buyer, "3005.00", "2005.00", 7);
        seedAccount(seller, "0.00", "0.00", 4);
        seedPosition(buyer, 1000, 0, 0, "10000.00", "10.0000", 3);
        seedPosition(seller, 1000, 200, 0, "10000.00", "10.0000", 5);
        buyOrderNo = orderNo("B");
        sellOrderNo = orderNo("S");
        seedOrder(buyOrderNo, buyer, 1, QTY, 0, BigDecimal.ZERO, new BigDecimal("2005.00"), 0, 1, 6);
        seedOrder(sellOrderNo, seller, 2, QTY, 0, BigDecimal.ZERO, BigDecimal.ZERO, QTY, 1, 8);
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
    void booksMultipleDealsInOneBatchAndAggregatesDaily() {
        DealContext first = deal(1L);
        DealContext second = deal(2L);

        // 故意逆序传入，验证批次内按 dealSeq 排序执行
        batchService.bookBatch(List.of(second, first));

        assertThat(taskStatus(first.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(second.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(first.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(second.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(3);
        assertThat(orderStatus(sellOrderNo)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_order_daily WHERE order_no=?",
                Long.class, buyOrderNo)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT SUM(deal_qty) FROM deal_order_daily WHERE order_no=?",
                Long.class, buyOrderNo)).isEqualTo(QTY);
        assertThat(jdbc.queryForObject("SELECT frozen_amount FROM user_account WHERE user_id=?",
                BigDecimal.class, buyer)).isEqualByComparingTo("0.00");
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, buyer, stock)).isEqualTo(1000L + QTY);
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, seller, stock)).isEqualTo(1000L - QTY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no IN (?,?)",
                Long.class, first.dealNo(), second.dealNo())).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_status_log WHERE order_no IN (?,?)",
                Long.class, buyOrderNo, sellOrderNo)).isEqualTo(4);
    }

    @Test
    void deterministicBuyFailureIsolatesSideWithinBatch() {
        jdbc.update("UPDATE user_account SET balance=0.00,frozen_amount=0.00,total_asset=0.00 WHERE user_id=?", buyer);
        DealContext first = deal(1L);
        DealContext second = deal(2L);

        batchService.bookBatch(List.of(first, second));

        assertThat(taskStatus(first.dealNo(), DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(taskStatus(first.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(second.dealNo(), DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no IN (?,?)",
                Long.class, first.dealNo(), second.dealNo())).isEqualTo(4);
    }

    @Test
    void replayAfterCommitIsIdempotentAcrossBatch() {
        DealContext first = deal(1L);
        DealContext second = deal(2L);
        batchService.bookBatch(List.of(first, second));
        BigDecimal buyerBalance = balance(buyer);
        int buyerVersion = version(buyer);
        long dailyQty = jdbc.queryForObject("SELECT SUM(deal_qty) FROM deal_order_daily WHERE order_no=?",
                Long.class, buyOrderNo);

        batchService.bookBatch(List.of(first, second));

        assertThat(balance(buyer)).isEqualByComparingTo(buyerBalance);
        assertThat(version(buyer)).isEqualTo(buyerVersion);
        assertThat(jdbc.queryForObject("SELECT SUM(deal_qty) FROM deal_order_daily WHERE order_no=?",
                Long.class, buyOrderNo)).isEqualTo(dailyQty);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no IN (?,?)",
                Long.class, first.dealNo(), second.dealNo())).isEqualTo(8);
    }

    private DealContext deal(long seq) {
        DealContext ctx = new DealContext("N3D" + IdWorker.getId(), seqBase + seq, stock,
                new BigDecimal("9.90"), 100, buyOrderNo, sellOrderNo, buyer, seller);
        dealFactService.recordDealFact(ctx);
        return ctx;
    }

    private String orderNo(String side) {
        return "N3" + side + IdWorker.getId();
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
                IdWorker.getId(), userId, "N3A" + userId, "CNY", balance, frozen, balance, 1, version);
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
                IdWorker.getId(), orderNo, userId, "N3R" + IdWorker.getId(), tradeDate, stock, direction,
                qty, matched, matchedAmount, frozenAmount, frozenQty, status,
                tradeDate.atTime(15, 0), version);
    }
}
