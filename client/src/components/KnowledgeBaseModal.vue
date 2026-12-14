<template>
  <div v-if="visible" class="kb-backdrop" @click.self="close">
    <div
      ref="panelRef"
      class="kb-modal"
      role="dialog"
      aria-modal="true"
      tabindex="-1"
      aria-label="跨视频知识库问答"
      @keydown="handleKeydown"
    >
      <div class="kb-header">
        <div class="kb-title-wrap">
          <span class="kb-badge">MULTI-VIDEO RAG</span>
          <h3>跨视频知识库问答</h3>
        </div>
        <button class="close-btn" type="button" aria-label="关闭跨视频知识库" @click="close">
          ×
        </button>
      </div>

      <div class="kb-body">
        <div class="kb-scope">
          <div class="kb-scope-head">
            <span>检索范围（默认全部已解析视频，可勾选指定视频对比）</span>
            <button
              v-if="selectedIds.length > 0"
              type="button"
              class="kb-clear-btn"
              @click="selectedIds = []"
            >
              恢复全部
            </button>
          </div>
          <div class="kb-video-chips">
            <button
              type="button"
              class="kb-chip"
              :class="{ active: selectedIds.length === 0 }"
              @click="selectedIds = []"
            >
              全部视频 ({{ videos.length }})
            </button>
            <button
              v-for="video in videos"
              :key="video.id"
              type="button"
              class="kb-chip"
              :class="{ active: selectedIds.includes(video.id) }"
              :title="video.filename"
              @click="toggleVideo(video.id)"
            >
              {{ shortName(video.filename) }}
            </button>
          </div>
        </div>

        <div class="kb-input-wrap">
          <textarea
            v-model="question"
            maxlength="500"
            placeholder="跨多个视频提问，例如：对比不同视频对 Attention 机制的讲解角度和公式推导（Ctrl / ⌘ + Enter 提问）"
            :disabled="loading"
            @keydown.ctrl.enter.prevent="ask"
            @keydown.meta.enter.prevent="ask"
          ></textarea>
          <div class="kb-actions-row">
            <div class="kb-presets">
              <button
                v-for="preset in presets"
                :key="preset"
                type="button"
                class="kb-preset-btn"
                :disabled="loading"
                @click="question = preset"
              >
                {{ preset }}
              </button>
            </div>
            <button
              type="button"
              class="kb-ask-btn"
              :disabled="loading || !question.trim()"
              @click="ask"
            >
              {{ loading ? '跨视频检索中…' : '知识库提问' }}
            </button>
          </div>
        </div>

        <p v-if="error" class="inline-error" role="alert">{{ error }}</p>

        <div v-if="loading" class="kb-loading">
          <div class="quantum-loader small"></div>
          <p>正在通过 Qdrant 向量库跨视频召回证据并综合生成回答…</p>
        </div>

        <div v-else-if="result" class="kb-result">
          <div class="kb-stats">
            <span>检索视频 {{ result.indexedVideos }}/{{ result.searchedVideos }}</span>
            <span>Qdrant 向量命中 {{ result.qdrantHits }}</span>
            <span>引用片段 {{ result.hits?.length || 0 }} 条</span>
            <span>耗时 {{ (result.durationMs / 1000).toFixed(2) }}s</span>
          </div>

          <div class="markdown-content kb-answer" v-html="renderedAnswer"></div>

          <div v-if="result.hits?.length" class="kb-hits">
            <h4>跨视频溯源证据（点击跳转到对应视频与时间戳）</h4>
            <button
              v-for="hit in result.hits"
              :key="`${hit.mediaId}-${hit.startMs}`"
              type="button"
              class="kb-hit-card"
              @click="jumpToHit(hit)"
            >
              <div class="kb-hit-meta">
                <strong class="kb-hit-file">{{ hit.filename }}</strong>
                <span class="kb-hit-time">{{ formatTime(hit.startMs) }}</span>
                <span class="kb-hit-tag">{{ hit.source }}</span>
                <span class="kb-hit-score">相关度 {{ Math.round(hit.score * 100) }}%</span>
              </div>
              <p class="kb-hit-snippet">{{ hit.snippet }}</p>
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { apiRequest } from '../api.js'
import { renderMarkdown } from '../markdown.js'

