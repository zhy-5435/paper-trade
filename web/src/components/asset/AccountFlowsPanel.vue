<script setup lang="ts">
import { onMounted, ref } from 'vue'
import * as accountApi from '@/api/account'
import * as positionApi from '@/api/position'
import type {
  FundFlow,
  FundFlowQueryParams,
  PositionFlow,
  PositionFlowQueryParams,
} from '@/types/api'
import {
  BIZ_TYPE_LABELS,
  FLOW_TYPE_LABELS,
  POSITION_CHANGE_LABELS,
  formatDateTime,
} from '@/utils/format'
import { fmtAmount, fmtPrice, fmtSigned, signClass } from '@/utils/money'

defineProps<{
  stockName: (code: string) => string
}>()

const flowTab = ref<'fund' | 'position'>('fund')

const fundFlowType = ref<number | undefined>()
const fundRecords = ref<FundFlow[]>([])
const fundTotal = ref(0)
const fundPage = ref(1)
const fundPageSize = ref(10)
const fundLoading = ref(false)

const positionFlowRecords = ref<PositionFlow[]>([])
const positionFlowTotal = ref(0)
const positionFlowPage = ref(1)
const positionFlowPageSize = ref(10)
const positionFlowLoading = ref(false)

async function loadFundFlows(silent = true): Promise<void> {
  if (!silent) fundLoading.value = true
  try {
    const params: FundFlowQueryParams = {
      page: fundPage.value,
      size: fundPageSize.value,
    }
    if (fundFlowType.value !== undefined) params.flowType = fundFlowType.value
    const res = await accountApi.listFlows(params, { silent })
    fundRecords.value = res.records
    fundTotal.value = res.total
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) fundLoading.value = false
  }
}

async function loadPositionFlows(silent = true): Promise<void> {
  if (!silent) positionFlowLoading.value = true
  try {
    const params: PositionFlowQueryParams = {
      page: positionFlowPage.value,
      size: positionFlowPageSize.value,
    }
    const res = await positionApi.listPositionFlows(params, { silent })
    positionFlowRecords.value = res.records
    positionFlowTotal.value = res.total
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) positionFlowLoading.value = false
  }
}

function onFlowTypeChange(): void {
  fundPage.value = 1
  void loadFundFlows(false)
}

function onFundPageChange(): void {
  void loadFundFlows(false)
}

function onFundSizeChange(): void {
  fundPage.value = 1
  void loadFundFlows(false)
}

function onPositionPageChange(): void {
  void loadPositionFlows(false)
}

function onPositionSizeChange(): void {
  positionFlowPage.value = 1
  void loadPositionFlows(false)
}

onMounted(() => {
  void loadFundFlows(false)
  void loadPositionFlows(false)
})

defineExpose({
  refreshFund: () => loadFundFlows(true),
})
</script>

