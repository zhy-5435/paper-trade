// 统一结果卡 v2：按链路六段展示（压测端→受理→撮合→记账→撤单→资源+正确性）。
// 兼容旧 lite/JMeter/k6-open/accept-bench summary（schema 1），新 k6 场景库为 schema 2。
// 用法：
//   node loadtest/report.cjs <标签>            结果卡，写 target/perf/<标签>-report.md
//   node loadtest/report.cjs --all             全量台账，写 target/perf/ledger.md
//   node loadtest/report.cjs compare <标签>    与 perf-test/baseline.json 对比
//   node loadtest/report.cjs baseline <标签…>  用指定轮次生成/更新 perf-test/baseline.json
const fs = require('node:fs');
const path = require('node:path');
const root = path.resolve(__dirname, '..');
const perf = path.join(root, 'target', 'perf');
const baselinePath = path.join(root, 'perf-test', 'baseline.json');
const RECONCILE_KEYS = ['fund', 'position', 'order_daily', 'deal_authority', 'overfill'];

const num = (v, d = 1) => (v == null || v === '' || Number.isNaN(Number(v)) ? '—' : Number(v).toFixed(d));
const int = (v) => (v == null || Number.isNaN(Number(v)) ? '—' : Math.round(Number(v)).toLocaleString('en-US'));
const readJson = (file) => { try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return null; } };

function findSummary(label) {
    for (const file of [path.join(perf, `${label}-summary.json`), path.join(perf, `${label}.json`)]) {
        if (fs.existsSync(file)) return readJson(file);
    }
    return null;
}

function resources(label) {
    const rs = readJson(path.join(perf, `${label}-resources-summary.json`));
    if (!rs) return null;
    const cpu = (v) => (v == null || Number.isNaN(Number(v)) ? null : Math.max(0, Number(v)));
    return {
        app: cpu(rs.appCpuPct?.avg), mysql: cpu(rs.mysqldCpuPct?.avg), driver: cpu(rs.driverCpuPct?.avg),
        hikariActiveMax: rs.hikariActive?.max, hikariPendingMax: rs.hikariPending?.max,
    };
}

function judge(m) {
    if (m.kind === 'mock') {
        if ((m.dropped ?? 0) > 0) return { status: 'INVALID', text: `⚠ 作废（dropped ${m.dropped}）` };
        if (m.target && m.achieved < m.target * 0.95) return { status: 'INVALID', text: `⚠ 作废（到达率 ${num(m.achieved / m.target * 100)}%）` };
        if (m.errors > 0) return { status: 'INVALID', text: `⚠ 压测端失败（错误 ${m.errors}）` };
        return { status: 'PASS', text: '✅ 通过' };
    }
    if (m.kind === 'accept-legacy') {
        return m.errors === 0 ? { status: 'PASS', text: '✅ 通过' } : { status: 'FAIL', text: `❌ 未通过（拒绝/错误 ${m.errors}）` };
    }
    if ((m.dropped ?? 0) > 0) return { status: 'INVALID', text: `⚠ 作废（压测端 dropped ${m.dropped}）` };
    if (m.open && m.target && m.achieved != null && m.achieved < m.target * 0.95) {
        return { status: 'INVALID', text: `⚠ 作废（到达率 ${num(m.achieved / m.target * 100)}%）` };
    }
    if (m.errors > 0) return { status: 'FAIL', text: `❌ 未通过（业务错误 ${m.errors}）` };
    if (m.hard === false) return { status: 'FAIL', text: '❌ 未通过（硬线/对账失败）' };
    if (m.hard == null) return { status: 'INCOMPLETE', text: '⚠ 未完成收尾' };
    return { status: 'PASS', text: '✅ 通过' };
}

function baselineKey(m) {
    if (m.scenario.startsWith('ACCEPT-')) return m.scenario;
    if (m.scenario === 'HOT' || m.scenario === 'MIXED' || m.scenario === 'CANCEL') return `${m.scenario}@${Number(m.target)}`;
    return null;
}

