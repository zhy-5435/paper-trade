<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import * as accountApi from '@/api/account'
import { fmtAmount } from '@/utils/money'
import { newRequestId } from '@/utils/requestId'

const props = defineProps<{
  modelValue: boolean
  mode: 'deposit' | 'withdraw'
  available: number
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  changed: []
}>()

const amount = ref<number | null>(null)
const requestId = ref('')
const submitting = ref(false)

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})
const quickAmounts = computed(() =>
  props.mode === 'deposit' ? [10000, 50000, 100000] : [1000, 5000, 10000],
)
const moneyMax = computed(() =>
  props.mode === 'withdraw' ? Math.floor(props.available * 100) / 100 : undefined,
)

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    amount.value = null
    requestId.value = newRequestId()
  },
)

watch(amount, () => {
  if (props.modelValue && !submitting.value) requestId.value = newRequestId()
})

async function submitMoney(): Promise<void> {
  const value = amount.value
  if (!value || value < 0.01) {
    ElMessage.warning('请输入不小于 0.01 的金额')
    return
  }
  if (props.mode === 'withdraw' && value > props.available) {
    ElMessage.warning(`可出金金额为 ¥${fmtAmount(props.available)}`)
    return
  }
  submitting.value = true
  try {
    const payload = { requestId: requestId.value, amount: value.toFixed(2) }
    const flow =
      props.mode === 'deposit'
        ? await accountApi.deposit(payload)
        : await accountApi.withdraw(payload)
    ElMessage.success(`${props.mode === 'deposit' ? '入金' : '出金'}成功，流水号 ${flow.flowNo}`)
    visible.value = false
    emit('changed')
  } catch {
    // 错误已由 http 拦截器提示，保留弹窗便于重试（requestId 不变仍幂等）
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="mode === 'deposit' ? '模拟入金' : '模拟出金'"
    width="420px"
    append-to-body
  >
    <div class="money-balance">
      <div>
        <span>当前可用资金</span>
        <strong class="num">¥{{ fmtAmount(available) }}</strong>
      </div>
      <span class="money-badge">{{ mode === 'deposit' ? '入金' : '出金' }}</span>
    </div>
    <label class="money-label">{{ mode === 'deposit' ? '入金金额' : '出金金额' }}</label>
    <el-input-number
      v-model="amount"
      :min="0.01"
      :max="moneyMax"
      :precision="2"
      :step="1000"
      controls-position="right"
      class="money-input"
    />
    <div class="quick-amounts">
      <button v-for="item in quickAmounts" :key="item" type="button" @click="amount = item">
        ¥{{ fmtAmount(item, 0) }}
      </button>
      <button
        v-if="mode === 'withdraw'"
        type="button"
        @click="amount = Math.floor(available * 100) / 100"
      >
        全部
      </button>
    </div>
    <p class="money-tip">提交会自动携带 requestId，重复点击或网络重试不会重复记账。</p>

    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="submitMoney">
        确认{{ mode === 'deposit' ? '入金' : '出金' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.money-balance {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  margin-bottom: 16px;
  border-radius: 9px;
  background: var(--color-primary-light);
}

.money-balance > div {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.money-balance span {
  color: var(--text-second);
  font-size: 11px;
}

.money-balance strong {
  font-size: 17px;
  font-weight: 650;
}

.money-badge {
  padding: 3px 9px;
  border-radius: 999px;
  background: #fff;
  color: var(--color-primary-dark) !important;
  font-size: 10px !important;
  font-weight: 600;
}

.money-label {
  display: block;
  margin-bottom: 7px;
  font-size: 12px;
  font-weight: 550;
}

.money-input {
  width: 100%;
}

.quick-amounts {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.quick-amounts button {
  flex: 1;
  height: 30px;
  border: 1px solid var(--border-light);
  border-radius: 6px;
  background: #fbfcfe;
  color: var(--text-second);
  font-size: 11px;
  cursor: pointer;
  transition: all 0.14s ease;
}

.quick-amounts button:hover {
  border-color: #b9d9ff;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
}

.money-tip {
  margin-top: 12px;
  color: var(--text-placeholder);
  font-size: 10px;
  line-height: 1.6;
}
</style>
