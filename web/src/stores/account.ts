import { ref } from 'vue'
import { defineStore } from 'pinia'
import * as accountApi from '@/api/account'
import type { AccountSummary } from '@/types/api'
import { useAuthStore } from './auth'

export const useAccountStore = defineStore('account', () => {
  const summary = ref<AccountSummary | null>(null)
  const refreshing = ref(false)
  const lastUpdated = ref<string>('')

  async function refresh(silent = true): Promise<void> {
    const auth = useAuthStore()
    if (!auth.isLoggedIn || auth.isAdmin) {
      summary.value = null
      return
    }
    if (refreshing.value) return
    refreshing.value = true
    try {
      summary.value = await accountApi.getAccount({ silent })
      lastUpdated.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    } finally {
      refreshing.value = false
    }
  }

  function reset(): void {
    summary.value = null
    lastUpdated.value = ''
  }

  return { summary, refreshing, lastUpdated, refresh, reset }
})