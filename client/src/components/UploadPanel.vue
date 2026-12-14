<template>
  <div class="ingest-shell">
    <input
      id="file-input"
      type="file"
      accept=".mp4,.mov,.mkv,.avi,.webm,.m4v"
      hidden
      tabindex="-1"
      aria-hidden="true"
      @change="handleFileChange"
    />

    <div
      class="ingest-deck"
      :class="{ processing: uploading, 'is-dragover': isDragOver }"
      @dragenter.prevent="handleDragEnter"
      @dragover.prevent="isDragOver = true"
      @dragleave.prevent="handleDragLeave"
      @drop.prevent="handleDrop"
    >
      <div class="deck-rim" aria-hidden="true"></div>

      <template v-if="!uploading">
        <div class="deck-header">
          <div class="deck-header-left">
            <span class="deck-dot"></span>
            <span class="deck-heading">新建视频分析任务</span>
          </div>
          <span class="deck-meta">断点续传 · 并发解析</span>
        </div>

        <label
          for="file-input"
          tabindex="0"
          class="drop-stage"
          @keydown.enter.prevent="$event.currentTarget.click()"
          @keydown.space.prevent="$event.currentTarget.click()"
        >
          <div class="drop-icon">
            <svg
              width="22"
              height="22"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="1.8"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path>
              <polyline points="17 8 12 3 7 8"></polyline>
              <line x1="12" y1="3" x2="12" y2="15"></line>
            </svg>
          </div>
          <div class="drop-copy">
            <span class="drop-title">
              {{ isDragOver ? '松开鼠标，立即开始上传' : '拖入本地视频，或点击浏览文件' }}
            </span>
            <span class="drop-sub">支持 GB 级大文件分片上传 · MP4 / MOV / MKV / WEBM</span>
          </div>
          <span class="drop-action-tag">选择文件</span>
        </label>

        <div class="deck-separator" aria-hidden="true">
          <span>或粘贴在线视频链接</span>
        </div>

        <div class="url-command" @click.stop>
          <span class="url-prefix-icon" aria-hidden="true">
            <svg
              width="16"
              height="16"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="1.9"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"></path>
              <path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"></path>
            </svg>
          </span>
          <input
            v-model="videoUrl"
            type="text"
            inputmode="url"
            autocomplete="off"
            spellcheck="false"
            placeholder="粘贴 B 站 / YouTube / 抖音 视频链接…"
            aria-label="视频链接"
            :disabled="uploading"
            @keyup.enter="$emit('import-url')"
          />
          <button
            type="button"
            class="url-submit-btn"
            :disabled="uploading || !videoUrl.trim()"
            aria-label="解析视频链接"
            @click="$emit('import-url')"
          >
            <span>解析导入</span>
            <svg
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2.2"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <line x1="5" y1="12" x2="19" y2="12"></line>
              <polyline points="12 5 19 12 12 19"></polyline>
            </svg>
          </button>
        </div>

        <div class="platform-strip">
          <span>Bilibili</span>
          <span>YouTube</span>
          <span>抖音</span>
          <span>直链 MP4</span>
        </div>
      </template>

      <div v-else class="ingest-busy">
        <div class="studio-spinner"></div>
        <span class="busy-label">{{ uploadProgress.label }}</span>
        <span v-if="uploadProgress.filename" class="busy-file">{{ uploadProgress.filename }}</span>
        <div
          v-if="uploadProgress.percent !== null"
          class="upload-progress"
          role="progressbar"
          aria-label="视频上传进度"
          aria-valuemin="0"
          aria-valuemax="100"
          :aria-valuenow="uploadProgress.percent"
        >
          <span :style="{ width: `${uploadProgress.percent}%` }"></span>
        </div>
        <span v-if="uploadProgress.detail" class="busy-stat" aria-live="polite">
          {{ uploadProgress.detail }}
        </span>
        <span v-if="uploadProgress.warning" class="busy-warning" role="status">
          {{ uploadProgress.warning }}
        </span>
        <div v-if="cancellable" class="busy-actions">
          <button type="button" @click="$emit('cancel')">取消上传</button>
        </div>
      </div>
    </div>

    <div v-if="resumeHint && !uploading" class="upload-resume" role="status">
      <span class="resume-text">{{ resumeHint }}</span>
      <div class="resume-actions">
        <button type="button" class="primary" @click="$emit('resume')">继续上传</button>
        <button type="button" class="ghost" @click="$emit('discard')">重新开始</button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'

