package com.stocksim.stock.event;

public record StockStatusChangedEvent(String stockCode, Integer status) {
}
