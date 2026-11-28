const fs = require('node:fs');

const output = process.argv[2] || 'target/perf/round-perf-m0.jmx';
const esc = (value) => String(value)
  .replaceAll('&', '&amp;')
  .replaceAll('<', '&lt;')
  .replaceAll('>', '&gt;')
  .replaceAll('"', '&quot;');

const usersFile = process.argv[3] || 'target/perf/users.csv';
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
      <stringProp name="HTTPSampler.domain">localhost</stringProp>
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

const headerManager = `
    <HeaderManager guiclass="HeaderPanel" testclass="HeaderManager" testname="请求头" enabled="true">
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
def userNo = driverNo
def requestId = null
def retrying = false
if (scenario == 'S2') {
  def pending = vars.get('S2_PENDING')
  retrying = pending ? true : false
  if (retrying) {
    userNo = pending as int
    requestId = vars.get('S2_PENDING_REQUEST')
  } else {
    def pairSeq = (vars.get('S2_PAIR_SEQ') ?: '0') as int + 1
    vars.put('S2_PAIR_SEQ', pairSeq.toString())
    userNo = (pairSeq % 2 == 1) ? 1 : 2
    def orderSeq = (vars.get('S2_ORDER_SEQ') ?: '0') as int + 1
    vars.put('S2_ORDER_SEQ', orderSeq.toString())
    requestId = 'RP-M0-S2-' + userNo + '-' + orderSeq
    vars.put('S2_PENDING', userNo.toString())
    vars.put('S2_PENDING_REQUEST', requestId)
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
  buy = userNo == 1
}
vars.put('STOCK', stock[0])
vars.put('DIRECTION', buy ? '1' : '2')
vars.put('PRICE', buy ? stock[1] : stock[2])
if (scenario != 'S2') requestId = 'RP-M0-' + scenario + '-' + vars.get('USERNAME') + '-' + seq
vars.put('REQUEST_ID', requestId)
def doOrder = true
if (scenario == 'S2' && !retrying && userNo == 1) {
  def started = vars.get('S2_START')
  if (!started) {
    started = System.nanoTime().toString()
    vars.put('S2_START', started)
  }
  def duration = (vars.get('DURATION') as int)
  def elapsedSeconds = (System.nanoTime() - (started as long)) / 1000000000D
  doOrder = elapsedSeconds < duration - Math.min(15D, duration / 4D)
  if (!doOrder) {
    vars.put('S2_PENDING', '')
    // 截止轮不消耗买卖配对序号，避免等待轮之后单独发出卖单。
    vars.put('S2_PAIR_SEQ', ((vars.get('S2_PAIR_SEQ') as int) - 1).toString())
  }
}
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

const jmx = `<?xml version="1.0" encoding="UTF-8"?>
<jmeterTestPlan version="1.2" properties="5.0" jmeter="5.6.3">
  <hashTree>
    <TestPlan guiclass="TestPlanGui" testclass="TestPlan" testname="round-perf M0 legacy 基线" enabled="true">
      <stringProp name="TestPlan.comments"></stringProp>
      <boolProp name="TestPlan.functional_mode">false</boolProp>
      <boolProp name="TestPlan.serialize_threadgroups">false</boolProp>
      <elementProp name="TestPlan.user_defined_variables" elementType="Arguments">
        <collectionProp name="Arguments.arguments">
          <elementProp name="SCENARIO" elementType="Argument"><stringProp name="Argument.value">S1</stringProp><stringProp name="Argument.name">SCENARIO</stringProp></elementProp>
          <elementProp name="THREADS" elementType="Argument"><stringProp name="Argument.value">200</stringProp><stringProp name="Argument.name">THREADS</stringProp></elementProp>
          <elementProp name="DURATION" elementType="Argument"><stringProp name="Argument.value">60</stringProp><stringProp name="Argument.name">DURATION</stringProp></elementProp>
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
          <boolProp name="LoopController.continue_forever">true</boolProp>
          <stringProp name="LoopController.loops">-1</stringProp>
        </elementProp>
        <stringProp name="ThreadGroup.num_threads">\${THREADS}</stringProp>
        <stringProp name="ThreadGroup.ramp_time">15</stringProp>
        <longProp name="ThreadGroup.duration">\${DURATION}</longProp>
        <stringProp name="ThreadGroup.delay">0</stringProp>
        <boolProp name="ThreadGroup.scheduler">true</boolProp>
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
            <JSR223PostProcessor guiclass="TestBeanGUI" testclass="JSR223PostProcessor" testname="记录 S2 业务结果" enabled="true">
              <stringProp name="scriptLanguage">groovy</stringProp>
              <stringProp name="script"><![CDATA[
if (vars.get('SCENARIO') == 'S2') {
  def body = prev.getResponseDataAsString()
  def matcher = body =~ /\\x22code\\x22\\s*:\\s*(\\d+)/
  def code = matcher.find() ? matcher.group(1) : 'UNKNOWN'
  if (code != '5001') vars.put('S2_PENDING', '')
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
</hashTree>
</jmeterTestPlan>`;

fs.writeFileSync(output, jmx, 'utf8');
console.log(output);
