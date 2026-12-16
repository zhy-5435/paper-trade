<script setup lang="ts">
import { onMounted } from 'vue'
import AppSidebar from '@/components/layout/AppSidebar.vue'
import AppTopbar from '@/components/layout/AppTopbar.vue'
import { usePolling } from '@/composables/usePolling'
import { useAccountStore } from '@/stores/account'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const accountStore = useAccountStore()

onMounted(() => {
  if (!auth.isAdmin) void accountStore.refresh(true)
})

usePolling(() => accountStore.refresh(true, 5000), { interval: 7000, delay: 7000 })
</script>

<template>
  <div class="app-shell">
    <AppSidebar />

    <div class="main">
      <AppTopbar />

      <main class="content">
        <router-view v-slot="{ Component }">
          <transition name="fade-slide" mode="out-in">
            <component :is="Component" />
          </transition>
        </router-view>
      </main>
    </div>
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  min-height: 100vh;
  background: #fff;
}

.main {
  display: flex;
  flex: 1;
  min-width: 0;
  flex-direction: column;
}

.content {
  flex: 1;
  min-width: 0;
}
</style>
