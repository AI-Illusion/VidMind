<script setup>
import { ref } from 'vue'

const authPanel = ref(null)
const authForm = defineModel({ type: Object, required: true })
defineProps({
  authMode: String,
  authError: Boolean,
  authMessage: String,
  authLoading: Boolean,
  trapPanelFocus: Function,
})
const emit = defineEmits(['close', 'submit', 'switch'])
const closeAuthModal = () => emit('close')
const handleAuth = () => emit('submit')
const switchAuthMode = () => emit('switch')
</script>

<template>
  <div class="auth-backdrop" @click.self="closeAuthModal">
    <div
      ref="authPanel"
      class="auth-panel"
      role="dialog"
      aria-modal="true"
      aria-labelledby="auth-title"
      @keydown="trapPanelFocus($event, authPanel)"
    >
      <div class="auth-header">
        <div class="auth-heading">
          <span class="auth-kicker">VidMind Workspace</span>
          <h2 id="auth-title" class="auth-title">
            {{ authMode === 'login' ? '欢迎回来' : '创建账号' }}
          </h2>
        </div>
        <button type="button" class="close-btn" aria-label="关闭登录窗口" @click="closeAuthModal">
          <svg
            width="18"
            height="18"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="2"
            stroke-linecap="round"
          >
            <line x1="18" y1="6" x2="6" y2="18"></line>
            <line x1="6" y1="6" x2="18" y2="18"></line>
          </svg>
        </button>
      </div>

      <form class="auth-body" @submit.prevent="handleAuth">
        <div class="input-group">
          <label for="auth-username">用户名</label>
          <input
            id="auth-username"
            v-model="authForm.username"
            type="text"
            placeholder="输入账号"
            autocomplete="username"
            autofocus
          />
        </div>
        <div class="input-group">
          <label for="auth-password">密码</label>
          <input
            id="auth-password"
            v-model="authForm.password"
            type="password"
            placeholder="输入密码"
            :autocomplete="authMode === 'login' ? 'current-password' : 'new-password'"
          />
        </div>
        <div v-if="authMode === 'register'" class="input-group">
          <label for="auth-nickname">昵称</label>
          <input
            id="auth-nickname"
            v-model="authForm.nickname"
            type="text"
            placeholder="设置一个好听的名字"
            autocomplete="nickname"
          />
        </div>

        <button type="submit" class="primary-btn auth-submit" :disabled="authLoading">
          <span v-if="!authLoading">{{ authMode === 'login' ? '立即登录' : '提交注册' }}</span>
          <span v-else>请求处理中…</span>
        </button>

        <div class="auth-toggle">
          <span class="toggle-text">{{
            authMode === 'login' ? '还没有账号？' : '已有账号？'
          }}</span>
          <button
            type="button"
            class="toggle-link"
            :disabled="authLoading"
            @click="switchAuthMode()"
          >
            {{ authMode === 'login' ? '立即注册' : '返回登录' }}
          </button>
        </div>

        <p
          v-if="authMessage"
          class="auth-msg"
          :class="{ error: authError }"
          :role="authError ? 'alert' : 'status'"
          aria-live="polite"
        >
          {{ authMessage }}
        </p>
      </form>
    </div>
  </div>
</template>
