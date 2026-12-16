<script setup lang="ts">
import AuthPanel from '@/components/auth/AuthPanel.vue'
import LoginBrandPanel from '@/components/auth/LoginBrandPanel.vue'
</script>

<template>
  <div class="login-page">
    <LoginBrandPanel />
    <AuthPanel />
  </div>
</template>

<style scoped>
.login-page {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(430px, 0.85fr);
  min-height: 100vh;
  background: linear-gradient(155deg, #f4f9ff 0%, #ffffff 46%, #f3f9ff 78%, #e9f4ff 100%);
}

@media (max-width: 1080px) {
  .login-page {
    grid-template-columns: 1fr;
  }
}
</style>
