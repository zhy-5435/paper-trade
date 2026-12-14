const fs = require('node:fs');

const output = process.argv[2] || 'target/perf/round-perf-m0.jmx';
const esc = (value) => String(value)
  .replaceAll('&', '&amp;')
  .replaceAll('<', '&lt;')
  .replaceAll('>', '&gt;')
  .replaceAll('"', '&quot;');

const usersFile = process.argv[3] || 'target/perf/users.csv';
const scenario = process.env.SCENARIO || 'S1';
if (!/^S[1-4]$/.test(scenario)) throw new Error('invalid SCENARIO');
const arrivalRate = Number(process.argv[4] || process.env.ARRIVAL_RATE || 0);
const rampTime = Number(process.env.RAMP_TIME || 5);
const threads = Number(process.argv[5] || 200);
const duration = Number(process.argv[6] || 60);
if (!Number.isFinite(arrivalRate) || arrivalRate < 0 || !Number.isInteger(rampTime) || rampTime < 0
  || !Number.isInteger(threads) || threads < 1 || !Number.isInteger(duration) || duration < 1) {
  throw new Error('invalid ARRIVAL_RATE, RAMP_TIME, threads or duration');
}
if (scenario === 'S2' && arrivalRate <= 0) throw new Error('S2 requires a positive ARRIVAL_RATE');
const s2Loops = Math.max(1, Math.floor(arrivalRate * duration / (2 * threads)));
const users = fs.readFileSync(usersFile, 'utf8').trim().split(/\r?\n/).slice(1)
  .map((line) => line.split(','));
if (!users.length || users.some((row) => row.length !== 3)) {
  throw new Error(`invalid users file: ${usersFile}`);
}
const userVariables = users.flatMap(([username, token, userId], index) => {
  const number = index + 1;
  return [
    ['USERNAME', username],
    ['TOKEN', token],
    ['USER_ID', userId],
  ].map(([name, value]) => `<elementProp name="${name}_${number}" elementType="Argument"><stringProp name="Argument.value">${esc(value)}</stringProp><stringProp name="Argument.name">${name}_${number}</stringProp></elementProp>`);
}).join('\n');

const sampler = (name, path, body = '') => `
    <HTTPSamplerProxy guiclass="HttpTestSampleGui" testclass="HTTPSamplerProxy" testname="${name}" enabled="true">
      <elementProp name="HTTPsampler.Arguments" elementType="Arguments">
        <collectionProp name="Arguments.arguments">
          ${body ? `<elementProp name="" elementType="HTTPArgument"><boolProp name="HTTPArgument.always_encode">false</boolProp><stringProp name="Argument.name"></stringProp><stringProp name="Argument.value">${esc(body)}</stringProp><stringProp name="Argument.metadata">=</stringProp></elementProp>` : ''}
        </collectionProp>
      </elementProp>
      <stringProp name="HTTPSampler.domain">127.0.0.1</stringProp>
      <stringProp name="HTTPSampler.port">8080</stringProp>
      <stringProp name="HTTPSampler.protocol">http</stringProp>
      <stringProp name="HTTPSampler.contentEncoding">UTF-8</stringProp>
      <stringProp name="HTTPSampler.path">${path}</stringProp>
      <stringProp name="HTTPSampler.method">POST</stringProp>
      <boolProp name="HTTPSampler.follow_redirects">true</boolProp>
      <boolProp name="HTTPSampler.use_keepalive">true</boolProp>
      <boolProp name="HTTPSampler.postBodyRaw">${body ? 'true' : 'false'}</boolProp>
      <stringProp name="HTTPSampler.connect_timeout">5000</stringProp>
      <stringProp name="HTTPSampler.response_timeout">30000</stringProp>
    </HTTPSamplerProxy>`;

const headerManager = `    <HeaderManager guiclass="HeaderPanel" testclass="HeaderManager" testname="请求头" enabled="true">
      <collectionProp name="HeaderManager.headers">
        <elementProp name="" elementType="Header"><stringProp name="Header.name">Content-Type</stringProp><stringProp name="Header.value">application/json</stringProp></elementProp>
        <elementProp name="" elementType="Header"><stringProp name="Header.name">Authorization</stringProp><stringProp name="Header.value">Bearer \${TOKEN}</stringProp></elementProp>
      </collectionProp>
    </HeaderManager>`;

