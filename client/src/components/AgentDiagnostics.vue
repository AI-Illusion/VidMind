<template>
  <div v-if="traceStages.length" class="agent-meta-block">
    <span class="meta-label">{{ title }}</span>
    <div class="stage-list">
      <span v-for="stage in traceStages" :key="stage[0]" class="stage-chip">
        <span class="stage-name">{{ stage[0] }}</span>
        <span class="stage-dur">{{ stage[1] }}</span>
      </span>
    </div>
  </div>
  <div v-if="evaluation && Object.keys(evaluation).length" class="quality-row">
    <span class="quality-chip" :class="{ ok: evaluation.structuredValid }">
      结构完整 {{ evaluation.structuredValid ? '通过' : '待完善' }}
    </span>
    <span class="quality-chip">原始引文 {{ evaluation.citations || 0 }} 条</span>
    <span v-if="evaluation.needsReview" class="quality-chip warn">存在待确认内容</span>
  </div>
</template>

<script setup>
defineProps({
  title: { type: String, default: '执行轨迹' },
  traceStages: { type: Array, required: true },
  evaluation: Object,
})
</script>