const props = defineProps({
  visible: { type: Boolean, default: false },
  videos: { type: Array, default: () => [] },
  demoMode: { type: Boolean, default: false },
})

const emit = defineEmits(['close', 'jump'])

const panelRef = ref(null)
const selectedIds = ref([])
const question = ref('')
const loading = ref(false)
const error = ref('')
const result = ref(null)

const presets = [
  '对比这些视频讲解同一主题时的核心差异与互补点',
  '汇总所有视频里最关键的公式、原理和实践要点',
]

const renderedAnswer = computed(() => renderMarkdown(result.value?.answer || ''))

watch(
  () => props.visible,
  async (open) => {
    if (open) {
      error.value = ''
      await nextTick()
      panelRef.value?.focus()
    }
  },
)

const close = () => emit('close')

const handleKeydown = (event) => {
  if (event.key === 'Escape') {
    event.stopPropagation()
    close()
  }
}

const toggleVideo = (id) => {
  if (selectedIds.value.includes(id)) {
    selectedIds.value = selectedIds.value.filter((item) => item !== id)
  } else {
    selectedIds.value = [...selectedIds.value, id]
  }
}

const shortName = (name = '') => {
  const clean = name.replace(/\.[^/.]+$/, '')
  return clean.length > 18 ? `${clean.slice(0, 18)}…` : clean
}

