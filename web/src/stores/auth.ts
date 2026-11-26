import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import * as authApi from '@/api/auth'
import type { LoginPayload, RegisterPayload, RegisterResponse } from '@/types/api'
import { AUTH_STORAGE_KEY } from '@/utils/constants'

export interface AuthSession {
  token: string
  userId: number
  username: string
  role: number
  nickname: string
}

function readSession(): AuthSession | null {
  try {
    const raw = localStorage.getItem(AUTH_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<AuthSession>
    if (!parsed.token || !parsed.username || typeof parsed.role !== 'number') return null
    return {
      token: parsed.token,
      userId: Number(parsed.userId ?? 0),
      username: parsed.username,
      role: parsed.role,
      nickname: parsed.nickname ?? '',
    }
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', () => {
  const session = ref<AuthSession | null>(readSession())

  const isLoggedIn = computed(() => Boolean(session.value?.token))
  const isAdmin = computed(() => session.value?.role === 2)
  const token = computed(() => session.value?.token ?? '')
  const role = computed(() => session.value?.role ?? 0)
  const username = computed(() => session.value?.username ?? '')
  const displayName = computed(() => session.value?.nickname || session.value?.username || '')

  function persist(): void {
    if (session.value) {
      localStorage.setItem(AUTH_STORAGE_KEY, JSON.stringify(session.value))
    } else {
      localStorage.removeItem(AUTH_STORAGE_KEY)
    }
  }

  async function login(payload: LoginPayload): Promise<AuthSession> {
    const res = await authApi.login(payload)
    const next: AuthSession = {
      token: res.token,
      userId: res.userId,
      username: res.username,
      role: res.role,
      nickname: res.nickname ?? '',
    }
    session.value = next
    persist()
    return next
  }

  async function register(payload: RegisterPayload): Promise<RegisterResponse> {
    return authApi.register(payload)
  }

  function logout(): void {
    session.value = null
    persist()
  }

  function updateNickname(nickname: string): void {
    if (!session.value) return
    session.value = { ...session.value, nickname }
    persist()
  }

  return {
    session,
    isLoggedIn,
    isAdmin,
    token,
    role,
    username,
    displayName,
    login,
    register,
    logout,
    updateNickname,
  }
})