<template>
  <button type="button" class="vm-brand" aria-label="VidMind 视频资料库" @click="home">
    <span>
      <svg
        width="26"
        height="26"
        viewBox="0 0 30 30"
        fill="none"
        stroke="currentColor"
        stroke-linejoin="round"
        stroke-linecap="round"
        aria-hidden="true"
      >
        <path d="M4 8.5 11 24 18 8.5" stroke-width="3.4" />
        <path d="M14 5.5 26 13 17.5 19" stroke-width="2.8" /></svg></span
    >VidMind
  </button>
</template>
<script setup>
import { inject } from 'vue'
const { home } = inject('workspace')
</script>
<style>
.vm-brand {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  font-size: 22px;
  font-weight: 720;
  letter-spacing: -0.9px;
  color: var(--ink);
  line-height: 1;
}
.vm-brand span {
  display: grid;
  place-items: center;
  width: 33px;
  height: 33px;
  border-radius: 11px;
  color: white;
  background: #365cc8;
}
</style>
