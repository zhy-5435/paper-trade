<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, SwitchButton, User } from '@element-plus/icons-vue'
import dayjs from 'dayjs'
import ProfileDialog from '@/components/ProfileDialog.vue'
import { useAccountStore } from '@/stores/account'
import { useAuthStore } from '@/stores/auth'
import {
  DEMO_ACCOUNTS,
  DEMO_PASSWORD,
  homePathForRole,
  type DemoUsername,
} from '@/utils/constants'
import { fmtAmount } from '@/utils/money'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const accountStore = useAccountStore()

const profileOpen = ref(false)
const switching = ref('')
const clock = ref(dayjs().format('YYYY-MM-DD HH:mm:ss'))
let clockTimer: number | undefined

const pageTitle = computed(() => route.meta.title ?? 'StockSim')
const avatarText = computed(() => (auth.displayName || 'U').slice(0, 1).toUpperCase())

function handleCommand(command: string): void {
  if (command === 'profile') {
    profileOpen.value = true
    return
  }
  if (command === 'logout') {
    void confirmLogout()
    return
  }
  if (command.startsWith('demo:')) {
    void switchDemo(command.slice(5) as DemoUsername)
  }
}

async function switchDemo(username: DemoUsername): Promise<void> {
  if (username === auth.username) {
    ElMessage.info('当前已是该账号')
    return
  }
  switching.value = username
  try {
    accountStore.reset()
    await auth.login({ username, password: DEMO_PASSWORD[username] })
    if (!auth.isAdmin) await accountStore.refresh(true)
    ElMessage.success(`已切换为 ${username}`)
    await router.replace(homePathForRole(auth.role))
  } catch {
    // 错误已由 http 拦截器提示
  } finally {
    switching.value = ''
  }
}

async function confirmLogout(): Promise<void> {
  try {
    await ElMessageBox.confirm('确认退出当前账号？', '退出登录', {
      type: 'warning',
      confirmButtonText: '退出',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  auth.logout()
  accountStore.reset()
  ElMessage.success('已退出登录')
  await router.replace('/login')
}

onMounted(() => {
  clockTimer = window.setInterval(() => {
    clock.value = dayjs().format('YYYY-MM-DD HH:mm:ss')
  }, 1000)
})

onUnmounted(() => {
  if (clockTimer) window.clearInterval(clockTimer)
})
</script>

<template>
  <header class="topbar">
    <div class="topbar-copy">
      <div class="crumb">StockSim / {{ pageTitle }}</div>
      <div class="title-row">
        <h1>{{ pageTitle }}</h1>
        <span class="mode-tag"><i /> 轮询模式</span>
      </div>
    </div>

    <div class="topbar-right">
      <div v-if="!auth.isAdmin" class="account-mini">
        <div class="mini-item">
          <span>总资产</span>
          <strong class="num">{{ accountStore.summary ? `¥${fmtAmount(accountStore.summary.totalAsset)}` : '--' }}</strong>
        </div>
        <span class="mini-sep" />
        <div class="mini-item">
          <span>可用资金</span>
          <strong class="num available">
            {{ accountStore.summary ? `¥${fmtAmount(accountStore.summary.availableAmount)}` : '--' }}
          </strong>
        </div>
      </div>
      <div v-else class="admin-chip">运营控制台</div>

      <span class="clock num">{{ clock }}</span>

      <el-dropdown trigger="click" @command="handleCommand">
        <button class="user-chip" :class="{ busy: switching }">
          <span class="avatar">{{ avatarText }}</span>
          <span class="user-copy">
            <strong>{{ auth.displayName }}</strong>
            <small>{{ auth.isAdmin ? '管理员' : `@${auth.username}` }}</small>
          </span>
          <el-icon class="arrow"><ArrowDown /></el-icon>
        </button>
        <template #dropdown>
          <el-dropdown-menu class="user-menu">
            <el-dropdown-item command="profile" :icon="User">个人资料</el-dropdown-item>
            <el-dropdown-item divided disabled class="menu-label-item">演示账号切换</el-dropdown-item>
            <el-dropdown-item
              v-for="account in DEMO_ACCOUNTS"
              :key="account.username"
              :command="`demo:${account.username}`"
              :disabled="Boolean(switching)"
            >
              <div class="dd-account" :class="{ current: auth.username === account.username }">
                <span class="dd-avatar">{{ account.username.slice(0, 1).toUpperCase() }}</span>
                <span class="dd-copy">
                  <strong>{{ account.username }}</strong>
                  <small>{{ account.desc }}</small>
                </span>
                <span v-if="auth.username === account.username" class="dd-current">当前</span>
              </div>
            </el-dropdown-item>
            <el-dropdown-item divided command="logout" :icon="SwitchButton">退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
  </header>

  <ProfileDialog v-model="profileOpen" />
</template>

<style scoped>
.topbar {
  position: sticky;
  top: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  height: 74px;
  flex-shrink: 0;
  padding: 0 28px;
  border-bottom: 1px solid var(--border-light);
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(10px);
}

.crumb {
  color: var(--text-placeholder);
  font-size: 10px;
  letter-spacing: 0.06em;
}

.title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 3px;
}

.title-row h1 {
  font-size: 18px;
  font-weight: 650;
  letter-spacing: -0.2px;
}

.mode-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 20px;
  padding: 0 8px;
  border-radius: 999px;
  background: #f2f8ff;
  color: #5b93d1;
  font-size: 10px;
  font-weight: 500;
}

.mode-tag i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--color-success);
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 18px;
}

