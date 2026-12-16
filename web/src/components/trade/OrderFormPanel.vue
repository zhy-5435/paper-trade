<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import * as orderApi from '@/api/order'
import OrderStatusTag from '@/components/OrderStatusTag.vue'
import type { Order, Position, Quote, Stock } from '@/types/api'
import { directionLabel, stockStatusMeta } from '@/utils/format'
import { fmtAmount, fmtPrice, toNumber } from '@/utils/money'
import { newRequestId } from '@/utils/requestId'

const props = defineProps<{
  stock?: Stock
  quote?: Quote
  position?: Position
  availableCash: number
  lastOrder: Order | null
}>()

const emit = defineEmits<{
  submitted: [order: Order]
}>()

const direction = ref(1)
const orderPrice = ref<number | null>(null)
const orderQty = ref<number | null>(null)
const submitting = ref(false)
let requestKey = ''

const latest = computed(() => toNumber(props.quote?.latestPrice))
const limitUp = computed(() => toNumber(props.quote?.limitUpPrice))
const limitDown = computed(() => toNumber(props.quote?.limitDownPrice))
const isSuspended = computed(() => Boolean(props.stock) && props.stock!.status !== 1)
const quoteStatus = computed(() => stockStatusMeta(props.stock?.status ?? 1))
const lotSize = computed(() => props.stock?.lotSize ?? 100)
const availableToSell = computed(() => props.position?.availableQty ?? 0)

const maxBuyQty = computed(() => {
  const price = orderPrice.value ?? latest.value
  if (!price || price <= 0) return 0
  return Math.floor(props.availableCash / (price * lotSize.value)) * lotSize.value
})
const maxQty = computed(() => (direction.value === 1 ? maxBuyQty.value : availableToSell.value))
const estimatedAmount = computed(() => (orderPrice.value ?? 0) * (orderQty.value ?? 0))

const priceHint = computed(() => {
  if (!props.quote) return '等待行情'
  return `跌停 ${fmtPrice(limitDown.value)} · 涨停 ${fmtPrice(limitUp.value)}`
})

const pricePresets = computed(() =>
  [
    { label: '跌停', value: limitDown.value },
    { label: '最新', value: latest.value },
    { label: '涨停', value: limitUp.value },
  ].filter((item) => item.value > 0),
)

watch(
  () => props.stock?.stockCode,
  () => {
    orderQty.value = null
    orderPrice.value = props.quote ? toNumber(props.quote.latestPrice) : null
  },
)

watch(
  () => props.quote,
  () => {
    if (orderPrice.value === null && props.quote) orderPrice.value = toNumber(props.quote.latestPrice)
  },
)

watch([direction, orderPrice, orderQty, () => props.stock?.stockCode], () => {
  requestKey = ''
})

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
  if (!props.stock || !props.quote) {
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
  if (direction.value === 1 && price * qty > props.availableCash) {
    ElMessage.warning('可用资金不足，请调整价格或数量')
    return false
  }
  if (direction.value === 2 && qty > availableToSell.value) {
    ElMessage.warning(`可卖数量不足，当前可卖 ${availableToSell.value} 股（当日买入不可卖）`)
    return false
  }
  return true
}

async function submitOrder(): Promise<void> {
  if (!validateOrder() || !props.stock) return
  submitting.value = true
  if (!requestKey) requestKey = newRequestId()
  try {
    const order = await orderApi.createOrder({
      requestId: requestKey,
      stockCode: props.stock.stockCode,
      direction: direction.value,
      price: (orderPrice.value as number).toFixed(2),
      quantity: orderQty.value as number,
    })
    requestKey = ''
    emit('submitted', order)
  } catch {
    // 保留 requestKey，用户不改参数重试时仍保持幂等
  } finally {
    submitting.value = false
  }
}
</script>

<template>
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
        :disabled="isSuspended || !stock"
        @click="submitOrder"
      >
        {{ direction === 1 ? '买入' : '卖出' }} {{ stock?.stockName ?? '' }}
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
</template>

<style scoped>
.order-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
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
</style>