const videoUrl = defineModel({ type: String, required: true })
defineProps({
  uploading: Boolean,
  uploadProgress: { type: Object, required: true },
  cancellable: Boolean,
  resumeHint: String,
})
const emit = defineEmits(['select', 'import-url', 'cancel', 'resume', 'discard'])
const isDragOver = ref(false)
let dragDepth = 0

const handleDragEnter = () => {
  dragDepth += 1
  isDragOver.value = true
}

// 拖过子元素也会触发 dragleave，用进出计数避免提示文案反复闪烁。
const handleDragLeave = () => {
  dragDepth = Math.max(0, dragDepth - 1)
  if (!dragDepth) isDragOver.value = false
}

const resetDragState = () => {
  dragDepth = 0
  isDragOver.value = false
}

function handleFileChange(event) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (files.length) emit('select', files[0], files.length - 1)
}

function handleDrop(event) {
  resetDragState()
  const files = event.dataTransfer?.files
  if (files?.length) emit('select', files[0], files.length - 1)
}
</script>

<style scoped>
.ingest-shell {
  width: 100%;
}

.ingest-deck {
  position: relative;
  padding: 20px 22px 18px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: 20px;
  box-shadow: var(--shadow-md), var(--inner-highlight);
  overflow: hidden;
  transition:
    border-color 0.22s ease,
    box-shadow 0.22s ease,
    transform 0.22s ease;
}

.deck-rim {
  position: absolute;
  top: 0;
  left: 24px;
  right: 24px;
  height: 1px;
  background: linear-gradient(
    90deg,
    transparent 0%,
    rgba(99, 102, 241, 0.7) 35%,
    rgba(56, 189, 248, 0.7) 65%,
    transparent 100%
  );
  opacity: 0.75;
  pointer-events: none;
}

.ingest-deck:hover {
  border-color: var(--border-strong);
}

.ingest-deck.is-dragover {
  border-color: var(--accent);
  box-shadow: var(--shadow-glow);
  transform: translateY(-2px);
}

.deck-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 14px;
}

.deck-header-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.deck-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--accent-gradient);
}

.deck-heading {
  font-size: 0.86rem;
  font-weight: 600;
  color: var(--text-primary);
}

.deck-meta {
  font-family: var(--font-mono);
  font-size: 0.72rem;
  color: var(--text-muted);
}

.drop-stage {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 18px 18px;
  border-radius: 14px;
  border: 1.5px dashed var(--border-default);
  background: var(--bg-surface-2);
  cursor: pointer;
  transition: all 0.22s ease;
}

.drop-stage:hover,
.ingest-deck.is-dragover .drop-stage {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.drop-icon {
  flex-shrink: 0;
  width: 44px;
  height: 44px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--accent-border);
  color: var(--accent-hover);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  box-shadow: var(--shadow-sm);
  transition: transform 0.22s ease;
}

.drop-stage:hover .drop-icon {
  transform: translateY(-2px);
}

.drop-copy {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
  text-align: left;
}

.drop-title {
  font-size: 0.94rem;
  font-weight: 600;
  color: var(--text-primary);
}

.drop-sub {
  font-size: 0.78rem;
  color: var(--text-secondary);
}

.drop-action-tag {
  flex-shrink: 0;
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 0.78rem;
  font-weight: 600;
  transition: all 0.2s ease;
}

.drop-stage:hover .drop-action-tag {
  border-color: var(--accent-border);
  color: var(--accent-hover);
}

.deck-separator {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 14px 0;
}

