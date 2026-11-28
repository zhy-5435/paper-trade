package com.stocksim.match.engine;

import io.micrometer.core.instrument.Timer;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class MatchAcceptTimingAspect {

    private final MatchStats stats;

    public MatchAcceptTimingAspect(MatchStats stats) {
        this.stats = stats;
    }

    @Around("execution(public * com.stocksim.order.service.impl.OrderServiceImpl.createOrder(..))")
    public Object timeAccept(ProceedingJoinPoint joinPoint) throws Throwable {
        Timer.Sample sample = stats.startAccept();
        try {
            Object result = joinPoint.proceed();
            stats.recordAccept(sample, true);
            return result;
        } catch (RuntimeException | Error e) {
            stats.recordAccept(sample, false);
            throw e;
        }
    }
}
