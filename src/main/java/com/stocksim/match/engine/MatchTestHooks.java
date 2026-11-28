package com.stocksim.match.engine;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "test-mode", havingValue = "true")
public class MatchTestHooks {

    public boolean isEnabled() {
        return true;
    }
}
