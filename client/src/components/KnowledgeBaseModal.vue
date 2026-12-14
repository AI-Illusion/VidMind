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

      <div class="kb-body">
        <div class="kb-scope">
          <div class="kb-scope-head">
            <span>检索范围（默认全部已解析视频，可勾选指定视频横向对比）</span>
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
  return clean.length > 20 ? `${clean.slice(0, 20)}…` : clean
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
  background: var(--bg-backdrop);
  backdrop-filter: blur(10px);
  z-index: 1800;
  display: flex;
  justify-content: center;
  align-items: center;
  padding: 20px;
}

.kb-modal {
  width: min(880px, 96vw);
  max-height: 90vh;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-xl);
  box-shadow: var(--shadow-lg), var(--inner-highlight);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  outline: none;
  animation: modal-pop 0.22s cubic-bezier(0.16, 1, 0.3, 1);
}

.kb-header {
  padding: 18px 24px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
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
  font-family: var(--font-mono);
  font-size: 0.68rem;
  font-weight: 600;
  letter-spacing: 0.08em;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  padding: 3px 9px;
  border-radius: 999px;
}

.kb-title-wrap h3 {
  font-size: 1.06rem;
  font-weight: 600;
  color: var(--text-primary);
}

.kb-body {
  padding: 22px 24px 28px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.kb-scope-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 0.82rem;
  color: var(--text-secondary);
  margin-bottom: 10px;
}

.kb-clear-btn {
  background: none;
  border: none;
  color: var(--accent-hover);
  cursor: pointer;
  font-size: 0.8rem;
  font-weight: 500;
}

.kb-video-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.kb-chip {
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  padding: 6px 13px;
  border-radius: 999px;
  font-size: 0.8rem;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.18s ease;
}

.kb-chip:hover {
  color: var(--text-primary);
  border-color: var(--border-strong);
}

.kb-chip.active {
  background: var(--accent-soft);
  border-color: var(--accent-border);
  color: var(--accent-hover);
  font-weight: 600;
}

.kb-input-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.kb-input-wrap textarea {
  width: 100%;
  min-height: 92px;
  background: var(--bg-input);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-md);
  color: var(--text-primary);
  padding: 13px 15px;
  font-size: 0.92rem;
  line-height: 1.6;
  resize: vertical;
  outline: none;
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.kb-input-wrap textarea:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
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
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  padding: 6px 11px;
  border-radius: 8px;
  font-size: 0.78rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.kb-preset-btn:hover:not(:disabled) {
  color: var(--text-primary);
  border-color: var(--accent-border);
  background: var(--accent-soft);
}

.kb-ask-btn {
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  border: none;
  padding: 10px 22px;
  border-radius: 10px;
  font-weight: 600;
  cursor: pointer;
  font-size: 0.88rem;
  box-shadow: 0 6px 18px -4px rgba(99, 102, 241, 0.45);
  transition: all 0.2s ease;
}

.kb-ask-btn:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.kb-ask-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
  box-shadow: none;
}

.kb-loading {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  padding: 32px 0;
  color: var(--text-secondary);
  font-size: 0.88rem;
}

.kb-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
}

.kb-stats span {
  font-family: var(--font-mono);
  font-size: 0.75rem;
  color: var(--accent-hover);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  padding: 4px 11px;
  border-radius: 999px;
}

.kb-answer {
  padding: 18px 22px;
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  margin-bottom: 20px;
}

.kb-hits h4 {
  font-size: 0.84rem;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 10px;
}

.kb-hit-card {
  width: 100%;
  text-align: left;
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  padding: 13px 16px;
  margin-bottom: 8px;
  cursor: pointer;
  transition:
    border-color 0.2s ease,
    background-color 0.2s ease,
    transform 0.2s ease;
  color: var(--text-primary);
}

.kb-hit-card:hover {
  border-color: var(--accent-border);
  background: var(--accent-soft);
  transform: translateX(2px);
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
  color: var(--text-primary);
  font-weight: 600;
}

.kb-hit-time {
  font-family: var(--font-mono);
  font-size: 0.75rem;
  color: var(--accent-hover);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  padding: 1px 7px;
  border-radius: 6px;
}

.kb-hit-tag,
.kb-hit-score {
  color: var(--text-muted);
  font-size: 0.74rem;
  font-family: var(--font-mono);
}

.kb-hit-snippet {
  font-size: 0.84rem;
  color: var(--text-body);
  line-height: 1.55;
}

@keyframes modal-pop {
  from {
    opacity: 0;
    transform: translateY(10px) scale(0.985);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}
</style>
