import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { SharedArray } from 'k6/data';

// 统一 k6 场景库：一个脚本覆盖全部压测场景，全部 constant-arrival-rate 真开环。
//   SCENARIO=accept-single|accept-b1|accept-b10  受理基准（只买不撮合）
//   SCENARIO=hot        热点定速对敲（单股 600000，买卖成对，速率单位=对/s）
//   SCENARIO=mixed      多股混合（S3 业务规则，容量阶梯也用本场景改 ARRIVAL_RATE）
//   SCENARIO=cancel     混合 + 每 VU 每第 5 笔成功订单撤单（约 20%）
// 驱动裸能力自检见独立脚本 k6-mock.js（不读用户文件）。
// 预热与计量分窗口：同一场景内按时间进度切分，steady_* 指标只统计计量窗口。
const scenarioKey = (__ENV.SCENARIO || 'mixed').toLowerCase();
const defs = {
    'accept-single': { rate: 1000, unit: 'requests/s', warmup: 20, measure: 20, pre: 300, max: 1000 },
    'accept-b1': { rate: 1400, unit: 'requests/s', warmup: 20, measure: 20, pre: 300, max: 1000 },
    'accept-b10': { rate: 100, unit: 'requests/s', warmup: 20, measure: 20, pre: 300, max: 1000 },
    hot: { rate: 108.323943438447, unit: 'pairs/s', warmup: 20, measure: 60, pre: 64, max: 200 },
    mixed: { rate: 600, unit: 'orders/s', warmup: 20, measure: 60, pre: 1500, max: 3000 },
    cancel: { rate: 600, unit: 'orders/s', warmup: 20, measure: 60, pre: 1500, max: 3000 },
};
const def = defs[scenarioKey];
if (!def) throw new Error(`unknown SCENARIO: ${scenarioKey}`);
const isAccept = scenarioKey.startsWith('accept-');
const isHot = scenarioKey === 'hot';
const isCancel = scenarioKey === 'cancel';
const batchSize = scenarioKey === 'accept-b10' ? 10 : 1;
const label = __ENV.RUN_LABEL || 'K6';
const base = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const rate = Number(__ENV.ARRIVAL_RATE || def.rate);
const measureSec = Number(__ENV.DURATION || def.measure);
const warmupSec = Number(__ENV.WARMUP_SECONDS != null && __ENV.WARMUP_SECONDS !== '' ? __ENV.WARMUP_SECONDS : def.warmup);
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || def.pre);
const maxVUs = Number(__ENV.MAX_VUS || def.max);

const users = new SharedArray('users', () => open('../target/perf/users.csv')
    .trim().split(/\r?\n/).slice(1).map((line) => {
        const [username, token, userId] = line.split(',');
        return { username, token, userId: Number(userId) };
    }));
// 多股混合价格表：买高卖低促进成交（与既有 S3 规则一致）
const stocks = [
    ['600000', '11.00', '9.00'], ['000001', '13.20', '10.80'],
    ['300059', '18.00', '12.00'], ['688981', '72.00', '48.00'],
    ['000007', '5.25', '4.75'], ['600901', '11.00', '9.00'],
    ['600902', '22.00', '18.00'], ['600903', '33.00', '27.00'],
];

const ordersSuccess = new Counter('orders_success');
const ordersFailed = new Counter('orders_failed');
const ordersRetried = new Counter('orders_retried');
const steadyRequests = new Counter('steady_requests');
const steadySuccess = new Counter('steady_success');
const steadyFailed = new Counter('steady_failed');
const cancelOk = new Counter('cancel_ok');
const cancelRejected = new Counter('cancel_3007');
const cancelBusy = new Counter('cancel_4002');
const cancelFailed = new Counter('cancel_failed');
const warmupDuration = new Trend('warmup_order_duration', true);
const steadyDuration = new Trend('steady_order_duration', true);
const steadyCancelDuration = new Trend('steady_cancel_duration', true);

