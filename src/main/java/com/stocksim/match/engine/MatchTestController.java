package com.stocksim.match.engine;

import com.stocksim.common.Result;
import com.stocksim.common.properties.MatchProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "管理端-撮合测试钩子")
@RestController
@RequestMapping("/api/admin/match/test")
@ConditionalOnExpression("'${stocksim.match.engine:striped}' == 'striped' and '${stocksim.match.test-mode:false}' == 'true'")
public class MatchTestController {

    private final DealJournal journal;
    private final MatchTestHooks hooks;
    private final MatchProperties properties;

    public MatchTestController(DealJournal journal, MatchTestHooks hooks, MatchProperties properties) {
        this.journal = journal;
        this.hooks = hooks;
        this.properties = properties;
    }

    @Operation(summary = "暂停 Journal 提交，保留草稿在途窗口")
    @PostMapping("/pause")
    public Result<String> pause() {
        hooks.pauseJournal();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复 Journal 提交")
    @PostMapping("/resume")
    public Result<String> resume() {
        hooks.resumeJournal();
        return Result.ok("resumed");
    }

    @Operation(summary = "暂停派发，保留提交后、offer 前崩溃窗口")
    @PostMapping("/pause-dispatch")
    public Result<String> pauseDispatch() {
        hooks.pauseDispatch();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复派发")
    @PostMapping("/resume-dispatch")
    public Result<String> resumeDispatch() {
        hooks.resumeDispatch();
        return Result.ok("resumed");
    }

    @Operation(summary = "暂停 worker，保留已入队、未执行崩溃窗口")
    @PostMapping("/pause-worker")
    public Result<String> pauseWorker() {
        hooks.pauseWorker();
        return Result.ok("paused");
    }

    @Operation(summary = "恢复 worker")
    @PostMapping("/resume-worker")
    public Result<String> resumeWorker() {
        hooks.resumeWorker();
        return Result.ok("resumed");
    }

    @Operation(summary = "下一次提交失败一次，同 dealNo 重试成功")
    @PostMapping("/fail-once")
    public Result<String> failOnce() {
        hooks.armFailOnce();
        return Result.ok("armed");
    }

    @Operation(summary = "原始提交与全部重试均失败，触发 fail-stop")
    @PostMapping("/fail-retry-exhaustion")
    public Result<String> failRetryExhaustion() {
        hooks.armRetryExhaustion(properties.getJournal().getRetry());
        return Result.ok("armed");
    }

    @Operation(summary = "手动触发统一 fail-stop 路径")
    @PostMapping("/halt")
    public Result<String> halt() {
        journal.halt("[test-mode] 手动 fail-stop");
        return Result.ok("halted");
    }
}
