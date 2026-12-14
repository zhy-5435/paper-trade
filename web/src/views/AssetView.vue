<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Coin, Lock, Minus, Plus, Refresh, TrendCharts, Wallet } from '@element-plus/icons-vue'
import * as accountApi from '@/api/account'
import * as positionApi from '@/api/position'
import * as stockApi from '@/api/stock'
import { usePolling } from '@/composables/usePolling'
import { useAccountStore } from '@/stores/account'
import type {
  FundFlow,
  FundFlowQueryParams,
  Position,
  PositionFlow,
  PositionFlowQueryParams,
  Stock,
} from '@/types/api'
import {
  BIZ_TYPE_LABELS,
  FLOW_TYPE_LABELS,
  POSITION_CHANGE_LABELS,
  formatDateTime,
} from '@/utils/format'
import {
  fmtAmount,
  fmtPct,
  fmtPrice,
  fmtSigned,
  signClass,
  toNumber,
} from '@/utils/money'
import { newRequestId } from '@/utils/requestId'

const accountStore = useAccountStore()

const positions = ref<Position[]>([])
const stocks = ref<Stock[]>([])
const positionsLoading = ref(false)

const flowTab = ref<'fund' | 'position'>('fund')

const fundFlowType = ref<number | undefined>()
const fundRecords = ref<FundFlow[]>([])
const fundTotal = ref(0)
const fundPage = ref(1)
const fundPageSize = ref(10)
const fundLoading = ref(false)

const positionFlowRecords = ref<PositionFlow[]>([])
const positionFlowTotal = ref(0)
const positionFlowPage = ref(1)
const positionFlowPageSize = ref(10)
const positionFlowLoading = ref(false)

const moneyDialog = reactive({
  visible: false,
  mode: 'deposit' as 'deposit' | 'withdraw',
  amount: null as number | null,
  requestId: '',
  submitting: false,
})

const stockMap = computed<Record<string, Stock>>(() =>
  Object.fromEntries(stocks.value.map((s) => [s.stockCode, s])),
)

const summary = computed(() => accountStore.summary)
const available = computed(() => toNumber(summary.value?.availableAmount))
const quickAmounts = computed(() =>
  moneyDialog.mode === 'deposit' ? [10000, 50000, 100000] : [1000, 5000, 10000],
)
const moneyMax = computed(() =>
  moneyDialog.mode === 'withdraw' ? Math.floor(available.value * 100) / 100 : undefined,
)

function stockName(code: string): string {
  return stockMap.value[code]?.stockName ?? code
}

async function loadStocks(): Promise<void> {
  try {
    const page = await stockApi.listStocks({ page: 1, size: 200 }, { silent: true })
    stocks.value = page.records
  } catch {
    // 股票名称仅用于展示
  }
}

async function loadPositions(silent = true): Promise<void> {
  if (!silent) positionsLoading.value = true
  try {
    positions.value = await positionApi.listPositions({ silent })
  } finally {
    if (!silent) positionsLoading.value = false
  }
}

async function loadFundFlows(silent = true): Promise<void> {
  if (!silent) fundLoading.value = true
  try {
    const params: FundFlowQueryParams = {
      page: fundPage.value,
      size: fundPageSize.value,
    }
    if (fundFlowType.value !== undefined) params.flowType = fundFlowType.value
    const res = await accountApi.listFlows(params, { silent })
    fundRecords.value = res.records
    fundTotal.value = res.total
  } finally {
    if (!silent) fundLoading.value = false
  }
}

async function loadPositionFlows(silent = true): Promise<void> {
  if (!silent) positionFlowLoading.value = true
  try {
    const params: PositionFlowQueryParams = {
      page: positionFlowPage.value,
      size: positionFlowPageSize.value,
    }
    const res = await positionApi.listPositionFlows(params, { silent })
    positionFlowRecords.value = res.records
    positionFlowTotal.value = res.total
  } finally {
    if (!silent) positionFlowLoading.value = false
  }
}

async function reload(silent = true): Promise<void> {
  await Promise.allSettled([accountStore.refresh(silent, 3000), loadPositions(true)])
}

function openMoney(mode: 'deposit' | 'withdraw'): void {
  moneyDialog.mode = mode
  moneyDialog.amount = null
  moneyDialog.requestId = newRequestId()
  moneyDialog.visible = true
}

