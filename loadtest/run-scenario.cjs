const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.resolve(__dirname, '..');
const perfDir = path.join(root, 'target', 'perf');
const [scenario, threadsArg, durationArg, jmeterArg] = process.argv.slice(2);
const threads = Number(threadsArg);
const duration = Number(durationArg);
const arrivalRate = Number(process.env.ARRIVAL_RATE || 0);
const rampTime = Number(process.env.RAMP_TIME || 5);
const warmupSeconds = Number(process.env.LOAD_WARMUP_SECONDS || 3);
const startupWarmupSeconds = Number(process.env.STARTUP_WARMUP_SECONDS || 0);
// G3 诊断：允许显式提高并发上限以区分闭环线程数限制与服务端限制（默认保持历史上限）
const maxThreads = Number(process.env.MAX_THREADS || (scenario === 'S2' ? 100 : 200));
if (!/^S[1-4]$/.test(scenario || '') || !Number.isInteger(threads) || threads < 1 || threads > maxThreads
  || !Number.isInteger(duration) || duration < 1 || !Number.isFinite(arrivalRate) || arrivalRate < 0
  || !Number.isInteger(rampTime) || rampTime < 0 || !Number.isInteger(warmupSeconds) || warmupSeconds < 0
  || !Number.isInteger(startupWarmupSeconds) || startupWarmupSeconds < 0) {
  throw new Error('usage: node loadtest/run-scenario.cjs S1|S2|S3|S4 threads duration [apache-jmeter-directory]; S2 uses independent two-user driver pairs');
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
const purpose = process.env.PURPOSE || (scenario === 'S4' ? 'mixed' : 'acceptance');
const jmeter = path.resolve(jmeterArg || process.env.JMETER_HOME || 'target/tools/apache-jmeter-5.6.3');
const matchMode = process.env.MATCH_MODE || 'striped';
const loadedCapacity = Number(process.env.CLOADED || 0);
const targetDealRate = Number(process.env.S2_TARGET_DEAL_RATE || (loadedCapacity > 0 ? loadedCapacity * 0.8 : 0));
if (!Number.isFinite(loadedCapacity) || loadedCapacity < 0 || !Number.isFinite(targetDealRate) || targetDealRate < 0) {
  throw new Error('CLOADED and S2_TARGET_DEAL_RATE must be non-negative');
}
if (scenario === 'S2' && targetDealRate > 0 && Math.abs(arrivalRate - targetDealRate * 2) > 0.001) {
  throw new Error('S2 ARRIVAL_RATE must equal 2 * S2_TARGET_DEAL_RATE');
}
const jar = path.join(jmeter, 'bin', 'ApacheJMeter.jar');
if (!fs.existsSync(jar)) throw new Error(`JMeter not found: ${jar}`);
const jtl = path.join(perfDir, `${label}.jtl`);
fs.rmSync(jtl, { force: true });
const scenarioJmx = path.join(perfDir, `${label}.jmx`);
command(['node', 'loadtest/generate-jmx.cjs', scenarioJmx, path.join(perfDir, 'users.csv'), String(arrivalRate), String(threads), String(duration)], { env: { ...process.env, SCENARIO: scenario } });

function command(args, options = {}) {
  const result = spawnSync(args[0], args.slice(1), { cwd: root, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, ...options });
  if (result.status !== 0) throw new Error(result.stderr || result.stdout || `${args[0]} exit ${result.status}`);
  return result.stdout.trim();
}

function percentile(values, q) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.max(0, Math.ceil(sorted.length * q) - 1)];
}

