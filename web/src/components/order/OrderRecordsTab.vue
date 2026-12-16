<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import * as orderApi from '@/api/order'
import OrderStatusTag from '@/components/OrderStatusTag.vue'
import { useAccountStore } from '@/stores/account'
import type { Order, OrderQueryParams } from '@/types/api'
import {
  ORDER_STATUS,
  directionClass,
  directionLabel,
  formatDateTime,
} from '@/utils/format'
import { fmtAmount, fmtPrice } from '@/utils/money'

const props = defineProps<{
  stockName: (code: string) => string
  total: number
}>()

const emit = defineEmits<{
  'update:total': [value: number]
}>()

const accountStore = useAccountStore()

const orders = ref<Order[]>([])
const page = ref(1)
const pageSize = ref(10)
const status = ref<number | undefined>()
const dateRange = ref<string[] | null>([])
const loading = ref(false)

const statusOptions = computed(() =>
  Object.entries(ORDER_STATUS).map(([value, meta]) => ({
    value: Number(value),
    label: meta.label,
  })),
)

async function loadOrders(silent = true): Promise<void> {
  if (!silent) loading.value = true
  try {
    const params: OrderQueryParams = {
      page: page.value,
      size: pageSize.value,
    }
    if (status.value !== undefined) params.status = status.value
    if (dateRange.value && dateRange.value.length === 2) {
      params.startTime = dateRange.value[0]
      params.endTime = dateRange.value[1]
    }
    const res = await orderApi.listOrders(params, { silent })
    orders.value = res.records
    emit('update:total', res.total)
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) loading.value = false
  }
}

function queryOrders(): void {
  page.value = 1
  void loadOrders(false)
}

function resetOrders(): void {
  status.value = undefined
  dateRange.value = []
  page.value = 1
  void loadOrders(false)
}

function onPageChange(): void {
  void loadOrders(false)
}

function onSizeChange(): void {
  page.value = 1
  void loadOrders(false)
}

async function cancelOrder(order: Order): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认撤销订单 ${order.orderNo}？撤单后将释放对应冻结资金或持仓。`,
      '撤单确认',
      { type: 'warning', confirmButtonText: '确认撤单', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await orderApi.cancelOrder(order.orderNo)
    ElMessage.success('撤单成功')
    void Promise.allSettled([loadOrders(true), accountStore.refresh(true)])
  } catch {
    void loadOrders(true)
  }
}

onMounted(() => {
  void loadOrders(false)
})

defineExpose({
  refresh: () => loadOrders(false),
})
</script>

<template>
  <div>
    <div class="toolbar">
      <div class="filters">
        <el-select v-model="status" clearable placeholder="全部状态" class="status-select">
          <el-option
            v-for="option in statusOptions"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
        <el-date-picker
          v-model="dateRange"
          type="datetimerange"
          value-format="YYYY-MM-DD HH:mm:ss"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          class="date-range"
        />
        <el-button type="primary" :icon="Search" @click="queryOrders">查询</el-button>
        <el-button @click="resetOrders">重置</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="orders" row-key="orderNo" :show-overflow-tooltip="true">
      <el-table-column type="expand" width="34">
        <template #default="{ row }">
          <div class="detail-grid">
            <div class="detail-item">
              <span>订单号</span>
              <strong class="mono">{{ row.orderNo }}</strong>
            </div>
            <div class="detail-item">
              <span>已成交金额</span>
              <strong class="num">{{ fmtAmount(row.matchedAmount) }}</strong>
            </div>
            <div class="detail-item">
              <span>手续费</span>
              <strong class="num">{{ fmtAmount(row.feeAmount) }}</strong>
            </div>
            <div class="detail-item">
              <span>冻结金额</span>
              <strong class="num">{{ fmtAmount(row.frozenAmount) }}</strong>
            </div>
            <div class="detail-item">
              <span>冻结数量</span>
              <strong class="num">{{ row.frozenQty }}</strong>
            </div>
            <div class="detail-item">
              <span>交易日</span>
              <strong class="num">{{ row.tradeDate }}</strong>
            </div>
            <div class="detail-item">
              <span>过期时间</span>
              <strong class="num">{{ formatDateTime(row.expireTime) }}</strong>
            </div>
            <div class="detail-item">
              <span>订单类型</span>
              <strong>{{ row.orderType === 1 ? '限价单' : `类型 ${row.orderType}` }}</strong>
            </div>
            <div class="detail-item">
              <span>委托时间</span>
              <strong class="num">{{ formatDateTime(row.createTime) }}</strong>
            </div>
            <div class="detail-item wide">
              <span>拒绝 / 撤单原因</span>
              <strong :class="{ muted: !row.rejectReason }">{{ row.rejectReason || '无' }}</strong>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="委托时间" width="168">
        <template #default="{ row }">
          <span class="num">{{ formatDateTime(row.createTime) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="订单号" min-width="160">
        <template #default="{ row }">
          <span class="mono order-no">{{ row.orderNo }}</span>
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
      <el-table-column label="委托价" width="92" align="right">
        <template #default="{ row }"><span class="num">{{ fmtPrice(row.entrustPrice) }}</span></template>
      </el-table-column>
      <el-table-column label="委托 / 已成" width="104" align="right">
        <template #default="{ row }">
          <span class="num">{{ row.entrustQty }} / {{ row.matchedQty }}</span>
        </template>
      </el-table-column>
      <el-table-column label="成交金额" width="112" align="right">
        <template #default="{ row }">
          <span class="num">{{ fmtAmount(row.matchedAmount) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="108">
        <template #default="{ row }"><OrderStatusTag :status="row.status" /></template>
      </el-table-column>
      <el-table-column label="操作" width="86" align="right" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.status === 1 || row.status === 2"
            link
            type="primary"
            @click="cancelOrder(row)"
          >
            撤单
          </el-button>
          <span v-else class="muted">--</span>
        </template>
      </el-table-column>
      <template #empty>
        <div class="empty-block">
          <span class="icon">∅</span>
          当前筛选条件下没有订单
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

.status-select {
  width: 140px;
}

.date-range {
  width: 350px;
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

.detail-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px 26px;
  margin: 4px 30px 14px;
  padding: 16px 18px;
  border: 1px solid var(--border-light);
  border-radius: 8px;
  background: #fbfcfe;
}

.detail-item {
  min-width: 0;
}

.detail-item span {
  display: block;
  margin-bottom: 3px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.detail-item strong {
  display: block;
  overflow: hidden;
  font-size: 12px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.detail-item.wide {
  grid-column: span 2;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

@media (max-width: 1280px) {
  .date-range {
    width: 300px;
  }

  .detail-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
