<script setup lang="ts">
import { computed } from 'vue'
import { orderStatusMeta } from '@/utils/format'

const props = defineProps<{ status: number }>()
const meta = computed(() => orderStatusMeta(props.status))
</script>

<template>
  <span class="status-tag" :class="meta.className">
    <span class="dot" />
    {{ meta.label }}
  </span>
</template>