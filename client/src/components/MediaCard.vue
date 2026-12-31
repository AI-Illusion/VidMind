<template>
  <article class="media-card" :class="statusClass">
    <div class="mc-preview">
      <slot name="preview" />
      <div
        v-if="statusClass === 'processing' && Number.isFinite(activeTask?.percent)"
        class="mc-progress"
        :style="{ width: activeTask.percent + '%' }"
      ></div>
    </div>
    <div class="mc-body">
      <div class="mc-title" :title="item.filename">
        {{ item.filename.replace(/\.(mp4|mov|mkv|avi|webm|m4v)$/i, '') }}
      </div>
      <details ref="menu" class="mc-menu" @keydown.esc="menu.open = false" @focusout="blurMenu">
        <summary :aria-label="'更多操作 ' + item.filename" title="更多操作">•••</summary>
        <div @click="menu.open = false">
          <button class="mc-danger" :disabled="deleting" @click="emit('delete', item)">
            {{ deleting ? '正在删除…' : '删除视频' }}
          </button>
          <button
            :disabled="item.status !== 'COMPLETED'"
            :title="actionTitle('下载音频')"
            @click="emit('download', item)"
          >
            下载音频
          </button>
          <button
            :disabled="item.status !== 'COMPLETED'"
            :title="actionTitle('提取文字')"
            @click="emit('transcribe', item.id)"
          >
            提取文字
          </button>
          <slot name="options" />
        </div>
      </details>
      <div class="mc-meta">
        <time>{{ formatTime(item.uploadTime) }}</time><span
          class="mc-state"
          :title="activePhaseText || statusTitle"
          >{{ statusLabel }}</span
        >
        <button
          :disabled="item.status !== 'COMPLETED'"
          :title="actionTitle('打开视频分析')"
          @click="emit('analyze', item)"
        >
          <span>{{ agentButtonLabel }}</span><svg
            width="14"
            height="14"
            viewBox="0 0 24 24"
            stroke="currentColor"
            stroke-width="1.8"
            fill="none"
            aria-hidden="true"
          >
            <path d="M5 19 19 5H7m12 0v12" />
          </svg>
        </button>
      </div>
      <div v-if="activePhaseText" class="mc-phase" :title="activePhaseText">
        {{ activePhaseText }}
      </div>
    </div>
  </article>
</template>
<script setup>
import { computed, ref } from 'vue'
import { effectiveMediaState } from '../taskSync.js'

const props = defineProps({
  item: { type: Object, required: true },
  task: { type: Object, default: null },
  deleting: { type: Boolean, default: false },
})
const emit = defineEmits(['delete', 'download', 'transcribe', 'analyze'])

const activeTask = computed(() => props.task || props.item.activeTask || null)
const state = computed(() => effectiveMediaState(props.item, props.task))

const statusClass = computed(() => {
  switch (state.value) {
    case 'UPLOADING':
    case 'QUEUED':
    case 'ANALYZING':
    case 'TRANSCRIBING':
      return 'processing'
    case 'DONE':
      return 'completed'
    case 'PAUSED':
      return 'paused'
    case 'FAILED':
    case 'FILE_FAILED':
      return 'failed'
    case 'IDLE':
      return 'idle'
    default:
      return 'unknown'
  }
})

const statusLabel = computed(() => {
  const t = activeTask.value
  switch (state.value) {
    case 'UPLOADING':
      return '处理中'
    case 'QUEUED':
      return '排队中'
    case 'ANALYZING':
      if (t?.state === 'PAUSING') return '暂停中'
      return Number.isFinite(t?.percent) ? `分析中 ${t.percent}%` : '分析中'
    case 'TRANSCRIBING':
      return '转写中'
    case 'PAUSED':
      return '已暂停'
    case 'FAILED':
      return '分析失败'
    case 'FILE_FAILED':
      return '文件异常'
    case 'DONE': {
      const count = Number(props.item.documentCount) || 0
      return count > 1 ? `已出稿 · ${count}份` : '已出稿'
    }
    case 'IDLE':
      return '待分析'
    default:
      return '待处理'
  }
})

const statusTitle = computed(() => {
  const t = activeTask.value
  switch (state.value) {
    case 'QUEUED':
      return '分析任务已排队，等待 Worker 开始执行'
    case 'ANALYZING':
      return t?.phase ? `后台分析中：${t.phase}` : 'Video Agent 正在后台分析，点击可查看实时进度'
    case 'TRANSCRIBING':
      return '语音文字提取正在后台执行'
    case 'PAUSED':
      return '已保留分析进度与草稿，点击可继续分析'
    case 'FAILED':
      return '上次分析未完成，点击可查看原因或重试'
    case 'DONE':
      return '已生成正式分析文稿，点击可查阅或继续追问'
    case 'IDLE':
      return '视频已上传就绪，尚未发起 Agent 分析'
    default:
      return null
  }
})

const activePhaseText = computed(() => {
  if (!['QUEUED', 'ANALYZING', 'TRANSCRIBING'].includes(state.value)) return ''
  return activeTask.value?.phase || ''
})

