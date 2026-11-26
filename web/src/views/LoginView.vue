<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import {
  ArrowRight,
  Connection,
  Lock,
  Timer,
  TrendCharts,
  User,
  Wallet,
} from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { DEMO_ACCOUNTS, homePathForRole } from '@/utils/constants'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

const activeTab = ref<'login' | 'register'>('login')
const loading = ref(false)
const registerLoading = ref(false)

const loginFormRef = ref<FormInstance>()
const registerFormRef = ref<FormInstance>()

const loginForm = reactive({
  username: '',
  password: '',
})

const registerForm = reactive({
  username: '',
  password: '',
  confirm: '',
  nickname: '',
  phone: '',
  email: '',
})

const loginRules: FormRules<typeof loginForm> = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}

const registerRules: FormRules<typeof registerForm> = {
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
    { min: 3, max: 50, message: '用户名长度需在 3–50 之间', trigger: 'blur' },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, max: 64, message: '密码长度需在 6–64 之间', trigger: 'blur' },
  ],
  confirm: [
    { required: true, message: '请再次输入密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (value !== registerForm.password) callback(new Error('两次输入的密码不一致'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  phone: [{ pattern: /^1\d{10}$/, message: '请输入 11 位手机号', trigger: 'blur' }],
  email: [{ type: 'email', message: '邮箱格式不正确', trigger: 'blur' }],
}

const brandTicker = [
  { code: '600000', name: '浦发银行', price: '10.10', ratio: '+1.00%', up: true },
  { code: '000001', name: '平安银行', price: '11.88', ratio: '-0.67%', up: false },
  { code: '300059', name: '东方财富', price: '15.60', ratio: '+3.31%', up: true },
]

function fillDemo(account: (typeof DEMO_ACCOUNTS)[number]): void {
  activeTab.value = 'login'
  loginForm.username = account.username
  loginForm.password = account.password
  ElMessage.info(`已填入演示账号 ${account.username}，点击登录即可`)
}

async function submitLogin(): Promise<void> {
  const valid = await loginFormRef.value?.validate().catch(() => false)
  if (!valid) return
  loading.value = true
  try {
    const session = await auth.login({ ...loginForm })
    ElMessage.success(`欢迎回来，${session.nickname || session.username}`)
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : ''
    await router.replace(redirect || homePathForRole(session.role))
  } finally {
    loading.value = false
  }
}

async function submitRegister(): Promise<void> {
  const valid = await registerFormRef.value?.validate().catch(() => false)
  if (!valid) return
  registerLoading.value = true
  try {
    await auth.register({
      username: registerForm.username,
      password: registerForm.password,
      nickname: registerForm.nickname || undefined,
      phone: registerForm.phone || undefined,
      email: registerForm.email || undefined,
    })
    ElMessage.success('注册成功')
    loginForm.username = registerForm.username
    loginForm.password = ''
    activeTab.value = 'login'
  } finally {
    registerLoading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <section class="brand">
      <div class="brand-grid" />
      <div class="brand-glow brand-glow-a" />
      <div class="brand-glow brand-glow-b" />

      <div class="brand-top">
        <span class="brand-logo">
          <svg viewBox="0 0 32 32" aria-hidden="true">
            <path d="M8 21.5V17h3v4.5zm6.5 0V11h3v10.5zm6.5 0V14h3v7.5z" fill="currentColor" />
            <path d="M7 24h18" stroke="currentColor" stroke-width="2" stroke-linecap="round" opacity=".65" />
          </svg>
        </span>
        <div class="brand-word">
          <strong>StockSim</strong>
          <span>PAPER TRADE</span>
        </div>
      </div>

      <div class="brand-copy">
        <span class="live-pill"><i /> 演示环境 · 3s 轮询模式</span>
        <h1>股票模拟交易与清算系统</h1>
        <div class="feature-row">
          <div class="feature">
            <span class="feature-icon"><el-icon><Connection /></el-icon></span>
            <div><strong>撮合闭环</strong><small>双向挂单 · 成交回报</small></div>
          </div>
          <div class="feature">
            <span class="feature-icon"><el-icon><Wallet /></el-icon></span>
            <div><strong>资金与持仓</strong><small>冻结解冻 · 浮盈联动</small></div>
          </div>
          <div class="feature">
            <span class="feature-icon"><el-icon><Timer /></el-icon></span>
            <div><strong>日终清算</strong><small>过期撤单 · 推进交易日</small></div>
          </div>
        </div>
      </div>

      <div class="ticker-card">
        <div class="ticker-head">
          <span><el-icon><TrendCharts /></el-icon> 模拟行情预览</span>
          <span class="live-dot">LIVE</span>
        </div>
        <div v-for="row in brandTicker" :key="row.code" class="ticker-row">
          <div class="ticker-name">
            <strong>{{ row.name }}</strong>
            <small>{{ row.code }}</small>
          </div>
          <span class="ticker-price num">{{ row.price }}</span>
          <span class="ticker-ratio num" :class="row.up ? 'profit' : 'loss'">{{ row.ratio }}</span>
        </div>
        <div class="ticker-foot">行情每 3 秒自动刷新 · 数据仅用于演示</div>
      </div>

      <div class="brand-foot">Spring Boot · MySQL · Redis · RocketMQ</div>
    </section>

    <section class="auth">
      <div class="auth-inner">
        <div class="mobile-brand">
          <span class="brand-logo">
            <svg viewBox="0 0 32 32" aria-hidden="true">
              <path d="M8 21.5V17h3v4.5zm6.5 0V11h3v10.5zm6.5 0V14h3v7.5z" fill="currentColor" />
            </svg>
          </span>
          <strong>StockSim</strong>
        </div>

        <div class="segmented">
          <button :class="{ active: activeTab === 'login' }" @click="activeTab = 'login'">登录</button>
          <button :class="{ active: activeTab === 'register' }" @click="activeTab = 'register'">注册</button>
        </div>

        <template v-if="activeTab === 'login'">
          <div class="auth-heading">
            <h2>欢迎回来</h2>
          </div>

          <el-form
            ref="loginFormRef"
            :model="loginForm"
            :rules="loginRules"
            label-position="top"
            class="auth-form"
            @submit.prevent="submitLogin"
          >
            <el-form-item prop="username">
              <el-input
                v-model="loginForm.username"
                size="large"
                placeholder="用户名"
                :prefix-icon="User"
                autocomplete="username"
                @keyup.enter="submitLogin"
              />
            </el-form-item>
            <el-form-item prop="password">
              <el-input
                v-model="loginForm.password"
                type="password"
                show-password
                size="large"
                placeholder="密码"
                :prefix-icon="Lock"
                autocomplete="current-password"
                @keyup.enter="submitLogin"
              />
            </el-form-item>
          </el-form>

          <el-button class="submit" type="primary" size="large" :loading="loading" @click="submitLogin">
            进入演示台
            <el-icon class="submit-icon"><ArrowRight /></el-icon>
          </el-button>

          <div class="demo-block">
            <div class="demo-title">
              <span>演示账号</span>
              <small>点击自动填充</small>
            </div>
            <div class="demo-grid">
              <button v-for="account in DEMO_ACCOUNTS" :key="account.username" class="demo-chip" @click="fillDemo(account)">
                <span class="demo-avatar">{{ account.username.slice(0, 1).toUpperCase() }}</span>
                <span class="demo-info">
                  <strong>{{ account.username }}</strong>
                  <small>{{ account.desc }}</small>
                </span>
              </button>
            </div>
            <p class="demo-password">密码：user01 / user02 为 123456，admin 为 admin123</p>
          </div>
        </template>

        <template v-else>
          <div class="auth-heading">
            <h2>创建账户</h2>
          </div>

          <el-form
            ref="registerFormRef"
            :model="registerForm"
            :rules="registerRules"
            label-position="top"
            class="auth-form register-form"
            @submit.prevent="submitRegister"
          >
            <el-form-item label="用户名" prop="username">
              <el-input v-model="registerForm.username" placeholder="3–50 个字符" />
            </el-form-item>
            <div class="form-grid">
              <el-form-item label="密码" prop="password">
                <el-input v-model="registerForm.password" type="password" show-password placeholder="至少 6 位" />
              </el-form-item>
              <el-form-item label="确认密码" prop="confirm">
                <el-input v-model="registerForm.confirm" type="password" show-password placeholder="再次输入" />
              </el-form-item>
            </div>
            <el-form-item label="昵称（选填）" prop="nickname">
              <el-input v-model="registerForm.nickname" placeholder="展示在顶栏" />
            </el-form-item>
            <div class="form-grid">
              <el-form-item label="手机号（选填）" prop="phone">
                <el-input v-model="registerForm.phone" maxlength="11" placeholder="11 位手机号" />
              </el-form-item>
              <el-form-item label="邮箱（选填）" prop="email">
                <el-input v-model="registerForm.email" placeholder="name@example.com" />
              </el-form-item>
            </div>
          </el-form>

          <el-button
            class="submit"
            type="primary"
            size="large"
            :loading="registerLoading"
            @click="submitRegister"
          >
            注册并开户
            <el-icon class="submit-icon"><ArrowRight /></el-icon>
          </el-button>
        </template>

        <p class="agreement">本系统为技术演示环境，所有行情与资金均为模拟数据。</p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.login-page {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(430px, 0.85fr);
  min-height: 100vh;
  background: linear-gradient(155deg, #f4f9ff 0%, #ffffff 46%, #f3f9ff 78%, #e9f4ff 100%);
}

.brand {
  position: relative;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  padding: 40px 56px 32px;
  border-right: 1px solid var(--border-light);
}

.brand-grid {
  position: absolute;
  inset: 0;
  background-image: linear-gradient(rgba(105, 177, 255, 0.07) 1px, transparent 1px),
    linear-gradient(90deg, rgba(105, 177, 255, 0.07) 1px, transparent 1px);
  background-size: 42px 42px;
  mask-image: radial-gradient(circle at 30% 28%, #000 0%, transparent 72%);
  pointer-events: none;
}

.brand-glow {
  position: absolute;
  border-radius: 50%;
  filter: blur(8px);
  pointer-events: none;
}

.brand-glow-a {
  width: 420px;
  height: 420px;
  right: -40px;
  top: -150px;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.24), transparent 68%);
}

.brand-glow-b {
  width: 340px;
  height: 340px;
  left: -120px;
  bottom: -160px;
  background: radial-gradient(circle, rgba(105, 177, 255, 0.18), transparent 70%);
}

.brand-top,
.brand-copy,
.ticker-card,
.brand-foot {
  position: relative;
  z-index: 1;
}

.brand-top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-logo {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: linear-gradient(135deg, #69b1ff, #4096ff);
  color: #fff;
  box-shadow: 0 8px 18px rgba(64, 150, 255, 0.28);
}

.brand-logo svg {
  width: 24px;
  height: 24px;
}

.brand-word {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}

.brand-word strong {
  font-size: 17px;
  letter-spacing: -0.2px;
}

.brand-word span {
  margin-top: 3px;
  font-size: 9px;
  font-weight: 600;
  letter-spacing: 0.22em;
  color: var(--text-placeholder);
}

.brand-copy {
  margin-top: 64px;
  max-width: 610px;
}

.live-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 28px;
  padding: 0 12px;
  border: 1px solid #cfe6ff;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.72);
  color: var(--color-primary-dark);
  font-size: 12px;
  font-weight: 500;
  backdrop-filter: blur(6px);
}

.live-pill i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-success);
  box-shadow: 0 0 0 4px rgba(0, 180, 42, 0.12);
}

.brand-copy h1 {
  margin-top: 22px;
  font-size: clamp(30px, 3vw, 42px);
  line-height: 1.32;
  letter-spacing: -0.8px;
  font-weight: 680;
}

.brand-copy > p {
  margin-top: 16px;
  max-width: 520px;
  color: var(--text-second);
  font-size: 14px;
  line-height: 1.85;
}

.feature-row {
  display: flex;
  flex-wrap: wrap;
  gap: 26px;
  margin-top: 30px;
}

.feature {
  display: flex;
  align-items: center;
  gap: 10px;
}

.feature-icon {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  background: #fff;
  border: 1px solid #d9eaff;
  color: var(--color-primary-dark);
  font-size: 16px;
}

.feature strong {
  display: block;
  font-size: 13px;
  font-weight: 600;
}

.feature small {
  display: block;
  margin-top: 2px;
  color: var(--text-placeholder);
  font-size: 11px;
}

.ticker-card {
  width: min(400px, 100%);
  margin-top: 32px;
  padding: 12px 14px 9px;
  border: 1px solid rgba(220, 223, 230, 0.9);
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.82);
  box-shadow: 0 12px 28px rgba(29, 33, 41, 0.06);
  backdrop-filter: blur(10px);
}

