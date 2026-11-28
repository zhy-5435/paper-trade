const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.resolve(__dirname, '..');
const perfDir = path.join(root, 'target', 'perf');
const [scenario, threadsArg, durationArg, jmeterArg] = process.argv.slice(2);
const threads = Number(threadsArg);
const duration = Number(durationArg);
if (!/^S[1-4]$/.test(scenario || '') || !Number.isInteger(threads) || threads < 1
  || (scenario === 'S2' && threads !== 1) || !Number.isFinite(duration) || duration < 1) {
  throw new Error('usage: node loadtest/run-scenario.cjs S1|S3|S4 threads duration [apache-jmeter-directory]; S2 uses 1 driver thread and 2 users');
}
const jmeter = path.resolve(jmeterArg || process.env.JMETER_HOME || 'target/tools/apache-jmeter-5.6.3');
const matchMode = process.env.MATCH_MODE || 'legacy';
const jar = path.join(jmeter, 'bin', 'ApacheJMeter.jar');
if (!fs.existsSync(jar)) throw new Error(`JMeter not found: ${jar}`);
const jtl = path.join(perfDir, `${scenario}.jtl`);
fs.rmSync(jtl, { force: true });
const scenarioJmx = path.join(perfDir, `${scenario}.jmx`);
const template = fs.readFileSync(path.join(perfDir, 'round-perf-m0.jmx'), 'utf8')
  .replaceAll('${THREADS}', String(threads))
  .replaceAll('${DURATION}', String(duration))
  .replace('<stringProp name="Argument.value">S1</stringProp>', `<stringProp name="Argument.value">${scenario}</stringProp>`);
fs.writeFileSync(scenarioJmx, template);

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

function parseCsvLine(line) {
  const values = [];
  let value = '';
  let quoted = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (ch === '"' && quoted && line[i + 1] === '"') {
      value += '"';
      i++;
    } else if (ch === '"') {
      quoted = !quoted;
    } else if (ch === ',' && !quoted) {
      values.push(value);
      value = '';
    } else {
      value += ch;
    }
  }
  values.push(value);
  return values;
}

let groups = {};
let metricsPromise = Promise.resolve(null);

async function metric(name, tags) {
  const query = new URLSearchParams(tags.map((tag) => ['tag', tag]));
  const response = await fetch(`http://localhost:8080/actuator/metrics/${name}?${query}`);
  if (!response.ok) {
    if (response.status === 404) return null;
    throw new Error(`${name}: HTTP ${response.status}`);
  }
  const body = await response.json();
  return body.measurements.find((item) => item.statistic === 'VALUE')?.value
    ?? body.measurements.find((item) => item.statistic === 'COUNT')?.value
    ?? null;
}

async function snapshot() {
  const value = async (name, tags) => await metric(name, tags) ?? 0;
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
    pendingBookings: await value('match.pending.bookings', []),
  };
}

function databaseStatus() {
  const text = command(['node', 'loadtest/perf-data.cjs', 'status']);
  const header = text.split('\n')[0].split('\t');
  const values = text.split('\n')[1].split('\t').map(Number);
  return Object.fromEntries(header.map((name, index) => [name, values[index]]));
}

