<script setup>
import { ref, watch } from 'vue'

const props = defineProps({
  title: { type: String, required: true },
  badge: { type: String, default: '' },
  preview: { type: String, default: '' },
  defaultOpen: { type: Boolean, default: false },
  scrollable: { type: Boolean, default: false },
  collapseLabel: { type: String, default: '收起' },
})

const isOpen = ref(props.defaultOpen)

watch(
  () => props.defaultOpen,
  (next) => {
    isOpen.value = next
  },
)

const toggle = () => {
  isOpen.value = !isOpen.value
}

const collapse = () => {
  isOpen.value = false
}
</script>

<template>
  <section class="collapsible-card" :class="{ 'is-open': isOpen }">
    <button
      type="button"
      class="collapsible-header"
      :aria-expanded="isOpen ? 'true' : 'false'"
      @click="toggle"
    >
      <span class="collapsible-heading">
        <span class="collapsible-title-row">
          <strong class="collapsible-title">{{ title }}</strong>
          <span v-if="badge" class="collapsible-badge">{{ badge }}</span>
        </span>
        <span v-if="!isOpen && preview" class="collapsible-preview">{{ preview }}</span>
      </span>
      <span class="collapsible-toggle">
        <span>{{ isOpen ? '收起' : '展开' }}</span>
        <span class="collapsible-chevron" aria-hidden="true">▾</span>
      </span>
    </button>

    <div v-if="isOpen" class="collapsible-panel">
      <div class="collapsible-body" :class="{ 'is-scrollable': scrollable }">
        <slot />
      </div>
      <div class="collapsible-footer">
        <button type="button" class="collapsible-collapse-btn" @click="collapse">
          {{ collapseLabel }} ▲
        </button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.collapsible-card {
  border: 1px solid var(--border-subtle, rgba(255, 255, 255, 0.08));
  border-radius: var(--radius-lg, 14px);
  background: var(--bg-surface-2, rgba(255, 255, 255, 0.03));
  overflow: hidden;
  transition: border-color 0.2s ease;
}

.collapsible-card.is-open {
  border-color: var(--accent-border, rgba(99, 102, 241, 0.32));
}

.collapsible-header {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border: none;
  background: transparent;
  color: var(--text-primary, inherit);
  text-align: left;
  cursor: pointer;
  transition: background-color 0.18s ease;
}

.collapsible-header:hover {
  background: var(--accent-soft, rgba(99, 102, 241, 0.08));
}

.collapsible-heading {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  flex: 1;
}

.collapsible-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.collapsible-title {
  font-size: 0.9rem;
  font-weight: 600;
  color: var(--text-primary, inherit);
}

.collapsible-badge {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--accent-soft, rgba(99, 102, 241, 0.14));
  color: var(--accent-hover, #818cf8);
  font-size: 0.74rem;
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

.collapsible-preview {
  font-size: 0.8rem;
  color: var(--text-muted, #9ca3af);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.collapsible-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid var(--border-default, rgba(255, 255, 255, 0.12));
  background: var(--bg-surface, rgba(255, 255, 255, 0.04));
  color: var(--text-secondary, #cbd5e1);
  font-size: 0.78rem;
  font-weight: 500;
}

.collapsible-header:hover .collapsible-toggle {
  border-color: var(--accent-border, rgba(99, 102, 241, 0.35));
  color: var(--accent-hover, #818cf8);
}

.collapsible-chevron {
  display: inline-block;
  line-height: 1;
  transition: transform 0.2s ease;
}

.collapsible-card.is-open .collapsible-chevron {
  transform: rotate(180deg);
}

.collapsible-panel {
  border-top: 1px solid var(--border-subtle, rgba(255, 255, 255, 0.08));
}

.collapsible-body {
  padding: 14px 16px;
}

.collapsible-body.is-scrollable {
  max-height: 460px;
  overflow-y: auto;
}

.collapsible-footer {
  display: flex;
  justify-content: flex-end;
  padding: 8px 14px;
  border-top: 1px solid var(--border-subtle, rgba(255, 255, 255, 0.08));
  background: var(--bg-surface, rgba(255, 255, 255, 0.02));
}

.collapsible-collapse-btn {
  padding: 4px 12px;
  border-radius: 999px;
  border: 1px solid var(--border-default, rgba(255, 255, 255, 0.14));
  background: transparent;
  color: var(--text-secondary, #cbd5e1);
  font-size: 0.78rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.collapsible-collapse-btn:hover {
  border-color: var(--accent-border, rgba(99, 102, 241, 0.35));
  background: var(--accent-soft, rgba(99, 102, 241, 0.1));
  color: var(--accent-hover, #818cf8);
}
</style>
