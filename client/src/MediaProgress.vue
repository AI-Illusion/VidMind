<script setup>
import { computed, ref } from 'vue'
import { computeAnalysisProgress } from './analysisProgress.js'

const props = defineProps({
  snapshot: Object,
  fallback: String,
  stage: { type: String, default: '' },
  statusMessage: { type: String, default: '' },
  actions: { type: Array, default: () => [] },
  tasks: { type: Array, default: () => [] },
  elapsed: { type: String, default: '' },
  mode: { type: String, default: 'analysis' },
})

const detailsOpen = ref(true)

const state = computed(() =>
  computeAnalysisProgress({
    snapshot: props.snapshot,
    stage: props.stage,
    statusMessage: props.statusMessage,
    fallback: props.fallback,
    actions: props.actions,
    tasks: props.tasks,
    mode: props.mode,
  }),
)
</script>

<template>
  <section class="media-progress" role="status" aria-live="polite">
    <div class="progress-header">
      <div class="progress-title-wrap">
        <span class="progress-pulse" aria-hidden="true"></span>
        <strong class="progress-title">{{ state.headline }}</strong>
      </div>
      <div class="progress-metrics">
        <span v-if="state.stepLabel" class="progress-badge">{{ state.stepLabel }}</span>
        <span v-if="elapsed" class="progress-elapsed">{{ elapsed }}</span>
        <span class="progress-percent"
          >阶段 {{ state.activeStep + 1 }}/{{ state.steps.length }}</span
        >
      </div>
    </div>

    <small v-if="state.warning">{{ state.warning }}</small>
    <ol class="stage-stepper" aria-label="分析阶段">
      <li
        v-for="(step, idx) in state.steps"
        :key="step.key"
        class="stage-step"
        :class="`is-${step.state}`"
      >
        <span class="stage-dot" aria-hidden="true">
          <template v-if="step.state === 'done'">✓</template>
          <template v-else>{{ idx + 1 }}</template>
        </span>
        <span class="stage-label">{{ step.label }}</span>
      </li>
    </ol>

    <div v-if="state.rows.length" class="sub-progress-wrap">
      <div class="sub-progress-toggle-row">
        <button
          type="button"
          class="sub-progress-toggle"
          :aria-expanded="detailsOpen ? 'true' : 'false'"
          @click="detailsOpen = !detailsOpen"
        >
          <span>{{
            detailsOpen ? '收起各阶段明细' : `展开各阶段明细（${state.rows.length} 项）`
          }}</span>
          <span class="sub-progress-chevron" :class="{ 'is-open': detailsOpen }" aria-hidden="true"
            >▾</span
          >
        </button>
      </div>
      <div v-if="detailsOpen" class="sub-progress-list">
        <div v-for="row in state.rows" :key="row.key" class="progress-row">
          <div class="progress-row-head">
            <span>{{ row.label }}</span>
            <span class="progress-row-count"
              >{{ row.done }} / {{ row.total }} ({{ row.percent }}%)</span
            >
          </div>
          <div
            class="sub-track"
            role="progressbar"
            :aria-label="row.label"
            aria-valuemin="0"
            :aria-valuemax="row.total"
            :aria-valuenow="row.done"
          >
            <div class="sub-fill" :style="{ width: `${row.percent}%` }"></div>
          </div>
          <div
            v-if="row.retries || row.failed || row.hits || row.unresolved || row.excluded"
            class="progress-row-notes"
          >
            <small v-if="row.unresolved">待核实 {{ row.unresolved }} 项</small>
            <small v-if="row.excluded">已排除 {{ row.excluded }} 项</small>
            <small v-if="row.hits">已复用 {{ row.hits }} 项</small>
            <small v-if="row.retries">累计重试 {{ row.retries }} 次</small>
            <small v-if="row.failed" class="note-danger">失败 {{ row.failed }} 项</small>
          </div>
        </div>
      </div>
    </div>

    <small v-if="snapshot?.updatedAt" class="progress-updated">
      最近更新 {{ new Date(snapshot.updatedAt).toLocaleTimeString() }}
    </small>
  </section>
</template>

<style scoped>
.media-progress {
  box-sizing: border-box;
  width: 100%;
  padding: 16px 18px;
  border-radius: var(--radius-lg, 14px);
  background: var(--bg-surface-2, rgba(99, 102, 241, 0.08));
  border: 1px solid var(--accent-border, rgba(99, 102, 241, 0.3));
  box-shadow: var(--inner-highlight, none);
  font-size: 14px;
  line-height: 1.5;
  text-align: left;
}

