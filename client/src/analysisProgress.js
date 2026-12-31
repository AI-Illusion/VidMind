const ANALYSIS_STEPS = [
  { key: 'queue', label: '排队准备' },
  { key: 'media', label: '语音与画面' },
  { key: 'chunk', label: '知识分块' },
  { key: 'agent', label: '调研与撰稿' },
]

const PREPARE_STEPS = [
  { key: 'queue', label: '准备媒体' },
  { key: 'media', label: '语音与画面' },
  { key: 'insight', label: '分块与概览' },
]

const MEDIA_ROW_SPECS = [
  ['asr', '语音分片'],
  ['ocr', '关键画面'],
  ['chunk', '知识分块'],
]

function extractStepNumber(text) {
  if (!text) return 0
  const match = String(text).match(/第\s*(\d+)\s*步/)
  return match ? Number(match[1]) || 0 : 0
}

function buildRows(counts, tasks, mode) {
  const rows = MEDIA_ROW_SPECS.map(([key, label]) => {
    const total = counts[key + 'Total']
    const done = counts[key + 'Done'] || 0
    return {
      key,
      label,
      total,
      done: Number.isFinite(total) ? Math.min(done, total) : done,
      percent:
        Number.isFinite(total) && total > 0
          ? Math.floor((Math.max(0, Math.min(done, total)) * 100) / total)
          : 0,
      failed: counts[key + 'Failed'] || 0,
      retries: counts[key + 'Retries'] || 0,
      hits: counts[key + 'CacheHits'] || 0,
    }
  }).filter((row) => Number.isFinite(row.total) && row.total > 0)

  const list = Array.isArray(tasks) ? tasks : []
  const total = counts.tasksTotal ?? list.length
  if (mode !== 'prepare' && total > 0) {
    const count = (status) => list.filter((t) => t?.status === status).length
    const done = counts.tasksDone ?? count('DONE')
    rows.push({
      key: 'tasks',
      label: '当前计划已完成',
      done,
      total,
      percent: Math.floor((done * 100) / total),
      failed: 0,
      retries: 0,
      hits: 0,
      unresolved: counts.tasksUnresolved ?? count('UNRESOLVED'),
      excluded: counts.tasksExcluded ?? count('EXCLUDED'),
    })
  }
  return rows
}

function stepStates(definitions, activeIndex) {
  return definitions.map((step, index) => ({
    ...step,
    state: index < activeIndex ? 'done' : index === activeIndex ? 'active' : 'pending',
  }))
}

export function computeAnalysisProgress({
  snapshot = null,
  stage = '',
  statusMessage = '',
  fallback = '',
  actions = [],
  tasks = [],
  mode = 'analysis',
} = {}) {
  const counts = snapshot?.counts || {}
  const phase = String(snapshot?.phase || '').trim()
  const message = String(statusMessage || '').trim()
  const prepare = mode === 'prepare'
  const defs = prepare ? PREPARE_STEPS : ANALYSIS_STEPS
  const steps = Math.max(
    counts.agentSteps || 0,
    extractStepNumber(message),
    ...(Array.isArray(actions) ? actions.map(extractStepNumber) : []),
  )
  const agent =
    !prepare &&
    ((stage === 'AGENT_LOOP' && !/分块|目录/.test(phase)) ||
      /调查|撰写|审阅/.test(phase) ||
      counts.agentSteps != null ||
      (!phase && steps > 0))
  const chunk =
    /目录|分块|概览|推荐/.test(phase) ||
    counts.chunkTotal > 0 ||
    ['CONTEXT_COMPLETED', 'CHUNKS_COMPLETED', 'RETRIEVAL'].includes(stage)
  const media =
    /语音|画面|转写|关键帧|识别/.test(phase) ||
    counts.asrTotal > 0 ||
    counts.ocrTotal > 0 ||
    ['ASR', 'VIDEO_CONTEXT'].includes(stage)
  const activeStep = agent ? 3 : chunk ? 2 : media ? 1 : 0
  const rows = buildRows(counts, agent ? tasks : [], agent ? 'analysis' : 'prepare')
  const metrics = []
  if (agent && counts.chapters != null) metrics.push('已写 ' + counts.chapters + ' 章')
  if (agent && steps > 0) metrics.push('第 ' + steps + ' 步')
  return {
    activeStep,
    steps: stepStates(defs, activeStep),
    rows,
    stepLabel: metrics.join(' · '),
    headline: (agent && message) || phase || message || fallback || '正在排队',
    warning:
      counts.rerankFallbacks > 0
        ? '部分检索已使用基础排序' +
          (counts.rerankConfigurationErrors ? '，请检查重排服务配置' : '')
        : '',
  }
}