const formatTime = (ms) => {
  const total = Math.max(0, Math.floor(Number(ms || 0) / 1000))
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  const seconds = total % 60
  const base = `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
  return hours ? `${String(hours).padStart(2, '0')}:${base}` : base
}

const ask = async () => {
  const q = question.value.trim()
  if (!q || loading.value) return
  loading.value = true
  error.value = ''
  result.value = null
  try {
    if (props.demoMode) {
      result.value = {
        answer:
          '演示模式下展示了跨视频 RAG 综合问答能力：结合已选视频的 Qdrant 向量召回与画面 OCR 证据，可跨视频横向对比并一键跳转到任意视频的原片时间点。',
        hits: props.videos.slice(0, 2).map((v, i) => ({
          mediaId: v.id,
          filename: v.filename,
          startMs: i * 120000,
          endMs: (i + 1) * 120000,
          score: 0.89 - i * 0.06,
          source: 'ASR+OCR',
          snippet: '演示跨视频证据命中片段，点击可直接跳转到对应视频播放位置。',
        })),
        searchedVideos: props.videos.length,
        indexedVideos: props.videos.length,
        qdrantHits: 2,
        durationMs: 420,
      }
      return
    }
    const response = await apiRequest('/analysis/kb/ask', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        question: q,
        mediaIds: selectedIds.value.length ? selectedIds.value : null,
      }),
      timeoutMs: 120000,
    })
    if (!response.ok) {
      throw new Error((await response.text()) || '跨视频知识库问答失败')
    }
    result.value = await response.json()
  } catch (e) {
    error.value = e?.message || '跨视频知识库问答失败'
  } finally {
    loading.value = false
  }
}

const jumpToHit = (hit) => {
  emit('jump', hit)
}
</script>

<style scoped>
.kb-backdrop {
  position: fixed;
  inset: 0;
  background: rgba(5, 7, 11, 0.82);
  backdrop-filter: blur(8px);
  z-index: 1800;
  display: flex;
  justify-content: center;
  align-items: center;
  padding: 24px;
}
.kb-modal {
  width: min(860px, 96vw);
  max-height: 90vh;
  background: var(--bg-card);
  border: 1px solid var(--border-tech);
  border-top: 2px solid var(--accent-lime);
  border-radius: 6px;
  box-shadow: 0 24px 64px rgba(0, 0, 0, 0.85);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  outline: none;
}
.kb-header {
  padding: 18px 24px;
  border-bottom: 1px solid var(--border-tech);
  background: rgba(11, 12, 16, 0.92);
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.kb-title-wrap {
  display: flex;
  align-items: center;
  gap: 12px;
}
.kb-badge {
  font-size: 0.7rem;
  font-weight: 700;
  letter-spacing: 0.08em;
  background: rgba(197, 249, 70, 0.14);
  color: var(--accent-lime);
  border: 1px solid rgba(197, 249, 70, 0.4);
  padding: 2px 8px;
  border-radius: 3px;
}
.kb-title-wrap h3 {
  font-size: 1.1rem;
  color: var(--text-main);
}
.kb-body {
  padding: 20px 24px 26px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.kb-scope-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 0.82rem;
  color: var(--text-sub);
  margin-bottom: 10px;
}
.kb-clear-btn {
  background: none;
  border: none;
  color: var(--accent-lime);
  cursor: pointer;
  font-size: 0.8rem;
}
.kb-video-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.kb-chip {
  background: rgba(255, 255, 255, 0.03);
  border: 1px solid var(--border-tech);
  color: var(--text-main);
  padding: 6px 12px;
  border-radius: 999px;
  font-size: 0.8rem;
  cursor: pointer;
  transition: all 0.2s;
}
.kb-chip:hover {
  border-color: var(--accent-lime);
}
.kb-chip.active {
  background: rgba(197, 249, 70, 0.14);
  border-color: var(--accent-lime);
  color: var(--accent-lime);
  font-weight: 600;
}
.kb-input-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.kb-input-wrap textarea {
  width: 100%;
  min-height: 86px;
  background: #08090d;
  border: 1px solid var(--border-tech);
  border-radius: 4px;
  color: var(--text-main);
  padding: 12px 14px;
  font-size: 0.92rem;
  font-family: inherit;
  resize: vertical;
  outline: none;
}
.kb-input-wrap textarea:focus {
  border-color: var(--accent-lime);
}
.kb-actions-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.kb-presets {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.kb-preset-btn {
  background: rgba(255, 255, 255, 0.04);
  border: 1px solid var(--border-tech);
  color: var(--text-sub);
  padding: 5px 10px;
  border-radius: 4px;
  font-size: 0.78rem;
  cursor: pointer;
}
.kb-preset-btn:hover:not(:disabled) {
  color: var(--text-main);
  border-color: var(--accent-lime);
}
.kb-ask-btn {
  background: var(--accent-lime);
  color: var(--text-inverse);
  border: none;
  padding: 9px 20px;
  border-radius: 4px;
  font-weight: 700;
  cursor: pointer;
  font-size: 0.88rem;
}
.kb-ask-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.kb-loading {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  padding: 28px 0;
  color: var(--text-sub);
}
.kb-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 14px;
}
.kb-stats span {
  font-size: 0.78rem;
  color: var(--accent-lime);
  background: rgba(197, 249, 70, 0.08);
  border: 1px solid rgba(197, 249, 70, 0.25);
  padding: 3px 10px;
  border-radius: 999px;
}
.kb-answer {
  padding: 16px 18px;
  background: rgba(255, 255, 255, 0.02);
  border: 1px solid var(--border-tech);
  border-radius: 6px;
  margin-bottom: 18px;
}
.kb-hits h4 {
  font-size: 0.88rem;
  color: var(--text-sub);
  margin-bottom: 10px;
}
.kb-hit-card {
  width: 100%;
  text-align: left;
  background: rgba(255, 255, 255, 0.025);
  border: 1px solid var(--border-tech);
  border-radius: 6px;
  padding: 12px 14px;
  margin-bottom: 8px;
  cursor: pointer;
  transition:
    border-color 0.2s,
    background 0.2s;
  color: var(--text-main);
}
.kb-hit-card:hover {
  border-color: var(--accent-lime);
  background: rgba(197, 249, 70, 0.05);
}
.kb-hit-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 0.8rem;
}
.kb-hit-file {
  color: var(--text-main);
}
.kb-hit-time {
  font-family: monospace;
  color: var(--accent-lime);
  background: rgba(197, 249, 70, 0.12);
  padding: 1px 6px;
  border-radius: 3px;
}
.kb-hit-tag,
.kb-hit-score {
  color: var(--text-sub);
  font-size: 0.75rem;
}
.kb-hit-snippet {
  font-size: 0.84rem;
  color: #b7bdc4;
  line-height: 1.5;
}
</style>
