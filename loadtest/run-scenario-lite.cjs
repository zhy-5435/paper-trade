const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

// H0 方案 B：轻量 Node 闭环驱动（替代 JMeter 混部争用）
// 用法：node loadtest/run-scenario-lite.cjs S2|S3 <threads> <duration>
// 环境变量：
//   RUN_LABEL/MQ_TOPIC/MQ_CONSUMER_GROUP  与 run-scenario.cjs 同口径（label 必须是 topic/group 子串）
//   RAMP_TIME=5            爬升秒数（与 JMeter ThreadGroup.ramp_time 等价）
//   LOAD_WARMUP_SECONDS=3  就绪后、正式压测前的静默秒数（与 run-scenario.cjs 等价）
//   ARRIVAL_RATE           S2 固定到达率（请求/s，= 2 × 目标成交率），S3 忽略
//   S2_TARGET_DEAL_RATE    S2 目标成交率；>0 时强制 ARRIVAL_RATE = 2 × 目标
//   MAX_THREADS            并发上限（默认 S2=100/S3=200，400 线程定标需显式提高）
//   BASE_URL               默认 http://127.0.0.1:8080
// 语义与 generate-jmx.cjs 对齐：
//   S3：每线程固定 driverNo，userNo=(driverNo-1)%200+1；userIndex 偶数买入（高价+10%）、奇数卖出（低价-10%），
//       同一用户对共用同一股票；requestId=RP-M0-S3-<driverNo>-<seq>；硬截止 t0+duration。
//   S2：buyNo=(driverNo-1)*2+1，卖方=buyNo+1；股票 600000；买 11.00 / 卖 9.00；每线程 loops=floor(arrivalRate*duration/(2*threads)) 对，
//       恒定节拍（ConstantThroughputTimer calcMode=0 等价）：买按节拍发出，买成功后立即卖；失败侧保留 requestId 下轮重试。
//   setup（构造场景订单）只记迭代次数，不计入下单延迟统计，与 JMeter 组分离一致。
// 产物：target/perf/<label>-summary.json（字段与 run-scenario.cjs 同构，driver="lite"）、<label>-capacity.json。
// 等价性硬门槛（H规划§4.1）：与 JMeter 同机对照窗口成交速率偏差 ≤5%、下单 p99 偏差 ≤20%；见 lite-equivalence.cjs。

const root = path.resolve(__dirname, '..');
const perfDir = path.join(root, 'target', 'perf');
const [scenario, threadsArg, durationArg] = process.argv.slice(2);
const threads = Number(threadsArg);
const duration = Number(durationArg);
const arrivalRate = Number(process.env.ARRIVAL_RATE || 0);
const rampTime = Number(process.env.RAMP_TIME || 5);
const warmupSeconds = Number(process.env.LOAD_WARMUP_SECONDS || 3);
const startupWarmupSeconds = Number(process.env.STARTUP_WARMUP_SECONDS || 0);
const maxThreads = Number(process.env.MAX_THREADS || (scenario === 'S2' ? 100 : 200));
if (!/^S[23]$/.test(scenario || '') || !Number.isInteger(threads) || threads < 1 || threads > maxThreads
  || !Number.isInteger(duration) || duration < 1 || !Number.isFinite(arrivalRate) || arrivalRate < 0
  || !Number.isInteger(rampTime) || rampTime < 0 || !Number.isInteger(warmupSeconds) || warmupSeconds < 0
  || !Number.isInteger(startupWarmupSeconds) || startupWarmupSeconds < 0) {
  throw new Error('usage: node loadtest/run-scenario-lite.cjs S2|S3 threads duration');
}
const label = process.env.RUN_LABEL || scenario;
if (!/^[A-Za-z0-9._-]+$/.test(label)) throw new Error('RUN_LABEL contains unsupported characters');
const mqTopic = process.env.MQ_TOPIC || '';
const mqConsumerGroup = process.env.MQ_CONSUMER_GROUP || '';
if (!mqTopic || !mqConsumerGroup) {
  throw new Error('每轮必须显式指定独立的 MQ_TOPIC 与 MQ_CONSUMER_GROUP，避免复用旧消息');
}
if (!mqTopic.includes(label) || !mqConsumerGroup.includes(label)) {
  throw new Error('MQ_TOPIC/MQ_CONSUMER_GROUP 必须包含 RUN_LABEL，保证本轮到消息与日志可追溯');
}
const purpose = process.env.PURPOSE || 'acceptance';
const matchMode = process.env.MATCH_MODE || 'striped';
const loadedCapacity = Number(process.env.CLOADED || 0);
const targetDealRate = Number(process.env.S2_TARGET_DEAL_RATE || (loadedCapacity > 0 ? loadedCapacity * 0.8 : 0));
if (!Number.isFinite(loadedCapacity) || loadedCapacity < 0 || !Number.isFinite(targetDealRate) || targetDealRate < 0) {
  throw new Error('CLOADED and S2_TARGET_DEAL_RATE must be non-negative');
}
if (scenario === 'S2' && arrivalRate <= 0) throw new Error('S2 requires a positive ARRIVAL_RATE');
if (scenario === 'S2' && targetDealRate > 0 && Math.abs(arrivalRate - targetDealRate * 2) > 0.001) {
  throw new Error('S2 ARRIVAL_RATE must equal 2 * S2_TARGET_DEAL_RATE');
}
const s2Loops = scenario === 'S2' ? Math.max(1, Math.floor(arrivalRate * duration / (2 * threads))) : 0;
const base = process.env.BASE_URL || 'http://127.0.0.1:8080';