function buildModel(label, s) {
    const res = resources(label);
    const m = { label, res, hints: [], schema: s.schema || 1 };
    if (s.schema === 2) {
        const isMock = s.scenario === 'MOCK';
        const isAccept = s.scenario.startsWith('ACCEPT-');
        Object.assign(m, {
            kind: isMock ? 'mock' : 'round', scenario: s.scenario, driver: 'k6', open: true,
            duration: s.durationSeconds, warmup: s.warmupSeconds, measure: s.measureSeconds,
            target: s.targetRate, achieved: s.achievedRate, unit: s.rateUnit,
            ordersPerSecond: isAccept || s.scenario === 'MIXED' || s.scenario === 'CANCEL' ? s.ordersPerSecond : (isMock ? null : s.ordersPerSecond),
            dealTps: isAccept || isMock ? null : s.dealTps ?? null,
            success: s.orders.success, errors: s.orders.steadyFailed ?? s.orders.failed, retried: s.orders.retried, dropped: s.droppedIterations,
            warmupErrors: s.orders.failed - (s.orders.steadyFailed ?? s.orders.failed),
            client: s.steady ? { p50: s.steady.p50Ms, p95: s.steady.p95Ms, p99: s.steady.p99Ms, max: s.steady.maxMs } : {},
            server: {
                acceptPureP99: s.metricsAfter?.acceptPureP99Ms ?? null,
                acceptAccountP99: s.metricsAfter?.acceptAccountP99Ms ?? null,
                httpAvg: s.metricsAfter?.httpServerAvgMs ?? null,
                loopP99: s.metricsAfter?.loopP99Ms ?? null,
                factP99: s.metricsAfter?.factCommitP99Ms ?? null,
            },
            booking: s.bookingSteady ?? s.booking ?? null,
            bookingFull: s.bookingSteady ? s.booking : null,
            bookingSemantics: s.bookingSteady ? 'steady' : (s.booking ? 'full' : null),
            cancel: s.cancel ?? null,
            reconcileVals: RECONCILE_KEYS.map((k) => s.reconcile?.[k]),
            pending: s.databaseAfter?.pending_tasks, failed: s.databaseAfter?.failed_tasks,
            cancelResidual: s.databaseAfter?.cancel_residual,
            hard: s.hardLinesPassed ?? null,
            coverage: { match: !isAccept && !isMock, booking: !isAccept && !isMock, cancel: s.scenario === 'CANCEL' },
        });
    } else if (s.mode && s.ordersPerSecond != null) {
        const modeName = s.mode === 'single' ? 'SINGLE' : (s.batchSize === 1 ? 'B1' : `B${s.batchSize}`);
        Object.assign(m, {
            kind: 'accept-legacy', scenario: `受理 ${modeName}`, driver: 'accept-bench', open: false,
            duration: s.elapsedSeconds, target: null, achieved: s.ordersPerSecond, unit: '订单/s',
            ordersPerSecond: s.ordersPerSecond, dealTps: null,
            success: s.accepted, errors: (s.errors ?? 0) + (s.rejected ?? 0), dropped: null,
            client: { p99: s.requestP99Ms }, server: {}, booking: null, cancel: null,
            reconcileVals: [], pending: null, failed: null, cancelResidual: null, hard: null,
            coverage: { match: false, booking: false, cancel: false },
        });
    } else {
        const g = s.groups?.['创建订单'] || {};
        const isMock = s.scenario === 'MOCK';
        const driver = isMock ? 'k6（mock）' : (s.driver || (/JM/i.test(label) ? 'jmeter' : 'lite'));
        const open = driver.startsWith('k6');
        const paced = s.scenario === 'S2' && s.acceptance?.targetRate;
        Object.assign(m, {
            kind: isMock ? 'mock' : 'round', scenario: s.scenario ?? '—', driver, open: open || !!paced,
            duration: s.durationSeconds, warmup: s.warmupSeconds ?? null, measure: null,
            target: open ? s.targetRate ?? null : paced ? s.acceptance.targetRate : null,
            achieved: paced ? s.dealTps ?? null : s.requestTps ?? null,
            unit: paced ? '成交/s' : isMock ? '请求/s' : '单/s',
            threads: s.threads,
            ordersPerSecond: paced || isMock ? null : s.requestTps ?? null,
            dealTps: isMock ? null : s.dealTps ?? null,
            success: g.success ?? 0, errors: g.errors ?? 0, dropped: s.droppedIterations ?? null,
            client: { p50: g.p50Ms, p95: g.p95Ms, p99: g.p99Ms, max: g.maxMs },
            server: {
                acceptPureP99: (s.metrics || s.metricsAfter)?.acceptPureP99Ms ?? null,
                acceptAccountP99: (s.metrics || s.metricsAfter)?.acceptAccountP99Ms ?? null,
                httpAvg: (s.metrics || s.metricsAfter)?.httpServerAvgMs ?? null,
                loopP99: (s.metrics || s.metricsAfter)?.loopP99Ms ?? null,
                factP99: (s.metrics || s.metricsAfter)?.factP99Ms ?? null,
            },
            booking: s.booking ?? null,
            bookingFull: null,
            bookingSemantics: s.booking ? 'legacy' : null,
            cancel: null,
            reconcileVals: RECONCILE_KEYS.map((k) => s.reconcile?.[k]),
            pending: (s.drain?.status || s.databaseAfter || s.database)?.pending_tasks,
            failed: (s.drain?.status || s.databaseAfter || s.database)?.failed_tasks,
            cancelResidual: (s.drain?.status || s.databaseAfter || s.database)?.cancel_residual,
            hard: s.hardLinesPassed ?? null,
            coverage: { match: !isMock, booking: !isMock, cancel: s.scenario === 'S4' },
        });
        if (m.scenario === 'S4' && s.groups?.['撤销订单']) {
            const c = s.groups['撤销订单'];
            m.cancel = { ok: c.codes?.['0'] ?? null, rejected3007: c.codes?.['3007'] ?? null, busy4002: c.codes?.['4002'] ?? null, failed: c.errors, steady: { p99Ms: c.p99Ms } };
        }
    }
    m.reconcileKnown = m.reconcileVals.length > 0 && m.reconcileVals.every((v) => v != null);
    if (res?.hikariPendingMax > 0) m.hints.push(`⚠ 连接池出现等待：Hikari 等待峰值 ${Math.round(res.hikariPendingMax)}（活跃峰值 ${Math.round(res.hikariActiveMax ?? 0)}）`);
    if (res?.driver != null && res.driver >= 60) m.hints.push(`⚠ 压测端 CPU 均值 ${num(res.driver)}%，先排查驱动瓶颈`);
    if ((m.dropped ?? 0) > 0) m.hints.push(`⚠ 压测端 dropped ${m.dropped}，本轮不能记为服务端容量`);
    if (s.warmupDropped > 0) m.hints.push(`ℹ 预热期 dropped ${s.warmupDropped}（冷启动瞬态，单独观察，不计入判定）`);
    if (m.warmupErrors > 0) m.hints.push(`ℹ 预热期业务/连接错误 ${m.warmupErrors}（冷启动瞬态，不计入判定）`);
    if (m.retried > 0) m.hints.push(`ℹ 热点原地重试 ${m.retried} 次（复用 requestId，幂等）`);
    if (m.bookingFull?.p99Ms != null && m.booking?.p99Ms != null && m.bookingFull.p99Ms > m.booking.p99Ms * 2) {
        m.hints.push(`ℹ 全量 booking p99 ${num(m.bookingFull.p99Ms, 0)}ms（含冷启动积压；展示值为计量窗口口径）`);
    }
    m.verdict = judge(m);
    return m;
}