// 单场景单 VU 池：预热与计量在同一 constant-arrival-rate 场景内按时间进度切分，
// 避免双场景边界处新 VU 池初始化造成的连接风暴与 dropped。
// k6 的 rate 必须为整数：非整数速率换算为「每 10000s 的整数次数」，精度 1e-4/s。
const totalSec = warmupSec + measureSec;
const rateScale = Number.isInteger(rate) ? 1 : 10000;
export const options = {
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)', 'count'],
    scenarios: {
        main: {
            executor: 'constant-arrival-rate',
            rate: Math.round(rate * rateScale),
            timeUnit: `${rateScale}s`,
            duration: `${totalSec}s`,
            preAllocatedVUs,
            maxVUs,
        },
    },
};

// 每 VU 状态：热点对敲序号 / 撤单计数器（k6 的 VU ID 全局唯一，账户天然独占）
let pairSeq = 0;
let orderSeq = 0;

function headers(user) {
    return { 'Content-Type': 'application/json', Authorization: `Bearer ${user.token}` };
}

function bizCode(response) {
    try {
        const body = response.json();
        return { code: body.code, data: body.data };
    } catch (_) {
        return { code: -1, data: null };
    }
}

function recordOrder(stage, response, accepted, rejected) {
    ordersSuccess.add(accepted);
    ordersFailed.add(rejected);
    const trend = stage === 'warmup' ? warmupDuration : steadyDuration;
    trend.add(response.timings.duration);
    if (stage !== 'warmup') {
        steadySuccess.add(accepted);
        steadyFailed.add(rejected);
    }
}

function postOrder(stage, user, requestId, stockCode, direction, price) {
    const response = http.post(`${base}/api/orders`, JSON.stringify({
        requestId, stockCode, direction, price, quantity: 100,
    }), { headers: headers(user), tags: { name: 'create_order' } });
    if (stage !== 'warmup') steadyRequests.add(1);
    const { code, data } = bizCode(response);
    const ok = response.status === 200 && code === 0;
    recordOrder(stage, response, ok ? 1 : 0, ok ? 0 : 1);
    return { ok, code, orderNo: ok && data ? data.orderNo : null };
}

// 热点对敲：同一迭代内完成买+卖；失败侧原地重试（复用 requestId，幂等），最多 4 次。
function hotPair(stage) {
    const pairIndex = (__VU - 1) % Math.floor(users.length / 2);
    const buyer = users[pairIndex * 2];
    const seller = users[pairIndex * 2 + 1];
    pairSeq++;
    const buyId = `RP-K6-${label}-B${pairIndex}-${pairSeq}`;
    const sellId = `RP-K6-${label}-S${pairIndex}-${pairSeq}`;
    let buy = null;
    for (let attempt = 0; attempt < 4; attempt++) {
        if (attempt > 0) { ordersRetried.add(1); sleep(0.05); }
        buy = postOrder(stage, buyer, buyId, '600000', 1, '11.00');
        if (buy.ok) break;
    }
    if (!buy.ok) return;
    for (let attempt = 0; attempt < 4; attempt++) {
        if (attempt > 0) { ordersRetried.add(1); sleep(0.05); }
        const sell = postOrder(stage, seller, sellId, '600000', 2, '9.00');
        if (sell.ok) break;
    }
}

function acceptRequest(stage) {
    const user = users[(__VU - 1) % users.length];
    const orders = Array.from({ length: batchSize }, (_, i) => ({
        requestId: `RP-K6-${label}-${__VU}-${__ITER}-${i}`,
        stockCode: '600000', direction: 1, price: '9.00', quantity: 100,
    }));
    const url = `${base}/api/orders${batchSize > 1 ? '/batch' : ''}`;
    const payload = batchSize > 1 ? { orders } : orders[0];
    const response = http.post(url, JSON.stringify(payload), { headers: headers(user), tags: { name: 'create_order' } });
    if (stage !== 'warmup') steadyRequests.add(1);
    const { code, data } = bizCode(response);
    let accepted = 0;
    let rejected = 0;
    if (response.status === 200 && code === 0) {
        if (batchSize > 1 && Array.isArray(data)) {
            for (const item of data) { if (item.code === 0) accepted++; else rejected++; }
        } else {
            accepted = 1;
        }
    } else {
        rejected = batchSize;
    }
    recordOrder(stage, response, accepted, rejected);
}

