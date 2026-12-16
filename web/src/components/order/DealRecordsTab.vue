<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Search } from '@element-plus/icons-vue'
import * as dealApi from '@/api/deal'
import type { Deal } from '@/types/api'
import { directionClass, directionLabel, formatDateTime } from '@/utils/format'
import { fmtAmount, fmtPrice } from '@/utils/money'

const props = defineProps<{
  stockName: (code: string) => string
  total: number
}>()

const emit = defineEmits<{
  'update:total': [value: number]
}>()

const deals = ref<Deal[]>([])
const page = ref(1)
const pageSize = ref(10)
const stockCode = ref('')
const loading = ref(false)

async function loadDeals(silent = true): Promise<void> {
  if (!silent) loading.value = true
  try {
    const res = await dealApi.listDeals(
      {
        page: page.value,
        size: pageSize.value,
        stockCode: stockCode.value.trim() || undefined,
      },
      { silent },
    )
    deals.value = res.records
    emit('update:total', res.total)
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) loading.value = false
  }
}

function queryDeals(): void {
  page.value = 1
  void loadDeals(false)
}

function resetDeals(): void {
  stockCode.value = ''
  queryDeals()
}

function onPageChange(): void {
  void loadDeals(false)
}

function onSizeChange(): void {
  page.value = 1
  void loadDeals(false)
}

onMounted(() => {
  void loadDeals(false)
})

defineExpose({
  refresh: () => loadDeals(false),
})
</script>

<template>
  <div>
    <div class="toolbar">
      <div class="filters">
        <el-input
          v-model="stockCode"
          clearable
          maxlength="6"
          placeholder="股票代码"
          class="code-input"
          @keyup.enter="queryDeals"
        />
        <el-button type="primary" :icon="Search" @click="queryDeals">查询</el-button>
        <el-button @click="resetDeals">重置</el-button>
      </div>
      <span class="head-hint">dealSeq 为全局单调递增成交序号</span>
    </div>

    <el-table v-loading="loading" :data="deals" row-key="dealNo" :show-overflow-tooltip="true">
      <el-table-column label="成交时间" width="168">
        <template #default="{ row }">
          <span class="num">{{ formatDateTime(row.dealTime) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="成交编号" min-width="150">
        <template #default="{ row }">
          <span class="mono order-no">{{ row.dealNo }}</span>
        </template>
      </el-table-column>
      <el-table-column label="股票" min-width="130">
        <template #default="{ row }">
          <span class="strong">{{ props.stockName(row.stockCode) }}</span>
          <span class="mono table-code">{{ row.stockCode }}</span>
        </template>
      </el-table-column>
      <el-table-column label="方向" width="72">
        <template #default="{ row }">
          <span :class="directionClass(row.direction)">{{ directionLabel(row.direction) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="成交价" width="96" align="right">
        <template #default="{ row }"><span class="num">{{ fmtPrice(row.dealPrice) }}</span></template>
      </el-table-column>
      <el-table-column label="成交量" width="96" align="right">
        <template #default="{ row }"><span class="num">{{ row.dealQty }}</span></template>
      </el-table-column>
      <el-table-column label="成交额" width="120" align="right">
        <template #default="{ row }"><span class="num">{{ fmtAmount(row.dealAmount) }}</span></template>
      </el-table-column>
      <el-table-column label="dealSeq" width="130" align="right">
        <template #default="{ row }">
          <span class="seq-badge num">{{ row.dealSeq }}</span>
        </template>
      </el-table-column>
      <el-table-column label="关联订单" min-width="150">
        <template #default="{ row }">
          <span class="mono order-no">{{ row.orderNo }}</span>
        </template>
      </el-table-column>
      <template #empty>
        <div class="empty-block">
          <span class="icon">∅</span>
          暂无成交记录
        </div>
      </template>
    </el-table>

    <div class="pager">
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="total"
        :page-sizes="[10, 20, 50]"
        layout="total, sizes, prev, pager, next"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </div>
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 14px;
}

.filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.code-input {
  width: 150px;
}

.head-hint {
  color: var(--text-placeholder);
  font-size: 11px;
}

.table-code {
  margin-left: 8px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.order-no {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  color: var(--text-second);
  font-size: 10px;
  text-overflow: ellipsis;
  vertical-align: middle;
  white-space: nowrap;
}

.seq-badge {
  display: inline-block;
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 10px;
  font-weight: 600;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}
</style>