const orderSetup = `
    <JSR223Sampler guiclass="TestBeanGUI" testclass="JSR223Sampler" testname="构造场景订单" enabled="true">
      <stringProp name="scriptLanguage">groovy</stringProp>
      <stringProp name="script"><![CDATA[
def scenario = vars.get('SCENARIO')
def seq = (vars.get('SEQ') ?: '0') as int + 1
vars.put('SEQ', seq.toString())
def driverNo = ctx.getThreadNum() + 1
// G3 提高并发：线程数可超过压测用户数，按用户数取模复用（requestId 含 driverNo 保证幂等键唯一）
def userCount = (vars.get('USERS') ?: '200') as int
def userNo = ((driverNo - 1) % userCount) + 1
def requestId = null
if (scenario == 'S2') {
  def pairSeq = (vars.get('S2_PAIR_SEQ') ?: '0') as int
  def pendingSide = vars.get('S2_PENDING_SIDE') ?: 'buy'
  requestId = vars.get('S2_REQUEST_ID')
  def buyNo = (driverNo - 1) * 2 + 1
  if (requestId) {
    userNo = buyNo + (pendingSide == 'sell' ? 1 : 0)
  } else {
    pairSeq += 1
    vars.put('S2_PAIR_SEQ', pairSeq.toString())
    vars.put('S2_PENDING_SIDE', 'buy')
    userNo = buyNo
    requestId = 'RP-M6-S2-B' + userNo + '-' + pairSeq
    vars.put('S2_REQUEST_ID', requestId)
  }
}
def username = vars.get('USERNAME_' + userNo)
def token = vars.get('TOKEN_' + userNo)
def userId = vars.get('USER_ID_' + userNo)
if (!username || !token || !userId) throw new IllegalArgumentException('missing loadtest user ' + userNo)
vars.put('USERNAME', username)
vars.put('TOKEN', token)
vars.put('USER_ID', userId)
def userIndex = (vars.get('USER_ID') as long) - 900000001L
def pairIndex = ((int) (userIndex / 2)) % 8
def stocks = [
  ['600000', '11.00', '9.00'],
  ['000001', '13.20', '10.80'],
  ['300059', '18.00', '12.00'],
  ['688981', '72.00', '48.00'],
  ['000007', '5.25', '4.75'],
  ['600901', '11.00', '9.00'],
  ['600902', '22.00', '18.00'],
  ['600903', '33.00', '27.00']
]
def stock = stocks[pairIndex]
def buy = (userIndex % 2) == 0
if (scenario == 'S1') {
  stock = stocks[0]
  buy = true
}
if (scenario == 'S2') {
  stock = stocks[0]
  def pendingSide = vars.get('S2_PENDING_SIDE') ?: 'buy'
  buy = pendingSide == 'buy'
}
vars.put('STOCK', stock[0])
vars.put('DIRECTION', buy ? '1' : '2')
vars.put('PRICE', buy ? stock[1] : stock[2])
if (scenario != 'S2') requestId = 'RP-M0-' + scenario + '-' + driverNo + '-' + seq
vars.put('REQUEST_ID', requestId)
def doOrder = true
if (scenario == 'S4') {
  def started = props.get('S4_START_NANOS')
  if (started == null) {
    synchronized (props) {
      started = props.get('S4_START_NANOS')
      if (started == null) {
        started = System.nanoTime()
        props.put('S4_START_NANOS', started)
      }
    }
  }
  def duration = (vars.get('DURATION') as int)
  def elapsedSeconds = (System.nanoTime() - (started as long)) / 1000000000D
  doOrder = elapsedSeconds < duration - Math.min(15D, duration / 4D)
}
def doCancel = false
if (scenario == 'S4' && doOrder) {
  def counter = props.get('S4_CANCEL_COUNTER')
  if (counter == null) {
    synchronized (props) {
      counter = props.get('S4_CANCEL_COUNTER')
      if (counter == null) {
        counter = new java.util.concurrent.atomic.AtomicInteger()
        props.put('S4_CANCEL_COUNTER', counter)
      }
    }
  }
  doCancel = counter.incrementAndGet() % 5 == 0
}
vars.put('DO_ORDER', doOrder.toString())
vars.put('DO_WAIT', (!doOrder).toString())
vars.put('DO_CANCEL', doCancel.toString())
vars.put('DO_SELL', 'false')
return null
]]></stringProp>
              <boolProp name="cacheKey">true</boolProp>
              <stringProp name="TestElement.comments"></stringProp>
    </JSR223Sampler>`;

