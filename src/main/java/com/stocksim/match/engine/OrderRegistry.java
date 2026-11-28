package com.stocksim.match.engine;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class OrderRegistry {

    private final Set<String> orderNos = ConcurrentHashMap.newKeySet();

    public void add(String orderNo) {
        orderNos.add(orderNo);
    }

    public void remove(String orderNo) {
        orderNos.remove(orderNo);
    }

    public boolean contains(String orderNo) {
        return orderNos.contains(orderNo);
    }

    public void clear() {
        orderNos.clear();
    }
}
