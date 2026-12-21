// 统一结果卡：把 lite / JMeter / k6 / 受理 / mock 的不同 summary 归一成同一套五层指标。
// 用法：
//   node loadtest/report.cjs <标签>     # 打印结果卡并写 target/perf/<标签>-report.md
//   node loadtest/report.cjs --all      # 汇总所有轮次台账，写 target/perf/ledger.md 并打印
const fs = require('node:fs');
const path = require('node:path');
const root = path.resolve(__dirname, '..');
const perf = path.join(root, 'target', 'perf');
const RECONCILE_KEYS = ['fund', 'position', 'order_daily', 'deal_authority', 'overfill'];

const num = (v, d = 1) => {
    if (v == null || v === '' || Number.isNaN(Number(v))) return '—';
    return Number(v).toFixed(d);
};
const int = (v) => (v == null || Number.isNaN(Number(v)) ? '—' : Math.round(Number(v)).toLocaleString('en-US'));
const readJson = (file) => {
    try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; }
};

function findSummary(label) {
    for (const file of [path.join(perf, `${label}-summary.json`), path.join(perf, `${label}.json`)]) {
        if (fs.existsSync(file)) return { file, data: readJson(file) };
    }
    return null;
}

function judge(m) {
    if (m.kind === 'accept') {
        return m.acceptErrors === 0
            ? { status: 'PASS', text: '✅ 通过' }
            : { status: 'FAIL', text: `❌ 未通过（拒绝/错误 ${m.acceptErrors}）` };
    }
    if (m.kind === 'mock') {
        const ratio = m.target ? m.achieved / m.target : 1;
        if ((m.dropped ?? 0) > 0) return { status: 'INVALID', text: `⚠ 作废（dropped ${m.dropped}）` };
        if (ratio < 0.95) return { status: 'INVALID', text: `⚠ 作废（到达率 ${num(ratio * 100)}%）` };
        if (m.errors > 0) return { status: 'INVALID', text: `⚠ 压测端失败（错误 ${m.errors}）` };
        return { status: 'PASS', text: '✅ 通过' };
    }
    if ((m.dropped ?? 0) > 0) return { status: 'INVALID', text: `⚠ 作废（压测端 dropped ${m.dropped}）` };
    if (m.target && m.achieved != null && m.achieved < m.target * 0.95) {
        return { status: 'INVALID', text: `⚠ 作废（到达率 ${num(m.achieved / m.target * 100)}%）` };
    }
    if (m.errors > 0) return { status: 'FAIL', text: `❌ 未通过（业务错误 ${m.errors}）` };
    if (m.hard === false) return { status: 'FAIL', text: '❌ 未通过（硬线/对账失败）' };
    if (m.hard == null) return { status: 'INCOMPLETE', text: '⚠ 未完成收尾' };
    return { status: 'PASS', text: '✅ 通过' };
}