const sellSetup = `
    <JSR223Sampler guiclass="TestBeanGUI" testclass="JSR223Sampler" testname="构造 S2 卖单" enabled="true">
      <stringProp name="scriptLanguage">groovy</stringProp>
      <stringProp name="script"><![CDATA[
def driverNo = ctx.getThreadNum() + 1
def userNo = driverNo * 2
def pairSeq = vars.get('S2_PAIR_SEQ')
def username = vars.get('USERNAME_' + userNo)
def token = vars.get('TOKEN_' + userNo)
def userId = vars.get('USER_ID_' + userNo)
if (!username || !token || !userId || !pairSeq) throw new IllegalArgumentException('missing S2 seller ' + userNo)
vars.put('USERNAME', username)
vars.put('TOKEN', token)
vars.put('USER_ID', userId)
vars.put('STOCK', '600000')
vars.put('DIRECTION', '2')
vars.put('PRICE', '9.00')
vars.put('REQUEST_ID', 'RP-M6-S2-S' + userNo + '-' + pairSeq)
vars.put('S2_PENDING_SIDE', 'sell')
return null
]]></stringProp>
              <boolProp name="cacheKey">true</boolProp>
              <stringProp name="TestElement.comments"></stringProp>
    </JSR223Sampler>`;

const orderBody = '{"requestId":"${REQUEST_ID}","stockCode":"${STOCK}","direction":${DIRECTION},"price":${PRICE},"quantity":100}';
const assertion = (name, expression) => `
    <JSR223Assertion guiclass="TestBeanGUI" testclass="JSR223Assertion" testname="${name}" enabled="true">
      <stringProp name="scriptLanguage">groovy</stringProp>
      <stringProp name="script"><![CDATA[
def body = prev.getResponseDataAsString()
def codeMatcher = body =~ /\\x22code\\x22\\s*:\\s*(\\d+)/
if (codeMatcher.find()) prev.setResponseMessage(codeMatcher.group(1))
if (!(body =~ /${expression}/)) {
  AssertionResult.setFailureMessage('业务响应不符合预期: ' + body)
  AssertionResult.setFailure(true)
}
]]></stringProp>
    </JSR223Assertion>`;

const throughputTimer = arrivalRate > 0 ? `
    <ConstantThroughputTimer guiclass="TestBeanGUI" testclass="ConstantThroughputTimer" testname="固定到达率" enabled="true">
      <stringProp name="throughput">${arrivalRate * 60 / threads / (scenario === 'S2' ? 2 : 1)}</stringProp>
      <intProp name="calcMode">0</intProp>
    </ConstantThroughputTimer>
    <hashTree/>` : '';


