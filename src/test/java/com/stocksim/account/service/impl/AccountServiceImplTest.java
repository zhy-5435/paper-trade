package com.stocksim.account.service.impl;

import com.stocksim.account.dto.AccountResponse;
import com.stocksim.account.dto.FlowResponse;
import com.stocksim.account.dto.MoneyRequest;
import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.entity.UserAccount;
import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.account.mapper.UserAccountMapper;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.lock.LocalLockProvider;
import com.stocksim.common.lock.LockProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccountServiceImplTest {

    @Mock
    private UserAccountMapper userAccountMapper;
    @Mock
    private FundFlowMapper fundFlowMapper;
    @Mock
    private BizNoGenerator bizNoGenerator;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Spy
    private LockProvider lockProvider = new LocalLockProvider();
    @InjectMocks
    private AccountServiceImpl accountService;

    private UserAccount account(String balance, String frozen) {
        UserAccount a = new UserAccount();
        a.setId(100L);
        a.setUserId(2L);
        a.setAccountNo("A0000000000000000002");
        a.setCurrency("CNY");
        a.setBalance(new BigDecimal(balance));
        a.setFrozenAmount(new BigDecimal(frozen));
        a.setTotalAsset(BigDecimal.ZERO);
        a.setStatus(1);
        a.setVersion(0);
        return a;
    }

    private void txRunsCallback() {
        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
    }

    private FundFlow existingDepositFlow() {
        FundFlow flow = new FundFlow();
        flow.setFlowNo("F999");
        flow.setUserId(2L);
        flow.setAccountId(100L);
        flow.setRequestId("r1");
        flow.setFlowType(1);
        flow.setChangeBalance(new BigDecimal("100.00"));
        flow.setChangeFrozen(BigDecimal.ZERO);
        flow.setBalanceBefore(BigDecimal.ZERO);
        flow.setBalanceAfter(new BigDecimal("100.00"));
        flow.setFrozenBefore(BigDecimal.ZERO);
        flow.setFrozenAfter(BigDecimal.ZERO);
        flow.setBizType(4);
        return flow;
    }

    @Test
    void 开户并发唯一键冲突_当前读返回已提交账户() {
        when(userAccountMapper.selectOne(any())).thenReturn(null);
        when(bizNoGenerator.accountNo()).thenReturn("A1");
        UserAccount committed = account("0.00", "0.00");
        committed.setId(200L);
        when(userAccountMapper.insert(any(UserAccount.class))).thenThrow(new DuplicateKeyException("uk_user_id"));
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(committed);

        UserAccount result = accountService.openAccount(2L);

        assertThat(result.getId()).isEqualTo(200L);
        verify(userAccountMapper).selectByUserIdForUpdate(2L);
    }

    @Test
    void 开户唯一键冲突且当前读为空_原样重抛() {
        when(userAccountMapper.selectOne(any())).thenReturn(null);
        when(bizNoGenerator.accountNo()).thenReturn("A1");
        when(userAccountMapper.insert(any(UserAccount.class))).thenThrow(new DuplicateKeyException("uk_user_id"));
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(null);

        assertThatThrownBy(() -> accountService.openAccount(2L)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void 入金成功_流水前后余额勾稽() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(1);
        when(bizNoGenerator.flowNo()).thenReturn("F1");

        FlowResponse resp = accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00")));

        assertThat(resp.flowType()).isEqualTo(1);
        assertThat(resp.changeBalance()).isEqualByComparingTo("100.00");
        assertThat(resp.balanceBefore()).isEqualByComparingTo("0.00");
        assertThat(resp.balanceAfter()).isEqualByComparingTo("100.00");
        assertThat(resp.requestId()).isEqualTo("r1");

        ArgumentCaptor<UserAccount> updateCaptor = ArgumentCaptor.forClass(UserAccount.class);
        verify(userAccountMapper).updateById(updateCaptor.capture());
        assertThat(updateCaptor.getValue().getBalance()).isEqualByComparingTo("100.00");
        assertThat(updateCaptor.getValue().getVersion()).isEqualTo(0);

        ArgumentCaptor<FundFlow> flowCaptor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper).insert(flowCaptor.capture());
        assertThat(flowCaptor.getValue().getBalanceAfter()).isEqualByComparingTo("100.00");
        assertThat(flowCaptor.getValue().getBizType()).isEqualTo(4);
        assertThat(flowCaptor.getValue().getCreateTime()).isNotNull();
    }

    @Test
    void 重复requestId_返回原流水不动账() {
        when(fundFlowMapper.selectOne(any())).thenReturn(existingDepositFlow());

        FlowResponse resp = accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00")));

        assertThat(resp.flowNo()).isEqualTo("F999");
        assertThat(resp.balanceAfter()).isEqualByComparingTo("100.00");
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
    }

    @Test
    void 出金成功() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("100.00", "0.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(1);
        when(bizNoGenerator.flowNo()).thenReturn("F2");

        FlowResponse resp = accountService.withdraw(2L, new MoneyRequest("w1", new BigDecimal("30.00")));

        assertThat(resp.flowType()).isEqualTo(2);
        assertThat(resp.changeBalance()).isEqualByComparingTo("-30.00");
        assertThat(resp.balanceAfter()).isEqualByComparingTo("70.00");
    }

    @Test
    void 出金超可用余额_2001() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("100.00", "60.00"));

        assertThatThrownBy(() -> accountService.withdraw(2L, new MoneyRequest("w1", new BigDecimal("50.00"))))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(2001);
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
    }

    @Test
    void 账户冻结_入金拒绝2002() {
        txRunsCallback();
        UserAccount frozen = account("0.00", "0.00");
        frozen.setStatus(0);
        when(userAccountMapper.selectOne(any())).thenReturn(frozen);

        assertThatThrownBy(() -> accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00"))))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(2002);
    }

    @Test
    void CAS冲突_换事务重试后成功() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(0, 1);
        when(bizNoGenerator.flowNo()).thenReturn("F1");

        FlowResponse resp = accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00")));

        assertThat(resp.balanceAfter()).isEqualByComparingTo("100.00");
        verify(userAccountMapper, times(2)).updateById(any(UserAccount.class));
        verify(fundFlowMapper, times(1)).insert(any(FundFlow.class));
    }

    @Test
    void CAS冲突三次_抛5001() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(0);

        assertThatThrownBy(() -> accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00"))))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(userAccountMapper, times(3)).updateById(any(UserAccount.class));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
    }

    @Test
    void 并发重复提交_唯一键冲突回滚后返回原流水() {
        txRunsCallback();
        when(userAccountMapper.selectOne(any())).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(1);
        when(bizNoGenerator.flowNo()).thenReturn("F1");
        when(fundFlowMapper.insert(any(FundFlow.class))).thenThrow(new DuplicateKeyException("uk_user_request"));
        when(fundFlowMapper.selectOne(any())).thenReturn(null, null, existingDepositFlow());

        FlowResponse resp = accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00")));

        assertThat(resp.flowNo()).isEqualTo("F999");
    }

    @Test
    void 冻结_条件更新增加冻结并写流水() {
        when(userAccountMapper.freezeForOrder(2L, new BigDecimal("200.00"))).thenReturn(1);
        when(fundFlowMapper.insertFreezeFlow(anyLong(), eq("O1F3"), eq(2L), eq(new BigDecimal("200.00")), eq("O1")))
                .thenReturn(1);

        accountService.freeze(2L, new BigDecimal("200.00"), "O1F3", "O1");

        verify(userAccountMapper).freezeForOrder(2L, new BigDecimal("200.00"));
        verify(fundFlowMapper).insertFreezeFlow(anyLong(), eq("O1F3"), eq(2L), eq(new BigDecimal("200.00")), eq("O1"));
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
        verify(userAccountMapper, never()).selectOne(any());
    }

    @Test
    void 冻结超可用_2001() {
        when(userAccountMapper.freezeForOrder(2L, new BigDecimal("50.00"))).thenReturn(0);
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("100.00", "60.00"));

        assertThatThrownBy(() -> accountService.freeze(2L, new BigDecimal("50.00"), "O1F3", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(2001);
        verify(fundFlowMapper, never()).insertFreezeFlow(anyLong(), any(), any(), any(), any());
    }

    @Test
    void 冻结账户状态异常_2002() {
        UserAccount frozen = account("1000.00", "0.00");
        frozen.setStatus(0);
        when(userAccountMapper.freezeForOrder(2L, new BigDecimal("200.00"))).thenReturn(0);
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(frozen);

        assertThatThrownBy(() -> accountService.freeze(2L, new BigDecimal("200.00"), "O1F3", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(2002);
    }

    @Test
    void 冻结账户不存在_1001() {
        when(userAccountMapper.freezeForOrder(2L, new BigDecimal("200.00"))).thenReturn(0);
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(null);

        assertThatThrownBy(() -> accountService.freeze(2L, new BigDecimal("200.00"), "O1F3", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1001);
    }

    @Test
    void 冻结流水写入0行_5001() {
        when(userAccountMapper.freezeForOrder(2L, new BigDecimal("200.00"))).thenReturn(1);
        when(fundFlowMapper.insertFreezeFlow(anyLong(), eq("O1F3"), eq(2L), eq(new BigDecimal("200.00")), eq("O1")))
                .thenReturn(0);

        assertThatThrownBy(() -> accountService.freeze(2L, new BigDecimal("200.00"), "O1F3", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(userAccountMapper, never()).selectByUserIdForUpdate(any());
    }

    @Test
    void 解冻_冻结减少() {
        when(userAccountMapper.selectOne(any())).thenReturn(account("1000.00", "200.00"));
        when(userAccountMapper.updateById(any(UserAccount.class))).thenReturn(1);

        accountService.unfreeze(2L, new BigDecimal("200.00"), "O1C4", "O1");

        ArgumentCaptor<FundFlow> flowCaptor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper).insert(flowCaptor.capture());
        assertThat(flowCaptor.getValue().getFlowType()).isEqualTo(4);
        assertThat(flowCaptor.getValue().getChangeFrozen()).isEqualByComparingTo("-200.00");
        assertThat(flowCaptor.getValue().getFrozenAfter()).isEqualByComparingTo("0.00");
    }

    @Test
    void 买入扣款_扣余额同时按比例解冻() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("100000.00", "2005.00"));
        when(userAccountMapper.deductForBooking(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"))).thenReturn(1);

        accountService.deduct(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"), "D1B5", "D1");

        verify(userAccountMapper).deductForBooking(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"));
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<FundFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(fundFlowMapper).insertBatch(flowCaptor.capture());
        FundFlow flow = flowCaptor.getValue().get(0);
        assertThat(flow.getFlowType()).isEqualTo(5);
        assertThat(flow.getChangeBalance()).isEqualByComparingTo("-980.00");
        assertThat(flow.getChangeFrozen()).isEqualByComparingTo("-1002.50");
        assertThat(flow.getBalanceBefore()).isEqualByComparingTo("100000.00");
        assertThat(flow.getBalanceAfter()).isEqualByComparingTo("99020.00");
        assertThat(flow.getFrozenBefore()).isEqualByComparingTo("2005.00");
        assertThat(flow.getFrozenAfter()).isEqualByComparingTo("1002.50");
        assertThat(flow.getBizType()).isEqualTo(2);
    }

    @Test
    void 卖出入账() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.creditForBooking(2L, new BigDecimal("984.50"))).thenReturn(1);

        accountService.credit(2L, new BigDecimal("984.50"), "D1S6", "D1");

        verify(userAccountMapper).creditForBooking(2L, new BigDecimal("984.50"));
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<FundFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(fundFlowMapper).insertBatch(flowCaptor.capture());
        assertThat(flowCaptor.getValue().get(0).getFlowType()).isEqualTo(6);
        assertThat(flowCaptor.getValue().get(0).getBalanceAfter()).isEqualByComparingTo("984.50");
    }

    @Test
    void 手续费独立流水() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("1000.00", "0.00"));
        when(userAccountMapper.feeForBooking(2L, new BigDecimal("5.00"))).thenReturn(1);

        accountService.fee(2L, new BigDecimal("5.00"), "D1B7", "D1");

        verify(userAccountMapper).feeForBooking(2L, new BigDecimal("5.00"));
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<FundFlow>> flowCaptor = ArgumentCaptor.forClass(List.class);
        verify(fundFlowMapper).insertBatch(flowCaptor.capture());
        assertThat(flowCaptor.getValue().get(0).getFlowType()).isEqualTo(7);
        assertThat(flowCaptor.getValue().get(0).getChangeBalance()).isEqualByComparingTo("-5.00");
        assertThat(flowCaptor.getValue().get(0).getBalanceAfter()).isEqualByComparingTo("995.00");
    }

    @Test
    void 买入扣款条件更新0行_5001且仅失败回读一次() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("1000.00", "10.00"));
        when(userAccountMapper.deductForBooking(2L, new BigDecimal("20.00"), new BigDecimal("10.00"))).thenReturn(0);
        when(userAccountMapper.selectOne(any())).thenReturn(account("1000.00", "10.00"));

        assertThatThrownBy(() -> accountService.deduct(2L, new BigDecimal("20.00"), new BigDecimal("10.00"), "D1B5", "D1"))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        verify(userAccountMapper).selectOne(any());
        verify(fundFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 手续费条件更新0行_5001且仅失败回读一次() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("100.00", "90.00"));
        when(userAccountMapper.feeForBooking(2L, new BigDecimal("20.00"))).thenReturn(0);
        when(userAccountMapper.selectOne(any())).thenReturn(account("100.00", "90.00"));

        assertThatThrownBy(() -> accountService.fee(2L, new BigDecimal("20.00"), "D1B7", "D1"))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        verify(userAccountMapper).selectOne(any());
        verify(fundFlowMapper, never()).insertBatch(any());
    }

    @Test
    void 非法金额拒绝() {
        assertThatThrownBy(() -> accountService.freeze(2L, BigDecimal.ZERO, "O1F3", "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1001);
    }

    @Test
    void 账户查询_可用等于余额减冻结() {
        when(userAccountMapper.selectOne(any())).thenReturn(account("100.00", "30.00"));

        AccountResponse resp = accountService.getAccount(2L);

        assertThat(resp.availableAmount()).isEqualByComparingTo("70.00");
        assertThat(resp.balance()).isEqualByComparingTo("100.00");
        assertThat(resp.frozenAmount()).isEqualByComparingTo("30.00");
    }

    @Test
    void 买入合并结算_一次条件更新并写扣款与手续费流水() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("100000.00", "2005.00"));
        when(userAccountMapper.settleBuyForBooking(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"),
                new BigDecimal("5.00"))).thenReturn(1);

        List<FundFlow> sink = new java.util.ArrayList<>();
        accountService.settleBuy(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"), new BigDecimal("5.00"),
                "D1B5", "D1B7", "D1", sink);

        verify(userAccountMapper).settleBuyForBooking(2L, new BigDecimal("980.00"), new BigDecimal("1002.50"),
                new BigDecimal("5.00"));
        verify(userAccountMapper, never()).updateById(any(UserAccount.class));
        assertThat(sink).hasSize(2);
        FundFlow deduct = sink.get(0);
        assertThat(deduct.getFlowType()).isEqualTo(5);
        assertThat(deduct.getChangeBalance()).isEqualByComparingTo("-980.00");
        assertThat(deduct.getChangeFrozen()).isEqualByComparingTo("-1002.50");
        assertThat(deduct.getBalanceBefore()).isEqualByComparingTo("100000.00");
        assertThat(deduct.getBalanceAfter()).isEqualByComparingTo("99020.00");
        assertThat(deduct.getFrozenBefore()).isEqualByComparingTo("2005.00");
        assertThat(deduct.getFrozenAfter()).isEqualByComparingTo("1002.50");
        FundFlow feeFlow = sink.get(1);
        assertThat(feeFlow.getFlowType()).isEqualTo(7);
        assertThat(feeFlow.getChangeBalance()).isEqualByComparingTo("-5.00");
        assertThat(feeFlow.getBalanceBefore()).isEqualByComparingTo("99020.00");
        assertThat(feeFlow.getBalanceAfter()).isEqualByComparingTo("99015.00");
        assertThat(feeFlow.getFrozenBefore()).isEqualByComparingTo("1002.50");
    }

    @Test
    void 买入合并结算_零手续费只写扣款流水() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("10000.00", "1000.00"));
        when(userAccountMapper.settleBuyForBooking(2L, new BigDecimal("500.00"), new BigDecimal("1000.00"),
                BigDecimal.ZERO)).thenReturn(1);

        List<FundFlow> sink = new java.util.ArrayList<>();
        accountService.settleBuy(2L, new BigDecimal("500.00"), new BigDecimal("1000.00"), BigDecimal.ZERO,
                "D1B5", "D1B7", "D1", sink);

        assertThat(sink).hasSize(1);
        assertThat(sink.get(0).getFlowType()).isEqualTo(5);
        assertThat(sink.get(0).getBalanceAfter()).isEqualByComparingTo("9500.00");
        assertThat(sink.get(0).getFrozenAfter()).isEqualByComparingTo("0.00");
    }

    @Test
    void 买入合并结算条件更新0行_5001() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("100.00", "10.00"));
        when(userAccountMapper.settleBuyForBooking(2L, new BigDecimal("200.00"), new BigDecimal("10.00"),
                new BigDecimal("5.00"))).thenReturn(0);
        when(userAccountMapper.selectOne(any())).thenReturn(account("100.00", "10.00"));

        List<FundFlow> sink = new java.util.ArrayList<>();
        assertThatThrownBy(() -> accountService.settleBuy(2L, new BigDecimal("200.00"), new BigDecimal("10.00"),
                new BigDecimal("5.00"), "D1B5", "D1B7", "D1", sink))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        assertThat(sink).isEmpty();
    }

    @Test
    void 卖出合并结算_一次条件更新并写入账与手续费流水() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.settleSellForBooking(2L, new BigDecimal("984.50"), new BigDecimal("5.00")))
                .thenReturn(1);

        List<FundFlow> sink = new java.util.ArrayList<>();
        accountService.settleSell(2L, new BigDecimal("984.50"), new BigDecimal("5.00"),
                "D1S6", "D1S7", "D1", sink);

        verify(userAccountMapper).settleSellForBooking(2L, new BigDecimal("984.50"), new BigDecimal("5.00"));
        verify(userAccountMapper, never()).creditForBooking(anyLong(), any());
        assertThat(sink).hasSize(2);
        FundFlow credit = sink.get(0);
        assertThat(credit.getFlowType()).isEqualTo(6);
        assertThat(credit.getChangeBalance()).isEqualByComparingTo("984.50");
        assertThat(credit.getBalanceAfter()).isEqualByComparingTo("984.50");
        FundFlow feeFlow = sink.get(1);
        assertThat(feeFlow.getFlowType()).isEqualTo(7);
        assertThat(feeFlow.getChangeBalance()).isEqualByComparingTo("-5.00");
        assertThat(feeFlow.getBalanceBefore()).isEqualByComparingTo("984.50");
        assertThat(feeFlow.getBalanceAfter()).isEqualByComparingTo("979.50");
    }

    @Test
    void 卖出合并结算_零手续费走入账条件更新且只写一条流水() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("0.00", "0.00"));
        when(userAccountMapper.creditForBooking(2L, new BigDecimal("500.00"))).thenReturn(1);

        List<FundFlow> sink = new java.util.ArrayList<>();
        accountService.settleSell(2L, new BigDecimal("500.00"), BigDecimal.ZERO, "D1S6", "D1S7", "D1", sink);

        verify(userAccountMapper).creditForBooking(2L, new BigDecimal("500.00"));
        verify(userAccountMapper, never()).settleSellForBooking(anyLong(), any(), any());
        assertThat(sink).hasSize(1);
        assertThat(sink.get(0).getFlowType()).isEqualTo(6);
    }

    @Test
    void 卖出合并结算条件更新0行_5001() {
        when(userAccountMapper.selectByUserIdForUpdate(2L)).thenReturn(account("0.00", "100.00"));
        when(userAccountMapper.settleSellForBooking(2L, new BigDecimal("50.00"), new BigDecimal("100.00")))
                .thenReturn(0);
        when(userAccountMapper.selectOne(any())).thenReturn(account("0.00", "100.00"));

        List<FundFlow> sink = new java.util.ArrayList<>();
        assertThatThrownBy(() -> accountService.settleSell(2L, new BigDecimal("50.00"), new BigDecimal("100.00"),
                "D1S6", "D1S7", "D1", sink))
                .isInstanceOfSatisfying(com.stocksim.common.BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(5001));
        assertThat(sink).isEmpty();
    }

    @Test
    void 账户锁超时_5001且不开事务() throws InterruptedException {
        Lock held = mock(Lock.class);
        when(held.tryLock(3, TimeUnit.SECONDS)).thenReturn(false);
        doReturn(held).when(lockProvider).accountLock(2L);

        assertThatThrownBy(() -> accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00"))))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(transactionTemplate, never()).execute(any());
    }

    @Test
    void 账户锁后端故障_failFast5001() throws InterruptedException {
        Lock held = mock(Lock.class);
        when(held.tryLock(3, TimeUnit.SECONDS)).thenThrow(new RuntimeException("redis down"));
        doReturn(held).when(lockProvider).accountLock(2L);

        assertThatThrownBy(() -> accountService.deposit(2L, new MoneyRequest("r1", new BigDecimal("100.00"))))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(5001);
        verify(transactionTemplate, never()).execute(any());
    }
}