.account-mini {
  display: flex;
  align-items: center;
  gap: 18px;
  padding: 7px 16px;
  border: 1px solid var(--border-light);
  border-radius: 9px;
  background: #fbfdff;
}

.mini-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.mini-item span {
  color: var(--text-placeholder);
  font-size: 10px;
}

.mini-item strong {
  font-size: 13px;
  font-weight: 600;
  letter-spacing: -0.1px;
}

.mini-item strong.available {
  color: var(--color-primary-dark);
}

.mini-sep {
  width: 1px;
  height: 22px;
  background: var(--border-light);
}

.admin-chip {
  height: 28px;
  padding: 0 11px;
  display: inline-flex;
  align-items: center;
  border: 1px solid #d9eaff;
  border-radius: 999px;
  background: #f5faff;
  color: var(--color-primary-dark);
  font-size: 11px;
  font-weight: 600;
}

.clock {
  color: var(--text-placeholder);
  font-size: 11px;
}

.user-chip {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 5px 8px 5px 5px;
  border: 1px solid transparent;
  border-radius: 9px;
  background: transparent;
  cursor: pointer;
  transition: all 0.16s ease;
}

.user-chip:hover {
  border-color: var(--border-light);
  background: var(--bg-grey);
}

.user-chip.busy {
  opacity: 0.6;
  pointer-events: none;
}

.avatar {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border-radius: 9px;
  background: linear-gradient(135deg, #e8f3ff, #d4e9ff);
  color: var(--color-primary-dark);
  font-size: 13px;
  font-weight: 700;
}

.user-copy {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  line-height: 1.25;
}

.user-copy strong {
  max-width: 110px;
  overflow: hidden;
  font-size: 12px;
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-copy small {
  color: var(--text-placeholder);
  font-size: 10px;
}

.arrow {
  color: var(--text-placeholder);
  font-size: 11px;
}

.user-menu {
  min-width: 220px;
}

.menu-label-item {
  color: var(--text-placeholder) !important;
  font-size: 10px;
  letter-spacing: 0.1em;
}

.dd-account {
  display: flex;
  align-items: center;
  gap: 9px;
  min-width: 180px;
}

.dd-avatar {
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 10px;
  font-weight: 700;
}

.dd-copy {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}

.dd-copy strong {
  font-size: 12px;
}

.dd-copy small {
  color: var(--text-placeholder);
  font-size: 10px;
}

.dd-current {
  margin-left: auto;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 9px;
}

.dd-account.current .dd-copy strong {
  color: var(--color-primary-dark);
}

@media (max-width: 1360px) {
  .account-mini {
    display: none;
  }
}

@media (max-width: 1100px) {
  .clock {
    display: none;
  }

  .topbar {
    padding: 0 20px;
  }
}
</style>