function buildModel(label, summary) {
    const rs = readJson(path.join(perf, `${label}-resources-summary.json`));
    const cpu = (v) => (v == null || Number.isNaN(Number(v)) ? null : Math.max(0, Number(v)));
    const res = rs ? {
        app: cpu(rs.appCpuPct?.avg), mysql: cpu(rs.mysqldCpuPct?.avg), driver: cpu(rs.driverCpuPct?.avg),
        hikariActiveMax: rs.hikariActive?.max, hikariPendingMax: rs.hikariPending?.max,
    } : null;

    if (summary.mode && summary.ordersPerSecond != null) {
        const acceptErrors = (summary.errors ?? 0) + (summary.rejected ?? 0);
        const modeName = summary.mode === 'single' ? 'SINGLE' : (summary.batchSize === 1 ? 'B1' : `B${summary.batchSize}`);
        const accept = {
            kind: 'accept', label, scenario: `受理 ${modeName}`, driver: 'accept-bench', duration: summary.elapsedSeconds,
            achieved: summary.ordersPerSecond, unit: '订单/s', success: summary.accepted, acceptErrors,
            concurrency: summary.concurrency, requests: summary.requests, latency: { p99: summary.requestP99Ms },
            hints: [], acceptErrors: acceptErrors,
        };
        accept.verdict = judge(accept);
        return accept;
    }

    const g = summary.groups?.['创建订单'] || {};
    const isMock = summary.scenario === 'MOCK';
    const driver = isMock ? 'k6（mock）' : (summary.driver || (/JM/i.test(label) ? 'jmeter' : 'lite'));
    const open = driver.startsWith('k6');
    let resolution = 'closed';
    let target = null;
    let achieved = summary.requestTps ?? null;
    let unit = '单/s';
    if (open) {
        resolution = isMock ? 'mock' : 'open';
        target = summary.targetRate ?? null;
    } else if (summary.scenario === 'S2' && summary.acceptance?.targetRate) {
        resolution = 'paced';
        target = summary.acceptance.targetRate;
        achieved = summary.dealTps ?? null;
        unit = '成交/s';
    }

    const m = summary.metrics || summary.metricsAfter || {};
    const db = summary.drain?.status || summary.databaseAfter || {};
    const rec = summary.reconcile || {};
    const reconcileVals = RECONCILE_KEYS.map((k) => rec[k]);
    const model = {
        kind: isMock ? 'mock' : 'round',
        label, scenario: summary.scenario ?? '—', driver, duration: summary.durationSeconds,
        resolution, target, achieved, unit, threads: summary.threads,
        dealTps: summary.dealTps ?? null,
        success: g.success ?? 0, errors: g.errors ?? 0, dropped: summary.droppedIterations ?? null,
        latency: { p50: g.p50Ms, p95: g.p95Ms, p99: g.p99Ms, max: g.maxMs },
        server: {
            acceptPureP99: m.acceptPureP99Ms ?? null,
            acceptAccountP99: m.acceptAccountP99Ms ?? null,
            httpAvg: m.httpServerAvgMs ?? null,
            bookingP99: summary.booking?.p99Ms ?? summary.acceptance?.bookingP99Ms ?? null,
        },
        res,
        reconcileVals, reconcileKnown: reconcileVals.every((v) => v != null),
        pending: db.pending_tasks, failed: db.failed_tasks, cancel: db.cancel_residual,
        hard: summary.hardLinesPassed ?? null,
        hints: [],
    };
    if (res?.hikariPendingMax > 0) model.hints.push(`⚠ 连接池出现等待：Hikari 等待峰值 ${Math.round(res.hikariPendingMax)}（活跃峰值 ${Math.round(res.hikariActiveMax ?? 0)}）`);
    if (res?.driver != null && res.driver >= 60) model.hints.push(`⚠ 压测端 CPU 均值 ${num(res.driver)}%，先排查驱动瓶颈`);
    if ((model.dropped ?? 0) > 0) model.hints.push(`⚠ 压测端 dropped ${model.dropped}，本轮不能记为服务端容量`);
    model.verdict = judge(model);
    return model;
}

function renderCard(m) {
    const lines = [`### ${m.label} · ${m.scenario} · ${m.driver} · ${num(m.duration)}s · ${m.verdict.text}`, '', '| 层 | 指标 |', '|---|---|'];
    if (m.kind === 'accept') {
        lines.push(`| ① 流量 | 实际 ${num(m.achieved)} 订单/s · 请求 ${int(m.requests)} · 并发 ${m.concurrency} |`);
        lines.push(`| ② 客户端延迟 | 请求 p99 ${num(m.latency.p99)}ms |`);
        lines.push(`| ⑤ 正确性 | 接受 ${int(m.success)} · 拒绝/错误 ${m.acceptErrors}（五项对账见批次末尾） |`);
    } else {
        let traffic;
        if (m.resolution === 'open') {
            traffic = `目标 ${num(m.target, 0)}/s → 实际 ${num(m.achieved)}/s（${num(m.target ? m.achieved / m.target * 100 : null)}%） · ${int(m.success)} 成功 / ${m.errors} 错误 · dropped ${m.dropped ?? 0}`;
        } else if (m.resolution === 'paced') {
            traffic = `定速目标 ${num(m.target)} 成交/s → 实际 ${num(m.achieved)} 成交/s · ${int(m.success)} 成功 / ${m.errors} 错误`;
        } else if (m.resolution === 'mock') {
            traffic = `目标 ${num(m.target, 0)}/s → 实际 ${num(m.achieved)}/s（${num(m.target ? m.achieved / m.target * 100 : null)}%） · 成功 ${int(m.success)} / 错误 ${m.errors} · dropped ${m.dropped ?? 0}`;
        } else {
            traffic = `闭环 ${m.threads ?? '—'} 线程 · 实际 ${num(m.achieved)} 单/s · ${int(m.success)} 成功 / ${m.errors} 错误`;
        }
        lines.push(`| ① 流量 | ${traffic} |`);
        lines.push(`| ② 客户端延迟 | p50 ${num(m.latency.p50)}ms · p95 ${num(m.latency.p95)}ms · p99 ${num(m.latency.p99)}ms · max ${num(m.latency.max)}ms |`);
        const s = [];
        if (m.server.acceptPureP99 != null) s.push(`acceptPure p99 ${num(m.server.acceptPureP99)}ms`);
        if (m.server.acceptAccountP99 != null) s.push(`账户锁 p99 ${num(m.server.acceptAccountP99)}ms`);
        if (m.server.httpAvg != null) s.push(`/api/orders 均值 ${num(m.server.httpAvg)}ms`);
        if (m.server.bookingP99 != null) s.push(`booking p99 ${num(m.server.bookingP99, 0)}ms`);
        lines.push(`| ③ 服务端 | ${s.join(' · ') || '—'} |`);
        if (m.res) lines.push(`| ④ 资源 | CPU 应用 ${num(m.res.app)}% / MySQL ${num(m.res.mysql)}% / 驱动 ${num(m.res.driver)}% · Hikari 活跃峰值 ${int(m.res.hikariActiveMax)} · 等待峰值 ${int(m.res.hikariPendingMax)} |`);
        else lines.push('| ④ 资源 | —（无采样） |');
        if (m.kind === 'mock') {
            lines.push('| ⑤ 正确性 | 驱动自检：无 dropped、无错误即通过 |');
        } else {
            const rec = m.reconcileKnown ? m.reconcileVals.join('/') : '—';
            lines.push(`| ⑤ 正确性 | 五项对账 ${rec} · pending ${int(m.pending)} / failed ${int(m.failed)} / 撤单残留 ${int(m.cancel)} · 硬线 ${m.hard === true ? '✅' : m.hard === false ? '❌' : '—'} |`);
        }
    }
    if (m.hints.length) lines.push('', ...m.hints.map((h) => `> ${h}`));
    return lines.join('\n');
}

