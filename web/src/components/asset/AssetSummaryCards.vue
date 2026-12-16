<script setup lang="ts">
import { Coin, Lock, TrendCharts, Wallet } from '@element-plus/icons-vue'
import type { AccountSummary } from '@/types/api'
import { fmtAmount } from '@/utils/money'

defineProps<{
  summary: AccountSummary | null
}>()
</script>

<template>
  <div class="stats-grid">
    <div class="stat-card total">
      <div class="stat-top">
        <span class="stat-icon"><el-icon><Wallet /></el-icon></span>
        <span class="stat-label">总资产</span>
        <span class="stat-live"><i /> 5s</span>
      </div>
      <div class="stat-value num">
        ¥{{ summary ? fmtAmount(summary.totalAsset) : '--' }}
      </div>
      <div class="stat-foot">
        <span class="mono">{{ summary?.accountNo ?? '账户加载中' }}</span>
        <span>余额 + 持仓市值</span>
      </div>
    </div>

    <div class="stat-card">
      <div class="stat-top">
        <span class="stat-icon blue"><el-icon><TrendCharts /></el-icon></span>
        <span class="stat-label">可用资金</span>
      </div>
      <div class="stat-value num">
        ¥{{ summary ? fmtAmount(summary.availableAmount) : '--' }}
      </div>
      <div class="stat-foot"><span>可用于买入与出金</span></div>
    </div>

    <div class="stat-card">
      <div class="stat-top">
        <span class="stat-icon green"><el-icon><Coin /></el-icon></span>
        <span class="stat-label">账户余额</span>
      </div>
      <div class="stat-value num">
        ¥{{ summary ? fmtAmount(summary.balance) : '--' }}
      </div>
      <div class="stat-foot"><span>含挂单冻结部分</span></div>
    </div>

    <div class="stat-card">
      <div class="stat-top">
        <span class="stat-icon orange"><el-icon><Lock /></el-icon></span>
        <span class="stat-label">冻结资金</span>
      </div>
      <div class="stat-value num">
        ¥{{ summary ? fmtAmount(summary.frozenAmount) : '--' }}
      </div>
      <div class="stat-foot">
        <span>{{ summary?.status === 1 ? '账户状态正常' : '账户状态异常' }}</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.stats-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 14px;
  margin-bottom: 14px;
}

.stat-card {
  position: relative;
  overflow: hidden;
  min-height: 132px;
  padding: 16px 18px 14px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: #fff;
  box-shadow: 0 1px 2px rgba(29, 33, 41, 0.04);
}

.stat-card.total {
  border-color: #cfe6ff;
  background: linear-gradient(145deg, #eef7ff 0%, #ffffff 78%);
}

.stat-card.total::after {
  content: '';
  position: absolute;
  right: -34px;
  top: -46px;
  width: 132px;
  height: 132px;
  border-radius: 50%;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.18), transparent 68%);
}

.stat-top {
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-icon {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 15px;
}

.stat-icon.blue {
  background: #e8f3ff;
  color: #4096ff;
}

.stat-icon.green {
  background: #e8ffea;
  color: var(--color-success);
}

.stat-icon.orange {
  background: #fff3e6;
  color: var(--color-warning);
}

.stat-label {
  color: var(--text-second);
  font-size: 12px;
  font-weight: 500;
}

.stat-live {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  color: var(--color-success);
  font-size: 9px;
  font-weight: 600;
}

.stat-live i {
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: currentColor;
}

.stat-value {
  margin-top: 14px;
  font-size: 25px;
  font-weight: 650;
  letter-spacing: -0.6px;
  line-height: 1;
}

.stat-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 12px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.stat-foot .mono {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

@media (max-width: 1420px) {
  .stats-grid {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