.ticker-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 7px;
  border-bottom: 1px solid var(--border-light);
  color: var(--text-second);
  font-size: 12px;
  font-weight: 500;
}

.ticker-head > span:first-child {
  display: flex;
  align-items: center;
  gap: 6px;
}

.live-dot {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 10px;
  font-weight: 650;
  letter-spacing: 0.1em;
  color: var(--color-success);
}

.live-dot::before {
  content: '';
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

.ticker-row {
  display: grid;
  grid-template-columns: 1fr 72px 80px;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--border-light);
}

.ticker-name strong {
  display: block;
  font-size: 12px;
  font-weight: 550;
  line-height: 1.3;
}

.ticker-name small {
  color: var(--text-placeholder);
  font-size: 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.ticker-price {
  text-align: right;
  font-size: 13px;
  font-weight: 600;
}

.ticker-ratio {
  text-align: right;
  font-size: 12px;
  font-weight: 600;
}

.ticker-foot {
  padding-top: 7px;
  color: var(--text-placeholder);
  font-size: 10px;
}

.brand-foot {
  margin-top: 14px;
  color: #a4adba;
  font-size: 10px;
  letter-spacing: 0.12em;
  text-transform: uppercase;
}

.auth {
  display: grid;
  place-items: center;
  padding: 40px 48px;
  overflow-y: auto;
}

.auth-inner {
  width: 100%;
  max-width: 404px;
}

.mobile-brand {
  display: none;
  align-items: center;
  gap: 10px;
  margin-bottom: 24px;
}

.mobile-brand .brand-logo {
  width: 36px;
  height: 36px;
  border-radius: 10px;
}

.segmented {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 4px;
  border-radius: 9px;
  background: #f2f3f5;
}

.segmented button {
  height: 34px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--text-second);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.18s ease;
}

