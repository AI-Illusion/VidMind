<template>
  <div v-if="traceStages.length" class="agent-meta-block">
    <span v-if="showTitle" class="meta-label">{{ title }}</span>
    <div class="stage-list">
      <span v-for="stage in traceStages" :key="stage[0]" class="stage-chip">
        <span class="stage-name">{{ stage[0] }}</span>
        <span class="stage-dur">{{ stage[1] }}</span>
      </span>
    </div>
  </div>
  <div v-if="trace?.totalTokens != null" class="quality-row" aria-label="本次执行用量">
    <span class="quality-chip">本次统计 {{ trace.totalTokens.toLocaleString() }} Token</span>
    <span v-for="item in usageRows(trace.counters)" :key="item" class="quality-chip">{{
      item
    }}</span>
    <span v-if="trace.auxiliaryEstimatedCny > 0" class="quality-chip"
      >已计价的视觉与检索约 ¥{{ Number(trace.auxiliaryEstimatedCny).toFixed(6) }}</span
    >
    <span v-if="trace.estimatedCost > 0" class="quality-chip"
      >主模型估算 {{ Number(trace.estimatedCost).toFixed(6) }}（配置币种）</span
    >
    <span v-if="trace.counters?.unpricedCalls" class="quality-chip warn"
      >{{ trace.counters.unpricedCalls }} 次调用未完整计价</span
    >
    <span v-if="trace.counters?.missingUsageCalls" class="quality-chip warn"
      >{{ trace.counters.missingUsageCalls }} 次未返回用量</span
    >
    <span v-if="trace.counters?.usageFallbackCalls" class="quality-chip">含主模型估算用量</span>
    <span v-if="trace.counters?.rerankFallbacks" class="quality-chip warn"
      >重排回退 {{ trace.counters.rerankFallbacks }} 次</span
    >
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
function usageRows(c = {}) {
  return Object.entries({
    budget: '主模型',
    ocr: '画面识别',
    inspect: '画面回看',
    embedding: '向量化',
    rerank: '重排',
  }).flatMap(([key, label]) => {
    const n =
      key === 'budget'
        ? c.budgetTokens
        : (c[key + 'InputTokens'] || 0) + (c[key + 'OutputTokens'] || 0)
    return n ? [label + ' ' + n.toLocaleString()] : []
  })
}
defineProps({
  trace: Object,
  title: { type: String, default: '执行轨迹' },
  showTitle: { type: Boolean, default: true },
  traceStages: { type: Array, required: true },
  evaluation: Object,
})
</script>