function mixedOrder(stage) {
    const userIndex = (__VU - 1) % users.length;
    const user = users[userIndex];
    const stock = stocks[Math.floor(userIndex / 2) % stocks.length];
    const buy = userIndex % 2 === 0;
    const requestId = `RP-K6-${label}-${__VU}-${__ITER}`;
    const result = postOrder(stage, user, requestId, stock[0], buy ? 1 : 2, buy ? stock[1] : stock[2]);
    if (isCancel && result.ok) {
        orderSeq++;
        if (orderSeq % 5 === 0) cancelOrder(stage, user, result.orderNo);
    }
}

function cancelOrder(stage, user, orderNo) {
    const response = http.post(`${base}/api/orders/${orderNo}/cancel`, null, {
        headers: headers(user), tags: { name: 'cancel_order' },
    });
    if (stage !== 'warmup') steadyCancelDuration.add(response.timings.duration);
    const { code } = bizCode(response);
    if (response.status === 200 && code === 0) cancelOk.add(1);
    else if (code === 3007) cancelRejected.add(1);
    else if (code === 4002) cancelBusy.add(1);
    else cancelFailed.add(1);
}

function run(stage) {
    if (isAccept) acceptRequest(stage);
    else if (isHot) hotPair(stage);
    else mixedOrder(stage);
}

export default function () {
    const elapsed = exec.scenario.progress * totalSec;
    run(elapsed < warmupSec ? 'warmup' : 'steady');
}

function trendValues(data, metric) {
    const values = data.metrics[metric.name]?.values;
    if (!values || !values.count) return null;
    return {
        count: values.count,
        p50Ms: values['p(50)'] ?? null,
        p95Ms: values['p(95)'] ?? null,
        p99Ms: values['p(99)'] ?? null,
        maxMs: values.max ?? null,
    };
}

const scenarioNames = {
    'accept-single': 'ACCEPT-SINGLE', 'accept-b1': 'ACCEPT-B1', 'accept-b10': 'ACCEPT-B10',
    hot: 'HOT', mixed: 'MIXED', cancel: 'CANCEL',
};

export function handleSummary(data) {
    const count = (metric) => data.metrics[metric.name]?.values.count || 0;
    const totalDropped = data.metrics.dropped_iterations?.values.count || 0;
    const steadyReq = count(steadyRequests);
    // 到达率按场景速率单位换算：hot 一对=2 请求；其余 1 迭代=1 请求
    const achieved = steadyReq / measureSec / (isHot ? 2 : 1);
    // 计量窗口 dropped 用「应发迭代数 − 实发迭代数」推断；预热期 dropped 单独记录不判作废。
    const expectedMain = Math.round(rate * measureSec);
    const mainIterations = steadyReq / (isHot ? 2 : 1);
    const droppedMain = Math.max(0, Math.round(expectedMain - mainIterations));
    const summary = {
        schema: 2,
        scenario: scenarioNames[scenarioKey],
        scenarioKey,
        label,
        driver: 'k6',
        mode: 'open',
        batchSize,
        durationSeconds: data.state.testRunDurationMs / 1000,
        startedAt: new Date(Date.now() - data.state.testRunDurationMs).toISOString(),
        warmupSeconds: warmupSec,
        measureSeconds: measureSec,
        targetRate: rate,
        rateUnit: def.unit,
        achievedRate: achieved,
        requestTps: data.metrics.http_reqs?.values.rate || 0,
        droppedIterations: droppedMain,
        totalDropped,
        warmupDropped: Math.max(0, totalDropped - droppedMain),
        orders: {
            success: count(ordersSuccess),
            failed: count(ordersFailed),
            retried: count(ordersRetried),
            steadySuccess: count(steadySuccess),
            steadyFailed: count(steadyFailed),
        },
        ordersPerSecond: count(steadySuccess) / measureSec,
        steady: trendValues(data, steadyDuration),
        warmupLatency: trendValues(data, warmupDuration),
        cancel: isCancel ? {
            ok: count(cancelOk), rejected3007: count(cancelRejected),
            busy4002: count(cancelBusy), failed: count(cancelFailed),
            steady: trendValues(data, steadyCancelDuration),
        } : null,
        acceptance: {
            targetMet: achieved >= rate * 0.95 && droppedMain === 0,
        },
    };
    return { [__ENV.SUMMARY_PATH || `target/perf/${label}-summary.json`]: JSON.stringify(summary, null, 2) };
}