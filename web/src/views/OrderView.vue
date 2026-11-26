<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import * as dealApi from '@/api/deal'
import * as orderApi from '@/api/order'
import * as stockApi from '@/api/stock'
import OrderStatusTag from '@/components/OrderStatusTag.vue'
import { useAccountStore } from '@/stores/account'
import type { Deal, Order, OrderQueryParams, Stock } from '@/types/api'
import { ORDER_STATUS, directionClass, directionLabel, formatDateTime } from '@/utils/format'
import { fmtAmount, fmtPrice } from '@/utils/money'

const accountStore = useAccountStore()

const tab = ref<'orders' | 'deals'>('orders')
const stocks = ref<Stock[]>([])

const orders = ref<Order[]>([])
const orderTotal = ref(0)
const orderPage = ref(1)
const orderPageSize = ref(10)
const orderStatus = ref<number | undefined>()
const dateRange = ref<string[]>([])
const orderLoading = ref(false)

const deals = ref<Deal[]>([])
const dealTotal = ref(0)
const dealPage = ref(1)
const dealPageSize = ref(10)
const dealStockCode = ref('')
const dealLoading = ref(false)

const stockMap = computed<Record<string, Stock>>(() =>
  Object.fromEntries(stocks.value.map((s) => [s.stockCode, s])),
)

const statusOptions = computed(() =>
  Object.entries(ORDER_STATUS).map(([value, meta]) => ({
    value: Number(value),
    label: meta.label,
  })),
)

function stockName(code: string): string {
  return stockMap.value[code]?.stockName ?? code
}

async function loadStocks(): Promise<void> {
  try {
    const page = await stockApi.listStocks({ page: 1, size: 200 }, { silent: true })
    stocks.value = page.records
  } catch {
    // 股票名称仅用于展示
  }
}

async function loadOrders(silent = true): Promise<void> {
  if (!silent) orderLoading.value = true
  try {
    const params: OrderQueryParams = {
      page: orderPage.value,
      size: orderPageSize.value,
    }
    if (orderStatus.value !== undefined) params.status = orderStatus.value
    if (dateRange.value.length === 2) {
      params.startTime = dateRange.value[0]
      params.endTime = dateRange.value[1]
    }
    const res = await orderApi.listOrders(params, { silent })
    orders.value = res.records
    orderTotal.value = res.total
  } finally {
    if (!silent) orderLoading.value = false
  }
}

async function loadDeals(silent = true): Promise<void> {
  if (!silent) dealLoading.value = true
  try {
    const res = await dealApi.listDeals(
      {
        page: dealPage.value,
        size: dealPageSize.value,
        stockCode: dealStockCode.value.trim() || undefined,
      },
      { silent },
    )
    deals.value = res.records
    dealTotal.value = res.total
  } finally {
    if (!silent) dealLoading.value = false
  }
}

function queryOrders(): void {
  orderPage.value = 1
  void loadOrders(false)
}

function resetOrders(): void {
  orderStatus.value = undefined
  dateRange.value = []
  orderPage.value = 1
  void loadOrders(false)
}

function onOrderPageChange(): void {
  void loadOrders(false)
}

function onOrderSizeChange(): void {
  orderPage.value = 1
  void loadOrders(false)
}

function queryDeals(): void {
  dealPage.value = 1
  void loadDeals(false)
}

function resetDeals(): void {
  dealStockCode.value = ''
  queryDeals()
}

function onDealPageChange(): void {
  void loadDeals(false)
}

function onDealSizeChange(): void {
  dealPage.value = 1
  void loadDeals(false)
}

function refreshCurrent(): void {
  if (tab.value === 'orders') void loadOrders(false)
  else void loadDeals(false)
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
  void loadStocks()
  void loadOrders(false)
  void loadDeals(false)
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
          <div class="toolbar">
            <div class="filters">
              <el-select
                v-model="orderStatus"
                clearable
                placeholder="全部状态"
                class="status-select"
              >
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

          <el-table
            v-loading="orderLoading"
            :data="orders"
            row-key="orderNo"
            :show-overflow-tooltip="true"
          >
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
                <span class="strong">{{ stockName(row.stockCode) }}</span>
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
              v-model:current-page="orderPage"
              v-model:page-size="orderPageSize"
              :total="orderTotal"
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next"
              @current-change="onOrderPageChange"
              @size-change="onOrderSizeChange"
            />
          </div>
        </el-tab-pane>

        <el-tab-pane label="成交" name="deals">
          <div class="toolbar">
            <div class="filters">
              <el-input
                v-model="dealStockCode"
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

          <el-table v-loading="dealLoading" :data="deals" row-key="dealNo" :show-overflow-tooltip="true">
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
                <span class="strong">{{ stockName(row.stockCode) }}</span>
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
              v-model:current-page="dealPage"
              v-model:page-size="dealPageSize"
              :total="dealTotal"
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next"
              @current-change="onDealPageChange"
              @size-change="onDealSizeChange"
            />
          </div>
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

.code-input {
  width: 150px;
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