.segmented button.active {
  background: #fff;
  color: var(--text-main);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(29, 33, 41, 0.1);
}

.auth-heading {
  margin: 30px 0 22px;
}

.auth-heading h2 {
  font-size: 26px;
  font-weight: 650;
  letter-spacing: -0.4px;
}

.auth-form :deep(.el-form-item) {
  margin-bottom: 18px;
}

.auth-form :deep(.el-input__wrapper) {
  padding: 1px 14px;
  border-radius: 8px;
}

.auth-form :deep(.el-input__inner) {
  height: 44px;
}

.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
}

.register-form :deep(.el-form-item) {
  margin-bottom: 15px;
}

.register-form :deep(.el-form-item__label) {
  padding-bottom: 5px;
  font-size: 12px;
  color: var(--text-second);
}

.submit {
  width: 100%;
  height: 46px;
  margin-top: 4px;
  border: none;
  border-radius: 8px;
  background: linear-gradient(135deg, #69b1ff, #4096ff);
  font-size: 15px;
  font-weight: 600;
  box-shadow: 0 8px 18px rgba(64, 150, 255, 0.24);
}

.submit:hover {
  background: linear-gradient(135deg, #5aa8ff, #2f8bff);
}

.submit-icon {
  margin-left: 6px;
}

.demo-block {
  margin-top: 24px;
  padding-top: 18px;
  border-top: 1px dashed var(--border);
}

.demo-title {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-second);
}

.demo-title small {
  font-weight: 400;
  color: var(--text-placeholder);
}

.demo-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}

.demo-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 9px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: #fff;
  text-align: left;
  cursor: pointer;
  transition: all 0.16s ease;
}

.demo-chip:hover {
  border-color: var(--color-primary);
  background: var(--color-primary-light);
  transform: translateY(-1px);
}

.demo-avatar {
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  flex-shrink: 0;
  border-radius: 7px;
  background: var(--color-primary-light);
  color: var(--color-primary-dark);
  font-size: 11px;
  font-weight: 700;
}

.demo-info {
  min-width: 0;
  line-height: 1.25;
}

.demo-info strong {
  display: block;
  font-size: 12px;
  font-weight: 600;
}

.demo-info small {
  display: block;
  overflow: hidden;
  color: var(--text-placeholder);
  font-size: 10px;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.demo-password {
  margin-top: 10px;
  color: var(--text-placeholder);
  font-size: 11px;
  line-height: 1.5;
}

.agreement {
  margin-top: 26px;
  text-align: center;
  color: var(--text-placeholder);
  font-size: 11px;
}

@media (max-width: 1080px) {
  .login-page {
    grid-template-columns: 1fr;
  }

  .brand {
    display: none;
  }

  .auth {
    padding: 32px 24px;
  }

  .mobile-brand {
    display: flex;
  }
}
</style>