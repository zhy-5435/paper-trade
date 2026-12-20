// 开环轮次收尾：等待事实稳定与任务排空，采集服务端指标并写入对账结论。
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const root = path.resolve(__dirname, '..');
const label = process.argv[2];
if (!label) throw new Error('usage: node loadtest/finalize-open.cjs LABEL');
const summaryPath = path.join(root, 'target', 'perf', `${label}-summary.json`);
const summary = JSON.parse(fs.readFileSync(summaryPath, 'utf8'));
const run = (command) => {
    const result = spawnSync('node', ['loadtest/perf-data.cjs', command], { cwd: root, encoding: 'utf8' });
    if (result.status !== 0) throw new Error(result.stderr || result.stdout);
    return result.stdout.trim();
};
const status = () => {
    const lines = run('status').split(/\r?\n/);
    const names = lines[0].split(/\s+/);
    const values = lines[1].split(/\s+/).map(Number);
    return Object.fromEntries(names.map((name, i) => [name, values[i]]));
};
let previous = -1;
let stable = 0;
let after = status();
const deadline = Date.now() + 120000;
while (Date.now() < deadline) {
    if (after.failed_tasks > 0) break;
    stable = after.deals === previous && after.pending_tasks === 0 ? stable + 1 : 0;
    if (stable >= 3) break;
    previous = after.deals;
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 2000);
    after = status();
}
const reconcileText = run('reconcile');
const reconcile = Object.fromEntries([...reconcileText.matchAll(/^(fund|position|order_daily|deal_authority|overfill)=(\d+)$/gm)]
    .map((m) => [m[1], Number(m[2])]));
const metric = async (name, tags = []) => {
    const query = new URLSearchParams(tags.map((tag) => ['tag', tag]));
    const response = await fetch(`http://127.0.0.1:8080/actuator/metrics/${name}?${query}`);
    if (!response.ok) return null;
    return (await response.json()).measurements;
};
const value = (ms, statistic) => ms?.find((m) => m.statistic === statistic)?.value ?? null;
(async () => {
    const acceptCount = value(await metric('match.accept.pure.latency', ['mode:striped', 'outcome:success']), 'COUNT');
    const acceptP99 = value(await metric('match.accept.pure.latency.percentile', ['mode:striped', 'outcome:success', 'phi:0.99']), 'VALUE');
    const http = await metric('http.server.requests', ['uri:/api/orders']);
    const httpCount = value(http, 'COUNT');
    const httpTotal = value(http, 'TOTAL_TIME');
    const dispatcherRunning = value(await metric('match.running'), 'VALUE');
    const dispatcherFailStopped = value(await metric('match.fail.stopped'), 'VALUE');
    summary.databaseAfter = after;
    summary.dealTps = after.deals / summary.durationSeconds;
    summary.reconcile = reconcile;
    summary.metricsAfter = {
        acceptPureCount: acceptCount, acceptPureP99Ms: acceptP99 == null ? null : acceptP99 * 1000,
        httpServerCount: httpCount,
        httpServerAvgMs: httpCount ? httpTotal * 1000 / httpCount : null,
        dispatcherRunning, dispatcherFailStopped,
    };
    summary.hardLinesPassed = summary.groups['创建订单'].errors === 0
        && Object.values(reconcile).every((v) => v === 0)
        && after.pending_tasks === 0 && after.failed_tasks === 0 && after.cancel_residual === 0
        && acceptCount === summary.groups['创建订单'].success
        && dispatcherRunning === 1 && dispatcherFailStopped === 0;
    summary.failure = summary.hardLinesPassed ? null : 'hard lines failed; inspect summary/reconcile/status';
    fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));
    console.log(JSON.stringify(summary, null, 2));
    if (!summary.hardLinesPassed) process.exitCode = 1;
})().catch((error) => { console.error(error); process.exitCode = 1; });
