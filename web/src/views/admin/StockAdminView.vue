<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import { EditPen, Plus, Refresh, Search } from '@element-plus/icons-vue'
import * as adminApi from '@/api/admin'
import * as stockApi from '@/api/stock'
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

const dialog = reactive({
  visible: false,
  mode: 'create' as 'create' | 'edit',
  submitting: false,
})

const form = reactive({
  stockCode: '',
  stockName: '',
  market: 1,
  boardType: 1,
  issuePrice: 10,
  priceLimitPct: 10,
  lotSize: 100,
  listDate: '',
})

const formRef = ref<FormInstance>()

const rules: FormRules<typeof form> = {
  stockCode: [
    { required: true, message: '请输入股票代码', trigger: 'blur' },
    { pattern: /^\d{6}$/, message: '股票代码为 6 位数字', trigger: 'blur' },
  ],
  stockName: [
    { required: true, message: '请输入股票名称', trigger: 'blur' },
    { max: 32, message: '名称最多 32 个字符', trigger: 'blur' },
  ],
  market: [{ required: true, message: '请选择市场', trigger: 'change' }],
  boardType: [{ required: true, message: '请选择板块', trigger: 'change' }],
  issuePrice: [
    { required: true, message: '请输入发行价', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (Number(value) < 0.01) callback(new Error('发行价需不小于 0.01'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  priceLimitPct: [
    {
      validator: (_rule, value, callback) => {
        if (Number(value) < 1 || Number(value) > 50) callback(new Error('涨跌幅限制需在 1%–50%'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  lotSize: [{ required: true, message: '请输入每手股数', trigger: 'blur' }],
}

const filteredStocks = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  if (!keyword) return stocks.value
  return stocks.value.filter(
    (s) => s.stockCode.includes(keyword) || s.stockName.toLowerCase().includes(keyword),
  )
})

const stockRows = computed(() =>
  filteredStocks.value.map((stock) => {
    const quote = quotes.value[stock.stockCode]
    return {
      ...stock,
      latestText: quote ? fmtPrice(quote.latestPrice) : '--',
      ratioText: quote ? fmtPct(quote.changeRatio) : '--',
      ratioClass: quote ? signClass(quote.changeRatio) : 'flat',
    }
  }),
)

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
  } finally {
    refreshingQuotes.value = false
  }
}

function openCreate(): void {
  dialog.mode = 'create'
  dialog.visible = true
  form.stockCode = ''
  form.stockName = ''
  form.market = 1
  form.boardType = 1
  form.issuePrice = 10
  form.priceLimitPct = 10
  form.lotSize = 100
  form.listDate = ''
  formRef.value?.clearValidate()
}

function openEdit(stock: Stock): void {
  dialog.mode = 'edit'
  dialog.visible = true
  form.stockCode = stock.stockCode
  form.stockName = stock.stockName
  form.market = stock.market
  form.boardType = stock.boardType
  form.issuePrice = toNumber(stock.issuePrice)
  form.priceLimitPct = Math.round(toNumber(stock.priceLimitRatio) * 1000) / 10
  form.lotSize = stock.lotSize
  form.listDate = stock.listDate ?? ''
  formRef.value?.clearValidate()
}

async function submit(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  dialog.submitting = true
  try {
    const ratio = (form.priceLimitPct / 100).toFixed(4)
    if (dialog.mode === 'create') {
      await adminApi.createStock({
        stockCode: form.stockCode,
        stockName: form.stockName,
        market: form.market,
        boardType: form.boardType,
        issuePrice: form.issuePrice.toFixed(4),
        priceLimitRatio: ratio,
        lotSize: form.lotSize,
        listDate: form.listDate || null,
      })
      ElMessage.success(`已新增 ${form.stockCode} ${form.stockName}`)
    } else {
      await adminApi.updateStock({
        stockCode: form.stockCode,
        stockName: form.stockName,
        market: form.market,
        boardType: form.boardType,
        priceLimitRatio: ratio,
        lotSize: form.lotSize,
        listDate: form.listDate || null,
      })
      ElMessage.success(`已更新 ${form.stockCode} ${form.stockName}`)
    }
    dialog.visible = false
    await loadStocks()
  } finally {
    dialog.submitting = false
  }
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

    <el-dialog
      v-model="dialog.visible"
      :title="dialog.mode === 'create' ? '新增股票' : '编辑股票'"
      width="580px"
      append-to-body
      destroy-on-close
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-position="top">
        <div class="form-grid">
          <el-form-item label="股票代码" prop="stockCode">
            <el-input v-model="form.stockCode" :disabled="dialog.mode === 'edit'" maxlength="6" placeholder="6 位数字" />
          </el-form-item>
          <el-form-item label="股票名称" prop="stockName">
            <el-input v-model="form.stockName" maxlength="32" placeholder="如：浦发银行" />
          </el-form-item>
          <el-form-item label="市场" prop="market">
            <el-select v-model="form.market">
              <el-option label="沪市" :value="1" />
              <el-option label="深市" :value="2" />
              <el-option label="北交所（预留）" :value="3" />
            </el-select>
          </el-form-item>
          <el-form-item label="板块" prop="boardType">
            <el-select v-model="form.boardType">
              <el-option label="主板" :value="1" />
              <el-option label="创业板" :value="2" />
              <el-option label="科创板" :value="3" />
              <el-option label="北交所" :value="4" />
            </el-select>
          </el-form-item>
          <el-form-item label="发行价（仅新增可设）" prop="issuePrice">
            <el-input-number
              v-model="form.issuePrice"
              :min="0.01"
              :step="0.1"
              :precision="2"
              :disabled="dialog.mode === 'edit'"
              controls-position="right"
              class="full"
            />
          </el-form-item>
          <el-form-item label="涨跌幅限制（%）" prop="priceLimitPct">
            <el-input-number
              v-model="form.priceLimitPct"
              :min="1"
              :max="50"
              :step="1"
              :precision="0"
              controls-position="right"
              class="full"
            />
          </el-form-item>
          <el-form-item label="每手股数" prop="lotSize">
            <el-input-number
              v-model="form.lotSize"
              :min="1"
              :step="100"
              :precision="0"
              controls-position="right"
              class="full"
            />
          </el-form-item>
          <el-form-item label="上市日期">
            <el-date-picker
              v-model="form.listDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择日期"
              class="full"
            />
          </el-form-item>
        </div>
      </el-form>
      <p class="dialog-tip">
        新增股票会自动初始化当日行情；后端更新接口不支持修改发行价，编辑时该字段只读。
      </p>
      <template #footer>
        <el-button @click="dialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="dialog.submitting" @click="submit">
          {{ dialog.mode === 'create' ? '新增' : '保存' }}
        </el-button>
      </template>
    </el-dialog>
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

.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 2px 16px;
}

.form-grid :deep(.el-form-item) {
  margin-bottom: 16px;
}

.form-grid :deep(.el-form-item__label) {
  padding-bottom: 5px;
  color: var(--text-second);
  font-size: 12px;
}

.full {
  width: 100%;
}

.dialog-tip {
  color: var(--text-placeholder);
  font-size: 11px;
  line-height: 1.6;
}

@media (max-width: 900px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
}
</style>