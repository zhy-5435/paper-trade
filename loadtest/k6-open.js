import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import { SharedArray } from 'k6/data';

// 真正开环：constant-arrival-rate 按时间表注入，不用上一笔 RT 限制下一笔。
// 业务请求复用 S3 用户/股票/价格规则；MOCK=1 时只测驱动裸能力。
const mock = __ENV.MOCK === '1';
const label = __ENV.RUN_LABEL || 'K6';
const base = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const mockUrls = (__ENV.MOCK_URLS || `${base}`).split(',').map((u) => u.trim()).filter(Boolean);
const rate = Number(__ENV.ARRIVAL_RATE || 800);
const duration = __ENV.DURATION || '60s';
const users = mock ? [] : new SharedArray('users', () => open('../target/perf/users.csv')
    .trim().split(/\r?\n/).slice(1).map((line) => {
        const [username, token, userId] = line.split(',');
        return { username, token, userId: Number(userId) };
    }));
const stocks = [
    ['600000', '11.00', '9.00'], ['000001', '13.20', '10.80'],
    ['300059', '18.00', '12.00'], ['688981', '72.00', '48.00'],
    ['000007', '5.25', '4.75'], ['600901', '11.00', '9.00'],
    ['600902', '22.00', '18.00'], ['600903', '33.00', '27.00'],
];
const succeeded = new Counter('orders_success');
const failed = new Counter('orders_failed');
// 预热与计量分开统计：WARMUP_SECONDS>0 时先同速率预热，再开始 60s 计量窗口。
const warmupSec = Number(__ENV.WARMUP_SECONDS || 0);
const warmupDuration = new Trend('warmup_order_duration', true);
const steadyDuration = new Trend('steady_order_duration', true);
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 1500);
const maxVUs = Number(__ENV.MAX_VUS || 3000);

const openScenario = {
    executor: 'constant-arrival-rate',
    rate,
    timeUnit: '1s',
    duration,
    preAllocatedVUs,
    maxVUs,
};
const scenarios = {};
if (warmupSec > 0 && !mock) {
    scenarios.warmup = { ...openScenario, duration: `${warmupSec}s`, exec: 'openWarmup' };
    scenarios.open = { ...openScenario, startTime: `${warmupSec}s`, exec: 'openMain' };
} else {
    scenarios.open = openScenario;
}

export const options = {
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)', 'count'],
    scenarios,
};

function createOrder(stage) {
    const userIndex = (__VU - 1) % users.length;
    const user = users[userIndex];
    const stock = stocks[Math.floor(userIndex / 2) % stocks.length];
    const buy = userIndex % 2 === 0;
    const requestId = `RP-K6-${label}-${__VU}-${__ITER}`;
    const response = http.post(`${base}/api/orders`, JSON.stringify({
        requestId, stockCode: stock[0], direction: buy ? 1 : 2,
        price: buy ? stock[1] : stock[2], quantity: 100,
    }), {
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${user.token}` },
        tags: { name: 'create_order' },
    });
    if (stage === 'warmup') warmupDuration.add(response.timings.duration);
    else steadyDuration.add(response.timings.duration);
    let code = -1;
    try { code = response.json('code'); } catch (_) { /* 记录为失败 */ }
    if (response.status === 200 && code === 0) succeeded.add(1); else failed.add(1);
}

export function openWarmup() {
    createOrder('warmup');
}

export function openMain() {
    createOrder('steady');
}

export default function () {
    if (mock) {
        const mockBase = mockUrls[(__VU - 1) % mockUrls.length];
        const response = http.get(`${mockBase}/mock`, { tags: { name: 'mock' } });
        if (response.status === 200) succeeded.add(1); else failed.add(1);
        return;
    }
    createOrder('steady');
}

function steadyDurationValues(data, metric) {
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

export function handleSummary(data) {
    const durationSeconds = data.state.testRunDurationMs / 1000;
    const success = data.metrics.orders_success?.values.count || 0;
    const errors = data.metrics.orders_failed?.values.count || 0;
    const dropped = data.metrics.dropped_iterations?.values.count || 0;
    const latency = data.metrics.http_req_duration?.values || {};
    const summary = {
        scenario: mock ? 'MOCK' : 'S3', label, driver: 'k6-open',
        durationSeconds, targetRate: rate,
        requestTps: data.metrics.http_reqs?.values.rate || 0,
        dealTps: null,
        droppedIterations: dropped,
        groups: {
            '创建订单': {
                count: success + errors, success, errors,
                p50Ms: latency['p(50)'] ?? null, p95Ms: latency['p(95)'] ?? null,
                p99Ms: latency['p(99)'] ?? null, maxMs: latency.max ?? null,
            },
        },
        acceptance: {
            pacingTarget: rate,
            measuredRate: data.metrics.http_reqs?.values.rate || 0,
            targetMet: (data.metrics.http_reqs?.values.rate || 0) >= rate * 0.95 && dropped === 0,
        },
        steady: steadyDurationValues(data, steadyDuration),
    };
    return { [__ENV.SUMMARY_PATH || `target/perf/${label}-summary.json`]: JSON.stringify(summary, null, 2) };
}
