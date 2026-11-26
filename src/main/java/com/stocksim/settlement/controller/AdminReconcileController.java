package com.stocksim.settlement.controller;

import com.stocksim.common.Result;
import com.stocksim.common.audit.OperationAudit;
import com.stocksim.common.audit.OperationType;
import com.stocksim.settlement.dto.ReconcileResult;
import com.stocksim.settlement.service.ReconcileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "管理端-对账")
@RestController
@RequestMapping("/api/admin/reconcile")
public class AdminReconcileController {

    private final ReconcileService reconcileService;

    public AdminReconcileController(ReconcileService reconcileService) {
        this.reconcileService = reconcileService;
    }

    @Operation(summary = "手动触发一轮运行时对账（资金/持仓/订单三方口径），差异写 reconcile_diff 并告警")
    @OperationAudit(type = OperationType.ERROR_HANDLE, targetType = "reconcile")
    @PostMapping("/run")
    public Result<ReconcileResult> run() {
        return Result.ok(reconcileService.reconcileBatch());
    }
}