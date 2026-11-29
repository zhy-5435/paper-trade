package com.stocksim.match.notify;

import com.stocksim.match.engine.DealContext;
import com.stocksim.mq.DealMessageProducer;
import com.stocksim.mq.MqTestHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped")
public class JournalDealNotifier {

    private static final Logger log = LoggerFactory.getLogger(JournalDealNotifier.class);

    private final DealMessageProducer producer;
    private final MqTestHooks testHooks;

    public JournalDealNotifier(ObjectProvider<DealMessageProducer> producerProvider,
                               ObjectProvider<MqTestHooks> testHooksProvider) {
        this.producer = producerProvider.getIfAvailable();
        this.testHooks = testHooksProvider.getIfAvailable();
    }

    public void onDealCommitted(DealContext ctx) {
        if (testHooks != null && testHooks.consumeNotifyDisabledOnce()) {
            log.warn("[test-mode] 禁用一次成交通知，等待记账任务补偿, dealNo={}", ctx.dealNo());
            return;
        }
        if (producer == null) {
            log.warn("未装配 MQ 生产者，成交记账任务等待补偿, dealNo={}", ctx.dealNo());
            return;
        }
        send(ctx, true);
        send(ctx, false);
    }

    private void send(DealContext ctx, boolean buy) {
        try {
            producer.asyncSendOrderlyByUser(ctx, buy);
        } catch (Exception e) {
            log.warn("成交通知提交异常(F2)，记账任务补偿兜底, dealNo={}, side={}",
                    ctx.dealNo(), buy ? "BUY" : "SELL", e);
        }
    }
}