<template>
  <section class="panel flows-panel">
    <div class="panel-head">
      <div class="panel-title">账户流水</div>
      <span class="flow-hint">按时间倒序 · 分页查询</span>
    </div>
    <el-tabs v-model="flowTab" class="flow-tabs">
      <el-tab-pane label="资金流水" name="fund">
        <div class="flow-toolbar">
          <el-select
            v-model="fundFlowType"
            clearable
            placeholder="全部类型"
            class="type-select"
            @change="onFlowTypeChange"
          >
            <el-option
              v-for="(label, key) in FLOW_TYPE_LABELS"
              :key="key"
              :label="label"
              :value="Number(key)"
            />
          </el-select>
        </div>
        <el-table v-loading="fundLoading" :data="fundRecords" :show-overflow-tooltip="true">
          <el-table-column label="时间" width="168">
            <template #default="{ row }">
              <span class="num">{{ formatDateTime(row.createTime) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="类型" width="96">
            <template #default="{ row }">{{ FLOW_TYPE_LABELS[row.flowType] ?? row.flowType }}</template>
          </el-table-column>
          <el-table-column label="变动金额" width="120" align="right">
            <template #default="{ row }">
              <span class="num" :class="signClass(row.changeBalance)">
                {{ fmtSigned(row.changeBalance) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="变动冻结" width="110" align="right">
            <template #default="{ row }">
              <span class="num">{{ fmtSigned(row.changeFrozen) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="余额后" width="120" align="right">
            <template #default="{ row }"><span class="num">{{ fmtAmount(row.balanceAfter) }}</span></template>
          </el-table-column>
          <el-table-column label="业务" width="90">
            <template #default="{ row }">{{ BIZ_TYPE_LABELS[row.bizType] ?? row.bizType }}</template>
          </el-table-column>
          <el-table-column label="业务单号" min-width="150">
            <template #default="{ row }">
              <span class="mono subtle-text">{{ row.bizNo || '--' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="备注" min-width="130">
            <template #default="{ row }">
              <span class="muted">{{ row.remark || '--' }}</span>
            </template>
          </el-table-column>
          <template #empty><div class="empty-block">暂无资金流水</div></template>
        </el-table>
        <div class="pager">
          <el-pagination
            v-model:current-page="fundPage"
            v-model:page-size="fundPageSize"
            :total="fundTotal"
            :page-sizes="[10, 20, 50]"
            layout="total, sizes, prev, pager, next"
            @current-change="onFundPageChange"
            @size-change="onFundSizeChange"
          />
        </div>
      </el-tab-pane>

      <el-tab-pane label="持仓流水" name="position">
        <el-table v-loading="positionFlowLoading" :data="positionFlowRecords" :show-overflow-tooltip="true">
          <el-table-column label="时间" width="168">
            <template #default="{ row }">
              <span class="num">{{ formatDateTime(row.createTime) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="股票" width="130">
            <template #default="{ row }">
              <span>{{ stockName(row.stockCode) }}</span>
              <span class="mono table-code">{{ row.stockCode }}</span>
            </template>
          </el-table-column>
          <el-table-column label="类型" width="96">
            <template #default="{ row }">
              {{ POSITION_CHANGE_LABELS[row.changeType] ?? row.changeType }}
            </template>
          </el-table-column>
          <el-table-column label="变动数量" width="100" align="right">
            <template #default="{ row }"><span class="num">{{ fmtSigned(row.changeQty, 0) }}</span></template>
          </el-table-column>
          <el-table-column label="变动冻结" width="100" align="right">
            <template #default="{ row }"><span class="num">{{ fmtSigned(row.changeFrozen, 0) }}</span></template>
          </el-table-column>
          <el-table-column label="成交价" width="96" align="right">
            <template #default="{ row }">
              <span class="num">{{ row.dealPrice ? fmtPrice(row.dealPrice) : '--' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="持仓后" width="96" align="right">
            <template #default="{ row }"><span class="num">{{ row.totalQtyAfter }}</span></template>
          </el-table-column>
          <el-table-column label="成本后" width="120" align="right">
            <template #default="{ row }"><span class="num">{{ fmtAmount(row.costAfter) }}</span></template>
          </el-table-column>
          <el-table-column label="业务单号" min-width="160">
            <template #default="{ row }">
              <span class="mono subtle-text">{{ row.bizNo || '--' }}</span>
            </template>
          </el-table-column>
          <template #empty><div class="empty-block">暂无持仓流水</div></template>
        </el-table>
        <div class="pager">
          <el-pagination
            v-model:current-page="positionFlowPage"
            v-model:page-size="positionFlowPageSize"
            :total="positionFlowTotal"
            :page-sizes="[10, 20, 50]"
            layout="total, sizes, prev, pager, next"
            @current-change="onPositionPageChange"
            @size-change="onPositionSizeChange"
          />
        </div>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<style scoped>
.flows-panel {
  margin-bottom: 14px;
  overflow: hidden;
}

.flow-hint {
  color: var(--text-placeholder);
  font-size: 11px;
}

.flow-tabs :deep(.el-tabs__header) {
  margin: 0;
  padding: 0 20px;
  border-bottom: 1px solid var(--border-light);
}

.flow-tabs :deep(.el-tabs__nav-wrap::after) {
  display: none;
}

.flow-tabs :deep(.el-tabs__content) {
  padding: 14px 20px 18px;
}

.flow-toolbar {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.type-select {
  width: 150px;
}

.table-code {
  margin-left: 8px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.subtle-text {
  color: var(--text-placeholder);
  font-size: 10px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}
</style>