const agentButtonLabel = computed(() => {
  switch (state.value) {
    case 'QUEUED':
    case 'ANALYZING':
      return '查看进度'
    case 'PAUSED':
      return '继续分析'
    case 'DONE':
      return '查看文稿'
    case 'FAILED':
      return '查看 / 重试'
    default:
      return '点击分析'
  }
})

const actionTitle = (label) =>
  props.item.status === 'COMPLETED' ? null : `视频尚未处理完成，暂时无法${label}`

const formatTime = (timeStr) => {
  if (!timeStr) return '--'
  const date = new Date(timeStr)
  if (Number.isNaN(date.getTime())) return '--'
  if (date.toDateString() === new Date().toDateString()) return '今天'
  return `${date.getMonth() + 1}/${date.getDate()}`
}

const menu = ref(null)
function blurMenu(event) {
  if (!event.currentTarget.contains(event.relatedTarget)) event.currentTarget.open = false
}
</script>
<style>
.media-card {
  position: relative;
  min-width: 0;
  align-self: start;
  border: 1px solid var(--edge);
  border-radius: 15px;
  background: var(--card);
  box-shadow: 0 1px 3px #10241a05;
  transition: box-shadow 0.2s ease;
}
.media-card:hover {
  box-shadow: 0 5px 18px #152d5412;
}
.mc-preview {
  position: relative;
  overflow: hidden;
  border-radius: 14px 14px 0 0;
  background: var(--paper);
}
.mc-preview .vm-preview {
  aspect-ratio: 16/8.7;
}
.mc-progress {
  position: absolute;
  bottom: 0;
  height: 3px;
  background: #398bfc;
}
.mc-body {
  padding: 15px 15px 16px;
  min-width: 0;
}
.mc-title {
  margin-right: 30px;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  color: var(--ink);
  font-size: 15px;
  font-weight: 650;
}
.mc-menu {
  position: relative;
  float: right;
  margin-top: -25px;
  z-index: 2;
}
.mc-menu[open] {
  z-index: 5;
}
.mc-menu summary {
  cursor: pointer;
  list-style: none;
  color: var(--sub);
  padding: 1px 3px;
  line-height: 23px;
  letter-spacing: 2px;
  font-size: 11px;
}
.mc-menu summary::-webkit-details-marker {
  display: none;
}
.mc-menu > div {
  position: absolute;
  right: 0;
  bottom: 100%;
  display: flex;
  flex-direction: column;
  background: var(--card);
  box-shadow: var(--shadow-md);
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 5px;
  min-width: 114px;
}
.mc-menu button {
  justify-content: flex-start;
  padding: 6px 12px;
  border-radius: 6px;
  font-size: 13px;
}
.mc-menu button:hover {
  background: var(--hover);
}
.mc-danger {
  order: 2;
  color: var(--danger);
}
.mc-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
  color: var(--sub);
  font-size: 12.5px;
}
.mc-meta time {
  white-space: nowrap;
}
.mc-state {
  display: flex;
  align-items: center;
  gap: 6px;
  border-left: 1px solid var(--edge);
  padding-left: 8px;
  line-height: 1.2;
}
.mc-state:before {
  content: '';
  display: block;
  flex: none;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--sub);
}
.completed .mc-state:before {
  background: var(--success);
}
.processing .mc-state:before {
  background: var(--accent);
}
.failed .mc-state:before {
  background: var(--danger);
}
.paused .mc-state:before {
  background: var(--warning);
}
.mc-meta button {
  margin-left: auto;
  color: var(--accent);
  gap: 4px;
  font-weight: 600;
  font-size: 13px;
}
.mc-meta button:before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: 1;
  border-radius: 14px;
}
.mc-phase {
  margin-top: 5px;
  color: var(--sub);
  font-size: 12px;
  white-space: nowrap;
  text-overflow: ellipsis;
  overflow: hidden;
}
.is-list .media-card {
  display: flex;
  align-items: center;
  border-width: 0 0 1px;
  border-radius: 0;
  box-shadow: none;
  padding: 12px 0;
}
.is-list .mc-preview {
  width: clamp(90px, 13vw, 151px);
  flex: none;
  border-radius: 9px;
}
.is-list .mc-body {
  flex: 1;
  padding: 6px 4px 6px 16px;
}
.is-list .mc-menu > div {
  bottom: auto;
  top: 100%;
}
.is-list .media-card:last-child .mc-menu > div {
  top: auto;
  bottom: 100%;
}
@container (width < 270px) {
  .mc-meta time {
    display: none;
  }
  .mc-state {
    border: 0;
    padding: 0;
  }
}
@media (max-width: 570px) {
  .is-list .mc-meta time {
    display: none;
  }
  .is-list .mc-state {
    border: 0;
    padding: 0;
  }
  .is-list .mc-meta button svg {
    display: none;
  }
  .is-list .mc-preview {
    width: 78px;
  }
  .is-list .mc-body {
    padding-left: 9px;
  }
}
</style>