.deck-separator::before {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  height: 1px;
  background: var(--border-subtle);
}

.deck-separator span {
  position: relative;
  z-index: 1;
  padding: 0 12px;
  background: var(--bg-surface);
  font-size: 0.74rem;
  color: var(--text-muted);
}

.url-command {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 5px 5px 13px;
  background: var(--bg-input);
  border: 1px solid var(--border-default);
  border-radius: 12px;
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.url-command:focus-within {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.url-prefix-icon {
  display: inline-flex;
  color: var(--accent-cyan);
  flex-shrink: 0;
}

.url-command input {
  flex: 1;
  min-width: 0;
  border: none;
  outline: none;
  background: transparent;
  color: var(--text-primary);
  font-size: 0.88rem;
}

.url-command input::placeholder {
  color: var(--text-muted);
}

.url-submit-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: none;
  border-radius: 9px;
  padding: 9px 15px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.82rem;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: all 0.2s ease;
}

.url-submit-btn:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
  box-shadow: 0 6px 18px -4px rgba(99, 102, 241, 0.5);
}

.url-submit-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.platform-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 12px;
}

.platform-strip span {
  font-family: var(--font-mono);
  font-size: 0.7rem;
  color: var(--text-muted);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  padding: 2px 9px;
  border-radius: 999px;
}

.ingest-busy {
  min-height: 220px;
  padding: 24px 16px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
}

.studio-spinner {
  width: 36px;
  height: 36px;
  border: 2.5px solid var(--border-default);
  border-top-color: var(--accent);
  border-right-color: var(--accent-cyan);
  border-radius: 50%;
  animation: studio-spin 0.8s linear infinite;
}

.busy-label {
  font-size: 0.96rem;
  font-weight: 600;
  color: var(--text-primary);
}

.busy-file {
  max-width: 90%;
  font-size: 0.82rem;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.upload-progress {
  width: min(340px, 88%);
  height: 6px;
  margin-top: 4px;
  background: var(--bg-surface-2);
  border-radius: 999px;
  overflow: hidden;
}

.upload-progress span {
  display: block;
  height: 100%;
  background: var(--accent-gradient);
  border-radius: 999px;
  transition: width 0.25s ease;
}

.busy-stat {
  max-width: 90%;
  font-family: var(--font-mono);
  font-size: 0.76rem;
  color: var(--text-muted);
  text-align: center;
}

.busy-warning {
  max-width: 90%;
  font-size: 0.8rem;
  color: var(--danger);
  text-align: center;
}

.busy-actions {
  margin-top: 4px;
}

.busy-actions button {
  border: 1px solid var(--border-default);
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  padding: 6px 14px;
  font-size: 0.8rem;
  cursor: pointer;
  transition: all 0.2s ease;
}

.busy-actions button:hover {
  border-color: var(--danger-border);
  background: var(--danger-soft);
  color: var(--danger);
}

.upload-resume {
  margin-top: 12px;
  padding: 11px 14px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--accent-border);
  box-shadow: var(--shadow-sm);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 0.82rem;
  color: var(--text-body);
}

.resume-actions {
  display: flex;
  gap: 8px;
}

.resume-actions button {
  padding: 5px 12px;
  border-radius: 8px;
  font-size: 0.8rem;
  font-weight: 500;
  cursor: pointer;
}

.resume-actions button.primary {
  border: none;
  background: var(--accent);
  color: var(--text-on-accent);
}

.resume-actions button.ghost {
  border: 1px solid var(--border-default);
  background: transparent;
  color: var(--text-secondary);
}

@keyframes studio-spin {
  to {
    transform: rotate(360deg);
  }
}

@media (max-width: 560px) {
  .drop-stage {
    flex-direction: column;
    align-items: flex-start;
  }
  .drop-action-tag {
    align-self: flex-start;
  }
  .url-command {
    flex-wrap: wrap;
    padding: 8px 10px;
  }
  .url-submit-btn {
    width: 100%;
    justify-content: center;
  }
}
</style>
