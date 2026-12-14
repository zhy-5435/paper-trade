import { ref } from 'vue'
import { defineStore } from 'pinia'
import * as accountApi from '@/api/account'
import type { AccountSummary } from '@/types/api'
import { useAuthStore } from './auth'

export const useAccountStore = defineStore('account', () => {
  const summary = ref<AccountSummary | null>(null)
  const refreshing = ref(false)
  const lastUpdated = ref<string>('')
  let lastRefreshAt = 0

  async function refresh(silent = true, maxAgeMs = 0): Promise<void> {
    const auth = useAuthStore()
    if (!auth.isLoggedIn || auth.isAdmin) {
      summary.value = null
      return
    }
    if (maxAgeMs > 0 && summary.value && Date.now() - lastRefreshAt < maxAgeMs) return
    if (refreshing.value) return
    refreshing.value = true
    try {
      summary.value = await accountApi.getAccount({ silent })
      lastRefreshAt = Date.now()
      lastUpdated.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    } finally {
      refreshing.value = false
    }
  }

  function reset(): void {
    summary.value = null
    lastUpdated.value = ''
    lastRefreshAt = 0
  }

  return { summary, refreshing, lastUpdated, refresh, reset }
})