function renderCard(m) {
    const window = m.schema === 2 ? `预热 ${m.warmup}s + 计量 ${m.measure}s` : `${num(m.duration)}s`;
    const lines = [`### ${m.label} · ${m.scenario} · ${m.driver} · ${window} · ${m.verdict.text}`, '', '| 链路段 | 指标 |', '|---|---|'];
    if (m.kind === 'accept-legacy') {
        lines.push(`| ① 压测端 | 闭环 ${m.threads ?? 64} 并发 · 实际 ${num(m.achieved)} 订单/s |`);
        lines.push(`| ② 受理 | 接受 ${int(m.success)} · 拒绝/错误 ${m.errors} · 请求 p99 ${num(m.client.p99)}ms |`);
        lines.push('| ③ 撮合 | 不适用（只受理不撮合） |');
        lines.push('| ④ 记账 | 不适用 |');
        lines.push('| ⑤ 撤单 | 本轮未覆盖 |');
        lines.push('| ⑥ 资源+正确性 | 对账见批次末尾 |');
    } else {
        const ratio = m.target ? `（${num(m.achieved / m.target * 100)}%）` : '';
        const traffic = m.target
            ? `目标 ${num(m.target, m.target < 200 ? 2 : 0)} ${m.unit} → 实际 ${num(m.achieved, 2)} ${m.unit}${ratio}`
            : `闭环 ${m.threads ?? '—'} 线程 → ${num(m.achieved)} ${m.unit}`;
        lines.push(`| ① 压测端 | ${traffic} · dropped ${m.dropped ?? 0} · 驱动 CPU ${num(m.res?.driver)}% |`);
        if (m.kind === 'mock') {
            lines.push(`| ② 受理 | 不适用（mock 自检） · 成功 ${int(m.success)} / 错误 ${m.errors} · p99 ${num(m.client.p99)}ms |`);
            lines.push('| ③ 撮合 | 不适用 |', '| ④ 记账 | 不适用 |', '| ⑤ 撤单 | 不适用 |');
            lines.push('| ⑥ 资源+正确性 | 驱动自检：无 dropped、无错误即通过 |');
        } else {
            const accept = [`受理 ${num(m.ordersPerSecond)} 单/s`, `成功 ${int(m.success)} / 错误 ${m.errors}`];
            if (m.server.acceptPureP99 != null) accept.push(`acceptPure p99 ${num(m.server.acceptPureP99)}ms`);
            if (m.server.httpAvg != null) accept.push(`/api/orders 均值 ${num(m.server.httpAvg)}ms`);
            accept.push(`客户端 p50 ${num(m.client.p50)} / p95 ${num(m.client.p95)} / p99 ${num(m.client.p99)} / max ${num(m.client.max)}ms`);
            lines.push(`| ② 受理 | ${accept.join(' · ')} |`);
            if (m.coverage.match) {
                const match = [`成交 ${num(m.dealTps)} 笔/s`];
                match.push(m.server.loopP99 != null ? `撮合 p99 ${num(m.server.loopP99)}ms` : '撮合 p99 未采集');
                match.push(m.server.factP99 != null ? `事实提交 p99 ${num(m.server.factP99)}ms` : '事实提交 p99 未采集');
                lines.push(`| ③ 撮合 | ${match.join(' · ')} |`);
            } else lines.push('| ③ 撮合 | 不适用（只受理不撮合） |');
            if (m.coverage.booking) {
                const book = [];
                book.push(m.booking?.p99Ms != null ? `booking p99 ${num(m.booking.p99Ms, 0)}ms（${m.bookingSemantics === 'steady' ? '计量窗口' : '全量'}）` : 'booking p99 未采集');
                book.push(`排空后 pending ${int(m.pending)} / failed ${int(m.failed)}`);
                lines.push(`| ④ 记账 | ${book.join(' · ')} |`);
            } else lines.push('| ④ 记账 | 不适用 |');
            if (m.cancel) {
                lines.push(`| ⑤ 撤单 | 成功 ${int(m.cancel.ok)} / 已终态3007 ${int(m.cancel.rejected3007)} / 在途4002 ${int(m.cancel.busy4002)} / 异常 ${int(m.cancel.failed)} · 撤单 p99 ${num(m.cancel.steady?.p99Ms)}ms · 残留 ${int(m.cancelResidual)} |`);
            } else lines.push('| ⑤ 撤单 | 本轮未覆盖 |');
            const rec = m.reconcileKnown ? m.reconcileVals.join('/') : '—';
            const res = m.res
                ? `CPU 应用 ${num(m.res.app)}% / MySQL ${num(m.res.mysql)}% · Hikari 活跃峰值 ${int(m.res.hikariActiveMax)} / 等待峰值 ${int(m.res.hikariPendingMax)}`
                : '无采样';
            lines.push(`| ⑥ 资源+正确性 | ${res} · 五项对账 ${rec} · 撤单残留 ${int(m.cancelResidual)} · 硬线 ${m.hard === true ? '✅' : m.hard === false ? '❌' : '—'} |`);
        }
    }
    if (m.hints.length) lines.push('', ...m.hints.map((h) => `> ${h}`));
    return lines.join('\n');
}

