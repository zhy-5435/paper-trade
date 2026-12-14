package com.stocksim.order.service;

import com.stocksim.common.PageResult;
import com.stocksim.order.dto.BatchOrderResult;
import com.stocksim.order.dto.CoalescedOrderRequest;
import com.stocksim.order.dto.CoalescedOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

public interface OrderService {

    OrderResponse createOrder(Long userId, CreateOrderRequest request);

    List<BatchOrderResult> createOrders(Long userId, List<CreateOrderRequest> requests);

    /**
     * H2 跨用户组批受理：整批一个事务一次 COMMIT，逐单保存点隔离失败，撮合投递仍为 AFTER_COMMIT。
     * 批内涉及的全部用户账户锁按 userId 升序获取（全局一致加锁序，避免与单笔/批量/撤单路径死锁）。
     * 业务失败只影响该单并以 BizException 回传；锁获取失败或系统异常向外抛出，由协调器决定整批降级。
     */
    List<CoalescedOrderResult> createCoalesced(List<CoalescedOrderRequest> requests);

    PageResult<OrderResponse> listOrders(Long userId, long page, long size, Integer status,
                                         LocalDateTime startTime, LocalDateTime endTime);

    /** 未成交列表（status IN (1,2)，时间倒序，限条数，不执行 COUNT） */
    List<OrderResponse> listOpenOrders(Long userId, int limit);

    OrderResponse getOrder(Long userId, String orderNo);

    /**
     * 状态机 CAS 流转（撮合/撤单/清算复用）：update 携带业务字段（id/version/status 由本方法设置），
     * 非法迁移抛 BizException，版本冲突返回 false 由调用方重试或留单。
     * 成功流转同事务写 order_status_log：changeType 1撮合 2用户撤单 3过期撤单 4清算；系统操作 operatorId 为空。
     */
    boolean casTransit(TradeOrder current, int toStatus, TradeOrder update, int changeType, Long operatorId);

    TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                           BigDecimal unfreeze, boolean buy);

    /** 批量记账：状态变化日志收集到 sink，由调用方多值 INSERT；sink 为空时立即落库 */
    TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                           BigDecimal unfreeze, boolean buy, List<OrderStatusLog> statusLogSink);
}