const users = fs.readFileSync(path.join(perfDir, 'users.csv'), 'utf8').trim().split(/\r?\n/).slice(1)
  .map((line) => line.split(','))
  .map(([username, token, userId]) => ({ username, token, userId: BigInt(userId) }));
if (!users.length) throw new Error('target/perf/users.csv 为空，请先执行 perf-data.cjs setup/tokens');

// 与 generate-jmx.cjs 完全一致：买价=发行价×1.1、卖价=发行价×0.9，按用户对分配股票。
const stocks = [
  ['600000', '11.00', '9.00'],
  ['000001', '13.20', '10.80'],
  ['300059', '18.00', '12.00'],
  ['688981', '72.00', '48.00'],
  ['000007', '5.25', '4.75'],
  ['600901', '11.00', '9.00'],
  ['600902', '22.00', '18.00'],
  ['600903', '33.00', '27.00'],
];
const userIdBase = 900000001n;

function percentile(values, q) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.max(0, Math.ceil(sorted.length * q) - 1)];
}

function round(value, digits = 1) {
  return Number(Number(value).toFixed(digits));
}

function sleep(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
}

async function sleepUntil(epochMs) {
  const wait = epochMs - Date.now();
  if (wait > 0) await new Promise((resolve) => setTimeout(resolve, wait));
}

