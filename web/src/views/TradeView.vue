<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import * as orderApi from '@/api/order'
import * as positionApi from '@/api/position'
import * as stockApi from '@/api/stock'
import OpenOrdersPanel from '@/components/trade/OpenOrdersPanel.vue'
import OrderFormPanel from '@/components/trade/OrderFormPanel.vue'
import QuotePanel from '@/components/trade/QuotePanel.vue'
import StockListPanel from '@/components/trade/StockListPanel.vue'
import { usePolling } from '@/composables/usePolling'
import { useStockLookup } from '@/composables/useStockLookup'
import { useAccountStore } from '@/stores/account'
import type { Order, Position, Quote } from '@/types/api'
import { directionLabel, formatTime } from '@/utils/format'
import { fmtPrice, toNumber } from '@/utils/money'

const accountStore = useAccountStore()
const { stocks, stockMap, stockName, fetchStocks } = useStockLookup()

const quotes = ref<Record<string, Quote>>({})
const positions = ref<Position[]>([])
const openOrders = ref<Order[]>([])
const selectedCode = ref('')
const stocksLoading = ref(false)
const ordersLoading = ref(false)
const quoteUpdatedAt = ref('')
const lastOrder = ref<Order | null>(null)

let mounted = true
const detailTimers = new Map<string, number[]>()
const notifiedOrders = new Set<string>()

const selectedStock = computed(() => stockMap.value[selectedCode.value])
const selectedQuote = computed(() => quotes.value[selectedCode.value])
const selectedPosition = computed(() =>
  positions.value.find((p) => p.stockCode === selectedCode.value),
)
const availableCash = computed(() => toNumber(accountStore.summary?.availableAmount))

async function loadStocks(): Promise<void> {
  stocksLoading.value = true
  try {
    const records = await fetchStocks()
    if (!selectedCode.value || !records.some((s) => s.stockCode === selectedCode.value)) {
      selectedCode.value = records[0]?.stockCode ?? ''
    }
    await loadQuotes(true)
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    stocksLoading.value = false
  }
}

async function loadQuotes(silent = true): Promise<void> {
  const codes = stocks.value.map((s) => s.stockCode)
  if (!codes.length) return
  try {
    const list = await stockApi.batchQuotes(codes, { silent })
    const map: Record<string, Quote> = {}
    for (const quote of list) map[quote.stockCode] = quote
    quotes.value = map
    const selected = map[selectedCode.value]
    if (selected?.quoteTime) quoteUpdatedAt.value = formatTime(selected.quoteTime)
  } catch {
    // 错误已由 http 拦截器提示
  }
}

async function loadPositions(silent = true): Promise<void> {
  try {
    positions.value = await positionApi.listPositions({ silent })
  } catch {
    // 错误已由 http 拦截器提示
  }
}

async function loadOpenOrders(silent = true): Promise<void> {
  if (!silent) ordersLoading.value = true
  try {
    openOrders.value = await orderApi.listOpenOrders(50, { silent })
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) ordersLoading.value = false
  }
}

function selectStock(code: string): void {
  if (selectedCode.value === code) return
  selectedCode.value = code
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

function onOrderSubmitted(order: Order): void {
  lastOrder.value = order
  ElMessage.success(`委托已提交：${order.orderNo}`)
  void loadOpenOrders(true)
  scheduleDetailRefresh(order.orderNo)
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

onMounted(() => {
  void refreshAll()
})

onUnmounted(() => {
  mounted = false
  detailTimers.forEach((timers) => timers.forEach((timer) => window.clearTimeout(timer)))
  detailTimers.clear()
  notifiedOrders.clear()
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
      <StockListPanel
        :stocks="stocks"
        :quotes="quotes"
        :selected-code="selectedCode"
        :loading="stocksLoading"
        @select="selectStock"
      />
      <QuotePanel :stock="selectedStock" :quote="selectedQuote" />
      <OrderFormPanel
        :stock="selectedStock"
        :quote="selectedQuote"
        :position="selectedPosition"
        :available-cash="availableCash"
        :last-order="lastOrder"
        @submitted="onOrderSubmitted"
      />
    </div>

    <OpenOrdersPanel
      :orders="openOrders"
      :loading="ordersLoading"
      :stock-name="stockName"
      @refresh="loadOpenOrders(false)"
      @cancel="cancelOrder"
    />
  </div>
</template>

<style scoped>
.trade-grid {
  display: grid;
  grid-template-columns: 300px minmax(320px, 1fr) 350px;
  gap: 14px;
  align-items: stretch;
}

.refresh-hint {
  color: var(--text-placeholder);
  font-size: 12px;
}

.refresh-hint b {
  color: var(--text-second);
  font-weight: 500;
}

@media (max-width: 1420px) {
  .trade-grid {
    grid-template-columns: 276px minmax(300px, 1fr) 330px;
    gap: 12px;
  }
}

@media (max-width: 1180px) {
  .trade-grid {
    grid-template-columns: 1fr;
  }
}
</style>
