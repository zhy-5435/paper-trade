// 统一收尾（schema 2）：等待事实稳定与任务排空 → 采集服务端链路计时 → 对账 → 硬线判定。
// 用法：node loadtest/finalize.cjs LABEL
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const root = path.resolve(__dirname, '..');
const label = process.argv[2];
if (!label) throw new Error('usage: node loadtest/finalize.cjs LABEL');
const summaryPath = path.join(root, 'target', 'perf', `${label}-summary.json`);
const summary = JSON.parse(fs.readFileSync(summaryPath, 'utf8'));
if (summary.schema !== 2) throw new Error(`${label} 不是 schema 2 summary（旧驱动轮次已归档，不再收尾）`);

const run = (command, ...extra) => {
    const result = spawnSync('node', ['loadtest/perf-data.cjs', command, ...extra], { cwd: root, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
    if (result.status !== 0) throw new Error(result.stderr || result.stdout);
    return result.stdout.trim();
};
const status = () => {
    const lines = run('status').split(/\r?\n/);
    const names = lines[0].split(/\s+/);
    const values = lines[1].split(/\s+/).map(Number);
    return Object.fromEntries(names.map((name, i) => [name, values[i]]));
};
const sleep = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
const percentile = (values, q) => {
    if (!values.length) return null;
    const sorted = [...values].sort((a, b) => a - b);
    return sorted[Math.max(0, Math.ceil(sorted.length * q) - 1)];
};

const metric = async (name, tags = []) => {
    const query = new URLSearchParams(tags.map((tag) => ['tag', tag]));
    try {
        const response = await fetch(`http://127.0.0.1:8080/actuator/metrics/${name}?${query}`, { signal: AbortSignal.timeout(5000) });
        if (!response.ok) return null;
        return (await response.json()).measurements;
    } catch { return null; }
};
const value = (ms, statistic) => ms?.find((m) => m.statistic === statistic)?.value ?? null;
const p99 = async (name, tags) => {
    const v = value(await metric(`${name}.percentile`, [...tags, 'phi:0.99']), 'VALUE');
    return v == null ? null : v * 1000;
};

async function drain() {
    const deadline = Date.now() + 300000;
    let previous = -1;
    let stable = 0;
    let after = status();
    while (Date.now() < deadline) {
        if (after.failed_tasks > 0) break;
        stable = after.deals === previous && after.pending_tasks === 0 ? stable + 1 : 0;
        if (stable >= 3) {
            // 数据库排空后再确认服务端队列（指标缺失不阻塞，只记录）
            const queues = {
                pendingBookings: value(await metric('match.pending.bookings'), 'VALUE'),
                journalQueueDepth: value(await metric('match.journal.queue.depth'), 'VALUE'),
                queueDepth: value(await metric('match.queue.depth'), 'VALUE'),
                pendingFactQty: value(await metric('match.pending.fact.qty'), 'VALUE'),
            };
            const busy = Object.values(queues).some((v) => v != null && v > 0);
            if (!busy) return { after, queues };
        }
        previous = after.deals;
        sleep(2000);
        after = status();
    }
    return { after, queues: null };
}

function bookingLags(since) {
    const text = since ? run('booking-lags', since) : run('booking-lags');
    const sides = { buy: [], sell: [] };
    for (const line of text.split(/\r?\n/).filter(Boolean)) {
        const [side, lag] = line.split(/\s+/).map(Number);
        sides[side === 1 ? 'buy' : 'sell'].push(lag);
    }
    const buyP99 = percentile(sides.buy, 0.99);
    const sellP99 = percentile(sides.sell, 0.99);
    let maxMs = null;
    for (const v of [...sides.buy, ...sides.sell]) { if (maxMs == null || v > maxMs) maxMs = v; }
    return {
        buyCount: sides.buy.length, sellCount: sides.sell.length,
        buyP99Ms: buyP99, sellP99Ms: sellP99,
        p99Ms: buyP99 == null ? sellP99 : sellP99 == null ? buyP99 : Math.max(buyP99, sellP99),
        maxMs,
    };
}

(async () => {
    const key = summary.scenarioKey;
    const { after, queues } = await drain();
    const reconcileText = run('reconcile');
    const reconcile = Object.fromEntries([...reconcileText.matchAll(/^(fund|position|order_daily|deal_authority|overfill)=(\d+)$/gm)]
        .map((m) => [m[1], Number(m[2])]));
    const striped = ['mode:striped'];
    const success = [...striped, 'outcome:success'];
    const acceptCount = value(await metric('match.accept.pure.latency', success), 'COUNT');
    const http = await metric('http.server.requests', ['uri:/api/orders']);
    const httpCount = value(http, 'COUNT');
    const httpTotal = value(http, 'TOTAL_TIME');
    const booking = after.deals > 0 ? bookingLags() : null;
    // 计量窗口口径：只统计预热结束后产生的成交，排除冷启动积压对 p99 的支配。
    const measureStart = summary.startedAt ? new Date(new Date(summary.startedAt).getTime() + summary.warmupSeconds * 1000).toISOString() : null;
    const bookingSteady = after.deals > 0 && measureStart ? bookingLags(measureStart) : null;
    const metricsAfter = {
        acceptPureCount: acceptCount,
        acceptPureP99Ms: await p99('match.accept.pure.latency', success),
        acceptAccountP99Ms: await p99('match.accept.account.latency', success),
        httpServerCount: httpCount,
        httpServerAvgMs: httpCount ? httpTotal * 1000 / httpCount : null,
        loopP99Ms: await p99('match.loop.latency', striped),
        factCommitP99Ms: await p99('deal.fact.commit.latency', success),
        bookingGaugeBuyP99Ms: await p99('booking.lag', [...striped, 'side:buy']),
        bookingGaugeSellP99Ms: await p99('booking.lag', [...striped, 'side:sell']),
        dispatcherRunning: value(await metric('match.running'), 'VALUE'),
        dispatcherFailStopped: value(await metric('match.fail.stopped'), 'VALUE'),
        queuesAtDrain: queues,
    };

    const failures = [];
    const orders = summary.orders;
    if (summary.droppedIterations > 0) failures.push(`计量窗口 dropped=${summary.droppedIterations}（压测端失败）`);
    if (!summary.acceptance.targetMet) failures.push('到达率不足目标 95%（压测端失败）');
    const steadyFailed = orders.steadyFailed ?? orders.failed;
    if (steadyFailed > 0) failures.push(`计量窗口业务错误=${steadyFailed}`);
    if (Object.values(reconcile).some((v) => v !== 0)) failures.push(`对账非0: ${JSON.stringify(reconcile)}`);
    if (after.pending_tasks !== 0) failures.push(`记账未排空 pending=${after.pending_tasks}`);
    if (after.failed_tasks !== 0) failures.push(`failed_tasks=${after.failed_tasks}`);
    if (after.cancel_residual !== 0) failures.push(`撤单残留=${after.cancel_residual}`);
    if (after.orders !== orders.success) failures.push(`受理=${orders.success} 落库=${after.orders}`);
    if (metricsAfter.dispatcherRunning !== 1) failures.push('dispatcher 未运行');
    if (metricsAfter.dispatcherFailStopped !== 0) failures.push('dispatcher fail-stop');
    // 批量接口不打 acceptPure 计时，逐笔场景才核对受理计数
    if (['mixed', 'cancel', 'hot', 'accept-single'].includes(key) && acceptCount !== orders.success) {
        failures.push(`acceptPure计数=${acceptCount} 成功=${orders.success}`);
    }
    if (key.startsWith('accept-') && after.deals !== 0) failures.push(`受理基准不应产生成交 deals=${after.deals}`);
    if (key === 'hot') {
        if (after.terminal_orders !== after.orders) failures.push(`热点存在未终结订单 open=${after.open_orders}`);
        if (after.deals * 2 !== after.orders) failures.push(`热点配对不完整 deals=${after.deals} orders=${after.orders}`);
    }
    if (key === 'cancel' && summary.cancel && summary.cancel.failed > 0) failures.push(`撤单异常码=${summary.cancel.failed}`);

    summary.databaseAfter = after;
    summary.dealTps = after.deals / summary.durationSeconds;
    summary.reconcile = reconcile;
    summary.metricsAfter = metricsAfter;
    summary.booking = booking;
    summary.bookingSteady = bookingSteady;
    summary.hardLinesPassed = failures.length === 0;
    summary.failure = failures.length ? failures.join('; ') : null;
    fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));
    console.log(JSON.stringify({ label, hardLinesPassed: summary.hardLinesPassed, failure: summary.failure, dealTps: summary.dealTps, bookingP99Ms: booking?.p99Ms ?? null }, null, 2));
    if (!summary.hardLinesPassed) process.exitCode = 1;
})().catch((error) => { console.error(error); process.exitCode = 1; });