const LEDGER_HEADER = '| 标签 | 场景 | 目标→实际 | 单/s | 成交/s | 客户端 p50/p99(ms) | acceptPure p99(ms) | booking p99(ms) | CPU 应用/MySQL/驱动(%) | 对账 | 判定 |\n|---|---|---|---:|---:|---|---:|---:|---|---|---|';

function renderRow(m) {
    const traffic = m.target
        ? `${num(m.target, m.target < 200 ? 2 : 0)}→${num(m.achieved, 1)} ${m.unit}`
        : `闭环→${num(m.achieved)} ${m.unit}`;
    const orders = m.kind === 'mock' ? '—' : num(m.ordersPerSecond);
    const deals = m.dealTps == null ? '—' : num(m.dealTps);
    const p50p99 = `${num(m.client.p50)}/${num(m.client.p99)}`;
    const acceptP99 = m.server.acceptPureP99 != null ? num(m.server.acceptPureP99) : '—';
    const bookingP99 = m.booking?.p99Ms != null ? num(m.booking.p99Ms, 0) : '—';
    const cpu = m.res ? `${num(m.res.app)}/${num(m.res.mysql)}/${num(m.res.driver)}` : '—';
    const rec = m.reconcileKnown ? m.reconcileVals.join('/') : '—';
    return `| ${m.label} | ${m.scenario} | ${traffic} | ${orders} | ${deals} | ${p50p99} | ${acceptP99} | ${bookingP99} | ${cpu} | ${rec} | ${m.verdict.text} |`;
}