function renderRow(m) {
    let traffic;
    if (m.kind === 'accept') traffic = `${num(m.achieved)} 订单/s`;
    else if (m.resolution === 'open') traffic = `${num(m.target, 0)}→${num(m.achieved)} 单/s`;
    else if (m.resolution === 'paced') traffic = `${num(m.target)}→${num(m.achieved)} 成交/s`;
    else if (m.resolution === 'mock') traffic = `${num(m.target, 0)}→${num(m.achieved)} 请求/s`;
    else traffic = `闭环→${num(m.achieved)} 单/s`;

    const successFail = m.kind === 'accept' ? `${int(m.success)}/${m.acceptErrors}` : `${int(m.success)}/${m.errors}`;
    const deals = m.kind === 'accept' || m.kind === 'mock' ? null : m.dealTps;
    const dealCell = deals == null ? '—' : num(deals);
    const p50p99 = m.kind === 'accept' ? `—/${num(m.latency.p99)}` : `${num(m.latency.p50)}/${num(m.latency.p99)}`;
    const serverP99 = m.server?.acceptPureP99 != null ? num(m.server.acceptPureP99) : '—';
    const cpu = m.res ? `${num(m.res.app)}/${num(m.res.mysql)}/${num(m.res.driver)}` : '—';
    const rec = m.kind === 'accept' || m.kind === 'mock' ? '—' : (m.reconcileKnown ? m.reconcileVals.join('/') : '—');
    return `| ${m.label} | ${m.scenario} / ${m.driver} | ${traffic} | ${successFail} | ${dealCell} | ${p50p99} | ${serverP99} | ${cpu} | ${rec} | ${m.verdict.text} |`;
}

function listAllLabels() {
    const labels = new Set();
    for (const name of fs.readdirSync(perf)) {
        if (!name.endsWith('.json')) continue;
        if (name.endsWith('-resources-summary.json') || name.endsWith('-round.json')) continue;
        if (name.endsWith('-summary.json')) { labels.add(name.slice(0, -'-summary.json'.length)); continue; }
        const data = readJson(path.join(perf, name));
        if (data && data.mode && data.ordersPerSecond != null && data.label) labels.add(data.label);
    }
    return [...labels];
}

function loadModel(label) {
    const found = findSummary(label);
    if (!found || !found.data) return null;
    return buildModel(label, found.data);
}

const arg = process.argv[2];
if (!arg) {
    console.error('usage: node loadtest/report.cjs <标签> | --all');
    process.exit(1);
}

if (arg === '--all') {
    const labels = listAllLabels();
    const rows = labels.map(loadModel).filter(Boolean);
    const header = '| 标签 | 场景/驱动 | 目标→实际 | 成功/失败 | 成交/s | 客户端 p50/p99(ms) | acceptPure p99(ms) | 应用/MySQL/驱动 CPU(%) | 对账 | 判定 |\n|---|---|---|---:|---:|---|---:|---|---|---|';
    const md = [`# 测试轮次台账（自动生成）`, '', header, ...rows.map(renderRow), ''].join('\n');
    fs.writeFileSync(path.join(perf, 'ledger.md'), md);
    console.log(md);
} else {
    const model = loadModel(arg);
    if (!model) { console.error(`未找到 ${arg} 的 summary`); process.exit(1); }
    const md = [renderCard(model), '', renderRow(model), ''].join('\n');
    fs.writeFileSync(path.join(perf, `${arg}-report.md`), md);
    process.stdout.write(md);
}