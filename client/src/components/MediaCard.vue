<template>
  <div class="project-card">
    <button
      class="delete-btn"
      :disabled="deleting"
      :title="deleting ? '正在删除…' : '删除视频'"
      :aria-label="`删除 ${item.filename}`"
      @click.stop="emit('delete', item)"
    >
      <svg
        width="16"
        height="16"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="1.8"
        stroke-linecap="round"
        stroke-linejoin="round"
      >
        <polyline points="3 6 5 6 21 6"></polyline>
        <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"></path>
        <path d="M10 11v6"></path>
        <path d="M14 11v6"></path>
        <path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"></path>
      </svg>
    </button>

    <div class="card-meta">
      <div class="meta-icon" :class="statusClass">
        <svg
          width="22"
          height="22"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.75"
          stroke-linecap="round"
          stroke-linejoin="round"
        >
          <polygon points="23 7 16 12 23 17 23 7"></polygon>
          <rect x="1" y="5" width="15" height="14" rx="2.5" ry="2.5"></rect>
        </svg>
      </div>
      <div class="meta-info">
        <div class="filename-mask" :title="item.filename">{{ item.filename }}</div>
        <div class="meta-tags">
          <span class="time-tag">{{ formatTime(item.uploadTime) }}</span>
          <span class="status-indicator" :class="statusClass" :title="statusTitle">
            {{ statusLabel }}
          </span>
        </div>
      </div>
    </div>

    <div class="action-dock">
      <button
        class="dock-item"
        :disabled="item.status !== 'COMPLETED'"
        :title="actionTitle('下载音频')"
        @click="emit('download', item)"
      >
        <span class="item-icon">
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <path d="M9 18V5l12-2v13"></path>
            <circle cx="6" cy="18" r="3"></circle>
            <circle cx="18" cy="16" r="3"></circle>
          </svg>
        </span>
        <span class="item-label">下载音频</span>
      </button>

      <button
        class="dock-item"
        :disabled="item.status !== 'COMPLETED'"
        :title="actionTitle('提取文字')"
        @click="emit('transcribe', item.id)"
      >
        <span class="item-icon">
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path>
            <polyline points="14 2 14 8 20 8"></polyline>
            <line x1="16" y1="13" x2="8" y2="13"></line>
            <line x1="16" y1="17" x2="8" y2="17"></line>
          </svg>
        </span>
        <span class="item-label">提取文字</span>
      </button>

      <button
        class="dock-item ai-core"
        :disabled="item.status !== 'COMPLETED'"
        :title="actionTitle('打开 Video Agent')"
        @click="emit('analyze', item)"
      >
        <span class="item-icon">
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.9"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <path d="M12 2l2.4 7.2L22 12l-7.6 2.8L12 22l-2.4-7.2L2 12l7.6-2.8L12 2z"></path>
          </svg>
        </span>
        <span class="item-label">Video Agent</span>
      </button>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  item: { type: Object, required: true },
  task: { type: Object, default: null },
  deleting: { type: Boolean, default: false },
})
const emit = defineEmits(['delete', 'download', 'transcribe', 'analyze'])
const statusClass = computed(() =>
  props.task ? 'processing' : mediaStatusClass(props.item.status),
)
const statusLabel = computed(() =>
  props.task
    ? props.task.type === 'ai'
      ? 'ANALYZING'
      : 'TRANSCRIBING'
    : mediaStatusLabel(props.item.status),
)
const statusTitle = computed(() =>
  !props.task
    ? null
    : props.task.type === 'ai'
      ? 'AI 分析正在后台执行，完成后会提示你'
      : '文字提取正在后台执行，完成后会提示你',
)
const actionTitle = (label) =>
  props.item.status === 'COMPLETED' ? null : `视频尚未处理完成，暂时无法${label}`

const mediaStatusClass = (status) =>
  ['COMPLETED', 'PROCESSING', 'FAILED'].includes(status) ? status.toLowerCase() : 'unknown'