const jmx = `<?xml version="1.0" encoding="UTF-8"?>
<jmeterTestPlan version="1.2" properties="5.0" jmeter="5.6.3">
  <hashTree>
    <TestPlan guiclass="TestPlanGui" testclass="TestPlan" testname="round-perf M0 legacy 基线" enabled="true">
      <stringProp name="TestPlan.comments"></stringProp>
      <boolProp name="TestPlan.functional_mode">false</boolProp>
      <boolProp name="TestPlan.serialize_threadgroups">false</boolProp>
      <elementProp name="TestPlan.user_defined_variables" elementType="Arguments">
        <collectionProp name="Arguments.arguments">
          <elementProp name="SCENARIO" elementType="Argument"><stringProp name="Argument.value">${scenario}</stringProp><stringProp name="Argument.name">SCENARIO</stringProp></elementProp>
          <elementProp name="THREADS" elementType="Argument"><stringProp name="Argument.value">${threads}</stringProp><stringProp name="Argument.name">THREADS</stringProp></elementProp>
          <elementProp name="USERS" elementType="Argument"><stringProp name="Argument.value">${users.length}</stringProp><stringProp name="Argument.name">USERS</stringProp></elementProp>
          <elementProp name="DURATION" elementType="Argument"><stringProp name="Argument.value">${duration}</stringProp><stringProp name="Argument.name">DURATION</stringProp></elementProp>
          <elementProp name="RAMP_TIME" elementType="Argument"><stringProp name="Argument.value">${rampTime}</stringProp><stringProp name="Argument.name">RAMP_TIME</stringProp></elementProp>
          <elementProp name="DO_ORDER" elementType="Argument"><stringProp name="Argument.value">true</stringProp><stringProp name="Argument.name">DO_ORDER</stringProp></elementProp>
          <elementProp name="DO_WAIT" elementType="Argument"><stringProp name="Argument.value">false</stringProp><stringProp name="Argument.name">DO_WAIT</stringProp></elementProp>
          <elementProp name="DO_CANCEL" elementType="Argument"><stringProp name="Argument.value">false</stringProp><stringProp name="Argument.name">DO_CANCEL</stringProp></elementProp>
${userVariables}
        </collectionProp>
      </elementProp>
      <stringProp name="TestPlan.user_define_classpath"></stringProp>
    </TestPlan>
    <hashTree>
      <ThreadGroup guiclass="ThreadGroupGui" testclass="ThreadGroup" testname="legacy 压测线程组" enabled="true">
        <stringProp name="ThreadGroup.on_sample_error">continue</stringProp>
        <elementProp name="ThreadGroup.main_controller" elementType="LoopController">
          <boolProp name="LoopController.continue_forever">${scenario === 'S2' ? 'false' : 'true'}</boolProp>
          <stringProp name="LoopController.loops">${scenario === 'S2' ? s2Loops : -1}</stringProp>
        </elementProp>
        <stringProp name="ThreadGroup.num_threads">${threads}</stringProp>
        <stringProp name="ThreadGroup.ramp_time">${rampTime}</stringProp>
        <longProp name="ThreadGroup.duration">${duration}</longProp>
        <stringProp name="ThreadGroup.delay">0</stringProp>
        <boolProp name="ThreadGroup.scheduler">${scenario === 'S2' ? 'false' : 'true'}</boolProp>
      </ThreadGroup>
      <hashTree>
${orderSetup}
        <hashTree/>
          <IfController guiclass="IfControllerGui" testclass="IfController" testname="执行本轮订单" enabled="true">
            <stringProp name="IfController.condition">\${DO_ORDER}</stringProp>
            <boolProp name="IfController.evaluateExpression">false</boolProp>
            <boolProp name="IfController.useSeparator">true</boolProp>
          </IfController>
          <hashTree>
${sampler('创建订单', '/api/orders', orderBody)}
          <hashTree>
${throughputTimer}
            <JSR223PostProcessor guiclass="TestBeanGUI" testclass="JSR223PostProcessor" testname="记录 S2 业务结果" enabled="true">
              <stringProp name="scriptLanguage">groovy</stringProp>
              <stringProp name="script"><![CDATA[
if (vars.get('SCENARIO') == 'S2') {
  def body = prev.getResponseDataAsString()
  def matcher = body =~ /\\x22code\\x22\\s*:\\s*(\\d+)/
  def code = matcher.find() ? matcher.group(1) : 'UNKNOWN'
  if (code == '0' && vars.get('DIRECTION') == '1') {
    vars.put('DO_SELL', 'true')
  } else if (code == '0' && vars.get('DIRECTION') == '2') {
    vars.remove('S2_REQUEST_ID')
    vars.put('S2_PENDING_SIDE', 'buy')
  }
}
]]></stringProp>
            </JSR223PostProcessor>
            <hashTree/>
${headerManager}
            <hashTree/>
            <RegexExtractor guiclass="RegexExtractorGui" testclass="RegexExtractor" testname="提取订单号" enabled="true">
              <stringProp name="RegexExtractor.useHeaders">false</stringProp>
              <stringProp name="RegexExtractor.refname">CANCEL_ORDER_NO</stringProp>
              <stringProp name="RegexExtractor.regex">"orderNo"\\s*:\\s*"([^"]+)"</stringProp>
              <stringProp name="RegexExtractor.template">$1$</stringProp>
              <stringProp name="RegexExtractor.default"></stringProp>
              <stringProp name="RegexExtractor.match_number">1</stringProp>
            </RegexExtractor>
            <hashTree/>
${assertion('下单业务成功', '\\x22code\\x22\\s*:\\s*0')}
            <hashTree/>
          </hashTree>
          <IfController guiclass="IfControllerGui" testclass="IfController" testname="完成 S2 卖单" enabled="true">
            <stringProp name="IfController.condition">\${DO_SELL}</stringProp>
            <boolProp name="IfController.evaluateExpression">false</boolProp>
            <boolProp name="IfController.useSeparator">true</boolProp>
          </IfController>
          <hashTree>
${sellSetup}
            <hashTree/>
${sampler('创建订单', '/api/orders', orderBody)}
            <hashTree>
              <JSR223PostProcessor guiclass="TestBeanGUI" testclass="JSR223PostProcessor" testname="完成 S2 配对" enabled="true">
                <stringProp name="scriptLanguage">groovy</stringProp>
                <stringProp name="script"><![CDATA[
def body = prev.getResponseDataAsString()
def matcher = body =~ /\\x22code\\x22\\s*:\\s*(\\d+)/
def code = matcher.find() ? matcher.group(1) : 'UNKNOWN'
if (code == '0') {
  vars.remove('S2_REQUEST_ID')
  vars.put('S2_PENDING_SIDE', 'buy')
}
]]></stringProp>
              </JSR223PostProcessor>
              <hashTree/>
${headerManager}
              <hashTree/>
${assertion('卖单业务成功', '\\x22code\\x22\\s*:\\s*0')}
              <hashTree/>
            </hashTree>
          </hashTree>
          <IfController guiclass="IfControllerGui" testclass="IfController" testname="20% 撤单" enabled="true">
            <stringProp name="IfController.condition">\${DO_CANCEL}</stringProp>
            <boolProp name="IfController.evaluateExpression">false</boolProp>
            <boolProp name="IfController.useSeparator">true</boolProp>
          </IfController>
          <hashTree>
${sampler('撤销订单', '/api/orders/\${CANCEL_ORDER_NO}/cancel')}
            <hashTree>
${headerManager}
              <hashTree/>
${assertion('撤单业务结果可接受', '\\x22code\\x22\\s*:\\s*(0|3007|4002)')}
              <hashTree/>
            </hashTree>
          </hashTree>
          <IfController guiclass="IfControllerGui" testclass="IfController" testname="等待线程组结束" enabled="true">
            <stringProp name="IfController.condition">\${DO_WAIT}</stringProp>
            <boolProp name="IfController.evaluateExpression">false</boolProp>
            <boolProp name="IfController.useSeparator">true</boolProp>
          </IfController>
          <hashTree>
            <JSR223Sampler guiclass="TestBeanGUI" testclass="JSR223Sampler" testname="S2 收尾等待" enabled="true">
              <stringProp name="scriptLanguage">groovy</stringProp>
              <stringProp name="script"><![CDATA[
Thread.sleep(50)
return null
]]></stringProp>
              <boolProp name="cacheKey">true</boolProp>
              <stringProp name="TestElement.comments"></stringProp>
            </JSR223Sampler>
            <hashTree/>
          </hashTree>
        </hashTree>
      </hashTree>
    </hashTree>
  </hashTree>
</jmeterTestPlan>`;

fs.writeFileSync(output, jmx, 'utf8');
console.log(output);
