package com.stocksim.order.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.order.coalesce.OrderAcceptCoalescer;
import com.stocksim.order.dto.CoalescedOrderRequest;
import com.stocksim.order.dto.CoalescedOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * H2 跨用户组批真实 DB 验收：一次 COMMIT 多用户下单、逐单失败隔离、幂等不重复冻结、
 * 协调器端到端（DeferredResult 前的 future 语义）。撮合处于 test-mode，订单保持待成交。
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
        "stocksim.perf.accept-group-commit.enabled=true",
        "stocksim.perf.accept-group-commit.max-wait-ms=5"
})
@EnabledIfSystemProperty(named = "stocksim.h2.it", matches = "true")
class AcceptGroupCommitIntegrationTest {

    private static final String RUN = java.util.UUID.randomUUID().toString();

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("stocksim.mq.topic", () -> "STOCKSIM_H2_" + RUN);
    }

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StockService stockService;
    @Autowired
    private RedisCacheClient cacheClient;
    @Autowired
    private OrderService orderService;
    @Autowired
    private OrderAcceptCoalescer coalescer;

    private Long userA;
    private Long userB;
    private Long poorUser;
    private String stock;
    private LocalDate tradeDate;
    private String requestId;

    @BeforeEach
    void setUp() {
        userA = IdWorker.getId();
        userB = IdWorker.getId();
        poorUser = IdWorker.getId();
        stock = String.valueOf(970000 + (int) (System.nanoTime() % 9000));
        tradeDate = TradeCalendar.currentTradingDay();
        stockService.createStock(new CreateStockRequest(stock, "H2组批测试", 1, 1,
                new BigDecimal("10.00"), new BigDecimal("0.10"), 100, tradeDate.minusYears(1)));
        seedAccount(userA, "100000.00");
        seedAccount(userB, "100000.00");
        seedAccount(poorUser, "0.00");
        requestId = "H2R" + IdWorker.getId();
    }

    @AfterEach
    void cleanUp() {
        for (String table : List.of("deal_order_daily", "fund_flow", "position_flow", "deal_booking_task",
                "trade_order", "user_position", "user_account")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id IN (?,?,?)", userA, userB, poorUser);
        }
        jdbc.update("DELETE FROM deal_record WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_quote WHERE stock_code=?", stock);
        jdbc.update("DELETE FROM stock_info WHERE stock_code=?", stock);
        cacheClient.delete(CacheKeys.stock(stock));
        cacheClient.delete(CacheKeys.quote(stock));
    }

    private CoalescedOrderRequest buy(Long userId, String rid) {
        return new CoalescedOrderRequest(userId,
                new CreateOrderRequest(rid, stock, 1, new BigDecimal("10.50"), 100L));
    }

    @Test
    void crossUserBatchCommitsBothOrdersWithFreezes() {
        List<CoalescedOrderResult> results = orderService.createCoalesced(
                List.of(buy(userA, requestId + "A"), buy(userB, requestId + "B")));

        assertThat(results).hasSize(2);
        assertThat(results).allMatch(CoalescedOrderResult::isAccepted);
        assertThat(orderCount(userA)).isEqualTo(1);
        assertThat(orderCount(userB)).isEqualTo(1);
        assertThat(frozen(userA)).isGreaterThan(new BigDecimal("1050.00"));
        assertThat(frozen(userB)).isGreaterThan(new BigDecimal("1050.00"));
        assertThat(fundFlows(userA)).isEqualTo(1);
        assertThat(fundFlows(userB)).isEqualTo(1);
    }

    @Test
    void insufficientBalanceIsolatedWithinBatch() {
        List<CoalescedOrderResult> results = orderService.createCoalesced(
                List.of(buy(userA, requestId + "A"), buy(poorUser, requestId + "P")));

        assertThat(results.get(0).isAccepted()).isTrue();
        assertThat(results.get(1).isAccepted()).isFalse();
        BizException failure = results.get(1).failure();
        assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.BALANCE_NOT_ENOUGH);
        assertThat(orderCount(userA)).isEqualTo(1);
        assertThat(orderCount(poorUser)).isZero();
        assertThat(fundFlows(poorUser)).isZero();
        assertThat(frozen(userA)).isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    void duplicateRequestIdReturnsExistingWithoutDoubleFreeze() {
        List<CoalescedOrderResult> first = orderService.createCoalesced(List.of(buy(userA, requestId)));
        BigDecimal frozenAfterFirst = frozen(userA);

        List<CoalescedOrderResult> second = orderService.createCoalesced(List.of(buy(userA, requestId)));

        assertThat(second.get(0).isAccepted()).isTrue();
        assertThat(second.get(0).response().orderNo()).isEqualTo(first.get(0).response().orderNo());
        assertThat(orderCount(userA)).isEqualTo(1);
        assertThat(frozen(userA)).isEqualByComparingTo(frozenAfterFirst);
        assertThat(fundFlows(userA)).isEqualTo(1);
    }

    @Test
    void mixedSuccessAndDuplicateInSameBatch() {
        orderService.createCoalesced(List.of(buy(userA, requestId)));
        BigDecimal frozenAfterFirst = frozen(userA);

        List<CoalescedOrderResult> results = orderService.createCoalesced(
                List.of(buy(userA, requestId), buy(userB, requestId + "B")));

        assertThat(results).allMatch(CoalescedOrderResult::isAccepted);
        assertThat(orderCount(userA)).isEqualTo(1);
        assertThat(orderCount(userB)).isEqualTo(1);
        assertThat(frozen(userA)).isEqualByComparingTo(frozenAfterFirst);
        assertThat(frozen(userB)).isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    void coalescerEndToEndPersistsAcrossUsers() throws Exception {
        CompletableFuture<OrderResponse> a = coalescer.submit(userA,
                buy(userA, requestId + "A").request());
        CompletableFuture<OrderResponse> b = coalescer.submit(userB,
                buy(userB, requestId + "B").request());

        assertThat(a.get(10, TimeUnit.SECONDS)).isNotNull();
        assertThat(b.get(10, TimeUnit.SECONDS)).isNotNull();
        assertThat(orderCount(userA)).isEqualTo(1);
        assertThat(orderCount(userB)).isEqualTo(1);
        assertThat(fundFlows(userA)).isEqualTo(1);
        assertThat(fundFlows(userB)).isEqualTo(1);
    }

    private void seedAccount(Long userId, String balance) {
        jdbc.update("INSERT INTO user_account (id,user_id,account_no,currency,balance,frozen_amount,total_asset,"
                        + "status,version,create_time,update_time,deleted) VALUES (?,?,?,?,?,0.00,?,1,0,NOW(3),NOW(3),0)",
                IdWorker.getId(), userId, "H2A" + userId, "CNY", balance, balance);
    }

    private int orderCount(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE user_id=?", Integer.class, userId);
    }

    private int fundFlows(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM fund_flow WHERE user_id=?", Integer.class, userId);
    }

    private BigDecimal frozen(Long userId) {
        return jdbc.queryForObject("SELECT frozen_amount FROM user_account WHERE user_id=?",
                BigDecimal.class, userId);
    }
}