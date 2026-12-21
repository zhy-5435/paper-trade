const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.resolve(__dirname, '..');
const perfDir = path.join(root, 'target', 'perf');
const userIdBase = 900000001n;
const datasetMeta = path.join(perfDir, 'dataset.meta');
// 用户数：P0/lite S3 默认 200；P2 开环每个 VU 需独立账户，用 USER_COUNT=3000 建库，
// setup 写入 dataset.meta，后续 reset/status/cleanup 自动沿用同一范围。
const userCount = (() => {
  const raw = process.env.USER_COUNT || (fs.existsSync(datasetMeta) ? fs.readFileSync(datasetMeta, 'utf8').trim() : '200');
  const n = Number(raw);
  if (!Number.isInteger(n) || n < 1 || n > 4500) throw new Error(`非法 USER_COUNT: ${raw}（1..4500）`);
  return n;
})();
const userIdMax = userIdBase + BigInt(userCount - 1);
const stocks = [
  { code: '600000', id: 1n, price: '10.00', ratio: '0.1000' },
  { code: '000001', id: 2n, price: '12.00', ratio: '0.1000' },
  { code: '300059', id: 3n, price: '15.00', ratio: '0.2000' },
  { code: '688981', id: 4n, price: '60.00', ratio: '0.2000' },
  { code: '000007', id: 5n, price: '5.00', ratio: '0.0500' },
  { code: '600901', id: 900001n, price: '10.00', ratio: '0.1000', temporary: true },
  { code: '600902', id: 900002n, price: '20.00', ratio: '0.1000', temporary: true },
  { code: '600903', id: 900003n, price: '30.00', ratio: '0.1000', temporary: true },
];

fs.mkdirSync(perfDir, { recursive: true });

