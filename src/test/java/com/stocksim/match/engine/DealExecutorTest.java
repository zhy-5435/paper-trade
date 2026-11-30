package com.stocksim.match.engine;

import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.notify.DealNotify;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DealExecutorTest {

    @Mock
    private DealNotify dealNotify;
    @Mock
    private BizNoGenerator bizNoGenerator;

    private DealSeq dealSeq;
    private BookOrder bid;
    private BookOrder ask;

    @BeforeEach
    void setUp() {
        dealSeq = new DealSeq();
        bid = new BookOrder(1L, "B1", 1L, "600000", 1, BigDecimal.TEN, 100L, LocalDateTime.now());
        ask = new BookOrder(2L, "S1", 2L, "600000", 2, BigDecimal.TEN, 100L, LocalDateTime.now());
        when(bizNoGenerator.dealNo()).thenAnswer(invocation -> "D" + dealSeq.current());
    }

    @Test
    void invariantFailureIsNotRetried() {
        doThrow(new BookingInvariantException("禁止超撮")).when(dealNotify).onDeal(any());

        assertThat(DealExecutor.execute(dealNotify, bizNoGenerator, dealSeq,
                "600000", bid, ask, BigDecimal.TEN, 100L)).isFalse();

        verify(dealNotify, times(1)).onDeal(any());
        assertThat(dealSeq.current()).isEqualTo(1);
        assertThat(dealSeq.committed()).isZero();
    }

    @Test
    void ordinaryCasConflictStillRetries() {
        doThrow(new BizException(ErrorCode.MATCH_CONFLICT, "并发冲突")).doNothing()
                .when(dealNotify).onDeal(any());

        assertThat(DealExecutor.execute(dealNotify, bizNoGenerator, dealSeq,
                "600000", bid, ask, BigDecimal.TEN, 100L)).isTrue();

        verify(dealNotify, times(2)).onDeal(any());
        assertThat(dealSeq.current()).isEqualTo(2);
        assertThat(dealSeq.committed()).isEqualTo(2);
    }
}
