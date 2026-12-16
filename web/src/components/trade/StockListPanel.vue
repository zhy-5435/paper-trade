<script setup lang="ts">
import { computed, ref } from 'vue'
import { Search } from '@element-plus/icons-vue'
import type { Quote, Stock } from '@/types/api'
import { stockStatusMeta } from '@/utils/format'
import { fmtPct, fmtPrice, signClass } from '@/utils/money'

const props = defineProps<{
  stocks: Stock[]
  quotes: Record<string, Quote>
  selectedCode: string
  loading: boolean
}>()

const emit = defineEmits<{
  select: [code: string]
}>()

const search = ref('')

const stockList = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const filtered = keyword
    ? props.stocks.filter(
        (s) => s.stockCode.includes(keyword) || s.stockName.toLowerCase().includes(keyword),
      )
    : props.stocks
  return filtered.map((stock) => {
    const quote = props.quotes[stock.stockCode]
    return {
      ...stock,
      latestPrice: quote ? fmtPrice(quote.latestPrice) : '--',
      changeText: quote ? fmtPct(quote.changeRatio) : '--',
      changeClass: quote ? signClass(quote.changeRatio) : 'flat',
    }
  })
})
</script>

<template>
  <section class="panel stock-panel">
    <div class="panel-head">
      <div class="panel-title">自选行情 <span class="sub">{{ stockList.length }} 只</span></div>
      <span class="stream"><i /> 3s</span>
    </div>
    <div class="stock-search">
      <el-input v-model="search" placeholder="搜索代码 / 名称" :prefix-icon="Search" clearable />
    </div>
    <div v-loading="loading" class="stock-list">
      <button
        v-for="stock in stockList"
        :key="stock.stockCode"
        class="stock-row"
        :class="{ active: selectedCode === stock.stockCode, suspended: stock.status !== 1 }"
        @click="emit('select', stock.stockCode)"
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
      <div v-if="!loading && !stockList.length" class="empty-block">
        <span class="icon">∅</span>
        没有匹配的股票
      </div>
    </div>
  </section>
</template>

<style scoped>
.stock-panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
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

@media (max-width: 1180px) {
  .stock-list {
    max-height: 310px;
  }
}
</style>
