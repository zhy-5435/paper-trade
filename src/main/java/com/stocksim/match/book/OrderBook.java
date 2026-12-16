package com.stocksim.match.book;

/**
 * 盘口接口隔离实现（04§7 演进红线）：盘口始终内存，DB 即顺序日志。
 * 实现非线程安全，由条带单写者线程（StockMatchWorker）串行访问。
 */
public interface OrderBook {

    void add(BookOrder order);

    BookOrder bestBid();

    BookOrder bestAsk();

    /** 乐观扣减剩余数量，归零自动摘单；registry 移除延迟到 Journal Ack 之后 */
    void reduce(BookOrder order, long qty);

    /** 撤单/过期移除（M7 日切用） */
    void remove(String orderNo);

    boolean contains(String orderNo);

    int size();
}