async function main() {
  const result = command([
    'java', '-Xms256m', '-Xmx1024m', '-jar', jar, '-n',
    '-t', scenarioJmx,
    '-l', jtl,
    '-Jjmeter.save.saveservice.output_format=csv',
    `-JSCENARIO=${scenario}`,]);
  console.log(result);

  const lines = fs.readFileSync(jtl, 'utf8').trim().split('\n');
  const headers = parseCsvLine(lines[0]);
  const rows = lines.slice(1).filter(Boolean).map((line) => {
    const cells = parseCsvLine(line);
    return Object.fromEntries(headers.map((header, index) => [header, cells[index]]));
  });
  groups = {};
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
  }

  metricsPromise = snapshot();
  metricsPromise.catch(() => {});

  const deadline = Date.now() + 180000;
  let status;
  while (Date.now() < deadline) {
    status = databaseStatus();
    if (status.pending_tasks === 0) break;
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 500);
  }
  const drainError = status.pending_tasks === 0 ? null : new Error('booking tasks did not drain');
  const reconcile = command(['node', 'loadtest/perf-data.cjs', 'reconcile']);
  const reconcileFailure = reconcile.split('\n')
    .map((line) => line.match(/^([a-z_]+)=(\d+)$/))
    .find((match) => match && Number(match[2]) !== 0);
  const reconcileError = reconcileFailure
    ? new Error(`reconciliation failed: ${reconcileFailure[0]}`)
    : null;
  const metrics = await metricsPromise;
  metrics.pendingBookings = await metric('match.pending.bookings', []);
  const orderGroup = groups['创建订单'];
  const setupGroup = groups['构造场景订单'];
  if (!orderGroup || !setupGroup) throw new Error('missing order or setup samples');
  const summary = {
    scenario,
    matchMode,
    threads,
    durationSeconds: duration,
    requestTps: orderGroup.success / duration,
    dealTps: status.deals / duration,
    groups,
    metrics,
    database: status,
    reconcile,
    failure: drainError?.message ?? reconcileError?.message,
  };
  fs.writeFileSync(path.join(perfDir, `${scenario}-summary.json`), JSON.stringify(summary, null, 2) + '\n');
  if (drainError) throw drainError;
  if (reconcileError) throw reconcileError;
  if (setupGroup.errors !== 0) throw new Error(`setup failures: ${JSON.stringify(setupGroup.codes)}`);
  if (scenario === 'S4') {
    const cancelGroup = groups['撤销订单'];
    if (!cancelGroup || cancelGroup.errors !== 0) {
      throw new Error(`cancel failures: ${JSON.stringify(cancelGroup?.codes || {})}`);
    }
  }
  const unexpectedErrors = scenario === 'S2'
    ? orderGroup.errors - (orderGroup.codes['5001'] || 0)
    : orderGroup.errors;
  if (unexpectedErrors !== 0) {
    throw new Error(`order failures: count=${orderGroup.count} success=${orderGroup.success} errors=${orderGroup.errors} codes=${JSON.stringify(orderGroup.codes)}`);
  }
  if (orderGroup.success !== status.orders) throw new Error(`accepted=${orderGroup.success} persisted=${status.orders}`);
  if (scenario === 'S1' && status.deals !== 0) throw new Error(`S1 unexpectedly produced ${status.deals} deals`);
  if (scenario === 'S2' && status.terminal_orders !== status.orders) throw new Error(`S2 left ${status.open_orders} open orders`);
  if (status.failed_tasks !== 0) throw new Error(`failed booking tasks=${status.failed_tasks}`);
  if (metrics.pendingBookings !== 0) throw new Error(`pending bookings=${metrics.pendingBookings}`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch(async (error) => {
  const metrics = await metricsPromise.catch(() => null);
  if (metrics) {
    metrics.pendingBookings = await metric('match.pending.bookings', []).catch(() => metrics.pendingBookings);
  }
  let failedStatus = null;
  let failedReconcile = null;
  try {
    failedStatus = databaseStatus();
  } catch (statusError) {
    failedStatus = { error: statusError.message };
  }
  try {
    failedReconcile = command(['node', 'loadtest/perf-data.cjs', 'reconcile']);
  } catch (reconcileError) {
    failedReconcile = reconcileError.message;
  }
  const orderGroup = groups['创建订单'];
  fs.writeFileSync(path.join(perfDir, `${scenario}-summary.json`), JSON.stringify({
    scenario,
    matchMode,
    threads,
    durationSeconds: duration,
    requestTps: orderGroup?.success / duration || 0,
    dealTps: failedStatus?.deals / duration || 0,
    groups,
    metrics,
    database: failedStatus,
    reconcile: failedReconcile,
    failure: error.message,
  }, null, 2) + '\n');
  console.error(error.stack);
  process.exitCode = 1;
});