async function placeOrder(user, stockCode, direction, price, requestId, record) {
  const started = Date.now();
  const latencyStart = process.hrtime.bigint();
  try {
    const response = await fetch(`${base}/api/orders`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${user.token}` },
      body: JSON.stringify({ requestId, stockCode, direction, price, quantity: 100 }),
      signal: AbortSignal.timeout(30000),
    });
    const elapsedMs = Number(process.hrtime.bigint() - latencyStart) / 1e6;
    const body = await response.json();
    const code = body && body.code != null ? String(body.code) : `HTTP${response.status}`;
    record(started, started + elapsedMs, elapsedMs, response.ok && body?.code === 0, code);
    return body?.code === 0;
  } catch (error) {
    const elapsedMs = Number(process.hrtime.bigint() - latencyStart) / 1e6;
    record(started, started + elapsedMs, elapsedMs, false, `ERR:${error.name || 'Error'}`);
    return false;
  }
}

function statsFor(samples) {
  const latencies = samples.map((sample) => sample.elapsed);
  return {
    count: samples.length,
    success: samples.filter((sample) => sample.success).length,
    errors: samples.filter((sample) => !sample.success).length,
    codes: samples.reduce((codes, sample) => {
      codes[sample.code] = (codes[sample.code] || 0) + 1;
      return codes;
    }, {}),
    p50Ms: percentile(latencies, 0.50),
    p95Ms: percentile(latencies, 0.95),
    p99Ms: percentile(latencies, 0.99),
    maxMs: latencies.length ? Math.max(...latencies) : null,
  };
}

async function runS3(threadIndex, t0, orders, iterations) {
  const driverNo = threadIndex + 1;
  const user = users[(driverNo - 1) % users.length];
  const userIndex = user.userId - userIdBase;
  const pairIndex = Number((userIndex / 2n) % 8n);
  const stock = stocks[pairIndex];
  const buy = userIndex % 2n === 0n;
  const stockCode = stock[0];
  const direction = buy ? 1 : 2;
  const price = buy ? stock[1] : stock[2];
  const threadStart = t0 + Math.floor(threadIndex * rampTime * 1000 / threads);
  const stopAt = t0 + duration * 1000;
  // 等价性对照用定速语义：ARRIVAL_RATE>0 时按 JMeter ConstantThroughputTimer 每线程节拍发单
  const intervalMs = arrivalRate > 0 ? 1000 * threads / arrivalRate : 0;
  await sleepUntil(threadStart);
  let seq = 0;
  const record = (started, ended, elapsed, success, code) => {
    orders.push({ started, ended, elapsed, success, code });
  };
  while (Date.now() < stopAt) {
    if (intervalMs && seq > 0) await sleepUntil(threadStart + Math.round(seq * intervalMs));
    if (Date.now() >= stopAt) break;
    seq += 1;
    await placeOrder(user, stockCode, direction, price, `RP-M0-S3-${driverNo}-${seq}`, record);
    iterations[threadIndex] += 1;
  }
}

async function runS2(threadIndex, t0, orders, iterations, sellAttempts) {
  const driverNo = threadIndex + 1;
  const buyerNo = (driverNo - 1) * 2 + 1;
  if (buyerNo + 1 > users.length) throw new Error(`S2 需要 ${threads * 2} 个用户，users.csv 不足`);
  const buyer = users[buyerNo - 1];
  const seller = users[buyerNo];
  const intervalMs = 1000 * 2 * threads / arrivalRate;
  const threadStart = t0 + Math.floor(threadIndex * rampTime * 1000 / threads);
  let pairSeq = 0;
  let pendingSide = 'buy';
  let requestId = null;
  const record = (started, ended, elapsed, success, code) => {
    orders.push({ started, ended, elapsed, success, code });
  };
  for (let loop = 0; loop < s2Loops; loop++) {
    await sleepUntil(threadStart + Math.round(loop * intervalMs));
    if (!requestId) {
      pairSeq += 1;
      requestId = `RP-M6-S2-B${buyerNo}-${pairSeq}`;
      pendingSide = 'buy';
    }
    if (pendingSide === 'buy') {
      const success = await placeOrder(buyer, '600000', 1, '11.00', requestId, record);
      iterations[threadIndex] += 1;
      if (success) {
        pendingSide = 'sell';
        const sold = await placeOrder(seller, '600000', 2, '9.00', `RP-M6-S2-S${buyerNo}-${pairSeq}`, record);
        sellAttempts[threadIndex] += 1;
        if (sold) {
          requestId = null;
          pendingSide = 'buy';
        }
      }
    } else {
      const sold = await placeOrder(seller, '600000', 2, '9.00', `RP-M6-S2-S${buyerNo}-${pairSeq}`, record);
      sellAttempts[threadIndex] += 1;
      iterations[threadIndex] += 1;
      if (sold) {
        requestId = null;
        pendingSide = 'buy';
      }
    }
  }
}

async function metric(name, tags) {
  const query = new URLSearchParams(tags.map((tag) => ['tag', tag]));
  let lastError;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const response = await fetch(`http://localhost:8080/actuator/metrics/${name}?${query}`, { signal: AbortSignal.timeout(5000) });
      if (!response.ok) {
        if (response.status === 404) return null;
        throw new Error(`${name}: HTTP ${response.status}`);
      }
      const body = await response.json();
      return body.measurements.find((item) => item.statistic === 'VALUE')?.value
        ?? body.measurements.find((item) => item.statistic === 'COUNT')?.value
        ?? null;
    } catch (error) {
      lastError = error;
      await new Promise((resolve) => setTimeout(resolve, 500));
    }
  }
  throw lastError;
}

