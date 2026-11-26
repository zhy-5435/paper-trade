<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Calendar, CircleCheck, Finished, Timer, Warning } from '@element-plus/icons-vue'
import dayjs from 'dayjs'
import * as adminApi from '@/api/admin'
import type { SettlementResult } from '@/types/api'
import { today } from '@/utils/format'

const running = ref(false)
const result = ref<SettlementResult | null>(null)
const lastRunAt = ref<string | null>(null)
const currentDate = ref(today())

const steps = [
  {
    title: '过期撤单',
    desc: '当日未成交委托置为已过期（6），解冻剩余资金 / 持仓',
  },
  {
    title: '行情日切',
    desc: '昨日收盘价接续为今日昨收，重置开高低与成交额',
  },
  {
    title: '清零 T+1',
    desc: '持仓 today_buy_qty 归零，当日买入次日变为可卖',
  },
]

const resultRows = computed(() => {
  if (!result.value) return []
  return [
    { label: '过期撤单', value: result.value.expiredOrders, unit: '笔' },
    { label: '行情日切', value: result.value.cutQuotes, unit: '只' },
    { label: 'T+1 清零', value: result.value.clearedPositions, unit: '条' },
  ]
})

async function runSettlement(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      '日切会撤掉全部当日未成交委托、推进行情到下一交易日并清零持仓当日买入数量，且不可回滚。\n\n确认执行一键日切？',
      '日切确认',
      {
        type: 'warning',
        confirmButtonText: '确认执行',
        cancelButtonText: '取消',
        distinguishCancelAndClose: true,
      },
    )
  } catch {
    return
  }
  running.value = true
  try {
    const data = await adminApi.runSettlement()
    result.value = data
    currentDate.value = data.nextDate
    lastRunAt.value = dayjs().format('YYYY-MM-DD HH:mm:ss')
    ElMessage.success(`日切完成：${data.closeDate} → ${data.nextDate}`)
  } catch {
    // 拦截器已提示
  } finally {
    running.value = false
  }
}
</script>

<template>
  <div class="page settlement-page">
    <div class="page-head">
      <div>
        <h1>日切清算</h1>
        <p>模拟交易日终清算：过期撤单 → 行情日切 → T+1 清零，每次执行推进一个交易日</p>
      </div>
      <div class="page-actions">
        <span class="trade-date mono">
          <el-icon><Calendar /></el-icon>
          当前交易日 {{ currentDate }}
        </span>
      </div>
    </div>

    <div class="settle-grid">
      <section class="panel run-panel">
        <div class="panel-head">
          <div class="panel-title">
            一键日切
            <span class="sub">幂等由后端保证，重复执行会继续推进日期</span>
          </div>
        </div>

        <div class="run-body">
          <ol class="step-flow">
            <li v-for="(step, index) in steps" :key="step.title">
              <span class="step-index mono">{{ index + 1 }}</span>
              <div class="step-text">
                <strong>{{ step.title }}</strong>
                <span>{{ step.desc }}</span>
              </div>
            </li>
          </ol>

          <div class="caution soft-card">
            <el-icon class="caution-icon"><Warning /></el-icon>
            <div>
              <strong>执行前请确认</strong>
              <p>
                日切后当日挂单全部转为「已过期」、行情日期推进到下一交易日。演示时建议先在不同账号挂几笔不成交的委托，再执行日切观察变化。
              </p>
            </div>
          </div>

          <div class="run-action">
            <el-button
              type="primary"
              size="large"
              :icon="Finished"
              :loading="running"
              class="run-button"
              @click="runSettlement"
            >
              {{ running ? '正在清算…' : '执行一键日切' }}
            </el-button>
            <span v-if="lastRunAt" class="last-run mono">上次执行 {{ lastRunAt }}</span>
          </div>
        </div>

        <transition name="fade-slide">
          <div v-if="result" class="result-block">
            <div class="result-head">
              <el-icon class="result-icon"><CircleCheck /></el-icon>
              <span>清算完成</span>
              <span class="result-date mono">
                {{ result.closeDate }} → {{ result.nextDate }}
              </span>
            </div>
            <div class="metric-grid">
              <div v-for="row in resultRows" :key="row.label" class="metric">
                <span class="metric-label">{{ row.label }}</span>
                <span class="metric-value num">{{ row.value }}<em>{{ row.unit }}</em></span>
              </div>
            </div>
            <p class="result-tip">
              过期订单明细需切换到对应普通用户，在「订单与成交」中按状态「已过期」查看；管理端当前未开放全量订单查询。
            </p>
          </div>
        </transition>
      </section>

      <aside class="side-col">
        <section class="panel side-card">
          <div class="panel-head">
            <div class="panel-title">日切做了什么</div>
          </div>
          <div class="panel-body side-body">
            <div class="side-item">
              <span class="side-dot" />
              <div>
                <strong>委托生命周期收口</strong>
                <p>待成交 / 部分成交的委托置为已过期，冻结的资金与持仓同步解冻，保证账实一致。</p>
              </div>
            </div>
            <div class="side-item">
              <span class="side-dot" />
              <div>
                <strong>行情衔接到新交易日</strong>
                <p>最新价写入昨收，重新计算涨跌停价，开盘价、最高、最低与成交量清零。</p>
              </div>
            </div>
            <div class="side-item">
              <span class="side-dot" />
              <div>
                <strong>T+1 可卖释放</strong>
                <p>持仓当日买入数量归零，昨日买入的股份在下一交易日变为可卖。</p>
              </div>
            </div>
          </div>
        </section>

        <section class="panel side-card">
          <div class="panel-head">
            <div class="panel-title">
              演示建议
              <el-icon class="title-icon"><Timer /></el-icon>
            </div>
          </div>
          <div class="panel-body side-body">
            <p class="demo-line">1. 用 user01 在远离现价的价位挂一笔买单，保持「待成交」。</p>
            <p class="demo-line">2. 执行日切，观察过期单数与行情日期推进。</p>
            <p class="demo-line">3. 切回 user01 查看订单状态变为「已过期」，资金已解冻。</p>
            <p class="demo-line">4. 次日再卖昨日买入的持仓，验证 T+1 限制解除。</p>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.trade-date {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 34px;
  padding: 0 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-grey);
  color: var(--text-second);
  font-size: 13px;
}

