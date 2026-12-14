<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search, WarningFilled } from '@element-plus/icons-vue'
import * as orderApi from '@/api/order'
import * as positionApi from '@/api/position'
import * as stockApi from '@/api/stock'
import OrderStatusTag from '@/components/OrderStatusTag.vue'
import { usePolling } from '@/composables/usePolling'
import { useAccountStore } from '@/stores/account'
import type { Order, Position, Quote, Stock } from '@/types/api'
import {
  BOARD_LABELS,
  MARKET_LABELS,
  directionClass,
  directionLabel,
  formatTime,
  stockStatusMeta,
} from '@/utils/format'
import {
  fmtAmount,
  fmtCompact,
  fmtHands,
  fmtPct,
  fmtPrice,
  fmtSigned,
  signClass,
  toNumber,
} from '@/utils/money'
import { newRequestId } from '@/utils/requestId'

const accountStore = useAccountStore()

const stocks = ref<Stock[]>([])
const quotes = ref<Record<string, Quote>>({})
const positions = ref<Position[]>([])
const openOrders = ref<Order[]>([])
const selectedCode = ref('')
const search = ref('')
const stocksLoading = ref(false)
const ordersLoading = ref(false)
const quoteUpdatedAt = ref('')
const lastOrder = ref<Order | null>(null)
const submitting = ref(false)
const direction = ref(1)
const orderPrice = ref<number | null>(null)
const orderQty = ref<number | null>(null)

let requestKey = ''
let mounted = true
const detailTimers = new Map<string, number[]>()
const notifiedOrders = new Set<string>()

const stockMap = computed<Record<string, Stock>>(() =>
  Object.fromEntries(stocks.value.map((s) => [s.stockCode, s])),
)

const filteredStocks = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  if (!keyword) return stocks.value
  return stocks.value.filter(
    (s) => s.stockCode.includes(keyword) || s.stockName.toLowerCase().includes(keyword),
  )
})

const selectedStock = computed(() => stockMap.value[selectedCode.value])
const selectedQuote = computed(() => quotes.value[selectedCode.value])
const selectedPosition = computed(() =>
  positions.value.find((p) => p.stockCode === selectedCode.value),
)

const latest = computed(() => toNumber(selectedQuote.value?.latestPrice))
const preClose = computed(() => toNumber(selectedQuote.value?.preClosePrice))
const changeAmount = computed(() => latest.value - preClose.value)
const changeRatio = computed(() => toNumber(selectedQuote.value?.changeRatio))
const latestClass = computed(() => signClass(changeRatio.value))
const limitUp = computed(() => toNumber(selectedQuote.value?.limitUpPrice))
const limitDown = computed(() => toNumber(selectedQuote.value?.limitDownPrice))
const isSuspended = computed(
  () => Boolean(selectedStock.value) && selectedStock.value!.status !== 1,
)
const quoteStatus = computed(() => stockStatusMeta(selectedStock.value?.status ?? 1))
const lotSize = computed(() => selectedStock.value?.lotSize ?? 100)
const availableToSell = computed(() => selectedPosition.value?.availableQty ?? 0)
const availableCash = computed(() => toNumber(accountStore.summary?.availableAmount))

const maxBuyQty = computed(() => {
  const price = orderPrice.value ?? latest.value
  if (!price || price <= 0) return 0
  return Math.floor(availableCash.value / (price * lotSize.value)) * lotSize.value
})

const maxQty = computed(() => (direction.value === 1 ? maxBuyQty.value : availableToSell.value))
const estimatedAmount = computed(() => (orderPrice.value ?? 0) * (orderQty.value ?? 0))

const priceHint = computed(() => {
  if (!selectedQuote.value) return '等待行情'
  return `跌停 ${fmtPrice(limitDown.value)} · 涨停 ${fmtPrice(limitUp.value)}`
})

const pricePosition = computed(() => {
  if (!limitUp.value || limitUp.value <= limitDown.value) return 50
  const ratio = ((latest.value - limitDown.value) / (limitUp.value - limitDown.value)) * 100
  return Math.min(100, Math.max(0, ratio))
})

const pricePresets = computed(() =>
  [
    { label: '跌停', value: limitDown.value },
    { label: '最新', value: latest.value },
    { label: '涨停', value: limitUp.value },
  ].filter((item) => item.value > 0),
)

