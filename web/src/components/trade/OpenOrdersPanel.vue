<script setup lang="ts">
import { Refresh } from '@element-plus/icons-vue'
import OrderStatusTag from '@/components/OrderStatusTag.vue'
import type { Order } from '@/types/api'
import { directionClass, directionLabel, formatTime } from '@/utils/format'
import { fmtPrice } from '@/utils/money'

defineProps<{
  orders: Order[]
  loading: boolean
  stockName: (code: string) => string
}>()

const emit = defineEmits<{
  refresh: []
  cancel: [order: Order]
}>()
</script>

<template>
  <section class="panel orders-panel">
    <div class="panel-head">
      <div class="panel-title">
        我的挂单
        <span class="sub">待成交 / 部分成交 · 3s 刷新</span>
      </div>
      <el-button text :icon="Refresh" @click="emit('refresh')">刷新</el-button>
    </div>
    <el-table
      v-loading="loading"
      :data="orders"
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
          <el-button link type="primary" @click="emit('cancel', row)">撤单</el-button>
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
</template>

<style scoped>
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
</style>
