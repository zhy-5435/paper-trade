<script setup lang="ts">
import { computed } from 'vue'
import { WarningFilled } from '@element-plus/icons-vue'
import type { Quote, Stock } from '@/types/api'
import { BOARD_LABELS, MARKET_LABELS, formatTime, stockStatusMeta } from '@/utils/format'
import { fmtCompact, fmtHands, fmtPct, fmtPrice, fmtSigned, signClass, toNumber } from '@/utils/money'

const props = defineProps<{
  stock?: Stock
  quote?: Quote
}>()

const latest = computed(() => toNumber(props.quote?.latestPrice))
const preClose = computed(() => toNumber(props.quote?.preClosePrice))
const changeAmount = computed(() => latest.value - preClose.value)
const changeRatio = computed(() => toNumber(props.quote?.changeRatio))
const latestClass = computed(() => signClass(changeRatio.value))
const limitUp = computed(() => toNumber(props.quote?.limitUpPrice))
const limitDown = computed(() => toNumber(props.quote?.limitDownPrice))
const isSuspended = computed(() => Boolean(props.stock) && props.stock!.status !== 1)
const quoteStatus = computed(() => stockStatusMeta(props.stock?.status ?? 1))
const pricePosition = computed(() => {
  if (!limitUp.value || limitUp.value <= limitDown.value) return 50
  const ratio = ((latest.value - limitDown.value) / (limitUp.value - limitDown.value)) * 100
  return Math.min(100, Math.max(0, ratio))
})
</script>

<template>
  <section class="panel quote-panel">
    <template v-if="stock">
      <div class="quote-head">
        <div>
          <div class="quote-name">
            {{ stock.stockName }}
            <span class="mono">{{ stock.stockCode }}</span>
          </div>
          <div class="quote-meta">
            昨收 {{ fmtPrice(quote?.preClosePrice) }} ·
            {{ MARKET_LABELS[stock.market] }} {{ BOARD_LABELS[stock.boardType] }}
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
          <strong class="num">{{ fmtPrice(quote?.openPrice) }}</strong>
        </div>
        <div class="qstat">
          <span>最高</span>
          <strong class="num profit">{{ fmtPrice(quote?.highPrice) }}</strong>
        </div>
        <div class="qstat">
          <span>最低</span>
          <strong class="num loss">{{ fmtPrice(quote?.lowPrice) }}</strong>
        </div>
        <div class="qstat">
          <span>换手量</span>
          <strong class="num">{{ quote ? fmtHands(quote.totalVolume) : '--' }}</strong>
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
        <span>成交额 <b class="num">{{ quote ? fmtCompact(quote.totalAmount) : '--' }}</b></span>
        <span>行情时间 <b class="num">{{ formatTime(quote?.quoteTime) }}</b></span>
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
</template>

<style scoped>
.quote-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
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

@media (max-width: 1420px) {
  .quote-stats {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
