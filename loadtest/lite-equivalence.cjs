const fs = require('node:fs');
const path = require('node:path');

// H0 方案 B 等价性硬门槛（H规划§4.1）：与 JMeter 同机对照，窗口成交速率偏差 ≤5%、下单 p99 偏差 ≤20%。
// 用法：node loadtest/lite-equivalence.cjs <jmeterLabel> <liteLabel> [jmeterS2Label liteS2Label]
// 产物：target/perf/<jm>-vs-<lite>-equivalence.json；任一门槛不满足时退出码 1（不得用于定标）。

const perfDir = path.join(__dirname, '..', 'target', 'perf');
const [jmLabel, liteLabel, jmS2Label, liteS2Label] = process.argv.slice(2);
if (!jmLabel || !liteLabel) {
  throw new Error('usage: node loadtest/lite-equivalence.cjs <jmeterLabel> <liteLabel> [jmeterS2Label liteS2Label]');
}

function read(label) {
  return JSON.parse(fs.readFileSync(path.join(perfDir, `${label}-summary.json`), 'utf8'));
}

function deviation(lite, jmeter) {
  return (lite - jmeter) / jmeter;
}

function comparePair(jmSummary, liteSummary, rateKey, title) {
  if (jmSummary.scenario !== liteSummary.scenario) {
    throw new Error(`${title} 场景不一致: ${jmSummary.scenario} vs ${liteSummary.scenario}`);
  }
  if (jmSummary.threads !== liteSummary.threads || jmSummary.durationSeconds !== liteSummary.durationSeconds) {
    throw new Error(`${title} 线程/时长不一致，不构成同口径对照`);
  }
  const jmRate = Number(jmSummary[rateKey]);
  const liteRate = Number(liteSummary[rateKey]);
  const jmP99 = Number(jmSummary.groups['创建订单'].p99Ms);
  const liteP99 = Number(liteSummary.groups['创建订单'].p99Ms);
  const rateDeviation = deviation(liteRate, jmRate);
  const p99Deviation = deviation(liteP99, jmP99);
  const pass = Math.abs(rateDeviation) <= 0.05 && Math.abs(p99Deviation) <= 0.20;
  return {
    scenario: jmSummary.scenario,
    threads: jmSummary.threads,
    durationSeconds: jmSummary.durationSeconds,
    metric: rateKey,
    jmeter: { rate: jmRate, p99Ms: jmP99, label: jmSummary.label },
    lite: { rate: liteRate, p99Ms: liteP99, label: liteSummary.label },
    rateDeviation: Number(rateDeviation.toFixed(4)),
    p99Deviation: Number(p99Deviation.toFixed(4)),
    thresholds: { rateDeviationAbs: 0.05, p99DeviationAbs: 0.20 },
    pass,
  };
}

const results = [];
results.push(comparePair(read(jmLabel), read(liteLabel), 'requestTps', 'S3'));
if (jmS2Label && liteS2Label) {
  results.push(comparePair(read(jmS2Label), read(liteS2Label), 'dealTps', 'S2'));
}

const output = {
  generatedAt: new Date().toISOString(),
  note: '窗口成交速率偏差 ≤5%、下单 p99 偏差 ≤20% 才可用于 G4 定标（H规划§4.1）',
  pairs: results,
  pass: results.every((result) => result.pass),
};
const name = `${jmLabel}-vs-${liteLabel}${jmS2Label ? `-and-s2-${jmS2Label}-vs-${liteS2Label}` : ''}-equivalence.json`;
fs.writeFileSync(path.join(perfDir, name), JSON.stringify(output, null, 2) + '\n');
console.log(JSON.stringify(output, null, 2));
if (!output.pass) {
  console.error('等价性硬门槛未通过：不得使用 lite 驱动做上下限定标');
  process.exitCode = 1;
}
