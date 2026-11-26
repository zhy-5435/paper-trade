package com.stocksim.mq;

import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.service.DealBookingService;
import com.stocksim.match.service.DealBookingTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 成交记账补偿任务（R2规划 Q7 / FUN-02）：以 deal_booking_task 为驱动，扫所有待记账任务（不设时间窗），
 * 本侧流水缺失 → 按 order_no 分片键补发普通顺序消息（消费幂等兜底）；流水已存在则直接置已记账自愈。
 * 待人工（status=3，确定性失败/死信耗尽）不自动重发，由管理端人工处理。历史成交无任务行的先回填。
 * 覆盖发送崩溃窗口、重试耗尽、死信三类异常；与消费幂等互为兜底，补发可同 dealNo。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
public class DealCompensateTask {

    private static final Logger log = LoggerFactory.getLogger(DealCompensateTask.class);

    private final DealRecordMapper dealRecordMapper;
    private final DealBookingService bookingService;
    private final DealBookingTaskService taskService;
    private final DealMessageProducer producer;
    private final MqProperties mqProperties;

    public DealCompensateTask(DealRecordMapper dealRecordMapper, DealBookingService bookingService,
                              DealBookingTaskService taskService, DealMessageProducer producer,
                              MqProperties mqProperties) {
        this.dealRecordMapper = dealRecordMapper;
        this.bookingService = bookingService;
        this.taskService = taskService;
        this.producer = producer;
        this.mqProperties = mqProperties;
    }

    @Scheduled(fixedDelayString = "${stocksim.mq.compensate-interval-ms:60000}")
    public void compensate() {
        int limit = mqProperties.getCompensateBatchSize();
        int backfilled = taskService.backfill(limit);
        List<DealBookingTask> pending = taskService.selectPending(limit);
        int resent = 0;
        int healed = 0;
        for (DealBookingTask task : pending) {
            try {
                DealRecord record = dealRecordMapper.selectByDealNo(task.getDealNo());
                if (record == null) {
                    continue;
                }
                boolean buy = task.getSide() == DealBookingTask.SIDE_BUY;
                if (bookingService.alreadyBooked(record.getDealNo(), buy)) {
                    // 任务状态滞后于账务（如升级前已记账/回填窗口）：以流水为准自愈
                    taskService.markBooked(record.getDealNo(), buy);
                    healed++;
                    continue;
                }
                producer.resendOrderly(DealContext.from(record), buy);
                resent++;
            } catch (Exception e) {
                // 单笔补发失败不影响本轮其他任务，下轮继续
                log.warn("补偿补发失败, dealNo={}, side={}", task.getDealNo(), task.getSide(), e);
            }
        }
        if (resent > 0 || healed > 0 || backfilled > 0) {
            log.warn("补偿完成: 补发 {} 条, 自愈 {} 条, 回填任务 {} 笔, 扫描待记账 {} 条",
                    resent, healed, backfilled, pending.size());
        }
    }
}