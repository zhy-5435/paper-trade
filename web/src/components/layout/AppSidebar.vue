<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { Calendar, DataLine, Management, Tickets, Wallet } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const auth = useAuthStore()

const userMenu = [
  { path: '/trade', label: '交易工作台', icon: DataLine, hint: '行情 · 下单 · 挂单' },
  { path: '/assets', label: '资产中心', icon: Wallet, hint: '资金 · 持仓 · 流水' },
  { path: '/orders', label: '订单与成交', icon: Tickets, hint: '查询 · 详情 · 撤单' },
]

const adminMenu = [
  { path: '/admin/stocks', label: '股票管理', icon: Management, hint: '新增 · 停复牌 · 行情' },
  { path: '/admin/settlement', label: '日切清算', icon: Calendar, hint: '过期撤单 · 推进交易日' },
]

const menus = computed(() => (auth.isAdmin ? adminMenu : userMenu))
</script>

<template>
  <aside class="sidebar">
    <div class="logo-area">
      <span class="logo-mark">
        <svg viewBox="0 0 32 32" aria-hidden="true">
          <path d="M8 21.5V17h3v4.5zm6.5 0V11h3v10.5zm6.5 0V14h3v7.5z" fill="currentColor" />
          <path d="M7 24h18" stroke="currentColor" stroke-width="2" stroke-linecap="round" opacity=".65" />
        </svg>
      </span>
      <span class="logo-text">
        <strong>StockSim</strong>
        <small>{{ auth.isAdmin ? 'ADMIN CONSOLE' : 'PAPER TRADE' }}</small>
      </span>
    </div>

    <nav class="menu-area">
      <div class="menu-label">{{ auth.isAdmin ? '管理' : '交易' }}</div>
      <el-menu :default-active="route.path" router class="side-menu">
        <el-menu-item v-for="item in menus" :key="item.path" :index="item.path">
          <el-icon><component :is="item.icon" /></el-icon>
          <div class="menu-copy">
            <span>{{ item.label }}</span>
            <small>{{ item.hint }}</small>
          </div>
        </el-menu-item>
      </el-menu>
    </nav>

    <div class="sidebar-note">
      <template v-if="auth.isAdmin">
        <span class="note-title">管理操作可追溯</span>
        <p>停复牌、行情刷新与日切均写入操作审计日志。</p>
      </template>
      <template v-else>
        <span class="note-title">演示提示</span>
        <p>用 user01 买入、user02 卖出，可以观察对手盘撮合与成交价。</p>
        <div class="note-chips">
          <span>user01</span>
          <span>user02</span>
        </div>
      </template>
    </div>
  </aside>
</template>

<style scoped>
.sidebar {
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  width: 224px;
  height: 100vh;
  flex-shrink: 0;
  border-right: 1px solid var(--border-light);
  background: #fff;
}

.logo-area {
  display: flex;
  align-items: center;
  gap: 11px;
  height: 74px;
  padding: 0 18px;
  border-bottom: 1px solid var(--border-light);
}

.logo-mark {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: linear-gradient(135deg, #69b1ff, #4096ff);
  color: #fff;
  box-shadow: 0 6px 14px rgba(64, 150, 255, 0.24);
}

.logo-mark svg {
  width: 21px;
  height: 21px;
}

.logo-text {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}

.logo-text strong {
  font-size: 16px;
  letter-spacing: -0.2px;
}

.logo-text small {
  margin-top: 3px;
  color: var(--text-placeholder);
  font-size: 8px;
  font-weight: 600;
  letter-spacing: 0.18em;
}

.menu-area {
  flex: 1;
  padding: 16px 12px;
  overflow-y: auto;
}

.menu-label {
  padding: 0 10px 8px;
  color: var(--text-placeholder);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.14em;
  text-transform: uppercase;
}

.side-menu {
  border-right: none;
}

.side-menu :deep(.el-menu-item) {
  height: 48px;
  margin-bottom: 4px;
  padding: 0 12px !important;
  border-radius: 8px;
  color: var(--text-second);
  line-height: 1.2;
}

.side-menu :deep(.el-menu-item:hover) {
  background: #f5f9ff;
  color: var(--text-main);
}

.side-menu :deep(.el-menu-item.is-active) {
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
}

.side-menu :deep(.el-menu-item .el-icon) {
  margin-right: 10px;
  font-size: 17px;
}

.menu-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.menu-copy span {
  font-size: 13px;
  font-weight: 550;
}

.menu-copy small {
  color: var(--text-placeholder);
  font-size: 10px;
  font-weight: 400;
}

.side-menu :deep(.el-menu-item.is-active) .menu-copy small {
  color: #6ea8e6;
}

.sidebar-note {
  margin: 12px;
  padding: 13px 14px;
  border: 1px solid #e4f0ff;
  border-radius: 9px;
  background: linear-gradient(160deg, #f5faff, #ffffff);
}

.note-title {
  display: block;
  color: var(--color-primary-dark);
  font-size: 11px;
  font-weight: 650;
  letter-spacing: 0.02em;
}

.sidebar-note p {
  margin-top: 6px;
  color: var(--text-second);
  font-size: 11px;
  line-height: 1.6;
}

.note-chips {
  display: flex;
  gap: 6px;
  margin-top: 8px;
}

.note-chips span {
  padding: 2px 7px;
  border-radius: 4px;
  background: #fff;
  border: 1px solid #dbeaff;
  color: var(--color-primary-dark);
  font-size: 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

@media (max-width: 1360px) {
  .sidebar {
    width: 206px;
  }
}
</style>
