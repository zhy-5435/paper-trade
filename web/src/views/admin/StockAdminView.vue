<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { EditPen, Plus, Refresh, Search } from '@element-plus/icons-vue'
import * as adminApi from '@/api/admin'
import * as stockApi from '@/api/stock'
import StockFormDialog from '@/components/admin/StockFormDialog.vue'
import { usePolling } from '@/composables/usePolling'
import type { Quote, Stock } from '@/types/api'
import {
  BOARD_LABELS,
  MARKET_LABELS,
  formatDate,
  stockStatusMeta,
} from '@/utils/format'
import { fmtPct, fmtPrice, signClass, toNumber } from '@/utils/money'

const stocks = ref<Stock[]>([])
const quotes = ref<Record<string, Quote>>({})
const search = ref('')
const stocksLoading = ref(false)
const refreshingQuotes = ref(false)
const dialogVisible = ref(false)
const editingStock = ref<Stock | null>(null)

const stockRows = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const filtered = keyword
    ? stocks.value.filter(
        (s) => s.stockCode.includes(keyword) || s.stockName.toLowerCase().includes(keyword),
      )
    : stocks.value
  return filtered.map((stock) => {
    const quote = quotes.value[stock.stockCode]
    return {
      ...stock,
      latestText: quote ? fmtPrice(quote.latestPrice) : '--',
      ratioText: quote ? fmtPct(quote.changeRatio) : '--',
      ratioClass: quote ? signClass(quote.changeRatio) : 'flat',
    }
  })
})

const counts = computed(() => ({
  listed: stocks.value.filter((s) => s.status === 1).length,
  suspended: stocks.value.filter((s) => s.status === 0).length,
  delisted: stocks.value.filter((s) => s.status === 2).length,
}))

function limitPct(ratio: string | number): string {
  return `${Math.round(toNumber(ratio) * 1000) / 10}%`
}

async function loadStocks(): Promise<void> {
  stocksLoading.value = true
  try {
    const page = await stockApi.listStocks({ page: 1, size: 200 })
    stocks.value = page.records
    await loadQuotes(true)
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    stocksLoading.value = false
  }
}

async function loadQuotes(silent = true): Promise<void> {
  const codes = stocks.value.map((s) => s.stockCode)
  if (!codes.length) return
  const list = await stockApi.batchQuotes(codes, { silent })
  const map: Record<string, Quote> = {}
  for (const quote of list) map[quote.stockCode] = quote
  quotes.value = map
}

async function refreshQuotes(): Promise<void> {
  refreshingQuotes.value = true
  try {
    const count = await adminApi.refreshQuotes()
    ElMessage.success(`已刷新 ${count} 只股票行情`)
    await loadQuotes(true)
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    refreshingQuotes.value = false
  }
}

function openCreate(): void {
  editingStock.value = null
  dialogVisible.value = true
}

function openEdit(stock: Stock): void {
  editingStock.value = stock
  dialogVisible.value = true
}

async function changeStatus(stock: Stock, status: number): Promise<void> {
  const label = status === 0 ? '停牌' : status === 1 ? '复牌' : '退市'
  const extra =
    status === 2
      ? '退市后该股票将无法继续交易，请确认。'
      : status === 0
        ? '停牌后该股票在交易页将禁止下单。'
        : '复牌后该股票恢复正常交易。'
  try {
    await ElMessageBox.confirm(`${extra}\n\n确认将 ${stock.stockCode} ${stock.stockName} 设为「${label}」？`, `${label}确认`, {
      type: status === 2 ? 'error' : 'warning',
      confirmButtonText: `确认${label}`,
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    await adminApi.updateStockStatus(stock.stockCode, status)
    ElMessage.success(`${stock.stockName} 已${label}`)
    await loadStocks()
  } catch {
    // 拦截器已提示
  }
}

onMounted(() => {
  void loadStocks()
})

usePolling(() => loadQuotes(true), { interval: 5000, delay: 5200 })
</script>

<template>
  <div class="page admin-stock-page">
    <div class="page-head">
      <div>
        <h1>股票管理</h1>
        <p>
          上市 {{ counts.listed }} 只 · 停牌 {{ counts.suspended }} 只 · 退市 {{ counts.delisted }} 只 ·
          停复牌与行情刷新均写入操作审计
        </p>
      </div>
      <div class="page-actions">
        <el-button :icon="Refresh" :loading="refreshingQuotes" @click="refreshQuotes">刷新行情</el-button>
        <el-button type="primary" :icon="Plus" @click="openCreate">新增股票</el-button>
      </div>
    </div>

    <section class="panel">
      <div class="panel-head">
        <div class="panel-title">股票列表 <span class="sub">行情 5s 轮询</span></div>
        <el-input
          v-model="search"
          placeholder="搜索代码 / 名称"
          :prefix-icon="Search"
          clearable
          class="admin-search"
        />
      </div>

      <el-table v-loading="stocksLoading" :data="stockRows" row-key="stockCode" :show-overflow-tooltip="true">
        <el-table-column label="股票" min-width="165">
          <template #default="{ row }">
            <div class="stock-cell">
              <span class="stock-name">{{ row.stockName }}</span>
              <span class="mono stock-code">{{ row.stockCode }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="市场 / 板块" width="120">
          <template #default="{ row }">
            {{ MARKET_LABELS[row.market] }} · {{ BOARD_LABELS[row.boardType] }}
          </template>
        </el-table-column>
        <el-table-column label="发行价" width="92" align="right">
          <template #default="{ row }"><span class="num">{{ fmtPrice(row.issuePrice) }}</span></template>
        </el-table-column>
        <el-table-column label="涨跌幅限制" width="100" align="right">
          <template #default="{ row }"><span class="num">{{ limitPct(row.priceLimitRatio) }}</span></template>
        </el-table-column>
        <el-table-column label="每手" width="76" align="right">
          <template #default="{ row }"><span class="num">{{ row.lotSize }}</span></template>
        </el-table-column>
        <el-table-column label="最新价" width="92" align="right">
          <template #default="{ row }">
            <span class="num" :class="row.ratioClass">{{ row.latestText }}</span>
          </template>
        </el-table-column>
        <el-table-column label="涨跌幅" width="92" align="right">
          <template #default="{ row }">
            <span class="num" :class="row.ratioClass">{{ row.ratioText }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="92">
          <template #default="{ row }">
            <span class="status-tag" :class="stockStatusMeta(row.status).className">
              <span class="dot" />{{ stockStatusMeta(row.status).label }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="上市日期" width="112">
          <template #default="{ row }"><span class="num">{{ formatDate(row.listDate) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="196" fixed="right" align="right">
          <template #default="{ row }">
            <el-button link type="primary" :icon="EditPen" @click="openEdit(row)">编辑</el-button>
            <el-button
              v-if="row.status !== 1"
              link
              type="warning"
              @click="changeStatus(row, 1)"
            >
              复牌
            </el-button>
            <el-button v-else link type="warning" @click="changeStatus(row, 0)">停牌</el-button>
            <el-button v-if="row.status !== 2" link type="danger" @click="changeStatus(row, 2)">
              退市
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <div class="empty-block">
            <span class="icon">∅</span>
            暂无股票，点击右上角新增
          </div>
        </template>
      </el-table>
    </section>

    <StockFormDialog v-model="dialogVisible" :stock="editingStock" @saved="loadStocks" />
  </div>
</template>

<style scoped>
.admin-search {
  width: 240px;
}

.stock-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.stock-name {
  font-size: 13px;
  font-weight: 550;
}

.stock-code {
  color: var(--text-placeholder);
  font-size: 10px;
}
</style>