function localPassword() {
  if (process.env.MYSQL_PASSWORD) return process.env.MYSQL_PASSWORD;
  const file = path.join(root, 'application-local.yml');
  const text = fs.readFileSync(file, 'utf8');
  const match = text.match(/^\s*password:\s*(.+?)\s*$/m);
  if (!match) throw new Error('application-local.yml 未配置 password');
  return match[1].replace(/^['"]|['"]$/g, '');
}

const optionFile = path.join(perfDir, 'mysql-client.cnf');
const escapedPassword = localPassword().replaceAll('\\', '\\\\').replaceAll('"', '\\"');
const mysqlHost = process.env.MYSQL_HOST || '127.0.0.1';
const mysqlPort = Number(process.env.MYSQL_PORT || 3306);
if (!Number.isInteger(mysqlPort) || mysqlPort < 1 || mysqlPort > 65535) {
  throw new Error('MYSQL_PORT must be an integer in 1..65535');
}
fs.writeFileSync(optionFile, `[client]\nuser=root\npassword="${escapedPassword}"\nhost=${mysqlHost}\nport=${mysqlPort}\nprotocol=tcp\ndefault-character-set=utf8mb4\n`, { mode: 0o600 });

function sql(text) {
  const result = spawnSync('mysql', [`--defaults-extra-file=${optionFile}`, '--batch', '--raw', '--skip-column-names', 'stock_sim'], {
    input: text,
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  if (result.status !== 0) {
    throw new Error(result.stderr || result.stdout || `mysql exit ${result.status}`);
  }
  return result.stdout.trim();
}

function chunks(values, size = 200) {
  const output = [];
  for (let i = 0; i < values.length; i += size) output.push(values.slice(i, i + size));
  return output;
}

function insertChunks(table, columns, values) {
  for (const chunk of chunks(values)) {
    try {
      sql(`INSERT IGNORE INTO ${table} (${columns.join(',')}) VALUES ${chunk.join(',')};`);
    } catch (error) {
      throw new Error(`${table} columns=${columns.length}: ${error.message}\n${chunk[0]}`);
    }
  }
}

function seedFlows() {
  const fund = [];
  const positions = [];
  const positionFlows = [];
  for (let i = 0; i < userCount; i++) {
    const userId = userIdBase + BigInt(i);
    const accountId = 910000001n + BigInt(i);
    const flowId = 930000001n + BigInt(i);
    fund.push(`(${flowId},'RPSEEDF${String(i + 1).padStart(6, '0')}',${userId},${accountId},1,1000000000.00,0.00,0.00,1000000000.00,0.00,0.00,4,NULL,'RP-M0 loadtest seed',NOW(3))`);
    for (let j = 0; j < stocks.length; j++) {
      const stock = stocks[j];
      const positionId = 940000001n + BigInt(i * stocks.length + j);
      const cost = (BigInt(Math.round(Number(stock.price) * 100)) * 10000n).toString();
      positions.push(`(${positionId},${userId},'${stock.code}',1000000,0,0,NULL,${cost}.00,${stock.price},NULL,0.00,0.00,0.0000,0,NOW(3),NOW(3),0)`);
      const positionFlowId = 950000001n + BigInt(i * stocks.length + j);
      positionFlows.push(`(${positionFlowId},'RPSEEDP${String(i * stocks.length + j + 1).padStart(7, '0')}',${userId},'${stock.code}',3,1000000,0,NULL,0,1000000,0,0,0.00,${cost}.00,'RP-M0-SEED',NOW(3))`);
    }
  }
  insertChunks('fund_flow', ['id', 'flow_no', 'user_id', 'account_id', 'flow_type', 'change_balance', 'change_frozen', 'balance_before', 'balance_after', 'frozen_before', 'frozen_after', 'biz_type', 'biz_no', 'remark', 'create_time'], fund);
  insertChunks('user_position', ['id', 'user_id', 'stock_code', 'total_qty', 'frozen_qty', 'today_buy_qty', 'today_buy_date', 'cost_amount', 'avg_cost_price', 'latest_price', 'market_value', 'floating_pnl', 'pnl_ratio', 'version', 'create_time', 'update_time', 'deleted'], positions);
  insertChunks('position_flow', ['id', 'flow_no', 'user_id', 'stock_code', 'change_type', 'change_qty', 'change_frozen', 'deal_price', 'total_qty_before', 'total_qty_after', 'frozen_qty_before', 'frozen_qty_after', 'cost_before', 'cost_after', 'biz_no', 'create_time'], positionFlows);
}

function resetTransactions() {
  sql(`
    DELETE FROM reconcile_diff WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM order_status_log WHERE order_no IN (SELECT order_no FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax});
    DELETE FROM deal_order_daily WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM fund_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM position_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM deal_booking_task WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM deal_record WHERE buyer_user_id BETWEEN ${userIdBase} AND ${userIdMax} OR seller_user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    DELETE FROM sys_operation_log WHERE operator_id BETWEEN ${userIdBase} AND ${userIdMax};
    UPDATE user_account SET balance=1000000000.00,frozen_amount=0.00,total_asset=1000000000.00,version=0 WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
    UPDATE user_position p JOIN stock_info s ON s.stock_code=p.stock_code SET p.total_qty=1000000,p.frozen_qty=0,p.today_buy_qty=0,p.today_buy_date=NULL,p.cost_amount=ROUND(s.issue_price*1000000,2),p.avg_cost_price=s.issue_price,p.latest_price=NULL,p.market_value=0.00,p.floating_pnl=0.00,p.pnl_ratio=0.0000,p.version=0 WHERE p.user_id BETWEEN ${userIdBase} AND ${userIdMax};
    UPDATE stock_quote q JOIN stock_info s ON s.stock_code=q.stock_code
    SET q.pre_close_price=s.issue_price,q.open_price=NULL,q.latest_price=s.issue_price,q.high_price=NULL,q.low_price=NULL,
        q.limit_up_price=ROUND(s.issue_price*(1+s.price_limit_ratio),2),q.limit_down_price=ROUND(s.issue_price*(1-s.price_limit_ratio),2),
        q.total_volume=0,q.total_amount=0.00,q.change_ratio=0.0000,q.quote_time=NOW(3),q.version=0
    WHERE q.stock_code IN (${stocks.map((s) => `'${s.code}'`).join(',')});
  `);
  seedFlows();
}

function snapshotOriginals() {
  const quoteFile = path.join(perfDir, 'quotes-before.tsv');
  if (!fs.existsSync(quoteFile)) {
    const rows = sql(`SELECT id,stock_code,DATE_FORMAT(trade_date,'%Y-%m-%d'),COALESCE(pre_close_price,'NULL'),COALESCE(open_price,'NULL'),latest_price,COALESCE(high_price,'NULL'),COALESCE(low_price,'NULL'),limit_up_price,limit_down_price,total_volume,total_amount,change_ratio,DATE_FORMAT(quote_time,'%Y-%m-%d %H:%i:%s.%f'),version,DATE_FORMAT(create_time,'%Y-%m-%d %H:%i:%s.%f'),DATE_FORMAT(update_time,'%Y-%m-%d %H:%i:%s.%f') FROM stock_quote WHERE stock_code IN ('600000','000001','300059','688981','000007');`);
    fs.writeFileSync(quoteFile, rows);
  }
  const adminFile = path.join(perfDir, 'admin-before.tsv');
  if (!fs.existsSync(adminFile)) {
    fs.writeFileSync(adminFile, sql(`SELECT id,COALESCE(DATE_FORMAT(last_login_time,'%Y-%m-%d %H:%i:%s.%f'),'NULL'),version,DATE_FORMAT(create_time,'%Y-%m-%d %H:%i:%s.%f'),DATE_FORMAT(update_time,'%Y-%m-%d %H:%i:%s.%f') FROM sys_user WHERE id=1;`));
  }
  const auditFile = path.join(perfDir, 'audit-before.txt');
  if (!fs.existsSync(auditFile)) fs.writeFileSync(auditFile, sql('SELECT COALESCE(MAX(id),0) FROM sys_operation_log;'));
}

function restoreOriginals() {
  const val = (v) => v === 'NULL' ? 'NULL' : `'${v.replaceAll("'", "''")}'`;
  const quoteFile = path.join(perfDir, 'quotes-before.tsv');
  if (fs.existsSync(quoteFile)) {
    const quotes = fs.readFileSync(quoteFile, 'utf8').trim();
    for (const line of quotes.split('\n').filter(Boolean)) {
      const q = line.split('\t');
      sql(`UPDATE stock_quote SET id=${q[0]},stock_code=${val(q[1])},trade_date=${val(q[2])},pre_close_price=${q[3] === 'NULL' ? 'NULL' : q[3]},open_price=${q[4] === 'NULL' ? 'NULL' : q[4]},latest_price=${q[5]},high_price=${q[6] === 'NULL' ? 'NULL' : q[6]},low_price=${q[7] === 'NULL' ? 'NULL' : q[7]},limit_up_price=${q[8]},limit_down_price=${q[9]},total_volume=${q[10]},total_amount=${q[11]},change_ratio=${q[12]},quote_time=${val(q[13])},version=${q[14]},create_time=${val(q[15])},update_time=${val(q[16])} WHERE stock_code=${val(q[1])};`);
    }
  }
  const adminFile = path.join(perfDir, 'admin-before.tsv');
  const auditFile = path.join(perfDir, 'audit-before.txt');
  if (fs.existsSync(adminFile)) {
    const admin = fs.readFileSync(adminFile, 'utf8').trim().split('\t');
    const audit = fs.existsSync(auditFile) ? fs.readFileSync(auditFile, 'utf8').trim() : null;
    sql(`UPDATE sys_user SET last_login_time=${admin[1] === 'NULL' ? 'NULL' : val(admin[1])},version=${admin[2]},create_time=${val(admin[3])},update_time=${val(admin[4])} WHERE id=${admin[0]};`);
    if (audit !== null) sql(`DELETE FROM sys_operation_log WHERE id>${audit};`);
  }
}

function assertIsolated() {
  const occupied = Number(sql(`SELECT
    (SELECT COUNT(*) FROM sys_user WHERE id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM user_account WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM user_position WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM fund_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM position_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM deal_booking_task WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax})
    + (SELECT COUNT(*) FROM stock_info WHERE stock_code IN ('600901','600902','600903'))
    + (SELECT COUNT(*) FROM stock_quote WHERE stock_code IN ('600901','600902','600903'));`));
  if (occupied !== 0) throw new Error(`压测保留 ID/股票码已存在 ${occupied} 行，拒绝重置或覆盖`);
}

function setup() {
  assertIsolated();
  const hash = sql("SELECT password FROM sys_user WHERE username='user01' LIMIT 1;");
  if (!hash.startsWith('$2')) throw new Error('未找到种子用户密码哈希');
  snapshotOriginals();
  resetTransactions();
  const users = [];
  const accounts = [];
  for (let i = 0; i < userCount; i++) {
    const n = i + 1;
    const userId = userIdBase + BigInt(i);
    const accountId = 910000001n + BigInt(i);
    users.push(`(${userId},'rp_u${String(n).padStart(3, '0')}','${hash}','RP压测用户${n}',1,1,NOW(3),0,NOW(3),NOW(3),0)`);
    accounts.push(`(${accountId},${userId},'RP-A-${String(n).padStart(6, '0')}','CNY',0.00,0.00,0.00,1,0,NOW(3),NOW(3),0)`);
  }
  insertChunks('sys_user', ['id', 'username', 'password', 'nickname', 'role', 'status', 'last_login_time', 'version', 'create_time', 'update_time', 'deleted'], users);
  insertChunks('user_account', ['id', 'user_id', 'account_no', 'currency', 'balance', 'frozen_amount', 'total_asset', 'status', 'version', 'create_time', 'update_time', 'deleted'], accounts);
  for (const stock of stocks.filter((s) => s.temporary)) {
    sql(`INSERT IGNORE INTO stock_info (id,stock_code,stock_name,market,board_type,issue_price,price_limit_ratio,lot_size,status,list_date) VALUES (${stock.id},'${stock.code}','RP压测${stock.code}',1,1,${stock.price},${stock.ratio},100,1,CURDATE());
         INSERT IGNORE INTO stock_quote (id,stock_code,trade_date,pre_close_price,latest_price,limit_up_price,limit_down_price,quote_time) SELECT id,stock_code,CURDATE(),issue_price,issue_price,ROUND(issue_price*(1+price_limit_ratio),2),ROUND(issue_price*(1-price_limit_ratio),2),NOW(3) FROM stock_info WHERE stock_code='${stock.code}';`);
  }
  sql(`UPDATE user_account SET balance=1000000000.00,total_asset=1000000000.00 WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};`);
  seedFlows();
  fs.writeFileSync(datasetMeta, String(userCount));
  console.log(`setup users=${userCount} stocks=${stocks.length}`);
}

async function login(username, password) {
  const response = await fetch('http://localhost:8080/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  });
  const result = await response.json();
  if (result.code !== 0) throw new Error(`${username} login failed: ${result.message}`);
  return result.data.token;
}

async function tokens() {
  const rows = new Array(userCount);
  let next = 0;
  async function worker() {
    for (;;) {
      const i = next++;
      if (i >= userCount) return;
      const userId = userIdBase + BigInt(i);
      const username = `rp_u${String(i + 1).padStart(3, '0')}`;
      rows[i] = `${username},${await login(username, '123456')},${userId}`;
    }
  }
  await Promise.all(Array.from({ length: Math.min(16, userCount) }, worker));
  fs.writeFileSync(path.join(perfDir, 'users.csv'), ['USERNAME,TOKEN,USER_ID', ...rows].join('\n') + '\n');
  fs.writeFileSync(path.join(perfDir, 'admin.token'), await login('admin', 'admin123'));
  console.log(`tokens users=${userCount}`);
}

function probe() {
  const dealCount = Number(process.env.PROBE_DEALS || 2000);
  if (!Number.isInteger(dealCount) || dealCount < 1) throw new Error('PROBE_DEALS 必须为正整数');
  const pending = Number(sql(`SELECT COUNT(*) FROM deal_booking_task WHERE status=1 AND user_id BETWEEN ${userIdBase} AND ${userIdMax};`));
  if (pending !== 0) throw new Error(`仍有 ${pending} 条待记账任务，请先等待或检查`);
  const [maxSeq, tradeDate] = sql('SELECT COALESCE(MAX(deal_seq),0) FROM deal_record; SELECT trade_date FROM stock_quote WHERE stock_code=\'600000\';').split('\n');
  const orders = [];
  const deals = [];
  const tasks = [];
  for (let n = 1; n <= dealCount; n++) {
    const buyer = userIdBase + BigInt((n - 1) % userCount);
    const seller = userIdBase + BigInt(n % userCount);
    const buyOrder = `RPB${String(n).padStart(7, '0')}`;
    const sellOrder = `RPS${String(n).padStart(7, '0')}`;
    const dealNo = `RPP${String(n).padStart(7, '0')}`;
    const buyId = 960000001n + BigInt((n - 1) * 2);
    const sellId = buyId + 1n;
    const dealId = 970000001n + BigInt(n - 1);
    orders.push(`(${buyId},'${buyOrder}',${buyer},'RP-M0-PROBE-B${n}','${tradeDate}','600000',1,1,9.0000,100,0,0.00,905.00,0,0.00,1,CONCAT('${tradeDate}',' 15:00:00'),NULL,1,0,NOW(3),NOW(3),0)`);
    orders.push(`(${sellId},'${sellOrder}',${seller},'RP-M0-PROBE-S${n}','${tradeDate}','600000',2,1,9.0000,100,0,0.00,0.00,100,0.00,1,CONCAT('${tradeDate}',' 15:00:00'),NULL,1,0,NOW(3),NOW(3),0)`);
    deals.push(`(${dealId},'${dealNo}','600000',9.0000,100,900.00,'${buyOrder}','${sellOrder}',${buyer},${seller},${BigInt(maxSeq) + BigInt(n)},NOW(3))`);
    tasks.push(`(${980000001n + BigInt((n - 1) * 2)},'${dealNo}',1,'${buyOrder}',${buyer},1,0,NULL,NULL,NOW(3),NOW(3))`);
    tasks.push(`(${980000002n + BigInt((n - 1) * 2)},'${dealNo}',2,'${sellOrder}',${seller},1,0,NULL,NULL,NOW(3),NOW(3))`);
  }
  insertChunks('trade_order', ['id', 'order_no', 'user_id', 'request_id', 'trade_date', 'stock_code', 'direction', 'order_type', 'entrust_price', 'entrust_qty', 'matched_qty', 'matched_amount', 'frozen_amount', 'frozen_qty', 'fee_amount', 'status', 'expire_time', 'reject_reason', 'source', 'version', 'create_time', 'update_time', 'deleted'], orders);
  insertChunks('deal_record', ['id', 'deal_no', 'stock_code', 'deal_price', 'deal_qty', 'deal_amount', 'buyer_order_no', 'seller_order_no', 'buyer_user_id', 'seller_user_id', 'deal_seq', 'deal_time'], deals);
  insertChunks('deal_booking_task', ['id', 'deal_no', 'side', 'order_no', 'user_id', 'status', 'attempt_count', 'last_error', 'last_attempt_time', 'create_time', 'update_time'], tasks);
  const fundFreeze = [];
  const positionFreeze = [];
  for (let i = 0; i < userCount; i++) {
    const userId = userIdBase + BigInt(i);
    const accountId = 910000001n + BigInt(i);
    const buys = Math.floor((dealCount - 1 - i) / userCount) + 1;
    const sells = Math.floor((dealCount - i - 1) / userCount) + 1;
    const frozen = buys * 905;
    fundFreeze.push(`(${990000001n + BigInt(i)},'RPPROBEF${String(i + 1).padStart(6, '0')}',${userId},${accountId},3,0.00,${frozen}.00,1000000000.00,1000000000.00,0.00,${frozen}.00,1,NULL,'RP-M0 probe freeze',NOW(3))`);
    positionFreeze.push(`(${991000001n + BigInt(i)},'RPPROBEP${String(i + 1).padStart(6, '0')}',${userId},'600000',4,0,${sells * 100},NULL,1000000,1000000,0,${sells * 100},10000000.00,10000000.00,NULL,NOW(3))`);
  }
  insertChunks('fund_flow', ['id', 'flow_no', 'user_id', 'account_id', 'flow_type', 'change_balance', 'change_frozen', 'balance_before', 'balance_after', 'frozen_before', 'frozen_after', 'biz_type', 'biz_no', 'remark', 'create_time'], fundFreeze);
  insertChunks('position_flow', ['id', 'flow_no', 'user_id', 'stock_code', 'change_type', 'change_qty', 'change_frozen', 'deal_price', 'total_qty_before', 'total_qty_after', 'frozen_qty_before', 'frozen_qty_after', 'cost_before', 'cost_after', 'biz_no', 'create_time'], positionFreeze);
  sql(`UPDATE user_account a JOIN (
         SELECT user_id,SUM(change_frozen) total FROM fund_flow WHERE flow_no LIKE 'RPPROBEF%' GROUP BY user_id
       ) freeze ON freeze.user_id=a.user_id
       SET a.frozen_amount=a.frozen_amount+freeze.total WHERE a.user_id BETWEEN ${userIdBase} AND ${userIdMax};
       UPDATE user_position p JOIN (
         SELECT user_id,SUM(sell_qty*100) total FROM (
           SELECT seller_user_id user_id,COUNT(*) sell_qty FROM deal_record WHERE deal_no LIKE 'RPP%' GROUP BY seller_user_id
         ) x GROUP BY user_id
       ) freeze ON freeze.user_id=p.user_id SET p.frozen_qty=p.frozen_qty+freeze.total WHERE p.user_id BETWEEN ${userIdBase} AND ${userIdMax} AND p.stock_code='600000';
       UPDATE stock_quote SET total_volume=total_volume+${dealCount * 100},total_amount=total_amount+${dealCount * 900}.00 WHERE stock_code='600000';`);
  console.log(`probe deals=${dealCount} tasks=${dealCount * 2}`);
}

async function postAdmin(endpoint) {
  const token = fs.readFileSync(path.join(perfDir, 'admin.token'), 'utf8').trim();
  const response = await fetch(`http://localhost:8080/api/admin/mq/test${endpoint}`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
  });
  const result = await response.json();
  if (result.code !== 0) throw new Error(`${endpoint}: ${result.message}`);
}

async function startProbe() {
  const started = Date.now();
  fs.writeFileSync(path.join(perfDir, 'probe-start.txt'), String(started));
  await postAdmin('/compensate');
  console.log(`probe started=${new Date(started).toISOString()}`);
}

async function waitProbe() {
  const started = Number(fs.readFileSync(path.join(perfDir, 'probe-start.txt'), 'utf8'));
  const deadline = Date.now() + 180000;
  while (Date.now() < deadline) {
    const pending = Number(sql(`SELECT COUNT(*) FROM deal_booking_task WHERE status=1 AND user_id BETWEEN ${userIdBase} AND ${userIdMax};`));
    if (pending === 0) {
      const elapsed = (Date.now() - started) / 1000;
      const deals = Number(sql(`SELECT COUNT(*) FROM deal_record WHERE deal_no LIKE 'RPP%' AND buyer_user_id BETWEEN ${userIdBase} AND ${userIdMax};`));
      const capacity = deals / elapsed;
      const result = { deals, elapsedSeconds: elapsed, capacityDealsPerSecond: capacity, finishedAt: new Date().toISOString() };
      fs.writeFileSync(path.join(perfDir, 'probe-result.json'), JSON.stringify(result, null, 2));
      console.log(JSON.stringify(result));
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error('等待记账容量探针超时');
}

function status() {
  const values = sql(`SELECT
    (SELECT COUNT(*) FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS orders,
    (SELECT COUNT(*) FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax} AND status=1) AS open_orders,
    (SELECT COUNT(*) FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax} AND status IN (2,3,4)) AS terminal_orders,
    (SELECT COUNT(*) FROM deal_record WHERE buyer_user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS deals,
    (SELECT COUNT(*) FROM deal_booking_task WHERE status=1 AND user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS pending_tasks,
    (SELECT COUNT(*) FROM deal_booking_task WHERE status=2 AND user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS booked_tasks,
    (SELECT COUNT(*) FROM deal_booking_task WHERE status=3 AND user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS failed_tasks,
    (SELECT COUNT(*) FROM trade_order WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax} AND status=5 AND (frozen_amount<>0 OR frozen_qty<>0)) AS cancel_residual,
    (SELECT COALESCE(SUM(attempt_count),0) FROM deal_booking_task WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS booking_attempts,
    (SELECT COALESCE(MAX(attempt_count),0) FROM deal_booking_task WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax}) AS max_booking_attempts;`);
  console.log(['orders', 'open_orders', 'terminal_orders', 'deals', 'pending_tasks', 'booked_tasks', 'failed_tasks', 'cancel_residual', 'booking_attempts', 'max_booking_attempts'].join('\t'));
  console.log(values);
}

function bookingLags() {
  // 可选参数：ISO 时间戳，只统计该时刻之后产生的成交（计量窗口口径）；缺省为全量。
  const since = process.argv[3];
  let filter = '';
  if (since) {
    const d = new Date(since);
    const pad = (n) => String(n).padStart(2, '0');
    const local = `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
    filter = ` AND d.deal_time >= '${local}'`;
  }
  const rows = sql(`SELECT t.side,TIMESTAMPDIFF(MICROSECOND,d.deal_time,t.update_time)/1000.0
    FROM deal_booking_task t JOIN deal_record d ON d.deal_no=t.deal_no
    WHERE t.status=2 AND t.user_id BETWEEN ${userIdBase} AND ${userIdMax}${filter};`);
  console.log(rows);
}

function reconcile() {
  // 对账必须在事实、记账任务与撮合队列完全排空后执行。
  // 买方/卖方 UNION ALL 聚合只扫描一次，写入临时表供成交量与超撮两项复用；
  // 全部查询限制在压测用户范围内，避免全表业务数据参与。
  const text = sql(`
    CREATE TEMPORARY TABLE rp_record_qty (order_no VARCHAR(64) PRIMARY KEY, record_qty BIGINT NOT NULL) ENGINE=MEMORY
      SELECT order_no, SUM(deal_qty) record_qty FROM (
        SELECT buyer_order_no AS order_no, deal_qty FROM deal_record
          WHERE buyer_user_id BETWEEN ${userIdBase} AND ${userIdMax}
        UNION ALL
        SELECT seller_order_no AS order_no, deal_qty FROM deal_record
          WHERE seller_user_id BETWEEN ${userIdBase} AND ${userIdMax}
      ) x GROUP BY order_no;

    SELECT '@@fund';
    SELECT a.user_id,a.balance,COALESCE(SUM(f.change_balance),0) flow_balance,a.frozen_amount,COALESCE(SUM(f.change_frozen),0) flow_frozen
      FROM user_account a LEFT JOIN fund_flow f ON f.user_id=a.user_id
      WHERE a.user_id BETWEEN ${userIdBase} AND ${userIdMax}
      GROUP BY a.user_id,a.balance,a.frozen_amount
      HAVING a.balance<>flow_balance OR a.frozen_amount<>flow_frozen;

    SELECT '@@position';
    SELECT p.user_id,p.stock_code,p.total_qty,COALESCE(SUM(f.change_qty),0) flow_qty,p.frozen_qty,COALESCE(SUM(f.change_frozen),0) flow_frozen
      FROM user_position p LEFT JOIN position_flow f ON f.user_id=p.user_id AND f.stock_code=p.stock_code
      WHERE p.user_id BETWEEN ${userIdBase} AND ${userIdMax}
      GROUP BY p.user_id,p.stock_code,p.total_qty,p.frozen_qty
      HAVING p.total_qty<>flow_qty OR p.frozen_qty<>flow_frozen;

    SELECT '@@order_daily';
    SELECT o.order_no,o.matched_qty,COALESCE(SUM(d.deal_qty),0) daily_qty,o.matched_amount,
           COALESCE(SUM(d.deal_amount),0) daily_amount,o.fee_amount,COALESCE(SUM(d.fee_amount),0) daily_fee
      FROM trade_order o LEFT JOIN deal_order_daily d ON d.user_id=o.user_id AND d.order_no=o.order_no
      WHERE o.user_id BETWEEN ${userIdBase} AND ${userIdMax}
      GROUP BY o.order_no,o.matched_qty,o.matched_amount,o.fee_amount
      HAVING o.matched_qty<>daily_qty OR o.matched_amount<>daily_amount OR o.fee_amount<>daily_fee;

    SELECT '@@deal_authority';
    SELECT o.order_no,COALESCE(r.record_qty,0) record_qty,COALESCE(SUM(d.deal_qty),0) daily_qty
      FROM trade_order o
      LEFT JOIN rp_record_qty r ON r.order_no=o.order_no
      LEFT JOIN deal_order_daily d ON d.user_id=o.user_id AND d.order_no=o.order_no
      WHERE o.user_id BETWEEN ${userIdBase} AND ${userIdMax}
      GROUP BY o.order_no,r.record_qty
      HAVING record_qty<>daily_qty;

    SELECT '@@overfill';
    SELECT o.order_no,o.entrust_qty,r.record_qty
      FROM trade_order o JOIN rp_record_qty r ON r.order_no=o.order_no
      WHERE o.user_id BETWEEN ${userIdBase} AND ${userIdMax} AND r.record_qty>o.entrust_qty;
  `);
  const sections = {};
  let current = null;
  for (const line of text.split('\n')) {
    if (!line) continue;
    if (line.startsWith('@@')) {
      current = line.slice(2);
      sections[current] = [];
      continue;
    }
    if (current) sections[current].push(line);
  }
  const output = [];
  for (const name of ['fund', 'position', 'order_daily', 'deal_authority', 'overfill']) {
    const rows = sections[name] || [];
    output.push(`${name}=${rows.length}`);
    output.push(...rows);
  }
  const result = output.join('\n');
  fs.writeFileSync(path.join(perfDir, 'reconcile.txt'), result + '\n');
  console.log(result);
}

function cleanup() {
  resetTransactions();
  sql(`DELETE FROM fund_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
       DELETE FROM position_flow WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
       DELETE FROM user_position WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
       DELETE FROM user_account WHERE user_id BETWEEN ${userIdBase} AND ${userIdMax};
       DELETE FROM sys_user WHERE id BETWEEN ${userIdBase} AND ${userIdMax} AND username LIKE 'rp\\_u%';
       DELETE FROM stock_quote WHERE stock_code IN ('600901','600902','600903');
       DELETE FROM stock_info WHERE stock_code IN ('600901','600902','600903') AND stock_name LIKE 'RP压测%';`);
  restoreOriginals();
  fs.rmSync(path.join(perfDir, 'users.csv'), { force: true });
  fs.rmSync(path.join(perfDir, 'admin.token'), { force: true });
  fs.rmSync(datasetMeta, { force: true });
  console.log('cleanup complete');
}

const commands = { setup, reset: resetTransactions, tokens, probe, 'probe-start': startProbe, 'probe-wait': waitProbe, status, 'booking-lags': bookingLags, reconcile, cleanup };
const command = process.argv[2];
if (!commands[command]) throw new Error(`usage: node loadtest/perf-data.cjs ${Object.keys(commands).join('|')}`);
Promise.resolve(commands[command]()).catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
