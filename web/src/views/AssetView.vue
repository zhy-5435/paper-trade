<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Minus, Plus, Refresh } from '@element-plus/icons-vue'
import * as positionApi from '@/api/position'
import AccountFlowsPanel from '@/components/asset/AccountFlowsPanel.vue'
import AssetSummaryCards from '@/components/asset/AssetSummaryCards.vue'
import MoneyDialog from '@/components/asset/MoneyDialog.vue'
import PositionTable from '@/components/asset/PositionTable.vue'
import { usePolling } from '@/composables/usePolling'
import { useStockLookup } from '@/composables/useStockLookup'
import { useAccountStore } from '@/stores/account'
import type { Position } from '@/types/api'
import { toNumber } from '@/utils/money'

const accountStore = useAccountStore()
const { stockName, fetchStocks } = useStockLookup()

const positions = ref<Position[]>([])
const positionsLoading = ref(false)
const moneyVisible = ref(false)
const moneyMode = ref<'deposit' | 'withdraw'>('deposit')
const flowsPane = ref<{ refreshFund: () => void } | null>(null)

const summary = computed(() => accountStore.summary)
const available = computed(() => toNumber(summary.value?.availableAmount))

async function loadPositions(silent = true): Promise<void> {
  if (!silent) positionsLoading.value = true
  try {
    positions.value = await positionApi.listPositions({ silent })
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    if (!silent) positionsLoading.value = false
  }
}

async function reload(silent = true): Promise<void> {
  await Promise.allSettled([accountStore.refresh(silent, 3000), loadPositions(true)])
}

function openMoney(mode: 'deposit' | 'withdraw'): void {
  moneyMode.value = mode
  moneyVisible.value = true
}

function onMoneyChanged(): void {
  void Promise.allSettled([
    reload(true),
    Promise.resolve(flowsPane.value?.refreshFund()),
  ])
}

onMounted(() => {
  void accountStore.refresh(false)
  void fetchStocks(true).catch(() => {
    // 股票名称仅用于展示
  })
  void loadPositions(true)
})

usePolling(() => reload(true), { interval: 5000, delay: 5200 })
</script>

<template>
  <div class="page asset-page">
    <div class="page-head">
      <div>
        <h1>资产中心</h1>
        <p>资金、持仓与流水实时轮询 · 出入金使用 requestId 幂等提交</p>
      </div>
      <div class="page-actions">
        <el-button :icon="Refresh" @click="reload(false)">刷新</el-button>
        <el-button :icon="Minus" @click="openMoney('withdraw')">出金</el-button>
        <el-button type="primary" :icon="Plus" @click="openMoney('deposit')">入金</el-button>
      </div>
    </div>

    <AssetSummaryCards :summary="summary" />

    <PositionTable
      :positions="positions"
      :loading="positionsLoading"
      :stock-name="stockName"
      @refresh="loadPositions(false)"
    />

    <AccountFlowsPanel ref="flowsPane" :stock-name="stockName" />

    <MoneyDialog
      v-model="moneyVisible"
      :mode="moneyMode"
      :available="available"
      @changed="onMoneyChanged"
    />
  </div>
</template>
