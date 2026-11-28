package com.stocksim.match.engine;

import com.stocksim.match.book.BookOrder;
import com.stocksim.match.book.OrderBook;

import java.math.BigDecimal;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

public final class StockMatchCore {

    private StockMatchCore() {
    }

    public static boolean match(OrderBook book, BooleanSupplier tradable,
                                Function<MatchCandidate, Boolean> persist,
                                Consumer<MatchCandidate> afterPersist) {
        boolean matched = false;
        while (true) {
            BookOrder bid = book.bestBid();
            BookOrder ask = book.bestAsk();
            if (bid == null || ask == null || bid.getPrice().compareTo(ask.getPrice()) < 0
                    || bid.getUserId().equals(ask.getUserId()) || !tradable.getAsBoolean()) {
                return matched;
            }
            BookOrder resting = earlier(bid, ask);
            MatchCandidate candidate = new MatchCandidate(bid, ask, resting.getPrice(),
                    Math.min(bid.getRemainQty(), ask.getRemainQty()));
            if (!persist.apply(candidate)) {
                return matched;
            }
            afterPersist.accept(candidate);
            matched = true;
        }
    }

    public static BookOrder earlier(BookOrder bid, BookOrder ask) {
        int cmp = bid.getCreateTime().compareTo(ask.getCreateTime());
        if (cmp != 0) {
            return cmp < 0 ? bid : ask;
        }
        return bid.getOrderId() <= ask.getOrderId() ? bid : ask;
    }

    public record MatchCandidate(BookOrder bid, BookOrder ask, BigDecimal price, long qty) {
    }
}
