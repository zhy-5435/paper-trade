import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';

// 驱动裸能力自检：只打本地 mock，不访问业务、不读用户文件。
const label = __ENV.RUN_LABEL || 'MOCK';
const urls = (__ENV.MOCK_URLS || 'http://127.0.0.1:18081').split(',').map((u) => u.trim()).filter(Boolean);
const rate = Number(__ENV.ARRIVAL_RATE || 2000);
const duration = Number(__ENV.DURATION || 15);
const success = new Counter('orders_success');
const failed = new Counter('orders_failed');
const steadyRequests = new Counter('steady_requests');
const steadyDuration = new Trend('steady_order_duration', true);

export const options = {
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)', 'count'],
    scenarios: {
        main: {
            executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: `${duration}s`,
            preAllocatedVUs: Number(__ENV.PRE_ALLOCATED_VUS || 1500),
            maxVUs: Number(__ENV.MAX_VUS || 3000),
        },
    },
};

export default function () {
    const base = urls[(__VU - 1) % urls.length];
    const response = http.get(`${base}/mock`, { tags: { name: 'mock' } });
    const ok = response.status === 200;
    success.add(ok ? 1 : 0);
    failed.add(ok ? 0 : 1);
    steadyRequests.add(1);
    steadyDuration.add(response.timings.duration);
}

export function handleSummary(data) {
    const count = (m) => data.metrics[m.name]?.values.count || 0;
    const dropped = data.metrics.dropped_iterations?.values.count || 0;
    const achieved = count(steadyRequests) / duration;
    const v = data.metrics[steadyDuration.name]?.values || {};
    const summary = {
        schema: 2, scenario: 'MOCK', scenarioKey: 'mock', label, driver: 'k6', mode: 'mock',
        durationSeconds: data.state.testRunDurationMs / 1000, warmupSeconds: 0, measureSeconds: duration,
        targetRate: rate, rateUnit: 'requests/s', achievedRate: achieved,
        requestTps: data.metrics.http_reqs?.values.rate || 0,
        droppedIterations: dropped,
        orders: { success: count(success), failed: count(failed), retried: 0, steadySuccess: count(success), steadyFailed: count(failed) },
        ordersPerSecond: achieved,
        steady: v.count ? { count: v.count, p50Ms: v['p(50)'] ?? null, p95Ms: v['p(95)'] ?? null, p99Ms: v['p(99)'] ?? null, maxMs: v.max ?? null } : null,
        warmupLatency: null, cancel: null,
        acceptance: { targetMet: achieved >= rate * 0.95 && dropped === 0 },
    };
    return { [__ENV.SUMMARY_PATH || `target/perf/${label}-summary.json`]: JSON.stringify(summary, null, 2) };
}