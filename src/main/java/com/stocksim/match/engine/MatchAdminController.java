package com.stocksim.match.engine;

import com.stocksim.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "管理端-撮合器")
@RestController
@RequestMapping("/api/admin/match")
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped")
public class MatchAdminController {

    private final StripedDispatcher dispatcher;

    public MatchAdminController(StripedDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Operation(summary = "fail-stop 后重建盘口并恢复撮合")
    @PostMapping("/resume")
    public Result<String> resume() {
        dispatcher.resume();
        return Result.ok(dispatcher.isRunning() ? "resumed" : "not-resumed");
    }
}