function fillAmount(amount: number): void {
  moneyDialog.amount = amount
}

async function submitMoney(): Promise<void> {
  const amount = moneyDialog.amount
  if (!amount || amount < 0.01) {
    ElMessage.warning('请输入不小于 0.01 的金额')
    return
  }
  if (moneyDialog.mode === 'withdraw' && amount > available.value) {
    ElMessage.warning(`可出金金额为 ¥${fmtAmount(available.value)}`)
    return
  }
  moneyDialog.submitting = true
  try {
    const payload = { requestId: moneyDialog.requestId, amount: amount.toFixed(2) }
    const flow =
      moneyDialog.mode === 'deposit'
        ? await accountApi.deposit(payload)
        : await accountApi.withdraw(payload)
    ElMessage.success(
      `${moneyDialog.mode === 'deposit' ? '入金' : '出金'}成功，流水号 ${flow.flowNo}`,
    )
    moneyDialog.visible = false
    void Promise.allSettled([reload(true), loadFundFlows(true)])
  } finally {
    moneyDialog.submitting = false
  }
}

function onFlowTypeChange(): void {
  fundPage.value = 1
  void loadFundFlows(false)
}

function onFundPageChange(): void {
  void loadFundFlows(false)
}

function onFundSizeChange(): void {
  fundPage.value = 1
  void loadFundFlows(false)
}

function onPositionPageChange(): void {
  void loadPositionFlows(false)
}

function onPositionSizeChange(): void {
  positionFlowPage.value = 1
  void loadPositionFlows(false)
}

watch(
  () => moneyDialog.amount,
  () => {
    if (moneyDialog.visible && !moneyDialog.submitting) {
      moneyDialog.requestId = newRequestId()
    }
  },
)

onMounted(() => {
  void accountStore.refresh(false)
  void loadPositions(true)
  void loadStocks()
  void loadFundFlows(false)
  void loadPositionFlows(false)
})

usePolling(() => reload(true), { interval: 5000, delay: 5200 })
</script>