const stockList = computed(() =>
  filteredStocks.value.map((stock) => {
    const quote = quotes.value[stock.stockCode]
    return {
      ...stock,
      latestPrice: quote ? fmtPrice(quote.latestPrice) : '--',
      changeText: quote ? fmtPct(quote.changeRatio) : '--',
      changeClass: quote ? signClass(quote.changeRatio) : 'flat',
    }
  }),
)

function stockName(code: string): string {
  return stockMap.value[code]?.stockName ?? code
}

async function loadStocks(): Promise<void> {
  stocksLoading.value = true
  try {
    const page = await stockApi.listStocks({ page: 1, size: 200 })
    stocks.value = page.records
    if (!selectedCode.value || !page.records.some((s) => s.stockCode === selectedCode.value)) {
      selectedCode.value = page.records[0]?.stockCode ?? ''
    }
    await loadQuotes(true)
  } finally {
    stocksLoading.value = false
  }
}

async function loadQuotes(silent = true): Promise<void> {
  const codes = stocks.value.map((s) => s.stockCode)
  if (!codes.length) return
  const list = await stockApi.batchQuotes(codes, { silent })
  const map: Record<string, Quote> = {}
  for (const quote of list) map[quote.stockCode] = quote
  quotes.value = map
  const selected = map[selectedCode.value]
  if (selected?.quoteTime) quoteUpdatedAt.value = formatTime(selected.quoteTime)
  if (orderPrice.value === null && selected) orderPrice.value = toNumber(selected.latestPrice)
}

async function loadPositions(silent = true): Promise<void> {
  positions.value = await positionApi.listPositions({ silent })
}

async function loadOpenOrders(silent = true): Promise<void> {
  if (!silent) ordersLoading.value = true
  try {
    openOrders.value = await orderApi.listOpenOrders(50, { silent })
  } finally {
    if (!silent) ordersLoading.value = false
  }
}

function selectStock(code: string): void {
  if (selectedCode.value === code) return
  selectedCode.value = code
  orderQty.value = null
  const quote = quotes.value[code]
  orderPrice.value = quote ? toNumber(quote.latestPrice) : null
}

function applyQtyRatio(ratio: number): void {
  const lot = lotSize.value
  const max = Math.floor(maxQty.value / lot) * lot
  if (max <= 0) {
    orderQty.value = null
    ElMessage.warning(direction.value === 1 ? '可用资金不足' : '暂无可卖持仓')
    return
  }
  const qty = Math.floor((max * ratio) / lot) * lot
  orderQty.value = Math.max(lot, qty)
}

function validateOrder(): boolean {
  if (!selectedStock.value || !selectedQuote.value) {
    ElMessage.warning('请先选择股票')
    return false
  }
  if (isSuspended.value) {
    ElMessage.warning(`该股票当前${quoteStatus.value.label}，无法下单`)
    return false
  }
  const price = orderPrice.value
  if (!price || price <= 0) {
    ElMessage.warning('请输入有效的委托价格')
    return false
  }
  if (price > limitUp.value + 1e-9 || price < limitDown.value - 1e-9) {
    ElMessage.warning(`委托价需在 ${fmtPrice(limitDown.value)} ~ ${fmtPrice(limitUp.value)} 之间`)
    return false
  }
  const qty = orderQty.value
  if (!qty || qty <= 0) {
    ElMessage.warning('请输入委托数量')
    return false
  }
  if (qty % lotSize.value !== 0) {
    ElMessage.warning(`委托数量需为 ${lotSize.value} 股的整数倍`)
    return false
  }
  if (direction.value === 1 && price * qty > availableCash.value) {
    ElMessage.warning('可用资金不足，请调整价格或数量')
    return false
  }
  if (direction.value === 2 && qty > availableToSell.value) {
    ElMessage.warning(`可卖数量不足，当前可卖 ${availableToSell.value} 股（当日买入不可卖）`)
    return false
  }
  return true
}

function clearDetailTimers(orderNo: string): void {
  const timers = detailTimers.get(orderNo)
  if (!timers) return
  timers.forEach((timer) => window.clearTimeout(timer))
  detailTimers.delete(orderNo)
}

