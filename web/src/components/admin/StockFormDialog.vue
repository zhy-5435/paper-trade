<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import * as adminApi from '@/api/admin'
import type { Stock } from '@/types/api'
import { toNumber } from '@/utils/money'

const props = defineProps<{
  modelValue: boolean
  stock: Stock | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: []
}>()

const mode = computed(() => (props.stock ? 'edit' : 'create'))
const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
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
const submitting = ref(false)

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

function resetForm(stock: Stock | null): void {
  if (stock) {
    form.stockCode = stock.stockCode
    form.stockName = stock.stockName
    form.market = stock.market
    form.boardType = stock.boardType
    form.issuePrice = toNumber(stock.issuePrice)
    form.priceLimitPct = Math.round(toNumber(stock.priceLimitRatio) * 1000) / 10
    form.lotSize = stock.lotSize
    form.listDate = stock.listDate ?? ''
  } else {
    form.stockCode = ''
    form.stockName = ''
    form.market = 1
    form.boardType = 1
    form.issuePrice = 10
    form.priceLimitPct = 10
    form.lotSize = 100
    form.listDate = ''
  }
}

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    resetForm(props.stock)
    void nextTick(() => formRef.value?.clearValidate())
  },
)

async function submit(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    const ratio = (form.priceLimitPct / 100).toFixed(4)
    if (mode.value === 'create') {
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
    visible.value = false
    emit('saved')
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="mode === 'create' ? '新增股票' : '编辑股票'"
    width="580px"
    append-to-body
    destroy-on-close
  >
    <el-form ref="formRef" :model="form" :rules="rules" label-position="top">
      <div class="form-grid">
        <el-form-item label="股票代码" prop="stockCode">
          <el-input v-model="form.stockCode" :disabled="mode === 'edit'" maxlength="6" placeholder="6 位数字" />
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
            :disabled="mode === 'edit'"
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
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="submit">
        {{ mode === 'create' ? '新增' : '保存' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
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
