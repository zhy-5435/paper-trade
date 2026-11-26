package com.stocksim.settlement.task;

import com.stocksim.common.properties.ReconcileProperties;
import com.stocksim.settlement.service.ReconcileService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReconcileTaskTest {

    private final ReconcileService service = mock(ReconcileService.class);

    @Test
    void 关闭时跳过() {
        ReconcileProperties properties = new ReconcileProperties();
        properties.setEnabled(false);

        new ReconcileTask(service, properties).run();

        verifyNoInteractions(service);
    }

    @Test
    void 开启时执行一轮且异常不外抛() {
        ReconcileProperties properties = new ReconcileProperties();
        when(service.reconcileBatch()).thenThrow(new RuntimeException("db down"));

        assertThatCode(() -> new ReconcileTask(service, properties).run()).doesNotThrowAnyException();
        verify(service).reconcileBatch();
    }
}