.progress-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.progress-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.progress-pulse {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: var(--accent-cyan, #38bdf8);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-cyan, #38bdf8) 24%, transparent);
  flex-shrink: 0;
  animation: pulse-dot 1.6s ease-in-out infinite;
}

.progress-title {
  color: var(--text-primary, inherit);
  font-size: 0.94rem;
  font-weight: 600;
}

.progress-metrics {
  display: flex;
  align-items: center;
  gap: 8px;
  font-variant-numeric: tabular-nums;
}

.progress-badge {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--accent-soft, rgba(99, 102, 241, 0.14));
  color: var(--accent-hover, #818cf8);
  font-size: 0.76rem;
  font-weight: 500;
}

.progress-elapsed {
  color: var(--text-muted, #9ca3af);
  font-family: var(--font-mono, monospace);
  font-size: 0.78rem;
}

.progress-percent {
  color: var(--text-primary, inherit);
  font-family: var(--font-mono, monospace);
  font-size: 0.98rem;
  font-weight: 700;
}

.stage-stepper {
  list-style: none;
  margin: 12px 0 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(92px, 1fr));
  gap: 8px;
}

.stage-step {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 0.78rem;
  color: var(--text-muted, #6b7280);
}

.stage-step.is-active {
  color: var(--text-primary, #f4f5f7);
  font-weight: 600;
}

.stage-step.is-done {
  color: var(--success, #34d399);
}

.stage-dot {
  width: 18px;
  height: 18px;
  border-radius: 999px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 0.7rem;
  font-family: var(--font-mono, monospace);
  border: 1px solid currentColor;
  flex-shrink: 0;
}

.stage-step.is-active .stage-dot {
  background: var(--accent-soft, rgba(99, 102, 241, 0.16));
  border-color: var(--accent-cyan, #38bdf8);
  color: var(--accent-cyan, #38bdf8);
}

.stage-step.is-done .stage-dot {
  background: var(--success-soft, rgba(52, 211, 153, 0.14));
  border-color: var(--success, #34d399);
}

.sub-progress-wrap {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle, rgba(255, 255, 255, 0.08));
}

.sub-progress-toggle-row {
  display: flex;
  justify-content: flex-end;
}

.sub-progress-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 10px;
  border-radius: 999px;
  border: 1px solid var(--border-subtle, rgba(255, 255, 255, 0.1));
  background: transparent;
  color: var(--text-secondary, #cbd5e1);
  font-size: 0.75rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.sub-progress-toggle:hover {
  border-color: var(--accent-border, rgba(99, 102, 241, 0.35));
  color: var(--accent-hover, #818cf8);
  background: var(--accent-soft, rgba(99, 102, 241, 0.08));
}

.sub-progress-chevron {
  display: inline-block;
  transition: transform 0.2s ease;
}

.sub-progress-chevron.is-open {
  transform: rotate(180deg);
}

.sub-progress-list {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.progress-row-head {
  display: flex;
  justify-content: space-between;
  font-size: 0.82rem;
  color: var(--text-body, inherit);
  font-variant-numeric: tabular-nums;
}

.progress-row-count {
  font-family: var(--font-mono, monospace);
  color: var(--text-secondary, #9ca3af);
}

.sub-track {
  width: 100%;
  height: 6px;
  margin-top: 5px;
  border-radius: 999px;
  background: var(--bg-surface-3, rgba(255, 255, 255, 0.08));
  overflow: hidden;
}

.sub-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent-gradient, linear-gradient(135deg, #6366f1 0%, #38bdf8 100%));
  transition: width 0.35s ease;
}

.progress-row-notes {
  margin-top: 4px;
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.progress-row-notes small,
.progress-updated {
  font-size: 0.75rem;
  color: var(--text-muted, #9ca3af);
}

.progress-row-notes .note-danger {
  color: var(--danger, #fb7185);
}

.progress-updated {
  display: block;
  margin-top: 10px;
}

@keyframes pulse-dot {
  0%,
  100% {
    opacity: 1;
    transform: scale(1);
  }
  50% {
    opacity: 0.55;
    transform: scale(0.88);
  }
}
</style>
