<template>
  <aside class="vm-nav">
    <div class="nav-logo">
      <VmBrand /><button
        class="vm-icon"
        v-if="kb || mobile"
        @click="$emit('close')"
        aria-label="收起侧栏"
      >
        <VmIcon name="sidebar" />
      </button>
    </div>
    <nav>
      <button :class="{ selected: !kb && !filtered }" @click="kb ? home() : $emit('all')">
        <VmIcon name="stack" />视频资料库
      </button>
      <button :class="{ selected: kb }" @click="kb ? $emit('new') : ask()">
        <VmIcon name="chat" />跨视频问答
      </button>
      <button @click.stop="openTasks" :title="status">
        <VmIcon name="timer" />后台任务<small v-if="count">{{ count }}</small>
      </button>
    </nav>
    <div class="nav-middle"><slot /></div>
    <div class="nav-bottom">
      <slot name="bottom" />
      <div class="account">
        <template v-if="user">
          <span class="avatar">{{ initial }}</span>
          <div class="identity">
            <strong>{{ user.nickname || user.username }}</strong><span>个人工作区</span>
          </div>
        </template>
        <button v-else @click="login" class="vm-main">登录 / 注册</button>
        <button class="vm-icon" aria-label="切换明暗主题" title="切换明暗主题" @click="toggleTheme">
          <VmIcon :name="theme === 'dark' ? 'sun' : 'moon'" />
        </button>
        <button v-if="user" class="vm-icon" title="退出登录" aria-label="退出登录" @click="logout">
          <VmIcon name="logout" />
        </button>
      </div>
    </div>
  </aside>
</template>
<script setup>
import { inject } from 'vue'
import VmBrand from './VmBrand.vue'
import VmIcon from './VmIcon.vue'
defineProps({ kb: Boolean, filtered: Boolean, mobile: Boolean })
const emit = defineEmits(['all', 'new', 'close'])
const { user, home, ask, tasks, count, theme, toggleTheme, initial, login, logout, status } =
  inject('workspace')
function openTasks() {
  tasks()
}
</script>
<style>
.vm-nav {
  display: flex;
  flex-direction: column;
  background: var(--paper);
  border-right: 1px solid var(--edge);
  padding: 24px 16px 18px;
  min-height: 0;
  overflow-y: auto;
  min-width: 0;
}
.nav-logo,
.account {
  display: flex;
  align-items: center;
  gap: 4px;
}
.nav-logo {
  justify-content: space-between;
  margin: 2px 6px 32px 9px;
}
.vm-nav nav,
.vm-nav .nav-middle {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.vm-nav nav button,
.vm-nav .nav-action {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 11px;
  padding: 0 12px;
  border-radius: 9px;
  min-height: 43px;
  font-size: 14px;
  color: var(--text-body);
  width: 100%;
  text-align: left;
}
.vm-nav nav button:hover,
.vm-nav .nav-action:hover {
  background: var(--hover);
  color: var(--ink);
}
.vm-nav nav button.selected,
.vm-nav .nav-action.selected {
  background: var(--weak);
  color: var(--accent);
  font-weight: 620;
}
.vm-nav nav small {
  margin-left: auto;
  background: var(--card);
  border: 1px solid var(--edge);
  border-radius: 6px;
  min-width: 21px;
  text-align: center;
  line-height: 19px;
  color: var(--sub);
}
.nav-middle {
  margin: 24px 0;
  padding-top: 21px;
  border-top: 1px solid var(--edge);
}
.nav-bottom {
  margin-top: auto;
}
.account {
  border-top: 1px solid var(--edge);
  padding: 17px 0 0;
  margin-top: 10px;
  justify-content: space-between;
}
.account .avatar {
  display: grid;
  place-items: center;
  font-weight: 650;
  background: var(--weak);
  color: var(--accent);
  width: 33px;
  height: 33px;
  border-radius: 50%;
}
.account .identity {
  min-width: 0;
  flex: 1;
  margin-left: 4px;
  font-size: 13.5px;
}
.identity strong,
.identity span {
  display: block;
  white-space: nowrap;
  text-overflow: ellipsis;
  overflow: hidden;
}
.identity span {
  color: var(--sub);
  font-size: 11px;
}
.vm-nav .vm-icon {
  width: 25px;
}
.vm-nav .vm-i {
  width: 18px;
}
.vm-nav .vm-icon .vm-i {
  width: 16px;
}
</style>