function listAllLabels() {
    const labels = new Set();
    for (const name of fs.readdirSync(perf)) {
        if (!name.endsWith('.json')) continue;
        if (name.endsWith('-resources-summary.json') || name.endsWith('-round.json') || name.endsWith('-capacity.json')) continue;
        if (name.endsWith('-summary.json')) { labels.add(name.slice(0, -'-summary.json'.length)); continue; }
        const data = readJson(path.join(perf, name));
        if (data && data.mode && data.ordersPerSecond != null && data.label) labels.add(data.label);
    }
    return [...labels];
}

function loadModel(label) {
    const s = findSummary(label);
    return s ? buildModel(label, s) : null;
}

function compareRows(m, b) {
    const rows = [];
    const add = (name, base, cur, fmt, bad) => {
        if (base == null || cur == null) { rows.push(`| ${name} | ${fmt(base)} | ${fmt(cur)} | — | 缺数据 |`); return; }
        const delta = base === 0 ? null : (cur - base) / base * 100;
        const flag = bad == null ? 'ℹ 参考' : bad(base, cur) ? '❌ 超线' : '✅';
        rows.push(`| ${name} | ${fmt(base)} | ${fmt(cur)} | ${delta == null ? '—' : (delta >= 0 ? '+' : '') + delta.toFixed(1) + '%'} | ${flag} |`);
    };
    const throughputKey = m.scenario === 'HOT' ? 'dealTps' : 'ordersPerSecond';
    const throughputCur = m.scenario === 'HOT' ? m.dealTps : m.ordersPerSecond;
    add(`吞吐（${m.scenario === 'HOT' ? '成交/s' : '单/s'}）`, b[throughputKey], throughputCur, (v) => num(v), (base, cur) => cur < base * 0.85);
    add('客户端 p99(ms)', b.clientP99Ms, m.client.p99, (v) => num(v), (base, cur) => cur > base * 1.5);
    // acceptPure/booking 为服务端累计/异步口径，受冷启动影响大，只作参考不设回归门。
    add('acceptPure p99(ms)', b.acceptPureP99Ms, m.server.acceptPureP99, (v) => num(v), null);
    if (m.coverage.booking) add('booking p99(ms)', b.bookingP99Ms, m.booking?.p99Ms, (v) => num(v, 0), null);
    return rows;
}