<template>
  <div class="page asset-page">
    <div class="page-head">
      <div>
        <h1>资产中心</h1>
        <p>资金、持仓与流水实时轮询 · 出入金使用 requestId 幂等提交</p>
      </div>
      <div class="page-actions">
        <el-button :icon="Refresh" @click="reload(false)">刷新</el-button>
        <el-button :icon="Minus" @click="openMoney('withdraw')">出金</el-button>
        <el-button type="primary" :icon="Plus" @click="openMoney('deposit')">入金</el-button>
      </div>
    </div>

    <div class="stats-grid">
      <div class="stat-card total">
        <div class="stat-top">
          <span class="stat-icon"><el-icon><Wallet /></el-icon></span>
          <span class="stat-label">总资产</span>
          <span class="stat-live"><i /> 5s</span>
        </div>
        <div class="stat-value num">
          ¥{{ summary ? fmtAmount(summary.totalAsset) : '--' }}
        </div>
        <div class="stat-foot">
          <span class="mono">{{ summary?.accountNo ?? '账户加载中' }}</span>
          <span>余额 + 持仓市值</span>
        </div>
      </div>

      <div class="stat-card">
        <div class="stat-top">
          <span class="stat-icon blue"><el-icon><TrendCharts /></el-icon></span>
          <span class="stat-label">可用资金</span>
        </div>
        <div class="stat-value num">
          ¥{{ summary ? fmtAmount(summary.availableAmount) : '--' }}
        </div>
        <div class="stat-foot"><span>可用于买入与出金</span></div>
      </div>

      <div class="stat-card">
        <div class="stat-top">
          <span class="stat-icon green"><el-icon><Coin /></el-icon></span>
          <span class="stat-label">账户余额</span>
        </div>
        <div class="stat-value num">
          ¥{{ summary ? fmtAmount(summary.balance) : '--' }}
        </div>
        <div class="stat-foot"><span>含挂单冻结部分</span></div>
      </div>

      <div class="stat-card">
        <div class="stat-top">
          <span class="stat-icon orange"><el-icon><Lock /></el-icon></span>
          <span class="stat-label">冻结资金</span>
        </div>
        <div class="stat-value num">
          ¥{{ summary ? fmtAmount(summary.frozenAmount) : '--' }}
        </div>
        <div class="stat-foot">
          <span>{{ summary?.status === 1 ? '账户状态正常' : '账户状态异常' }}</span>
        </div>
      </div>
    </div>

    <section class="panel positions-panel">
      <div class="panel-head">
        <div class="panel-title">
          当前持仓
          <span class="sub">{{ positions.length }} 只 · 浮盈随行情轮询</span>
        </div>
        <el-button text :icon="Refresh" @click="loadPositions(false)">刷新</el-button>
      </div>
      <el-table
        v-loading="positionsLoading"
        :data="positions"
        row-key="stockCode"
        :show-overflow-tooltip="true"
      >
        <el-table-column label="股票" min-width="150">
          <template #default="{ row }">
            <span class="strong">{{ stockName(row.stockCode) }}</span>
            <span class="mono table-code">{{ row.stockCode }}</span>
          </template>
        </el-table-column>
        <el-table-column label="持仓" width="90" align="right">
          <template #default="{ row }"><span class="num">{{ row.totalQty }}</span></template>
        </el-table-column>
        <el-table-column label="可用" width="90" align="right">
          <template #default="{ row }">
            <span class="num available">{{ row.availableQty }}</span>
          </template>
        </el-table-column>
        <el-table-column label="今买" width="86" align="right">
          <template #default="{ row }">
            <span class="num today-buy" :class="{ zero: !row.todayBuyQty }">{{ row.todayBuyQty }}</span>
          </template>
        </el-table-column>
        <el-table-column label="成本价" width="96" align="right">
          <template #default="{ row }">
            <span class="num">{{ fmtPrice(row.avgCostPrice) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="最新价" width="96" align="right">
          <template #default="{ row }">
            <span class="num">{{ fmtPrice(row.latestPrice) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="市值" width="120" align="right">
          <template #default="{ row }">
            <span class="num">{{ fmtAmount(row.marketValue) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="浮动盈亏" width="120" align="right">
          <template #default="{ row }">
            <span class="num" :class="signClass(row.floatingPnl)">
              {{ fmtSigned(row.floatingPnl) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="盈亏比例" width="100" align="right">
          <template #default="{ row }">
            <span class="num" :class="signClass(row.floatingPnl)">
              {{ fmtPct(row.pnlRatio) }}
            </span>
          </template>
        </el-table-column>
        <template #empty>
          <div class="empty-block">
            <span class="icon">∅</span>
            暂无持仓，买入成交后会出现在这里
          </div>
        </template>
      </el-table>
    </section>

    <section class="panel flows-panel">
      <div class="panel-head">
        <div class="panel-title">账户流水</div>
        <span class="flow-hint">按时间倒序 · 分页查询</span>
      </div>
      <el-tabs v-model="flowTab" class="flow-tabs">
        <el-tab-pane label="资金流水" name="fund">
          <div class="flow-toolbar">
            <el-select
              v-model="fundFlowType"
              clearable
              placeholder="全部类型"
              class="type-select"
              @change="onFlowTypeChange"
            >
              <el-option
                v-for="(label, key) in FLOW_TYPE_LABELS"
                :key="key"
                :label="label"
                :value="Number(key)"
              />
            </el-select>
          </div>
          <el-table v-loading="fundLoading" :data="fundRecords" :show-overflow-tooltip="true">
            <el-table-column label="时间" width="168">
              <template #default="{ row }">
                <span class="num">{{ formatDateTime(row.createTime) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="类型" width="96">
              <template #default="{ row }">{{ FLOW_TYPE_LABELS[row.flowType] ?? row.flowType }}</template>
            </el-table-column>
            <el-table-column label="变动金额" width="120" align="right">
              <template #default="{ row }">
                <span class="num" :class="signClass(row.changeBalance)">
                  {{ fmtSigned(row.changeBalance) }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="变动冻结" width="110" align="right">
              <template #default="{ row }">
                <span class="num">{{ fmtSigned(row.changeFrozen) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="余额后" width="120" align="right">
              <template #default="{ row }"><span class="num">{{ fmtAmount(row.balanceAfter) }}</span></template>
            </el-table-column>
            <el-table-column label="业务" width="90">
              <template #default="{ row }">{{ BIZ_TYPE_LABELS[row.bizType] ?? row.bizType }}</template>
            </el-table-column>
            <el-table-column label="业务单号" min-width="150">
              <template #default="{ row }">
                <span class="mono subtle-text">{{ row.bizNo || '--' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="备注" min-width="130">
              <template #default="{ row }">
                <span class="muted">{{ row.remark || '--' }}</span>
              </template>
            </el-table-column>
            <template #empty><div class="empty-block">暂无资金流水</div></template>
          </el-table>
          <div class="pager">
            <el-pagination
              v-model:current-page="fundPage"
              v-model:page-size="fundPageSize"
              :total="fundTotal"
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next"
              @current-change="onFundPageChange"
              @size-change="onFundSizeChange"
            />
          </div>
        </el-tab-pane>

        <el-tab-pane label="持仓流水" name="position">
          <el-table v-loading="positionFlowLoading" :data="positionFlowRecords" :show-overflow-tooltip="true">
            <el-table-column label="时间" width="168">
              <template #default="{ row }">
                <span class="num">{{ formatDateTime(row.createTime) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="股票" width="130">
              <template #default="{ row }">
                <span>{{ stockName(row.stockCode) }}</span>
                <span class="mono table-code">{{ row.stockCode }}</span>
              </template>
            </el-table-column>
            <el-table-column label="类型" width="96">
              <template #default="{ row }">
                {{ POSITION_CHANGE_LABELS[row.changeType] ?? row.changeType }}
              </template>
            </el-table-column>
            <el-table-column label="变动数量" width="100" align="right">
              <template #default="{ row }"><span class="num">{{ fmtSigned(row.changeQty, 0) }}</span></template>
            </el-table-column>
            <el-table-column label="变动冻结" width="100" align="right">
              <template #default="{ row }"><span class="num">{{ fmtSigned(row.changeFrozen, 0) }}</span></template>
            </el-table-column>
            <el-table-column label="成交价" width="96" align="right">
              <template #default="{ row }">
                <span class="num">{{ row.dealPrice ? fmtPrice(row.dealPrice) : '--' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="持仓后" width="96" align="right">
              <template #default="{ row }"><span class="num">{{ row.totalQtyAfter }}</span></template>
            </el-table-column>
            <el-table-column label="成本后" width="120" align="right">
              <template #default="{ row }"><span class="num">{{ fmtAmount(row.costAfter) }}</span></template>
            </el-table-column>
            <el-table-column label="业务单号" min-width="160">
              <template #default="{ row }">
                <span class="mono subtle-text">{{ row.bizNo || '--' }}</span>
              </template>
            </el-table-column>
            <template #empty><div class="empty-block">暂无持仓流水</div></template>
          </el-table>
          <div class="pager">
            <el-pagination
              v-model:current-page="positionFlowPage"
              v-model:page-size="positionFlowPageSize"
              :total="positionFlowTotal"
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next"
              @current-change="onPositionPageChange"
              @size-change="onPositionSizeChange"
            />
          </div>
        </el-tab-pane>
      </el-tabs>
    </section>

    <el-dialog
      v-model="moneyDialog.visible"
      :title="moneyDialog.mode === 'deposit' ? '模拟入金' : '模拟出金'"
      width="420px"
      append-to-body
    >
      <div class="money-balance">
        <div>
          <span>当前可用资金</span>
          <strong class="num">¥{{ fmtAmount(available) }}</strong>
        </div>
        <span class="money-badge">{{ moneyDialog.mode === 'deposit' ? '入金' : '出金' }}</span>
      </div>
      <label class="money-label">{{ moneyDialog.mode === 'deposit' ? '入金金额' : '出金金额' }}</label>
      <el-input-number
        v-model="moneyDialog.amount"
        :min="0.01"
        :max="moneyMax"
        :precision="2"
        :step="1000"
        controls-position="right"
        class="money-input"
      />
      <div class="quick-amounts">
        <button v-for="amount in quickAmounts" :key="amount" type="button" @click="fillAmount(amount)">
          ¥{{ fmtAmount(amount, 0) }}
        </button>
        <button
          v-if="moneyDialog.mode === 'withdraw'"
          type="button"
          @click="fillAmount(Math.floor(available * 100) / 100)"
        >
          全部
        </button>
      </div>
      <p class="money-tip">提交会自动携带 requestId，重复点击或网络重试不会重复记账。</p>

      <template #footer>
        <el-button @click="moneyDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="moneyDialog.submitting" @click="submitMoney">
          确认{{ moneyDialog.mode === 'deposit' ? '入金' : '出金' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.stats-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 14px;
  margin-bottom: 14px;
}

.stat-card {
  position: relative;
  overflow: hidden;
  min-height: 132px;
  padding: 16px 18px 14px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: #fff;
  box-shadow: 0 1px 2px rgba(29, 33, 41, 0.04);
}

.stat-card.total {
  border-color: #cfe6ff;
  background: linear-gradient(145deg, #eef7ff 0%, #ffffff 78%);
}

.stat-card.total::after {
  content: '';
  position: absolute;
  right: -34px;
  top: -46px;
  width: 132px;
  height: 132px;
  border-radius: 50%;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.18), transparent 68%);
}

.stat-top {
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-icon {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 15px;
}

.stat-icon.blue {
  background: #e8f3ff;
  color: #4096ff;
}

.stat-icon.green {
  background: #e8ffea;
  color: var(--color-success);
}

.stat-icon.orange {
  background: #fff3e6;
  color: var(--color-warning);
}

.stat-label {
  color: var(--text-second);
  font-size: 12px;
  font-weight: 500;
}

.stat-live {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  color: var(--color-success);
  font-size: 9px;
  font-weight: 600;
}

.stat-live i {
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: currentColor;
}

.stat-value {
  margin-top: 14px;
  font-size: 25px;
  font-weight: 650;
  letter-spacing: -0.6px;
  line-height: 1;
}

.stat-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 12px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.stat-foot .mono {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.positions-panel,
.flows-panel {
  margin-bottom: 14px;
  overflow: hidden;
}

.table-code {
  margin-left: 8px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.available {
  color: var(--color-primary-dark);
  font-weight: 600;
}

.today-buy {
  display: inline-block;
  min-width: 30px;
  padding: 1px 5px;
  border-radius: 4px;
  background: #fff3e6;
  color: var(--color-warning);
  font-weight: 500;
}

.today-buy.zero {
  background: transparent;
  color: var(--text-placeholder);
}

.flow-hint {
  color: var(--text-placeholder);
  font-size: 11px;
}

.flow-tabs :deep(.el-tabs__header) {
  margin: 0;
  padding: 0 20px;
  border-bottom: 1px solid var(--border-light);
}

.flow-tabs :deep(.el-tabs__nav-wrap::after) {
  display: none;
}

.flow-tabs :deep(.el-tabs__content) {
  padding: 14px 20px 18px;
}

.flow-toolbar {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.type-select {
  width: 150px;
}

.subtle-text {
  color: var(--text-placeholder);
  font-size: 10px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.money-balance {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  margin-bottom: 16px;
  border-radius: 9px;
  background: var(--color-primary-light);
}

.money-balance > div {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.money-balance span {
  color: var(--text-second);
  font-size: 11px;
}

.money-balance strong {
  font-size: 17px;
  font-weight: 650;
}

.money-badge {
  padding: 3px 9px;
  border-radius: 999px;
  background: #fff;
  color: var(--color-primary-dark) !important;
  font-size: 10px !important;
  font-weight: 600;
}

.money-label {
  display: block;
  margin-bottom: 7px;
  font-size: 12px;
  font-weight: 550;
}

.money-input {
  width: 100%;
}

.quick-amounts {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.quick-amounts button {
  flex: 1;
  height: 30px;
  border: 1px solid var(--border-light);
  border-radius: 6px;
  background: #fbfcfe;
  color: var(--text-second);
  font-size: 11px;
  cursor: pointer;
  transition: all 0.14s ease;
}

.quick-amounts button:hover {
  border-color: #b9d9ff;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
}

.money-tip {
  margin-top: 12px;
  color: var(--text-placeholder);
  font-size: 10px;
  line-height: 1.6;
}

@media (max-width: 1420px) {
  .stats-grid {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>