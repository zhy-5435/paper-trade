import { ref } from 'vue'
import { defineStore } from 'pinia'
import * as accountApi from '@/api/account'
import type { AccountSummary } from '@/types/api'
import { useAuthStore } from './auth'

export const useAccountStore = defineStore('account', () => {
  const summary = ref<AccountSummary | null>(null)
  let refreshing = false
  let lastRefreshAt = 0

  async function refresh(silent = true, maxAgeMs = 0): Promise<void> {
    const auth = useAuthStore()
    if (!auth.isLoggedIn || auth.isAdmin) {
      summary.value = null
      return
    }
    if (maxAgeMs > 0 && summary.value && Date.now() - lastRefreshAt < maxAgeMs) return
    if (refreshing) return
    refreshing = true
    try {
      summary.value = await accountApi.getAccount({ silent })
      lastRefreshAt = Date.now()
    } catch {
      // 错误已由 http 拦截器提示，保留上一次摘要
    } finally {
      refreshing = false
    }
  }

  function reset(): void {
    summary.value = null
    lastRefreshAt = 0
  }

  return { summary, refresh, reset }
})