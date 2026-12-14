package com.stocksim.match.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealBookingTaskMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

/**
 * 成交单侧记账任务（FUN-02）：成交事实与记账的中间状态唯一权威。
 * 任务行与 deal_record 同事务创建（T2/T2'），本侧记账成功与账务同事务置 2，事务回滚则保持 1；
 * 确定性失败（CHECK 约束等）与死信置 3 转人工，补偿只重试 1。失败记录用 REQUIRES_NEW 独立提交，
 * 避免随记账事务一起回滚而丢失。
 */
@Service
public class DealBookingTaskService {

    private static final Logger log = LoggerFactory.getLogger(DealBookingTaskService.class);
    private static final int MAX_ERROR_LENGTH = 200;
    private static final int MYSQL_CHECK_CONSTRAINT_VIOLATED = 3819;

    private final DealBookingTaskMapper taskMapper;
    private final DealRecordMapper dealRecordMapper;
    private final FundFlowMapper fundFlowMapper;
    private final MatchStats stats;

    public DealBookingTaskService(DealBookingTaskMapper taskMapper, DealRecordMapper dealRecordMapper,
                                  FundFlowMapper fundFlowMapper, MatchStats stats) {
        this.taskMapper = taskMapper;
        this.dealRecordMapper = dealRecordMapper;
        this.fundFlowMapper = fundFlowMapper;
        this.stats = stats;
    }

    /** 成交事实落库同事务创建买卖两条任务；已存在（重放/补偿回填）直接跳过 */
    public void createTasks(DealContext ctx) {
        insertTask(ctx.dealNo(), DealBookingTask.SIDE_BUY, ctx.buyerOrderNo(), ctx.buyerUserId());
        insertTask(ctx.dealNo(), DealBookingTask.SIDE_SELL, ctx.sellerOrderNo(), ctx.sellerUserId());
    }