function parseCsv(text) {
  const rows = [];
  let row = [];
  let value = '';
  let quoted = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === '"') {
      if (quoted && text[i + 1] === '"') {
        value += '"';
        i++;
      } else {
        quoted = !quoted;
      }
    } else if (ch === ',' && !quoted) {
      row.push(value);
      value = '';
    } else if ((ch === '\n' || ch === '\r') && !quoted) {
      if (ch === '\r' && text[i + 1] === '\n') i++;
      row.push(value);
      if (row.some((cell) => cell !== '')) rows.push(row);
      row = [];
      value = '';
    } else {
      value += ch;
    }
  }
  row.push(value);
  if (row.some((cell) => cell !== '')) rows.push(row);
  return rows;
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
  const percentile = async (name, tags) => {
    const measured = await metric(name, tags);
    return measured == null ? null : measured * 1000;
  };
  return {
    acceptSuccessCount: await value('match.accept.latency', [`mode:${matchMode}`, 'outcome:success']),
    acceptErrorCount: await value('match.accept.latency', [`mode:${matchMode}`, 'outcome:error']),
    acceptP50Ms: await percentile('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.5']),
    acceptP95Ms: await percentile('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.95']),
    acceptP99Ms: await percentile('match.accept.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptPureCount: await value('match.accept.pure.latency', [`mode:${matchMode}`, 'outcome:success']),
    acceptPureP50Ms: await percentile('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.5']),
    acceptPureP95Ms: await percentile('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.95']),
    acceptPureP99Ms: await percentile('match.accept.pure.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptValidateP99Ms: await percentile('match.accept.validate.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptAccountP99Ms: await percentile('match.accept.account.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    acceptDispatchP99Ms: await percentile('match.accept.dispatch.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    loopCount: await value('match.loop.latency', [`mode:${matchMode}`]),
    loopP99Ms: await percentile('match.loop.latency.percentile', [`mode:${matchMode}`, 'phi:0.99']),
    factSuccessCount: await value('deal.fact.commit.latency', [`mode:${matchMode}`, 'outcome:success']),
    factP99Ms: await percentile('deal.fact.commit.latency.percentile', [`mode:${matchMode}`, 'outcome:success', 'phi:0.99']),
    bookingBuyCount: await value('booking.lag', [`mode:${matchMode}`, 'side:buy']),
    bookingSellCount: await value('booking.lag', [`mode:${matchMode}`, 'side:sell']),
    bookingBuyP99Ms: await percentile('booking.lag.percentile', [`mode:${matchMode}`, 'side:buy', 'phi:0.99']),
    bookingSellP99Ms: await percentile('booking.lag.percentile', [`mode:${matchMode}`, 'side:sell', 'phi:0.99']),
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

function sleep(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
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
      // 口径修正（04 复核 §2.1）：这是含爬升/收尾的窗口平均完成率，不是饱和容量上限。
      // capacityDealsPerSecond 字段保留仅为兼容历史数据，解读一律用 windowCompletionRate。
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

let groups = {};
let metrics = null;
let metricsAfterLoad = null;
let metricsBefore = null;
let status = null;
let statusBefore = null;
let databaseAfterLoad = null;
let drain = null;
let reconcileText = null;
let capacity = null;
let activeSeconds = null;
let steadySeconds = null;
let requestTps = 0;
let dealTps = 0;
let hardLinesPassed = false;
let acceptanceResult = null;
let bookingStats = null;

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
  console.log(command([
    'java', '-Xms256m', '-Xmx1024m', '-jar', jar, '-n',
    '-t', scenarioJmx,
    '-l', jtl,
    '-Jjmeter.save.saveservice.output_format=csv',
    '-JSCENARIO=S' + scenario.slice(1),]));

  const csvRows = parseCsv(fs.readFileSync(jtl, 'utf8').trim());
  const headers = csvRows[0];
  const rows = csvRows.slice(1).map((cells) => {
    return Object.fromEntries(headers.map((header, index) => [header, cells[index]]));
  });
  for (const row of rows) {
    const group = groups[row.label] ||= { count: 0, success: 0, errors: 0, elapsed: [], codes: {} };
    group.count++;
    group.success += row.success === 'true' ? 1 : 0;
    group.errors += row.success === 'true' ? 0 : 1;
    group.elapsed.push(Number(row.elapsed));
    group.codes[row.responseMessage] = (group.codes[row.responseMessage] || 0) + 1;
  }
  for (const group of Object.values(groups)) {
    group.p50Ms = percentile(group.elapsed, 0.50);
    group.p95Ms = percentile(group.elapsed, 0.95);
    group.p99Ms = percentile(group.elapsed, 0.99);
    group.maxMs = Math.max(...group.elapsed);
    delete group.elapsed;
  }

  const orderGroup = groups['创建订单'];
  const setupGroup = groups['构造场景订单'];
  if (!orderGroup || !setupGroup) throw new Error('missing order or setup samples');
  const orderRows = rows.filter((row) => row.label === '创建订单');
  const firstStart = Math.min(...orderRows.map((row) => Number(row.timeStamp)));
  const lastEnd = Math.max(...orderRows.map((row) => Number(row.timeStamp) + Number(row.elapsed)));
  activeSeconds = (lastEnd - firstStart) / 1000;
  steadySeconds = (lastEnd - firstStart - rampTime * 1000) / 1000;
  if (steadySeconds <= 0) throw new Error('压测持续时间必须大于爬坡时间');
  requestTps = orderGroup.success / steadySeconds;
  metricsAfterLoad = await snapshot();
  databaseAfterLoad = databaseStatus();

  if (scenario === 'S2') await waitForS2Terminal();
  if (process.env.MEASURE_CAPACITY === '1') capacity = await measureLoadedCapacity(firstStart);
  // 对账前必须等事实、记账任务、Journal 队列与撮合队列全部排空，避免与异步记账争用数据库
  drain = await waitForFullDrain();
  status = drain.status;
  metrics = drain.metrics;
  dealTps = status.deals / steadySeconds;
  bookingStats = databaseBookingStats();
  reconcileText = command(['node', 'loadtest/perf-data.cjs', 'reconcile']);
  const reconcile = parseReconcile(reconcileText);

  const failures = [];
  if (status.pending_tasks !== 0) failures.push(`booking tasks did not drain: ${status.pending_tasks}`);
  if (Object.values(reconcile).some((count) => count !== 0)) failures.push(`reconciliation failed: ${JSON.stringify(reconcile)}`);
  if (setupGroup.errors !== 0) failures.push(`setup failures: ${JSON.stringify(setupGroup.codes)}`);
  if (scenario === 'S4') {
    const cancelGroup = groups['撤销订单'];
    if (!cancelGroup || cancelGroup.errors !== 0) failures.push(`cancel failures: ${JSON.stringify(cancelGroup?.codes || {})}`);
  }
  const unexpectedErrors = scenario === 'S2'
    ? orderGroup.errors - (orderGroup.codes['5001'] || 0)
    : orderGroup.errors;
  if (unexpectedErrors !== 0) failures.push(`order failures: ${JSON.stringify(orderGroup.codes)}`);
  if (orderGroup.success !== status.orders) failures.push(`accepted=${orderGroup.success} persisted=${status.orders}`);
  if (scenario === 'S1' && status.deals !== 0) failures.push(`S1 unexpectedly produced ${status.deals} deals`);
  if (scenario === 'S2' && status.terminal_orders !== status.orders) failures.push(`S2 left ${status.open_orders} open orders`);
  if (scenario === 'S2' && status.deals * 2 !== status.orders) failures.push(`S2 deals=${status.deals} orders=${status.orders}`);
  if (status.failed_tasks !== 0) failures.push(`failed booking tasks=${status.failed_tasks}`);
  if (status.cancel_residual !== 0) failures.push(`cancel residual=${status.cancel_residual}`);
  if (metrics.pendingBookings !== 0) failures.push(`pending bookings=${metrics.pendingBookings}`);
  if (metrics.dispatcherRunning !== 1) failures.push('dispatcher not running');
  if (metrics.dispatcherFailStopped !== 0) failures.push('dispatcher fail-stopped');
  if (metrics.dispatcherSuspended !== 0) failures.push('dispatcher suspended');
  if (metrics.acceptPureCount !== orderGroup.success) failures.push(`pure accept count=${metrics.acceptPureCount} samples=${orderGroup.success}`);
  if (status.deals > 0 && (metrics.bookingBuyCount !== status.deals || metrics.bookingSellCount !== status.deals)) {
    failures.push(`booking counts=${metrics.bookingBuyCount}/${metrics.bookingSellCount} deals=${status.deals}`);
  }

  const acceptanceTarget = scenario === 'S2' ? targetDealRate
    : matchMode === 'striped' && (scenario === 'S1' || scenario === 'S3') ? 1000 : null;
  const pacingTarget = scenario === 'S2' ? targetDealRate > 0 ? targetDealRate * 2 : arrivalRate : arrivalRate;
  const measuredRate = scenario === 'S2' ? dealTps : requestTps;
  const pureP99 = metricsAfterLoad?.acceptPureP99Ms;
  if (matchMode === 'striped' && (scenario === 'S1' || scenario === 'S3')
      && (typeof pureP99 !== 'number' || Number.isNaN(pureP99))) {
    failures.push('metrics missing acceptPureP99Ms (treated as invalid, not 0)');
  }
  const pureAcceptancePass = matchMode === 'striped' && (scenario === 'S1' || scenario === 'S3')
    ? measuredRate >= 1000 && typeof pureP99 === 'number' && pureP99 < 50 : null;
  const gaugeBookingP99Ms = Math.max(metrics.bookingBuyP99Ms ?? Infinity, metrics.bookingSellP99Ms ?? Infinity);
  const bookingP99Ms = bookingStats?.p99Ms ?? (Number.isFinite(gaugeBookingP99Ms) ? gaugeBookingP99Ms : null);
  const bookingPass = scenario === 'S2' && targetDealRate > 0
    ? measuredRate >= targetDealRate && bookingP99Ms != null && bookingP99Ms < 5000 : null;
  const acceptanceFailed = purpose === 'acceptance' && acceptanceTarget > 0 && measuredRate < acceptanceTarget
    || purpose === 'acceptance' && pureAcceptancePass === false
    || purpose === 'acceptance' && bookingPass === false;
  hardLinesPassed = failures.length === 0;
  acceptanceResult = {
    targetRate: acceptanceTarget || null,
    pacingTarget: pacingTarget || null,
    measuredRate,
    targetMet: acceptanceTarget > 0 ? measuredRate >= acceptanceTarget : null,
    pureAcceptancePass,
    bookingP99Ms: Number.isFinite(bookingP99Ms) ? bookingP99Ms : null,
    bookingPass,
  };
  const summary = {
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
    acceptance: acceptanceResult,
    hardLinesPassed,
    failure: failures.length ? failures.join('; ') : null,
  };
  fs.writeFileSync(path.join(perfDir, `${label}-summary.json`), JSON.stringify(summary, null, 2) + '\n');
  console.log(JSON.stringify(summary, null, 2));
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
    status ||= databaseStatus();
  } catch (statusError) {
    status = { error: statusError.message };
  }
  try {
    reconcileText ||= command(['node', 'loadtest/perf-data.cjs', 'reconcile']);
  } catch (reconcileError) {
    reconcileText = reconcileError.message;
  }
  fs.writeFileSync(path.join(perfDir, `${label}-summary.json`), JSON.stringify({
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
    reconcile: reconcileText,
    acceptance: acceptanceResult,
    hardLinesPassed,
    failure: error.message,
  }, null, 2) + '\n');
  console.error(error.stack);
  process.exitCode = 1;
});
