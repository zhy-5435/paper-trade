// 受理短基准：node loadtest/accept-benchmark.cjs LABEL single|batch BATCH_SIZE [CONCURRENCY] [SECONDS]
const fs = require('node:fs');
const path = require('node:path');
const root = path.resolve(__dirname, '..');
const [label, mode, batchArg, concurrencyArg = '64', secondsArg = '20'] = process.argv.slice(2);
const batchSize = Number(batchArg);
const concurrency = Number(concurrencyArg);
const seconds = Number(secondsArg);
if (!label || !['single', 'batch'].includes(mode) || batchSize < 1) throw new Error('invalid arguments');
const users = fs.readFileSync(path.join(root, 'target/perf/users.csv'), 'utf8').trim().split(/\r?\n/).slice(1)
    .map((line) => line.split(',')).map(([username, token, userId]) => ({ username, token, userId }));
const latencies = [];
let requests = 0;
let accepted = 0;
let rejected = 0;
let errors = 0;
async function worker(index) {
    const user = users[index % users.length];
    let seq = 0;
    const stopAt = Date.now() + seconds * 1000;
    while (Date.now() < stopAt) {
        seq++;
        const orders = Array.from({ length: mode === 'single' ? 1 : batchSize }, (_, i) => ({
            requestId: `RP-ACC-${label}-${index}-${seq}-${i}`,
            stockCode: '600000', direction: 1, price: '9.00', quantity: 100,
        }));
        const started = process.hrtime.bigint();
        try {
            const response = await fetch(`http://127.0.0.1:8080/api/orders${mode === 'single' ? '' : '/batch'}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${user.token}` },
                body: JSON.stringify(mode === 'single' ? orders[0] : { orders }),
                signal: AbortSignal.timeout(30000),
            });
            latencies.push(Number(process.hrtime.bigint() - started) / 1e6);
            requests++;
            const body = await response.json();
            if (!response.ok || body.code !== 0) { errors += orders.length; continue; }
            const results = mode === 'single' ? [{ code: body.code }] : body.data;
            for (const result of results) {
                if (result.code === 0) accepted++; else rejected++;
            }
        } catch (_) {
            latencies.push(Number(process.hrtime.bigint() - started) / 1e6);
            requests++;
            errors += orders.length;
        }
    }
}
(async () => {
    const started = Date.now();
    await Promise.all(Array.from({ length: concurrency }, (_, i) => worker(i)));
    latencies.sort((a, b) => a - b);
    const elapsed = (Date.now() - started) / 1000;
    const result = {
        label, mode, batchSize: mode === 'single' ? 1 : batchSize, concurrency,
        elapsedSeconds: elapsed, requests, accepted, rejected, errors,
        ordersPerSecond: accepted / elapsed,
        requestP99Ms: latencies[Math.max(0, Math.ceil(latencies.length * 0.99) - 1)] || null,
    };
    fs.writeFileSync(path.join(root, 'target/perf', `${label}.json`), JSON.stringify(result, null, 2));
    console.log(JSON.stringify(result));
    if (errors || rejected) process.exitCode = 1;
})();
