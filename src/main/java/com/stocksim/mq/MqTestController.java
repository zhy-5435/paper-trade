package com.stocksim.mq;

import com.stocksim.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * MQ 测试钩子端点（R2规划 Q5，仅 stocksim.mq.test-mode=true 时存在，需 notify=mq）。
 * 支撑 B6 在途撤单（暂停消费）/ B10 回查（一次性 UNKNOWN）手动用例；走 /api/admin/** 鉴权（role=2）。
 */
@Tag(name = "管理端-MQ测试钩子")
@RestController
@RequestMapping("/api/admin/mq/test")
@ConditionalOnExpression("'${stocksim.mq.test-mode:false}' == 'true' and '${stocksim.deal.notify:mq}' == 'mq'")
public class MqTestController {

    private final MqTestHooks testHooks;
    private final DealCompensateTask compensateTask;

    public MqTestController(MqTestHooks testHooks, DealCompensateTask compensateTask) {
        this.testHooks = testHooks;
        this.compensateTask = compensateTask;
    }

    @Operation(summary = "暂停买/卖消费（挂起队列，制造在途记账窗口）")
    @PostMapping("/pause")
    public Result<String> pause() {
        testHooks.pauseConsume();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复买/卖消费（重试补齐记账）")
    @PostMapping("/resume")
    public Result<String> resume() {
        testHooks.resumeConsume();
        return Result.ok("resumed");
    }

    @Operation(summary = "暂停成交通知，保留事实提交后、消息发送前崩溃窗口")
    @PostMapping("/pause-notify")
    public Result<String> pauseNotify() {
        testHooks.pauseNotify();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复成交通知")
    @PostMapping("/resume-notify")
    public Result<String> resumeNotify() {
        testHooks.resumeNotify();
        return Result.ok("resumed");
    }

    @Operation(summary = "暂停批量记账提交（ACK 已入本地队列、尚未提交的崩溃窗口）")
    @PostMapping("/pause-batch-flush")
    public Result<String> pauseBatchFlush() {
        testHooks.pauseBatchFlush();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复批量记账提交")
    @PostMapping("/resume-batch-flush")
    public Result<String> resumeBatchFlush() {
        testHooks.resumeBatchFlush();
        return Result.ok("resumed");
    }

    @Operation(summary = "下一次 BUY 本地执行器落库后返回 UNKNOWN（模拟 F2 触发回查）")
    @PostMapping("/unknown-once")
    public Result<String> unknownOnce() {
        testHooks.armUnknownOnce();
        return Result.ok("armed");
    }

    @Operation(summary = "禁用下一次 striped 成交通知，验证任务补偿闭环")
    @PostMapping("/notify-disabled-once")
    public Result<String> notifyDisabledOnce() {
        testHooks.armNotifyDisabledOnce();
        return Result.ok("armed");
    }

    @Operation(summary = "手动触发补偿任务（扫所有待记账任务补发，并回填历史成交任务）")
    @PostMapping("/compensate")
    public Result<String> compensate() {
        compensateTask.compensate();
        return Result.ok("compensated");
    }
}