function scheduleDetailRefresh(orderNo: string): void {
  clearDetailTimers(orderNo)
  const timers: number[] = []
  for (const delay of [600, 1600, 3200]) {
    const timer = window.setTimeout(async () => {
      if (!mounted) return
      try {
        const detail = await orderApi.getOrder(orderNo, { silent: true })
        if (lastOrder.value?.orderNo === orderNo) lastOrder.value = detail
        if ([3, 4, 5, 6].includes(detail.status)) {
          clearDetailTimers(orderNo)
          void loadOpenOrders(true)
          void loadPositions(true)
          void accountStore.refresh(true)
          if (detail.status === 3 && !notifiedOrders.has(orderNo)) {
            notifiedOrders.add(orderNo)
            ElMessage.success(`订单 ${orderNo} 已全部成交`)
          }
        }
      } catch {
        // 静默回查，下一次轮询兜底
      }
    }, delay)
    timers.push(timer)
  }
  detailTimers.set(orderNo, timers)
}

async function submitOrder(): Promise<void> {
  if (!validateOrder()) return
  submitting.value = true
  if (!requestKey) requestKey = newRequestId()
  try {
    const order = await orderApi.createOrder({
      requestId: requestKey,
      stockCode: selectedCode.value,
      direction: direction.value,
      price: (orderPrice.value as number).toFixed(2),
      quantity: orderQty.value as number,
    })
    requestKey = ''
    lastOrder.value = order
    ElMessage.success(`委托已提交：${order.orderNo}`)
    await loadOpenOrders(true)
    scheduleDetailRefresh(order.orderNo)
  } catch {
    // 保留 requestKey，用户不改参数重试时仍保持幂等
  } finally {
    submitting.value = false
  }
}

