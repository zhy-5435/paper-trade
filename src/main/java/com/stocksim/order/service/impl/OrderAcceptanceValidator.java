package com.stocksim.order.service.impl;

import com.stocksim.common.Amounts;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.TradingSession;
import com.stocksim.common.lock.LockProvider;
import com.stocksim.common.properties.TradeProperties;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.util.FeeCalculator;
import com.stocksim.position.dto.PositionResponse;
import com.stocksim.position.service.PositionService;
import com.stocksim.stock.dto.QuoteResponse;
import com.stocksim.stock.dto.StockResponse;
import com.stocksim.stock.service.QuoteService;
import com.stocksim.stock.service.StockService;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

@Component
public class OrderAcceptanceValidator {

    private static final int DIRECTION_BUY = 1;

    private final TradeProperties tradeProperties;
    private final StockService stockService;
    private final QuoteService quoteService;
    private final PositionService positionService;
    private final FeeCalculator feeCalculator;
    private final LockProvider lockProvider;

    public OrderAcceptanceValidator(TradeProperties tradeProperties, StockService stockService,
                                    QuoteService quoteService, PositionService positionService,
                                    FeeCalculator feeCalculator, LockProvider lockProvider) {
        this.tradeProperties = tradeProperties;
        this.stockService = stockService;
        this.quoteService = quoteService;
        this.positionService = positionService;
        this.feeCalculator = feeCalculator;
        this.lockProvider = lockProvider;
    }

    public void requireTradingSession() {
        if (tradeProperties.isSessionCheckEnabled()
                && !TradingSession.inSession(LocalDateTime.now(TradeCalendar.ZONE))) {
            throw new BizException(ErrorCode.NOT_TRADING_SESSION, "非交易时段");
        }
    }

    public PreparedOrder prepare(Long userId, CreateOrderRequest request) {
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

    public Lock tryAccountLock(Long userId) {
        Lock lock = lockProvider.accountLock(userId);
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

    public record PreparedOrder(QuoteResponse quote, BigDecimal freezeAmount) {
    }
}