const mediaStatusLabel = (status) =>
  ({
    COMPLETED: 'READY',
    PROCESSING: 'PROCESSING',
    FAILED: 'FAILED',
  })[status] || 'PENDING'

const formatTime = (timeStr) => {
  if (!timeStr) return '--'
  const date = new Date(timeStr)
  if (Number.isNaN(date.getTime())) return '--'
  return `${date.getMonth() + 1}/${date.getDate()} ${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
}
</script>

<style scoped>
.project-card {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm), var(--inner-highlight);
  overflow: hidden;
  transition:
    transform 0.22s ease,
    border-color 0.22s ease,
    box-shadow 0.22s ease;
}

.project-card:hover {
  transform: translateY(-2px);
  border-color: var(--accent-border);
  box-shadow: var(--shadow-md), var(--inner-highlight);
}

.card-meta {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 20px 44px 18px 20px;
}

.meta-icon {
  flex-shrink: 0;
  width: 46px;
  height: 46px;
  border-radius: 12px;
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent-hover);
  display: flex;
  align-items: center;
  justify-content: center;
}

.meta-icon.processing {
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.36);
  color: var(--accent-cyan);
}

.meta-icon.failed {
  background: var(--danger-soft);
  border-color: var(--danger-border);
  color: var(--danger);
}

.meta-info {
  min-width: 0;
  flex: 1;
}

.filename-mask {
  font-size: 0.96rem;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  letter-spacing: -0.01em;
}

.meta-tags {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 6px;
  font-size: 0.76rem;
}

.time-tag {
  font-family: var(--font-mono);
  color: var(--text-muted);
}

.status-indicator {
  display: inline-flex;
  align-items: center;
  font-family: var(--font-mono);
  font-size: 0.69rem;
  font-weight: 600;
  letter-spacing: 0.04em;
  padding: 2px 8px;
  border-radius: 999px;
}

.status-indicator.completed {
  color: var(--success);
  background: var(--success-soft);
  border: 1px solid var(--success-border);
}

.status-indicator.processing {
  color: var(--accent-cyan);
  background: rgba(56, 189, 248, 0.12);
  border: 1px solid rgba(56, 189, 248, 0.32);
  animation: pulse-soft 1.6s ease-in-out infinite;
}

.status-indicator.failed {
  color: var(--danger);
  background: var(--danger-soft);
  border: 1px solid var(--danger-border);
}

.status-indicator.unknown {
  color: var(--text-muted);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
}

.delete-btn {
  position: absolute;
  top: 12px;
  right: 12px;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  opacity: 0;
  transition: all 0.2s ease;
  z-index: 5;
}

.project-card:hover .delete-btn,
.delete-btn:focus-visible {
  opacity: 1;
}

.delete-btn:hover:not(:disabled) {
  color: var(--danger);
  background: var(--danger-soft);
  border-color: var(--danger-border);
}

.delete-btn:disabled {
  cursor: progress;
  opacity: 0.5;
}

.action-dock {
  display: grid;
  grid-template-columns: 1fr 1fr 1.25fr;
  gap: 8px;
  padding: 12px 14px 14px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
}

.dock-item {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 9px 10px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 0.8rem;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: all 0.2s ease;
}

.dock-item .item-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.dock-item:hover:not(:disabled) {
  color: var(--text-primary);
  border-color: var(--border-strong);
  background: var(--bg-surface-3);
}

.dock-item:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.dock-item.ai-core {
  border-color: transparent;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-weight: 600;
  box-shadow: 0 4px 14px -4px rgba(99, 102, 241, 0.45);
}

.dock-item.ai-core:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
  box-shadow: 0 8px 20px -4px rgba(99, 102, 241, 0.55);
  transform: translateY(-1px);
}

@keyframes pulse-soft {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.55;
  }
}

@media (max-width: 720px) {
  .action-dock {
    grid-template-columns: 1fr;
  }
  .delete-btn {
    opacity: 1;
  }
}
</style>
