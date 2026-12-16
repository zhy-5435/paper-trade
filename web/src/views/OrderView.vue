<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import DealRecordsTab from '@/components/order/DealRecordsTab.vue'
import OrderRecordsTab from '@/components/order/OrderRecordsTab.vue'
import { useStockLookup } from '@/composables/useStockLookup'

const { stockName, fetchStocks } = useStockLookup()

const tab = ref<'orders' | 'deals'>('orders')
const orderTotal = ref(0)
const dealTotal = ref(0)
const orderPane = ref<{ refresh: () => void } | null>(null)
const dealPane = ref<{ refresh: () => void } | null>(null)

function refreshCurrent(): void {
  if (tab.value === 'orders') orderPane.value?.refresh()
  else dealPane.value?.refresh()
}

onMounted(() => {
  void fetchStocks(true).catch(() => {
    // 股票名称仅用于展示
  })
})
</script>

<template>
  <div class="page order-page">
    <div class="page-head">
      <div>
        <h1>订单与成交</h1>
        <p>订单状态、成交明细与撤单入口集中查询 · 历史页手动刷新</p>
      </div>
      <div class="page-actions">
        <el-button :icon="Refresh" @click="refreshCurrent">刷新当前页</el-button>
      </div>
    </div>

    <section class="panel">
      <div class="panel-head">
        <div class="panel-title">
          {{ tab === 'orders' ? '订单记录' : '成交记录' }}
          <span class="sub">{{ tab === 'orders' ? `共 ${orderTotal} 笔` : `共 ${dealTotal} 笔` }}</span>
        </div>
        <span class="head-hint">点击订单行左侧箭头展开详情</span>
      </div>

      <el-tabs v-model="tab" class="record-tabs">
        <el-tab-pane label="订单" name="orders">
          <OrderRecordsTab
            ref="orderPane"
            v-model:total="orderTotal"
            :stock-name="stockName"
          />
        </el-tab-pane>

        <el-tab-pane label="成交" name="deals">
          <DealRecordsTab
            ref="dealPane"
            v-model:total="dealTotal"
            :stock-name="stockName"
          />
        </el-tab-pane>
      </el-tabs>
    </section>
  </div>
</template>

<style scoped>
.panel {
  overflow: hidden;
}

.head-hint {
  color: var(--text-placeholder);
  font-size: 11px;
}

.record-tabs :deep(.el-tabs__header) {
  margin: 0;
  padding: 0 20px;
  border-bottom: 1px solid var(--border-light);
}

.record-tabs :deep(.el-tabs__nav-wrap::after) {
  display: none;
}

.record-tabs :deep(.el-tabs__content) {
  padding: 14px 20px 18px;
}
</style>
