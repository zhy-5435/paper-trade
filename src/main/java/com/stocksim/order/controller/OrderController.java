package com.stocksim.order.controller;

import com.stocksim.common.PageResult;
import com.stocksim.common.Result;
import com.stocksim.common.context.UserContext;
import com.stocksim.common.properties.AcceptGroupCommitProperties;
import com.stocksim.common.ratelimit.RateLimit;
import com.stocksim.common.ratelimit.RateLimitType;
import com.stocksim.order.coalesce.OrderAcceptCoalescer;
import com.stocksim.order.dto.BatchOrderResult;
import com.stocksim.order.dto.CreateOrderBatchRequest;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.service.impl.OrderCancelService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.LocalDateTime;
import java.util.List;

@Tag(name = "订单")
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;
    private final OrderCancelService orderCancelService;
    private final OrderAcceptCoalescer coalescer;
    private final AcceptGroupCommitProperties groupCommitProperties;

    public OrderController(OrderService orderService, OrderCancelService orderCancelService,
                           OrderAcceptCoalescer coalescer, AcceptGroupCommitProperties groupCommitProperties) {
        this.orderService = orderService;
        this.orderCancelService = orderCancelService;
        this.coalescer = coalescer;
        this.groupCommitProperties = groupCommitProperties;
    }

    @Operation(summary = "创建限价单（买/卖，requestId 幂等）；group commit 开启时异步响应，语义不变")
    @RateLimit(type = RateLimitType.ORDER)
    @PostMapping
    public Object create(@Valid @RequestBody CreateOrderRequest request) {
        if (coalescer.isEnabled()) {
            // userId 必须在容器线程取出：协调线程与异步响应阶段没有 UserContext
            Long userId = UserContext.userId();
            DeferredResult<Result<OrderResponse>> deferred =
                    new DeferredResult<>(groupCommitProperties.getResponseTimeoutMs());
            var future = coalescer.submit(userId, request);
            if (future == null) {
                // 队列满背压：直接走原同步路径，不拒绝、不丢单
                return Result.ok(orderService.createOrder(userId, request));
            }
            future.whenComplete((response, error) -> {
                if (error != null) {
                    // 解包 CompletionException，让全局异常处理器按原 BizException 语义输出错误响应
                    Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                            ? error.getCause() : error;
                    deferred.setErrorResult(cause);
                } else {
                    deferred.setResult(Result.ok(response));
                }
            });
            return deferred;
        }
        return Result.ok(orderService.createOrder(UserContext.userId(), request));
    }

    @Operation(summary = "批量创建限价单（一次请求多笔，单事务提交，逐笔返回结果）")
    @RateLimit(type = RateLimitType.ORDER)
    @PostMapping("/batch")
    public Result<List<BatchOrderResult>> createBatch(
            @Valid @RequestBody CreateOrderBatchRequest request) {
        return Result.ok(orderService.createOrders(UserContext.userId(), request.orders()));
    }

    @Operation(summary = "用户主动撤单（在途记账冲突 4002，状态不允许 3007，非本人 1003）")
    @PostMapping("/{orderNo}/cancel")
    public Result<OrderResponse> cancel(@PathVariable String orderNo) {
        return Result.ok(orderCancelService.cancelByUser(UserContext.userId(), orderNo));
    }

    @Operation(summary = "我的订单分页（状态/时间筛选）")
    @GetMapping
    public Result<PageResult<OrderResponse>> list(@RequestParam(defaultValue = "1") long page,
                                                  @RequestParam(defaultValue = "10") long size,
                                                  @RequestParam(required = false) Integer status,
                                                  @RequestParam(required = false)
                                                  @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
                                                  @RequestParam(required = false)
                                                  @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return Result.ok(orderService.listOrders(UserContext.userId(), page, size, status, startTime, endTime));
    }

    @Operation(summary = "我的未成交订单（待成交/部分成交，倒序限条数，不分页计数）")
    @GetMapping("/open")
    public Result<List<OrderResponse>> open(@RequestParam(defaultValue = "50") int limit) {
        return Result.ok(orderService.listOpenOrders(UserContext.userId(), limit));
    }

    @Operation(summary = "订单详情")
    @GetMapping("/{orderNo}")
    public Result<OrderResponse> detail(@PathVariable String orderNo) {
        return Result.ok(orderService.getOrder(UserContext.userId(), orderNo));
    }
}