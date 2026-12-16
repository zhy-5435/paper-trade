<script setup lang="ts">
import { Refresh } from '@element-plus/icons-vue'
import type { Position } from '@/types/api'
import { fmtAmount, fmtPct, fmtPrice, fmtSigned, signClass } from '@/utils/money'

defineProps<{
  positions: Position[]
  loading: boolean
  stockName: (code: string) => string
}>()

const emit = defineEmits<{
  refresh: []
}>()
</script>

<template>
  <section class="panel positions-panel">
    <div class="panel-head">
      <div class="panel-title">
        当前持仓
        <span class="sub">{{ positions.length }} 只 · 浮盈随行情轮询</span>
      </div>
      <el-button text :icon="Refresh" @click="emit('refresh')">刷新</el-button>
    </div>
    <el-table
      v-loading="loading"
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
</template>

<style scoped>
.positions-panel {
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
</style>