async function cancelOrder(order: Order): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认撤销 ${stockName(order.stockCode)} ${directionLabel(order.direction)} ${order.entrustQty} 股 @ ${fmtPrice(order.entrustPrice)}？`,
      '撤单确认',
      { type: 'warning', confirmButtonText: '确认撤单', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await orderApi.cancelOrder(order.orderNo)
    clearDetailTimers(order.orderNo)
    ElMessage.success('撤单成功，冻结资金/持仓已释放')
    void Promise.allSettled([
      loadOpenOrders(true),
      loadPositions(true),
      accountStore.refresh(true),
    ])
  } catch {
    void loadOpenOrders(true)
  }
}

async function refreshAll(): Promise<void> {
  try {
    await loadStocks()
    await Promise.allSettled([
      loadPositions(true),
      loadOpenOrders(true),
      accountStore.refresh(true),
    ])
  } catch {
    // 错误已提示
  }
}

watch([direction, orderPrice, orderQty, selectedCode], () => {
  requestKey = ''
})

onMounted(() => {
  void refreshAll()
})

onUnmounted(() => {
  mounted = false
  detailTimers.forEach((timers) => timers.forEach((timer) => window.clearTimeout(timer)))
  detailTimers.clear()
})

usePolling(() => loadQuotes(true), { interval: 3000, delay: 3000 })
usePolling(() => loadOpenOrders(true), { interval: 3000, delay: 4200 })
usePolling(() => loadPositions(true), { interval: 8000, delay: 5600 })
</script>

<template>
  <div class="page trade-page">
    <div class="page-head">
      <div>
        <h1>交易工作台</h1>
        <p>行情 3 秒轮询 · 下单后自动回查真实状态 · 资金与盈亏以后端为准</p>
      </div>
      <div class="page-actions">
        <span class="refresh-hint">行情更新 <b class="num">{{ quoteUpdatedAt || '--' }}</b></span>
        <el-button :icon="Refresh" :loading="stocksLoading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <div class="trade-grid">
      <section class="panel stock-panel">
        <div class="panel-head">
          <div class="panel-title">自选行情 <span class="sub">{{ stockList.length }} 只</span></div>
          <span class="stream"><i /> 3s</span>
        </div>
        <div class="stock-search">
          <el-input v-model="search" placeholder="搜索代码 / 名称" :prefix-icon="Search" clearable />
        </div>
        <div v-loading="stocksLoading" class="stock-list">
          <button
            v-for="stock in stockList"
            :key="stock.stockCode"
            class="stock-row"
            :class="{ active: selectedCode === stock.stockCode, suspended: stock.status !== 1 }"
            @click="selectStock(stock.stockCode)"
          >
            <span class="stock-main">
              <span class="stock-name">
                {{ stock.stockName }}
                <em v-if="stock.status !== 1">{{ stockStatusMeta(stock.status).label }}</em>
              </span>
              <span class="stock-code mono">{{ stock.stockCode }}</span>
            </span>
            <span class="stock-quote">
              <strong class="num" :class="stock.changeClass">{{ stock.latestPrice }}</strong>
              <span class="num" :class="stock.changeClass">{{ stock.changeText }}</span>
            </span>
          </button>
          <div v-if="!stocksLoading && !stockList.length" class="empty-block">
            <span class="icon">∅</span>
            没有匹配的股票
          </div>
        </div>
      </section>

      <section class="panel quote-panel">
        <template v-if="selectedStock">
          <div class="quote-head">
            <div>
              <div class="quote-name">
                {{ selectedStock.stockName }}
                <span class="mono">{{ selectedStock.stockCode }}</span>
              </div>
              <div class="quote-meta">
                昨收 {{ fmtPrice(selectedQuote?.preClosePrice) }} ·
                {{ MARKET_LABELS[selectedStock.market] }} {{ BOARD_LABELS[selectedStock.boardType] }}
              </div>
            </div>
            <span class="status-tag" :class="quoteStatus.className">
              <span class="dot" />{{ quoteStatus.label }}
            </span>
          </div>

          <div class="quote-price-row">
            <div class="big-price num" :class="latestClass">
              {{ latest ? fmtPrice(latest) : '--' }}
            </div>
            <div class="price-change num" :class="latestClass">
              <span>{{ fmtSigned(changeAmount) }}</span>
              <span>{{ fmtPct(changeRatio) }}</span>
            </div>
          </div>

          <div class="quote-stats">
            <div class="qstat">
              <span>今开</span>
              <strong class="num">{{ fmtPrice(selectedQuote?.openPrice) }}</strong>
            </div>
            <div class="qstat">
              <span>最高</span>
              <strong class="num profit">{{ fmtPrice(selectedQuote?.highPrice) }}</strong>
            </div>
            <div class="qstat">
              <span>最低</span>
              <strong class="num loss">{{ fmtPrice(selectedQuote?.lowPrice) }}</strong>
            </div>
            <div class="qstat">
              <span>换手量</span>
              <strong class="num">{{ selectedQuote ? fmtHands(selectedQuote.totalVolume) : '--' }}</strong>
            </div>
          </div>

          <div class="limit-bar">
            <span class="loss num">跌停 {{ fmtPrice(limitDown) }}</span>
            <div class="limit-track">
              <span class="track-fill" :style="{ width: `${pricePosition}%` }" />
              <span class="track-dot" :style="{ left: `${pricePosition}%` }" />
            </div>
            <span class="profit num">涨停 {{ fmtPrice(limitUp) }}</span>
          </div>

          <div class="quote-foot">
            <span>成交额 <b class="num">{{ selectedQuote ? fmtCompact(selectedQuote.totalAmount) : '--' }}</b></span>
            <span>行情时间 <b class="num">{{ formatTime(selectedQuote?.quoteTime) }}</b></span>
          </div>

          <div v-if="isSuspended" class="suspend-banner">
            <el-icon><WarningFilled /></el-icon>
            该股票当前{{ quoteStatus.label }}，下单已禁用
          </div>

          <div class="quote-note">
            <span class="eyebrow">撮合口径</span>
            <p>成交价取更早挂单（resting）价格；创建订单接口返回撮合前快照，页面会自动回查。</p>
          </div>
        </template>
        <div v-else class="empty-block">
          <span class="icon">←</span>
          请选择左侧股票
        </div>
      </section>

      <section class="panel order-panel">
        <div class="panel-head">
          <div class="panel-title">下单</div>
          <span class="mono lot-hint">每手 {{ lotSize }} 股</span>
        </div>
        <div class="order-body">
          <div class="direction-switch">
            <button :class="{ active: direction === 1 }" class="buy" @click="direction = 1">买入</button>
            <button :class="{ active: direction === 2 }" class="sell" @click="direction = 2">卖出</button>
          </div>

          <div class="field">
            <div class="field-label">
              <span>委托价格</span>
              <small>{{ priceHint }}</small>
            </div>
            <el-input-number
              v-model="orderPrice"
              :min="0.01"
              :step="0.01"
              :precision="2"
              controls-position="right"
              class="full"
              :disabled="isSuspended"
            />
            <div class="price-shortcuts">
              <button
                v-for="preset in pricePresets"
                :key="preset.label"
                type="button"
                @click="orderPrice = preset.value"
              >
                {{ preset.label }} <b class="num">{{ fmtPrice(preset.value) }}</b>
              </button>
            </div>
          </div>

          <div class="field">
            <div class="field-label">
              <span>委托数量</span>
              <small>
                {{ direction === 1 ? `最多可买 ${maxBuyQty} 股` : `可卖 ${availableToSell} 股` }}
              </small>
            </div>
            <el-input-number
              v-model="orderQty"
              :min="lotSize"
              :step="lotSize"
              step-strictly
              :precision="0"
              controls-position="right"
              class="full"
              :disabled="isSuspended"
            />
            <div class="qty-shortcuts">
              <button type="button" @click="applyQtyRatio(0.25)">1/4</button>
              <button type="button" @click="applyQtyRatio(0.5)">1/2</button>
              <button type="button" @click="applyQtyRatio(0.75)">3/4</button>
              <button type="button" @click="applyQtyRatio(1)">全部</button>
            </div>
          </div>

          <div class="order-summary">
            <div>
              <span>预估金额</span>
              <strong class="num">¥{{ fmtAmount(estimatedAmount) }}</strong>
            </div>
            <div>
              <span>{{ direction === 1 ? '可用资金' : '可卖数量' }}</span>
              <strong class="num">
                {{ direction === 1 ? `¥${fmtAmount(availableCash)}` : `${availableToSell} 股` }}
              </strong>
            </div>
          </div>

          <el-button
            class="submit-order"
            :class="direction === 1 ? 'buy' : 'sell'"
            size="large"
            :loading="submitting"
            :disabled="isSuspended || !selectedStock"
            @click="submitOrder"
          >
            {{ direction === 1 ? '买入' : '卖出' }} {{ selectedStock?.stockName ?? '' }}
          </el-button>
          <p class="order-tip">requestId 自动生成 · 同一笔提交重试保持幂等</p>

          <div v-if="lastOrder" class="last-order">
            <div class="last-head">
              <span>最近委托</span>
              <OrderStatusTag :status="lastOrder.status" />
            </div>
            <div class="last-body">
              <span class="mono order-no">{{ lastOrder.orderNo }}</span>
              <span>{{ directionLabel(lastOrder.direction) }} {{ lastOrder.entrustQty }} 股 @ {{ fmtPrice(lastOrder.entrustPrice) }}</span>
              <span>已成 {{ lastOrder.matchedQty }} 股</span>
            </div>
          </div>
        </div>
      </section>
    </div>

    <section class="panel orders-panel">
      <div class="panel-head">
        <div class="panel-title">
          我的挂单
          <span class="sub">待成交 / 部分成交 · 3s 刷新</span>
        </div>
        <el-button text :icon="Refresh" @click="loadOpenOrders(false)">刷新</el-button>
      </div>
      <el-table
        v-loading="ordersLoading"
        :data="openOrders"
        row-key="orderNo"
        class="orders-table"
        :show-overflow-tooltip="true"
      >
        <el-table-column label="时间" width="100">
          <template #default="{ row }">
            <span class="num">{{ formatTime(row.createTime) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="股票" min-width="150">
          <template #default="{ row }">
            <span class="strong">{{ stockName(row.stockCode) }}</span>
            <span class="mono table-code">{{ row.stockCode }}</span>
          </template>
        </el-table-column>
        <el-table-column label="方向" width="76">
          <template #default="{ row }">
            <span :class="directionClass(row.direction)">{{ directionLabel(row.direction) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="委托价" width="96" align="right">
          <template #default="{ row }">
            <span class="num">{{ fmtPrice(row.entrustPrice) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="委托数量" width="100" align="right">
          <template #default="{ row }">
            <span class="num">{{ row.entrustQty }}</span>
          </template>
        </el-table-column>
        <el-table-column label="已成交" width="96" align="right">
          <template #default="{ row }">
            <span class="num">{{ row.matchedQty }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="106">
          <template #default="{ row }">
            <OrderStatusTag :status="row.status" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="84" align="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="cancelOrder(row)">撤单</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <div class="empty-block">
            <span class="icon">∅</span>
            暂无挂单，提交一笔委托后会出现在这里
          </div>
        </template>
      </el-table>
    </section>
  </div>
</template>

<style scoped>
.trade-grid {
  display: grid;
  grid-template-columns: 300px minmax(320px, 1fr) 350px;
  gap: 14px;
  align-items: stretch;
}

.stock-panel,
.quote-panel,
.order-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
}

.refresh-hint {
  color: var(--text-placeholder);
  font-size: 12px;
}

.refresh-hint b {
  color: var(--text-second);
  font-weight: 500;
}

.stream {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--color-success);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.08em;
}

.stream i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  box-shadow: 0 0 0 3px rgba(0, 180, 42, 0.1);
}

.stock-search {
  padding: 12px 12px 8px;
}

.stock-search :deep(.el-input__wrapper) {
  border-radius: 7px;
}

.stock-list {
  flex: 1;
  max-height: 530px;
  overflow-y: auto;
  padding: 0 8px 8px;
}

.stock-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 10px 10px;
  border: none;
  border-bottom: 1px solid #f2f4f7;
  border-radius: 7px;
  background: transparent;
  text-align: left;
  cursor: pointer;
  transition: background 0.14s ease;
}

.stock-row:hover {
  background: #f5f9ff;
}

.stock-row.active {
  background: var(--color-primary-light);
}

.stock-row.suspended {
  opacity: 0.55;
}

.stock-main {
  display: flex;
  min-width: 0;
  flex-direction: column;
  gap: 3px;
}

.stock-name {
  display: flex;
  align-items: center;
  gap: 5px;
  overflow: hidden;
  color: var(--text-main);
  font-size: 13px;
  font-weight: 550;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.stock-name em {
  padding: 1px 4px;
  border-radius: 3px;
  background: #fff3e6;
  color: var(--color-warning);
  font-size: 9px;
  font-style: normal;
  font-weight: 500;
}

.stock-code {
  color: var(--text-placeholder);
  font-size: 10px;
}

.stock-quote {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
}

.stock-quote strong {
  font-size: 13px;
  font-weight: 600;
}

.stock-quote span {
  font-size: 10px;
}

.quote-panel {
  padding: 20px 22px;
}

.quote-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.quote-name {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-size: 19px;
  font-weight: 650;
  letter-spacing: -0.2px;
}

.quote-name .mono {
  color: var(--text-placeholder);
  font-size: 11px;
  font-weight: 400;
}

.quote-meta {
  margin-top: 5px;
  color: var(--text-placeholder);
  font-size: 11px;
}

.quote-price-row {
  display: flex;
  align-items: flex-end;
  gap: 16px;
  margin-top: 18px;
}

.big-price {
  font-size: 46px;
  font-weight: 700;
  line-height: 1;
  letter-spacing: -1.6px;
}

.price-change {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding-bottom: 4px;
  font-size: 12px;
  font-weight: 600;
}

.quote-stats {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
  margin-top: 22px;
}

.qstat {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 9px 10px;
  border: 1px solid var(--border-light);
  border-radius: 7px;
  background: #fbfcfe;
}

.qstat span {
  color: var(--text-placeholder);
  font-size: 10px;
}

.qstat strong {
  font-size: 12px;
  font-weight: 600;
}

.limit-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 18px;
  font-size: 10px;
}

.limit-track {
  position: relative;
  flex: 1;
  height: 5px;
  border-radius: 999px;
  background: linear-gradient(90deg, #d8f5de, #eef1f4 48%, #ffe0dd);
}

.track-fill {
  position: absolute;
  inset: 0 auto 0 0;
  border-radius: 999px;
  background: linear-gradient(90deg, rgba(0, 180, 42, 0.35), rgba(245, 63, 63, 0.35));
}

.track-dot {
  position: absolute;
  top: 50%;
  width: 9px;
  height: 9px;
  border: 2px solid #fff;
  border-radius: 50%;
  background: var(--color-primary-dark);
  box-shadow: 0 0 0 2px rgba(64, 150, 255, 0.2);
  transform: translate(-50%, -50%);
}

.quote-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 14px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.quote-foot b {
  color: var(--text-second);
  font-weight: 500;
}

.suspend-banner {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 16px;
  padding: 9px 12px;
  border: 1px solid #ffe0b8;
  border-radius: 7px;
  background: #fff8ef;
  color: #c26a00;
  font-size: 11px;
}

.quote-note {
  margin-top: auto;
  padding-top: 18px;
}

.quote-note p {
  margin-top: 5px;
  color: var(--text-placeholder);
  font-size: 11px;
  line-height: 1.65;
}

.order-panel .panel-head {
  padding-bottom: 13px;
}

.lot-hint {
  color: var(--text-placeholder);
  font-size: 10px;
}

.order-body {
  padding: 16px 18px 18px;
}

.direction-switch {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 4px;
  border-radius: 8px;
  background: #f2f3f5;
}

.direction-switch button {
  height: 34px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-second);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.16s ease;
}

.direction-switch button.buy.active {
  background: var(--color-profit);
  color: #fff;
  box-shadow: 0 3px 8px rgba(245, 63, 63, 0.22);
}

.direction-switch button.sell.active {
  background: var(--color-loss);
  color: #fff;
  box-shadow: 0 3px 8px rgba(0, 180, 42, 0.2);
}

.field {
  margin-top: 16px;
}

.field-label {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 7px;
  font-size: 12px;
  font-weight: 550;
}

.field-label small {
  color: var(--text-placeholder);
  font-size: 10px;
  font-weight: 400;
  text-align: right;
}

.full {
  width: 100%;
}

.price-shortcuts,
.qty-shortcuts {
  display: flex;
  gap: 6px;
  margin-top: 8px;
}

.price-shortcuts button,
.qty-shortcuts button {
  flex: 1;
  height: 26px;
  padding: 0 4px;
  border: 1px solid var(--border-light);
  border-radius: 5px;
  background: #fbfcfe;
  color: var(--text-second);
  font-size: 10px;
  cursor: pointer;
  transition: all 0.14s ease;
}

.price-shortcuts button:hover,
.qty-shortcuts button:hover {
  border-color: #b9d9ff;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
}

.price-shortcuts b {
  font-weight: 500;
}

.order-summary {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  margin-top: 18px;
  padding: 11px 12px;
  border-radius: 8px;
  background: var(--bg-grey);
}

.order-summary > div {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.order-summary span {
  color: var(--text-placeholder);
  font-size: 10px;
}

.order-summary strong {
  font-size: 13px;
  font-weight: 600;
}

.submit-order {
  width: 100%;
  height: 46px;
  margin-top: 14px;
  border: none;
  border-radius: 8px;
  color: #fff;
  font-size: 15px;
  font-weight: 600;
}

.submit-order.buy {
  background: var(--color-profit);
  box-shadow: 0 7px 16px rgba(245, 63, 63, 0.2);
}

.submit-order.buy:hover {
  background: #e33535;
}

.submit-order.sell {
  background: var(--color-loss);
  box-shadow: 0 7px 16px rgba(0, 180, 42, 0.18);
}

.submit-order.sell:hover {
  background: #00a325;
}

.submit-order.is-disabled {
  background: #c9cdd4;
  box-shadow: none;
}

.order-tip {
  margin-top: 8px;
  color: var(--text-placeholder);
  font-size: 10px;
  text-align: center;
}

.last-order {
  margin-top: 14px;
  padding: 10px 12px;
  border: 1px solid var(--border-light);
  border-left: 3px solid var(--color-primary);
  border-radius: 7px;
  background: #fbfdff;
}

.last-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
  font-size: 11px;
  font-weight: 600;
}

.last-body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  color: var(--text-second);
  font-size: 10px;
}

.order-no {
  overflow: hidden;
  color: var(--text-placeholder);
  font-size: 9px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.orders-panel {
  margin-top: 14px;
  overflow: hidden;
}

.orders-table {
  width: 100%;
}

.table-code {
  margin-left: 8px;
  color: var(--text-placeholder);
  font-size: 10px;
}

@media (max-width: 1420px) {
  .trade-grid {
    grid-template-columns: 276px minmax(300px, 1fr) 330px;
    gap: 12px;
  }

  .quote-stats {
    grid-template-columns: repeat(2, 1fr);
  }
}

@media (max-width: 1180px) {
  .trade-grid {
    grid-template-columns: 1fr;
  }

  .stock-list {
    max-height: 310px;
  }
}
</style>