    private void insertTask(String dealNo, int side, String orderNo, Long userId) {
        DealBookingTask task = new DealBookingTask();
        task.setDealNo(dealNo);
        task.setSide(side);
        task.setOrderNo(orderNo);
        task.setUserId(userId);
        task.setStatus(DealBookingTask.STATUS_PENDING);
        task.setAttemptCount(0);
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            log.debug("记账任务已存在, dealNo={}, side={}", dealNo, side);
        }
    }

    /** 本侧记账成功，与账务同一事务提交（回滚则保持待记账） */
    public void markBooked(String dealNo, boolean buy) {
        int side = side(buy);
        if (taskMapper.markBooked(dealNo, side) == 0) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    stats.recordBookingCommitted(dealNo, side);
                }
            });
        } else {
            stats.recordBookingCommitted(dealNo, side);
        }
    }

    public boolean isBooked(String dealNo, boolean buy) {
        DealBookingTask task = find(dealNo, buy);
        return task != null && task.getStatus() == DealBookingTask.STATUS_BOOKED;
    }

    public boolean isFailed(String dealNo, boolean buy) {
        DealBookingTask task = find(dealNo, buy);
        return task != null && task.getStatus() == DealBookingTask.STATUS_FAILED;
    }

    /** 合并记账一次取回双侧任务，替代逐侧 COUNT 流水 + 查任务 */
    public List<DealBookingTask> findBoth(String dealNo) {
        return taskMapper.selectByDealNo(dealNo);
    }

    /** 批次 B：一次取回整批成交的任务行，避免逐笔查询 */
    public List<DealBookingTask> findByDealNos(Collection<String> dealNos) {
        if (dealNos.isEmpty()) {
            return List.of();
        }
        return taskMapper.selectByDealNos(dealNos);
    }

    /** 批次 B：成功任务集合批量置已记账，与批次账务同事务提交 */
    public int markBookedBatch(List<DealBookingTask> tasks) {
        return tasks.isEmpty() ? 0 : taskMapper.markBookedBatch(tasks);
    }

    public DealBookingTask find(String dealNo, boolean buy) {
        return taskMapper.selectOne(new LambdaQueryWrapper<DealBookingTask>()
                .eq(DealBookingTask::getDealNo, dealNo)
                .eq(DealBookingTask::getSide, side(buy)));
    }

    /** 可重试失败：累计尝试次数与原因，状态保持 1 由 MQ 继续重试/补偿兜底 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void markFailure(String dealNo, boolean buy, String reason) {
        taskMapper.recordFailure(dealNo, side(buy), truncate(reason));
    }

    /** 确定性失败/死信耗尽：置 3 停止自动重发，转人工补记 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public boolean markFailed(String dealNo, boolean buy, String reason) {
        return taskMapper.markFailed(dealNo, side(buy), truncate(reason)) > 0;
    }

    /** 同步记账使用保存点回滚单侧改动后，在成交事实所在事务内转人工 */
    public boolean markFailedInCurrentTransaction(String dealNo, boolean buy, String reason) {
        return taskMapper.markFailed(dealNo, side(buy), truncate(reason)) > 0;
    }

    /** 补偿驱动：扫所有待记账任务（不设时间窗，重试至记账成功或转人工） */
    public List<DealBookingTask> selectPending(int limit) {
        return taskMapper.selectByStatus(DealBookingTask.STATUS_PENDING, limit);
    }

    /** 管理端：查询异常任务（默认待人工） */
    public List<DealBookingTask> selectByStatus(int status, int limit) {
        return taskMapper.selectByStatus(status, limit);
    }

    /**
     * 历史成交回填：为没有任务行的 deal_record 补建任务（升级前成交 / 同步模式成交），
     * 状态按本侧记账流水是否已存在推导，已记账直接置 2。返回回填笔数（按成交计）。
     */
    public int backfill(int limit) {
        List<DealRecord> missing = dealRecordMapper.selectWithoutBookingTask(limit);
        for (DealRecord r : missing) {
            insertTaskWithStatus(r.getDealNo(), DealBookingTask.SIDE_BUY, r.getBuyerOrderNo(), r.getBuyerUserId(),
                    alreadyBooked(r.getDealNo(), true));
            insertTaskWithStatus(r.getDealNo(), DealBookingTask.SIDE_SELL, r.getSellerOrderNo(), r.getSellerUserId(),
                    alreadyBooked(r.getDealNo(), false));
        }
        return missing.size();
    }

    private void insertTaskWithStatus(String dealNo, int side, String orderNo, Long userId, boolean booked) {
        DealBookingTask task = new DealBookingTask();
        task.setDealNo(dealNo);
        task.setSide(side);
        task.setOrderNo(orderNo);
        task.setUserId(userId);
        task.setStatus(booked ? DealBookingTask.STATUS_BOOKED : DealBookingTask.STATUS_PENDING);
        task.setAttemptCount(0);
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            log.debug("回填跳过已存在任务, dealNo={}, side={}", dealNo, side);
        }
    }

    private boolean alreadyBooked(String dealNo, boolean buy) {
        String flowNo = buy ? BizNoGenerator.buyDealFund(dealNo) : BizNoGenerator.sellDealFund(dealNo);
        return fundFlowMapper.selectCount(
                new LambdaQueryWrapper<FundFlow>().eq(FundFlow::getFlowNo, flowNo)) > 0;
    }

    /** 人工补记入口：仅待人工任务可重置为待记账（失败预算清零），返回成交事实供立即重发 */
    @Transactional(rollbackFor = Exception.class)
    public DealRecord resetForRetry(String dealNo, boolean buy) {
        if (taskMapper.resetForRetry(dealNo, side(buy)) == 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "任务不存在或不在待人工状态");
        }
        DealRecord record = dealRecordMapper.selectByDealNo(dealNo);
        if (record == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "成交记录不存在: " + dealNo);
        }
        return record;
    }

    /**
     * 确定性失败识别：CHECK 约束违反（如余额不足触发 chk_account_amount）重试必然复现，
     * 应立即停止重试并转人工；其余异常（CAS 冲突、连接抖动等）按可重试处理。
     */
    public static boolean isDeterministicFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof BookingInvariantException) {
                return true;
            }
            if (t instanceof DataIntegrityViolationException && t.getCause() instanceof SQLException sql) {
                if (sql.getErrorCode() == MYSQL_CHECK_CONSTRAINT_VIOLATED) {
                    return true;
                }
            }
            if (t instanceof SQLException sql && sql.getErrorCode() == MYSQL_CHECK_CONSTRAINT_VIOLATED) {
                return true;
            }
        }
        return false;
    }

    private static int side(boolean buy) {
        return buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL;
    }

    private static String truncate(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() <= MAX_ERROR_LENGTH ? reason : reason.substring(0, MAX_ERROR_LENGTH);
    }
}