const [command, ...args] = process.argv.slice(2);
if (!command) {
    console.error('usage: node loadtest/report.cjs <标签> | --all | compare <标签> | baseline <标签…>');
    process.exit(1);
}

if (command === '--all') {
    const rows = listAllLabels().map(loadModel).filter(Boolean).map(renderRow);
    const md = ['# 测试轮次台账（自动生成）', '', LEDGER_HEADER, ...rows, ''].join('\n');
    fs.writeFileSync(path.join(perf, 'ledger.md'), md);
    console.log(md);
} else if (command === 'compare') {
    const label = args[0];
    const m = loadModel(label);
    if (!m) { console.error(`未找到 ${label} 的 summary`); process.exit(1); }
    const baseline = readJson(baselinePath);
    const key = baselineKey(m);
    const b = key && baseline?.scenarios?.[key];
    if (!b) { console.error(`基准中没有 ${key ?? m.scenario}（${baselinePath}）`); process.exit(1); }
    const lines = [`### ${label} vs 基准 ${b.label}（${key}）`, '', '| 指标 | 基准 | 本轮 | 偏差 | 判定（吞吐-15%/客户端p99×1.5） |', '|---|---:|---:|---:|---|', ...compareRows(m, b)];
    const md = lines.join('\n') + '\n';
    fs.writeFileSync(path.join(perf, `${label}-compare.md`), md);
    process.stdout.write(md);
} else if (command === 'baseline') {
    if (!args.length) { console.error('baseline 需要至少一个标签'); process.exit(1); }
    const baseline = readJson(baselinePath) || { scenarios: {} };
    const groups = new Map();
    for (const label of args) {
        const m = loadModel(label);
        if (!m) { console.error(`未找到 ${label}`); process.exit(1); }
        if (m.verdict.status !== 'PASS') { console.error(`${label} 判定为 ${m.verdict.text}，不能作基准`); process.exit(1); }
        const key = baselineKey(m);
        if (!key) { console.error(`${label}（${m.scenario}）不支持作为基准`); process.exit(1); }
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(m);
    }
    const avg = (vals) => { const v = vals.filter((x) => x != null); return v.length ? v.reduce((a, b) => a + b, 0) / v.length : null; };
    const max = (vals) => { const v = vals.filter((x) => x != null); return v.length ? Math.max(...v) : null; };
    for (const [key, ms] of groups) {
        baseline.scenarios[key] = {
            label: ms.map((m) => m.label).join('+'), commit: null,
            ordersPerSecond: avg(ms.map((m) => m.ordersPerSecond)), dealTps: avg(ms.map((m) => m.dealTps)),
            clientP99Ms: max(ms.map((m) => m.client.p99)),
            acceptPureP99Ms: max(ms.map((m) => m.server.acceptPureP99)),
            bookingP99Ms: max(ms.map((m) => m.booking?.p99Ms)),
            bookingSemantics: ms.every((m) => m.bookingSemantics === 'steady') ? 'steady' : 'full/legacy',
        };
        console.log(`baseline ${key} <- ${ms.map((m) => m.label).join('+')}`);
    }
    baseline.generatedAt = new Date().toISOString();
    fs.writeFileSync(baselinePath, JSON.stringify(baseline, null, 2) + '\n');
} else {
    const m = loadModel(command);
    if (!m) { console.error(`未找到 ${command} 的 summary`); process.exit(1); }
    const md = [renderCard(m), '', LEDGER_HEADER, renderRow(m), ''].join('\n');
    fs.writeFileSync(path.join(perf, `${command}-report.md`), md);
    process.stdout.write(md);
}