package com.stocksim.match.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.account.mapper.UserAccountMapper;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.notify.SyncDealNotify;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.position.mapper.UserPositionMapper;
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

@SpringBootTest(properties = {
        "stocksim.deal.notify=sync",
        "stocksim.match.engine=legacy",
        "stocksim.match.test-mode=true",
        "stocksim.mq.test-mode=false",
        "stocksim.quote.refresh-interval-ms=3600000",
        "stocksim.match.sweeper-interval-ms=3600000",
        "stocksim.rate-limit.enabled=false",
        "stocksim.reconcile.enabled=false"
})
@EnabledIfSystemProperty(named = "stocksim.n1.it", matches = "true")
class N1BookingIntegrationTest {

    private static final String RUN = java.util.UUID.randomUUID().toString();

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("stocksim.mq.topic", () -> "STOCKSIM_N1_" + RUN);
        registry.add("stocksim.mq.buy-consumer-group", () -> "stocksim-n1-buy-" + RUN);
        registry.add("stocksim.mq.sell-consumer-group", () -> "stocksim-n1-sell-" + RUN);
    }

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserAccountMapper accountMapper;
    @Autowired
    private UserPositionMapper positionMapper;
    @Autowired
    private TradeOrderMapper orderMapper;
    @Autowired
    private DealRecordMapper dealRecordMapper;
    @Autowired
    private StockService stockService;
    @Autowired
    private RedisCacheClient cacheClient;
    @Autowired
    private SyncDealNotify syncDealNotify;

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
        stock = String.valueOf(990000 + (int) (System.nanoTime() % 9000));
        tradeDate = TradeCalendar.currentTradingDay();
        stockService.createStock(new CreateStockRequest(stock, "N1集成测试", 1, 1,
                new BigDecimal("10.00"), new BigDecimal("0.10"), 100, tradeDate.minusYears(1)));
        seedAccount(buyer, "1000.00", "0.00", 7);
        seedAccount(seller, "0.00", "0.00", 4);
        seedPosition(buyer, 100, 0, 50, "1000.00", "10.0000", 3);
        seedPosition(seller, 100, 100, 0, "1000.00", "10.0000", 5);
        buyOrderNo = "N1B" + IdWorker.getId();
        sellOrderNo = "N1S" + IdWorker.getId();
        seedOrder(buyOrderNo, buyer, 1, 100, 0, BigDecimal.ZERO, new BigDecimal("995.00"), 0, 1, 6);
        seedOrder(sellOrderNo, seller, 2, 100, 0, BigDecimal.ZERO, BigDecimal.ZERO, 100, 1, 8);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM order_status_log WHERE order_no IN (?,?)", buyOrderNo, sellOrderNo);
        for (String table : List.of("deal_order_daily", "fund_flow", "position_flow", "deal_booking_task",
                "trade_order", "user_position", "user_account")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id IN (?,?)", buyer, seller);
        }
        jdbc.update("DELETE FROM deal_record WHERE buyer_order_no=? OR seller_order_no=?", buyOrderNo, sellOrderNo);
        jdbc.update("DELETE FROM stock_quote WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_info WHERE stock_code=?", stock);
        cacheClient.delete(CacheKeys.stock(stock));
        cacheClient.delete(CacheKeys.quote(stock));
    }

    @Test
    void conditionalUpdatesIncrementVersionsAndRejectTerminalOverTradeAndFreezeViolations() {
        assertThat(orderMapper.bookBuy(buyOrderNo, buyer, 100, new BigDecimal("1000.00"),
                new BigDecimal("5.00"), new BigDecimal("995.00"))).isEqualTo(1);
        assertThat(orderVersion(buyOrderNo)).isEqualTo(7);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(3);
        assertThat(orderMapper.bookBuy(buyOrderNo, buyer, 1, new BigDecimal("10.00"),
                BigDecimal.ZERO, BigDecimal.ZERO)).isZero();
        assertThat(orderVersion(buyOrderNo)).isEqualTo(7);

        jdbc.update("UPDATE trade_order SET matched_qty=90,matched_amount=900.00,frozen_amount=99.50,"
                + "fee_amount=4.50,status=2 WHERE order_no=?", buyOrderNo);
        assertThat(orderMapper.bookBuy(buyOrderNo, buyer, 20, new BigDecimal("200.00"),
                new BigDecimal("1.00"), new BigDecimal("20.00"))).isZero();
        assertThat(orderVersion(buyOrderNo)).isEqualTo(7);

        assertThat(accountMapper.deductForBooking(buyer, new BigDecimal("100.00"), BigDecimal.ZERO)).isEqualTo(1);
        assertThat(accountVersion(buyer)).isEqualTo(8);
        assertThat(accountMapper.deductForBooking(buyer, new BigDecimal("901.00"), BigDecimal.ZERO)).isZero();
        assertThat(accountMapper.deductForBooking(buyer, new BigDecimal("1.00"), new BigDecimal("1.00"))).isZero();
        assertThat(accountVersion(buyer)).isEqualTo(8);

        assertThat(positionMapper.reduceOnSellForBooking(seller, stock, 101,
                BigDecimal.ZERO, BigDecimal.ZERO)).isZero();
        assertThat(positionVersion(seller)).isEqualTo(5);
        assertThat(positionMapper.reduceOnSellForBooking(seller, stock, 100,
                BigDecimal.ZERO, BigDecimal.ZERO)).isEqualTo(1);
        assertThat(positionVersion(seller)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT total_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, seller, stock)).isZero();

        assertThat(positionMapper.addOnBuyForBooking(buyer, stock, 100, 150, tradeDate,
                new BigDecimal("1000.00"), new BigDecimal("5.00"), new BigDecimal("10.0500"))).isEqualTo(1);
        assertThat(positionVersion(buyer)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT today_buy_qty FROM user_position WHERE user_id=? AND stock_code=?",
                Long.class, buyer, stock)).isEqualTo(150);
    }

    @Test
    void synchronousInvariantFailureRollsBackSideAndCommitsFactWithManualTask() {
        String dealNo = "N1D" + IdWorker.getId();
        DealContext ctx = new DealContext(dealNo, System.nanoTime(), stock, new BigDecimal("9.90"), 100,
                buyOrderNo, sellOrderNo, buyer, seller);

        syncDealNotify.onDeal(ctx);

        assertThat(dealRecordMapper.countByDealNo(dealNo)).isEqualTo(1);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_booking_task WHERE deal_no=? AND status=1",
                Long.class, dealNo)).isZero();
        assertThat(orderMapper.selectByOrderNoAndUserIdForUpdate(buyOrderNo, buyer).getMatchedQty()).isZero();
        assertThat(accountVersion(buyer)).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=?", Long.class, dealNo)).isZero();
        assertThat(jdbc.queryForObject("SELECT total_volume FROM stock_quote WHERE stock_code=?", Long.class, stock))
                .isEqualTo(100);
    }

    @Test
    void synchronousSellFailureKeepsCommittedBuyAndManualSellTask() {
        jdbc.update("UPDATE trade_order SET frozen_amount=995.00 WHERE order_no=?", buyOrderNo);
        jdbc.update("UPDATE user_account SET balance=2000.00,frozen_amount=995.00,total_asset=2000.00 WHERE user_id=?", buyer);
        jdbc.update("UPDATE user_position SET total_qty=0,frozen_qty=0,cost_amount=0.00 WHERE user_id=?", seller);
        String dealNo = "N1D" + IdWorker.getId();
        DealContext ctx = new DealContext(dealNo, System.nanoTime(), stock, new BigDecimal("9.90"), 100,
                buyOrderNo, sellOrderNo, buyer, seller);

        syncDealNotify.onDeal(ctx);

        assertThat(dealRecordMapper.countByDealNo(dealNo)).isEqualTo(1);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_FAILED);
        assertThat(orderStatus(buyOrderNo)).isEqualTo(3);
        assertThat(orderStatus(sellOrderNo)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=? AND flow_no LIKE ?",
                Long.class, dealNo, dealNo + "B%")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=? AND flow_no LIKE ?",
                Long.class, dealNo, dealNo + "S%")).isZero();
    }

    @Test
    void synchronousReplayKeepsBookedTasksAndDoesNotDoubleAccount() {
        jdbc.update("UPDATE trade_order SET frozen_amount=995.00 WHERE order_no=?", buyOrderNo);
        jdbc.update("UPDATE user_account SET balance=2000.00,frozen_amount=995.00,total_asset=2000.00 WHERE user_id=?", buyer);
        String dealNo = "N1D" + IdWorker.getId();
        DealContext ctx = new DealContext(dealNo, System.nanoTime(), stock, new BigDecimal("9.90"), 100,
                buyOrderNo, sellOrderNo, buyer, seller);

        long initialVolume = jdbc.queryForObject(
                "SELECT total_volume FROM stock_quote WHERE stock_code=?", Long.class, stock);
        syncDealNotify.onDeal(ctx);
        int buyVersion = accountVersion(buyer);
        int sellVersion = accountVersion(seller);
        syncDealNotify.onDeal(ctx);

        assertThat(dealRecordMapper.countByDealNo(dealNo)).isEqualTo(1);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_BUY)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(taskStatus(dealNo, DealBookingTask.SIDE_SELL)).isEqualTo(DealBookingTask.STATUS_BOOKED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_booking_task WHERE deal_no=? AND attempt_count>0",
                Long.class, dealNo)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE biz_no=?", Long.class, dealNo)).isEqualTo(4);
        assertThat(accountVersion(buyer)).isEqualTo(buyVersion);
        assertThat(accountVersion(seller)).isEqualTo(sellVersion);
        assertThat(jdbc.queryForObject("SELECT total_volume FROM stock_quote WHERE stock_code=?", Long.class, stock))
                .isEqualTo(initialVolume + 100);
    }

    private void seedAccount(Long userId, String balance, String frozen, int version) {
        jdbc.update("INSERT INTO user_account (id,user_id,account_no,currency,balance,frozen_amount,total_asset,"
                        + "status,version,create_time,update_time,deleted) VALUES (?,?,?,?,?,?,?,?,?,NOW(3),NOW(3),0)",
                IdWorker.getId(), userId, "N1A" + userId, "CNY", balance, frozen, balance, 1, version);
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
                IdWorker.getId(), orderNo, userId, "N1R" + IdWorker.getId(), tradeDate, stock, direction,
                qty, matched, matchedAmount, frozenAmount, frozenQty, status,
                tradeDate.atTime(15, 0), version);
    }

    private int orderVersion(String orderNo) {
        return jdbc.queryForObject("SELECT version FROM trade_order WHERE order_no=?", Integer.class, orderNo);
    }

    private int orderStatus(String orderNo) {
        return jdbc.queryForObject("SELECT status FROM trade_order WHERE order_no=?", Integer.class, orderNo);
    }

    private int accountVersion(Long userId) {
        return jdbc.queryForObject("SELECT version FROM user_account WHERE user_id=?", Integer.class, userId);
    }

    private int positionVersion(Long userId) {
        return jdbc.queryForObject("SELECT version FROM user_position WHERE user_id=? AND stock_code=?",
                Integer.class, userId, stock);
    }

    private Integer taskStatus(String dealNo, int side) {
        return jdbc.queryForObject("SELECT status FROM deal_booking_task WHERE deal_no=? AND side=?",
                Integer.class, dealNo, side);
    }
}
