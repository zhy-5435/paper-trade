package com.stocksim.mq;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.Result;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.service.DealBookingTaskService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理端成交记账异常处理（FUN-02）：查看待人工任务、重置并立即补发。
 * 确定性失败/死信耗尽的任务由消费链路置 3，不再自动重发；人工排除原因后经此入口补记。
 * 走 /api/admin/** 鉴权（role=2）。
 */
@Tag(name = "管理端-成交记账异常")
@RestController
@RequestMapping("/api/admin/deal-booking")
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
public class AdminDealBookingController {

    private static final int MAX_QUERY_LIMIT = 500;

    private final DealBookingTaskService taskService;
    private final DealMessageProducer producer;
    private final MatchProperties matchProperties;

    public AdminDealBookingController(DealBookingTaskService taskService, DealMessageProducer producer,
                                      MatchProperties matchProperties) {
        this.taskService = taskService;
        this.producer = producer;
        this.matchProperties = matchProperties;
    }

    @Operation(summary = "查询记账任务（默认待人工 status=3；1待记账 2已记账 3待人工）")
    @GetMapping("/tasks")
    public Result<List<DealBookingTask>> tasks(@RequestParam(defaultValue = "3") int status,
                                               @RequestParam(defaultValue = "100") int limit) {
        if (status < 1 || status > 3) {
            throw new BizException(ErrorCode.PARAM_ERROR, "status 取值 1/2/3");
        }
        return Result.ok(taskService.selectByStatus(status, Math.min(Math.max(limit, 1), MAX_QUERY_LIMIT)));
    }

    @Operation(summary = "人工补记：待人工任务重置为待记账并立即补发（同 dealNo 幂等）")
    @PostMapping("/tasks/{dealNo}/{side}/retry")
    public Result<String> retry(@PathVariable String dealNo, @PathVariable int side) {
        if (side != DealBookingTask.SIDE_BUY && side != DealBookingTask.SIDE_SELL) {
            throw new BizException(ErrorCode.PARAM_ERROR, "side 取值 1买方/2卖方");
        }
        boolean buy = side == DealBookingTask.SIDE_BUY;
        DealRecord record = taskService.resetForRetry(dealNo, buy);
        DealContext ctx = DealContext.from(record);
        if ("striped".equals(matchProperties.getEngine())) {
            producer.syncSendDeal(ctx);
        } else {
            producer.resendOrderly(ctx, buy);
        }
        return Result.ok("已重新入队, dealNo=" + dealNo);
    }
}