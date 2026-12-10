<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import * as userApi from '@/api/user'
import { useAuthStore } from '@/stores/auth'
import type { Profile } from '@/types/api'
import { formatDateTime } from '@/utils/format'

const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: [profile: Profile]
}>()

const auth = useAuthStore()
const visible = ref(false)
const loading = ref(false)
const saving = ref(false)
const profile = ref<Profile | null>(null)
const phoneMasked = ref(false)
const formRef = ref<FormInstance>()

const form = reactive({
  nickname: '',
  phone: '',
  email: '',
})

const rules: FormRules<typeof form> = {
  nickname: [{ max: 50, message: '昵称最多 50 个字符', trigger: 'blur' }],
  phone: [{ pattern: /^1\d{10}$/, message: '请输入 11 位手机号', trigger: 'blur' }],
  email: [{ type: 'email', message: '邮箱格式不正确', trigger: 'blur' }],
}

watch(
  () => props.modelValue,
  (open) => {
    visible.value = open
    if (open) void load().catch(() => undefined)
  },
)

watch(visible, (open) => {
  if (open !== props.modelValue) emit('update:modelValue', open)
})

function roleLabel(role: number): string {
  return role === 2 ? '管理员' : '普通用户'
}

async function load(): Promise<void> {
  loading.value = true
  try {
    const data = await userApi.getProfile()
    profile.value = data
    form.nickname = data.nickname ?? ''
    phoneMasked.value = Boolean(data.phone?.includes('*'))
    form.phone = phoneMasked.value ? '' : data.phone ?? ''
    form.email = data.email ?? ''
  } finally {
    loading.value = false
  }
}

async function save(): Promise<void> {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  saving.value = true
  try {
    const updated = await userApi.updateProfile({
      nickname: form.nickname || undefined,
      phone: phoneMasked.value ? undefined : form.phone || undefined,
      email: form.email || undefined,
    })
    profile.value = updated
    auth.updateNickname(updated.nickname ?? '')
    ElMessage.success('资料已更新')
    emit('saved', updated)
    visible.value = false
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="个人资料" width="460px" append-to-body>
    <div v-loading="loading" class="profile">
      <div class="profile-head">
        <span class="profile-avatar">{{ (profile?.nickname || profile?.username || 'U').slice(0, 1) }}</span>
        <div>
          <div class="profile-name">{{ profile?.nickname || profile?.username || '--' }}</div>
          <div class="profile-meta">
            <span>@{{ profile?.username || '--' }}</span>
            <span class="divider" />
            <span>{{ roleLabel(profile?.role ?? 1) }}</span>
            <span class="divider" />
            <span>注册于 {{ formatDateTime(profile?.createTime) }}</span>
          </div>
        </div>
      </div>

      <el-form ref="formRef" :model="form" :rules="rules" label-position="top">
        <el-form-item label="昵称" prop="nickname">
          <el-input v-model="form.nickname" maxlength="50" placeholder="展示在顶栏的昵称" />
        </el-form-item>
        <el-form-item label="手机号" prop="phone">
          <el-input
            v-model="form.phone"
            maxlength="11"
            :disabled="phoneMasked"
            :placeholder="phoneMasked ? '已绑定，脱敏展示，暂不支持前端修改' : '选填，11 位手机号'"
          />
          <span v-if="phoneMasked" class="field-note">当前绑定 {{ profile?.phone }}</span>
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="form.email" maxlength="100" placeholder="选填" />
        </el-form-item>
      </el-form>
      <p class="profile-tip">修改资料不影响交易账户与登录凭证。</p>
    </div>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="save">保存</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.profile {
  min-height: 210px;
}

.profile-head {
  display: flex;
  gap: 14px;
  align-items: center;
  padding: 14px;
  margin-bottom: 18px;
  border-radius: 10px;
  background: var(--color-primary-light);
}

.profile-avatar {
  display: grid;
  place-items: center;
  width: 46px;
  height: 46px;
  border-radius: 12px;
  background: #fff;
  color: var(--color-primary-dark);
  font-size: 20px;
  font-weight: 650;
}

.profile-name {
  font-size: 16px;
  font-weight: 600;
}

.profile-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
  color: var(--text-second);
  font-size: 12px;
}

.divider {
  width: 1px;
  height: 10px;
  background: #c9d7e8;
}

.profile-tip {
  margin-top: 2px;
  color: var(--text-placeholder);
  font-size: 12px;
  line-height: 1.6;
}

.field-note {
  margin-top: 4px;
  color: var(--text-placeholder);
  font-size: 11px;
}
</style>