.settle-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 340px;
  gap: 18px;
  align-items: start;
}

.run-panel {
  overflow: hidden;
}

.run-body {
  padding: 24px 24px 20px;
}

.step-flow {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin: 0 0 20px;
  padding: 0;
  list-style: none;
}

.step-flow li {
  position: relative;
  display: flex;
  gap: 10px;
  padding: 14px;
  border: 1px solid var(--border-light);
  border-radius: 10px;
  background: #fbfcfe;
}

.step-index {
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 12px;
  font-weight: 600;
}

.step-text {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.step-text strong {
  font-size: 13px;
  font-weight: 600;
}

.step-text span {
  color: var(--text-second);
  font-size: 12px;
  line-height: 1.55;
}

.caution {
  display: flex;
  gap: 12px;
  padding: 15px 16px;
  border-color: #ffe0b8;
  background: #fff8f0;
}

.caution-icon {
  flex-shrink: 0;
  margin-top: 2px;
  color: var(--color-warning);
  font-size: 18px;
}

.caution strong {
  font-size: 13px;
  color: #ad5700;
}

.caution p {
  margin-top: 5px;
  color: #8a5a20;
  font-size: 12px;
  line-height: 1.65;
}

.run-action {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-top: 22px;
}

.run-button {
  min-width: 180px;
  letter-spacing: 0.5px;
}

.last-run {
  color: var(--text-placeholder);
  font-size: 12px;
}

.result-block {
  padding: 20px 24px 22px;
  border-top: 1px dashed var(--border);
  background: #f8fbff;
}

.result-head {
  display: flex;
  align-items: center;
  gap: 9px;
  font-size: 14px;
  font-weight: 600;
}

.result-icon {
  color: var(--color-success);
  font-size: 19px;
}

.result-date {
  margin-left: auto;
  padding: 3px 10px;
  border-radius: 999px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 12px;
  font-weight: 500;
}

.metric-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-top: 16px;
}

.metric {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 14px 16px;
  border: 1px solid var(--border-light);
  border-radius: 10px;
  background: #fff;
}

.metric-label {
  color: var(--text-second);
  font-size: 12px;
}

.metric-value {
  font-size: 24px;
  font-weight: 650;
  letter-spacing: -0.5px;
}

.metric-value em {
  margin-left: 3px;
  color: var(--text-placeholder);
  font-size: 12px;
  font-style: normal;
  font-weight: 400;
}

.result-tip {
  margin-top: 14px;
  color: var(--text-placeholder);
  font-size: 12px;
  line-height: 1.6;
}

.side-col {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.side-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 18px 20px 20px;
}

.side-item {
  display: flex;
  gap: 11px;
}

.side-dot {
  flex-shrink: 0;
  width: 7px;
  height: 7px;
  margin-top: 6px;
  border-radius: 50%;
  background: var(--color-primary);
  box-shadow: 0 0 0 3px var(--color-primary-light);
}

.side-item strong {
  font-size: 13px;
  font-weight: 600;
}

.side-item p {
  margin-top: 4px;
  color: var(--text-second);
  font-size: 12px;
  line-height: 1.6;
}

.title-icon {
  color: var(--text-placeholder);
  font-size: 14px;
}

.demo-line {
  color: var(--text-second);
  font-size: 12px;
  line-height: 1.7;
}

@media (max-width: 1180px) {
  .settle-grid {
    grid-template-columns: 1fr;
  }

  .side-col {
    display: grid;
    grid-template-columns: 1fr 1fr;
  }
}

@media (max-width: 820px) {
  .step-flow {
    grid-template-columns: 1fr;
  }

  .metric-grid,
  .side-col {
    grid-template-columns: 1fr;
  }
}
</style>