async function snapshot() {
  const value = async (name, tags) => await metric(name, tags);
  const percentileMs = async (name, tags) => {
    const measured = await metric(name, tags);
    return measured == null ? null : measured * 1000;
  };
  return {
    acceptSuccessCount: await value('match.accept.latency', [`mode:${matchMode}`, 'outcome:success']),
    acceptErrorCount: await value('match.accept.latency', [`mode:${matchMode}`, 'outcome:error']),
    acceptP50Ms: await percentileMs('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.5']),
    acceptP95Ms: await percentileMs('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.95']),
    acceptP99Ms: await percentileMs('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptPureCount: await value('match.accept.pure.latency', [`mode:${matchMode}`, 'outcome:success']),
    acceptPureP50Ms: await percentileMs('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.5']),
    acceptPureP95Ms: await percentileMs('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.95']),
    acceptPureP99Ms: await percentileMs('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptValidateP99Ms: await percentileMs('match.accept.validate.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptAccountP99Ms: await percentileMs('match.accept.account.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptDispatchP99Ms: await percentileMs('match.accept.dispatch.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    loopCount: await value('match.loop.latency', [`mode:${matchMode}`]),
    loopP99Ms: await percentileMs('match.loop.latency.percentile', [`mode:${matchMode}`, 'phi:0.99']),
    factSuccessCount: await value('deal.fact.commit.latency', [`mode:${matchMode}`, 'outcome:success']),
    factP99Ms: await percentileMs('deal.fact.commit.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    bookingBuyCount: await value('booking.lag', [`mode:${matchMode}`, 'side:buy']),
    bookingSellCount: await value('booking.lag', [`mode:${matchMode}`, 'side:sell']),
    bookingBuyP99Ms: await percentileMs('booking.lag.percentile', [`mode:${matchMode}`, 'side:buy', 'phi:0.99']),
    bookingSellP99Ms: await percentileMs('booking.lag.percentile', [`mode:${matchMode}`, 'side:sell', 'phi:0.99']),
    retryBackoffBuyCount: await value('booking.retry.backoff', [`mode:${matchMode}`, 'side:buy']),
    retryBackoffSellCount: await value('booking.retry.backoff', [`mode:${matchMode}`, 'side:sell']),
    pendingBookings: await value('match.pending.bookings', []),
    dispatcherRunning: await value('match.running', []),
    dispatcherFailStopped: await value('match.fail.stopped', []),
    dispatcherSuspended: await value('match.suspended', []),
    journalPendingDrafts: await value('match.journal.pending.drafts', []),
    journalQueueDepth: await value('match.journal.queue.depth', []),
    queueDepth: await value('match.queue.depth', []),
    pendingFactQty: await value('match.pending.fact.qty', []),
  };
}

const STARTUP_REQUIRED_METRICS = [
  'dispatcherRunning', 'dispatcherFailStopped', 'dispatcherSuspended',
  'acceptSuccessCount', 'acceptPureCount', 'factSuccessCount',
  'bookingBuyCount', 'bookingSellCount', 'pendingBookings',
  'journalPendingDrafts', 'journalQueueDepth', 'queueDepth',
];

const DRAIN_REQUIRED_METRICS = [
  'dispatcherRunning', 'dispatcherFailStopped', 'pendingBookings',
  'journalPendingDrafts', 'journalQueueDepth', 'queueDepth', 'pendingFactQty',
];

function requireMetrics(snapshotValues, keys, phase) {
  const missing = keys.filter((key) => snapshotValues[key] == null);
  if (missing.length) {
    throw new Error(`${phase} 指标缺失，本轮判无效: ${missing.join(',')}`);
  }
}

let metricsBefore = null;
let statusBefore = null;

async function validateReadiness() {
  metricsBefore = await snapshot();
  requireMetrics(metricsBefore, STARTUP_REQUIRED_METRICS, '就绪检查');
  if (metricsBefore.dispatcherRunning !== 1) throw new Error('撮合 dispatcher 未运行，本轮判无效');
  if (metricsBefore.dispatcherFailStopped !== 0) throw new Error('撮合 dispatcher 处于 fail-stop，本轮判无效');
  if (metricsBefore.dispatcherSuspended !== 0) throw new Error('撮合 dispatcher 处于暂停，本轮判无效');
  if (metricsBefore.pendingBookings !== 0 || metricsBefore.journalPendingDrafts !== 0
    || metricsBefore.journalQueueDepth !== 0 || metricsBefore.queueDepth !== 0) {
    throw new Error('重启后撮合/记账队列非空，本轮判无效');
  }
}

function command(args) {
  const result = spawnSync(args[0], args.slice(1), { cwd: root, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  if (result.status !== 0) throw new Error(result.stderr || result.stdout || `${args[0]} exit ${result.status}`);
  return result.stdout.trim();
}

function databaseStatus() {
  const text = command(['node', 'loadtest/perf-data.cjs', 'status']);
  const lines = text.split('\n');
  const header = lines[0].split('\t');
  const values = lines[1].split('\t').map(Number);
  return Object.fromEntries(header.map((name, index) => [name, values[index]]));
}

function databaseBookingStats() {
  const text = command(['node', 'loadtest/perf-data.cjs', 'booking-lags']);
  const sides = { buy: [], sell: [] };
  for (const line of text.split('\n').filter(Boolean)) {
    const [side, lag] = line.split('\t').map(Number);
    sides[side === 1 ? 'buy' : 'sell'].push(lag);
  }
  const buyP99Ms = percentile(sides.buy, 0.99);
  const sellP99Ms = percentile(sides.sell, 0.99);
  return {
    buyCount: sides.buy.length,
    sellCount: sides.sell.length,
    buyP99Ms,
    sellP99Ms,
    p99Ms: buyP99Ms == null ? sellP99Ms : sellP99Ms == null ? buyP99Ms : Math.max(buyP99Ms, sellP99Ms),
    buyMaxMs: sides.buy.length ? Math.max(...sides.buy) : null,
    sellMaxMs: sides.sell.length ? Math.max(...sides.sell) : null,
  };
}

async function waitForFactsStable() {
  const started = Date.now();
  const deadline = started + 60000;
  let previous = null;
  let stable = 0;
  while (Date.now() < deadline) {
    const current = databaseStatus().deals;
    stable = current === previous ? stable + 1 : 0;
    previous = current;
    if (stable >= 3) return { seconds: (Date.now() - started) / 1000, deals: current };
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error('成交事实在压测结束后 60 秒内未稳定');
}

async function waitForFullDrain() {
  const started = Date.now();
  const deadline = started + 300000;
  let previousDeals = -1;
  let stable = 0;
  let last = null;
  while (Date.now() < deadline) {
    const currentStatus = databaseStatus();
    const currentMetrics = await snapshot();
    requireMetrics(currentMetrics, DRAIN_REQUIRED_METRICS, '排空检查');
    if (currentMetrics.dispatcherFailStopped !== 0) {
      throw new Error('排空期间撮合进入 fail-stop，本轮判无效');
    }
    stable = currentStatus.deals === previousDeals ? stable + 1 : 0;
    previousDeals = currentStatus.deals;
    last = { status: currentStatus, metrics: currentMetrics };
    const drained = currentStatus.pending_tasks === 0
      && currentMetrics.pendingBookings === 0
      && currentMetrics.journalPendingDrafts === 0
      && currentMetrics.journalQueueDepth === 0
      && currentMetrics.queueDepth === 0
      && currentMetrics.pendingFactQty === 0;
    if (drained && stable >= 3) {
      return { ...last, seconds: (Date.now() - started) / 1000 };
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error(`事实/记账任务/撮合队列 300 秒内未完全排空: ${JSON.stringify(last?.status ?? {})}`);
}

async function waitForS2Terminal() {
  const deadline = Date.now() + 60000;
  let current = databaseStatus();
  while (current.terminal_orders !== current.orders && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 500));
    current = databaseStatus();
  }
  if (current.terminal_orders !== current.orders) {
    throw new Error(`S2 成交在压测结束后 60 秒内未终结: ${JSON.stringify(current)}`);
  }
}

async function measureLoadedCapacity(firstStart) {
  const stabilized = await waitForFactsStable();
  const initial = databaseStatus();
  if (initial.pending_tasks === 0) {
    const finishedAt = Date.now();
    const elapsedSeconds = (finishedAt - firstStart) / 1000;
    const completed = initial.booked_tasks - (statusBefore?.booked_tasks ?? 0);
    const result = {
      method: 'load-window-completion',
      metricSemantics: 'window_average_completion_rate_not_saturation_limit',
      windowCompletionRate: completed / 2 / elapsedSeconds,
      factStabilizationSeconds: stabilized.seconds,
      initialPendingTasks: 0,
      completedTasks: completed,
      elapsedSeconds,
      capacityDealsPerSecond: completed / 2 / elapsedSeconds,
      finishedAt: new Date(finishedAt).toISOString(),
    };
    fs.writeFileSync(path.join(perfDir, `${label}-capacity.json`), JSON.stringify(result, null, 2) + '\n');
    return result;
  }
  const started = Date.now();
  const deadline = started + 300000;
  let status = initial;
  while (Date.now() < deadline) {
    status = databaseStatus();
    if (status.pending_tasks === 0) break;
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  const elapsedSeconds = (Date.now() - started) / 1000;
  if (status.pending_tasks !== 0) throw new Error('记账积压 300 秒内未排空');
  const completed = status.booked_tasks - initial.booked_tasks;
  const result = {
    method: 'post-load-drain',
    factStabilizationSeconds: stabilized.seconds,
    initialPendingTasks: initial.pending_tasks,
    completedTasks: completed,
    elapsedSeconds,
    capacityDealsPerSecond: completed / 2 / elapsedSeconds,
    finishedAt: new Date().toISOString(),
  };
  fs.writeFileSync(path.join(perfDir, `${label}-capacity.json`), JSON.stringify(result, null, 2) + '\n');
  return result;
}

function parseReconcile(text) {
  const counts = {};
  for (const line of text.split('\n')) {
    const match = line.match(/^([a-z_]+)=(\d+)$/);
    if (match) counts[match[1]] = Number(match[2]);
  }
  return counts;
}

let metricsAfterLoad = null;
let metrics = null;
let databaseAfterLoad = null;
let drain = null;

async function main() {
  if (startupWarmupSeconds > 0) {
    console.log(`waiting for consumer startup: ${startupWarmupSeconds}s`);
    sleep(startupWarmupSeconds * 1000);
  }
  await validateReadiness();
  statusBefore = databaseStatus();
  if (statusBefore.orders !== 0 || statusBefore.deals !== 0 || statusBefore.pending_tasks !== 0 || statusBefore.booked_tasks !== 0) {
    throw new Error('压测数据库计数非零，请先重置压测数据');
  }
  if (metricsBefore.acceptSuccessCount !== 0 || metricsBefore.acceptPureCount !== 0) {
    throw new Error('Micrometer 受理计数非零，请为每个场景重启应用后再压测');
  }
  // 复用 topic/消费组时，旧消息可能在重置数据库后才被消费；静默期后再次确认零计数
  await new Promise((resolve) => setTimeout(resolve, 3000));
  const quiet = databaseStatus();
  if (quiet.orders !== 0 || quiet.deals !== 0 || quiet.pending_tasks !== 0 || quiet.failed_tasks !== 0) {
    throw new Error(`静默期出现旧消息污染，本轮判无效: ${JSON.stringify(quiet)}`);
  }
  if (warmupSeconds > 0) sleep(warmupSeconds * 1000);

  const orders = [];
  const iterations = new Array(threads).fill(0);
  const sellAttempts = new Array(threads).fill(0);
  const t0 = Date.now() + 100;
  console.log(`lite driver start: scenario=${scenario} threads=${threads} duration=${duration}s ramp=${rampTime}s arrival=${arrivalRate} loops=${s2Loops}`);
  if (scenario === 'S3') {
    await Promise.all(Array.from({ length: threads }, (_, i) => runS3(i, t0, orders, iterations)));
  } else {
    await Promise.all(Array.from({ length: threads }, (_, i) => runS2(i, t0, orders, iterations, sellAttempts)));
  }
  const finishedAt = Date.now();

  const orderStats = statsFor(orders);
  const firstStart = Math.min(...orders.map((sample) => sample.started));
  const lastEnd = Math.max(...orders.map((sample) => sample.ended));
  const activeSeconds = (lastEnd - firstStart) / 1000;
  const steadySeconds = (lastEnd - firstStart - rampTime * 1000) / 1000;
  if (steadySeconds <= 0) throw new Error('压测持续时间必须大于爬坡时间');
  const requestTps = orderStats.success / steadySeconds;
  const iterationsTotal = iterations.reduce((sum, value) => sum + value, 0);
  const sellAttemptsTotal = sellAttempts.reduce((sum, value) => sum + value, 0);

  metricsAfterLoad = await snapshot();
  databaseAfterLoad = databaseStatus();
  if (scenario === 'S2') await waitForS2Terminal();
  let capacity = null;
  if (process.env.MEASURE_CAPACITY === '1') capacity = await measureLoadedCapacity(firstStart);
  drain = await waitForFullDrain();
  const status = drain.status;
  metrics = drain.metrics;
  const dealTps = status.deals / steadySeconds;
  const bookingStats = databaseBookingStats();
  const reconcileText = command(['node', 'loadtest/perf-data.cjs', 'reconcile']);
  const reconcile = parseReconcile(reconcileText);

  const setupGroup = {
    count: iterationsTotal,
    success: iterationsTotal,
    errors: 0,
    codes: { OK: iterationsTotal },
    p50Ms: 0,
    p95Ms: 0,
    p99Ms: 0,
    maxMs: 0,
  };
  const groups = { '构造场景订单': setupGroup, '创建订单': orderStats };
  if (scenario === 'S2') {
    groups['构造 S2 卖单'] = {
      count: sellAttemptsTotal,
      success: sellAttemptsTotal,
      errors: 0,
      codes: { OK: sellAttemptsTotal },
      p50Ms: 0,
      p95Ms: 0,
      p99Ms: 0,
      maxMs: 0,
    };
  }

  const failures = [];
  if (status.pending_tasks !== 0) failures.push(`booking tasks did not drain: ${status.pending_tasks}`);
  if (Object.values(reconcile).some((count) => count !== 0)) failures.push(`reconciliation failed: ${JSON.stringify(reconcile)}`);
  const unexpectedErrors = scenario === 'S2'
    ? orderStats.errors - (orderStats.codes['5001'] || 0)
    : orderStats.errors;
  if (unexpectedErrors !== 0) failures.push(`order failures: ${JSON.stringify(orderStats.codes)}`);
  if (orderStats.success !== status.orders) failures.push(`accepted=${orderStats.success} persisted=${status.orders}`);
  if (scenario === 'S2' && status.terminal_orders !== status.orders) failures.push(`S2 left ${status.open_orders} open orders`);
  if (scenario === 'S2' && status.deals * 2 !== status.orders) failures.push(`S2 deals=${status.deals} orders=${status.orders}`);
  if (status.failed_tasks !== 0) failures.push(`failed booking tasks=${status.failed_tasks}`);
  if (status.cancel_residual !== 0) failures.push(`cancel residual=${status.cancel_residual}`);
  if (metrics.pendingBookings !== 0) failures.push(`pending bookings=${metrics.pendingBookings}`);
  if (metrics.dispatcherRunning !== 1) failures.push('dispatcher not running');
  if (metrics.dispatcherFailStopped !== 0) failures.push('dispatcher fail-stopped');
  if (metrics.dispatcherSuspended !== 0) failures.push('dispatcher suspended');
  if (metrics.acceptPureCount !== orderStats.success) failures.push(`pure accept count=${metrics.acceptPureCount} samples=${orderStats.success}`);
  if (status.deals > 0 && (metrics.bookingBuyCount !== status.deals || metrics.bookingSellCount !== status.deals)) {
    failures.push(`booking counts=${metrics.bookingBuyCount}/${metrics.bookingSellCount} deals=${status.deals}`);
  }

  const acceptanceTarget = scenario === 'S2' ? targetDealRate
    : matchMode === 'striped' && scenario === 'S3' ? 1000 : null;
  const pacingTarget = scenario === 'S2' ? targetDealRate > 0 ? targetDealRate * 2 : arrivalRate : arrivalRate;
  const measuredRate = scenario === 'S2' ? dealTps : requestTps;
  const pureP99 = metricsAfterLoad?.acceptPureP99Ms;
  if (matchMode === 'striped' && scenario === 'S3'
      && (typeof pureP99 !== 'number' || Number.isNaN(pureP99))) {
    failures.push('metrics missing acceptPureP99Ms (treated as invalid, not 0)');
  }
  const pureAcceptancePass = matchMode === 'striped' && scenario === 'S3'
    ? measuredRate >= 1000 && typeof pureP99 === 'number' && pureP99 < 50 : null;
  const gaugeBookingP99Ms = Math.max(metrics.bookingBuyP99Ms ?? Infinity, metrics.bookingSellP99Ms ?? Infinity);
  const bookingP99Ms = bookingStats?.p99Ms ?? (Number.isFinite(gaugeBookingP99Ms) ? gaugeBookingP99Ms : null);
  const bookingPass = scenario === 'S2' && targetDealRate > 0
    ? measuredRate >= targetDealRate && bookingP99Ms != null && bookingP99Ms < 5000 : null;
  const acceptanceFailed = purpose === 'acceptance' && acceptanceTarget > 0 && measuredRate < acceptanceTarget
    || purpose === 'acceptance' && pureAcceptancePass === false
    || purpose === 'acceptance' && bookingPass === false;

  const summary = {
    driver: 'lite',
    scenario,
    label,
    mq: { topic: mqTopic, consumerGroup: mqConsumerGroup },
    purpose,
    matchMode,
    threads,
    durationSeconds: duration,
    rampTimeSeconds: rampTime,
    warmupSeconds,
    startupWarmupSeconds,
    arrivalRate,
    activeSeconds,
    steadySeconds,
    requestTps,
    dealTps,
    groups,
    metricsBefore,
    databaseBefore: statusBefore,
    metricsAfterLoad,
    metrics,
    capacity,
    databaseAfterLoad,
    database: status,
    drain,
    booking: bookingStats,
    reconcile,
    acceptance: {
      targetRate: acceptanceTarget || null,
      pacingTarget: pacingTarget || null,
      measuredRate,
      targetMet: acceptanceTarget > 0 ? measuredRate >= acceptanceTarget : null,
      pureAcceptancePass,
      bookingP99Ms: Number.isFinite(bookingP99Ms) ? bookingP99Ms : null,
      bookingPass,
    },
    hardLinesPassed: failures.length === 0,
    failure: failures.length ? failures.join('; ') : null,
    driverWall: {
      t0: new Date(t0).toISOString(),
      finishedAt: new Date(finishedAt).toISOString(),
      s2Loops,
      iterations: iterationsTotal,
      sellAttempts: sellAttemptsTotal,
    },
  };
  fs.writeFileSync(path.join(perfDir, `${label}-summary.json`), JSON.stringify(summary, null, 2) + '\n');
  console.log(JSON.stringify({
    driver: summary.driver,
    scenario,
    label,
    threads,
    durationSeconds: duration,
    rampTimeSeconds: rampTime,
    arrivalRate,
    activeSeconds,
    steadySeconds,
    requestTps,
    dealTps,
    groups,
    acceptance: summary.acceptance,
    hardLinesPassed: summary.hardLinesPassed,
    failure: summary.failure,
    reconcile,
    capacity,
  }, null, 2));
  if (failures.length) throw new Error(failures.join('; '));
  if (acceptanceFailed) throw new Error('acceptance threshold failed');
}

main().catch(async (error) => {
  try {
    metrics ||= await snapshot();
  } catch (snapshotError) {
    metrics = { error: snapshotError.message };
  }
  try {
    statusBefore ||= null;
  } catch {}
  fs.writeFileSync(path.join(perfDir, `${label}-summary.json`), JSON.stringify({
    driver: 'lite',
    scenario,
    label,
    mq: { topic: mqTopic, consumerGroup: mqConsumerGroup },
    purpose,
    matchMode,
    threads,
    durationSeconds: duration,
    rampTimeSeconds: rampTime,
    arrivalRate,
    metricsBefore,
    databaseBefore: statusBefore,
    metrics,
    drain,
    hardLinesPassed: false,
    failure: error.message,
  }, null, 2) + '\n');
  console.error(error.stack);
  process.exitCode = 1;
});
