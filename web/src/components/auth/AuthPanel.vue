<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { ArrowRight, Lock, User } from '@element-plus/icons-vue'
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
</template>

<style scoped>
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

.brand-logo {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: linear-gradient(135deg, #69b1ff, #4096ff);
  color: #fff;
  box-shadow: 0 8px 18px rgba(64, 150, 255, 0.28);
}

.brand-logo svg {
  width: 24px;
  height: 24px;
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
  .auth {
    padding: 32px 24px;
  }

  .mobile-brand {
    display: flex;
  }
}
</style>
