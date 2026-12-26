import { computed, ref, watch } from 'vue'
import { API_BASE, apiRequest, captureAuthSession } from './api.js'
import { renderMarkdown } from './markdown.js'

const DEFAULT_ANALYSIS_MODE = 'LEARNING'
const SUPPORTED_MODES = new Set(['LEARNING', 'GENERAL'])
const DEFAULT_GOAL_BY_MODE = {
  LEARNING: '按视频内容类型生成结构化图文精讲',
  GENERAL: '提炼视频核心重点与关键时间线',
}

// 精简双模式：图文精讲（默认，按视频类型自适应结构）与极速概览（高密度要点与关键时间线）。
// 彻底移除前端 AUTO 前置路由，避免多一次无谓 LLM 调用，同时与后端 AnalysisMode 枚举保持一致。
const ANALYSIS_MODES = [
  { value: 'LEARNING', title: '图文精讲', description: '自动适配视频类型 · 截图与结构化精讲' },
  { value: 'GENERAL', title: '极速概览', description: '高密度重点 · 关键时间线与待办' },
]

// 单行动态快捷胶囊：点击仅填入方向词，不与模式产生高亮冲突。
const GOAL_CHIPS_BY_MODE = {
  LEARNING: [
    {
      title: '学习笔记',
      prompt:
        '按知识脉络生成结构化图文学习笔记，讲清核心原理、重难点、高频易错点，并附自测题与复习建议',
    },
    {
      title: '影视/纪录片精讲',
      prompt: '按剧情与主题脉络生成沉浸式图文精讲，梳理关键转折、名场面画面解读与核心看点',
    },
    {
      title: '技术原理与公式',
      prompt: '系统拆解视频中的技术架构、核心原理、推导公式与关键代码，配合画面截图与对比表格讲透',
    },
    {
      title: '深度干货拆解',
      prompt: '深度拆解视频的核心观点、方法论框架、底层逻辑与可复用案例',
    },
  ],
  GENERAL: [
    {
      title: '核心重点速览',
      prompt: '快速提炼视频核心主旨、关键结论与重要时间线，用高密度要点呈现',
    },
    {
      title: '会议纪要与待办',
      prompt: '整理会议核心议题、明确结论、关键分歧与可执行待办事项，并标注对应时间戳',
    },
    {
      title: '步骤与操作手册',
      prompt: '提取前置条件、分步操作流程、注意事项与异常处理，生成可直接照做的操作手册',
    },
    {
      title: '查错与观点核验',
      prompt: '逐项核查视频中的核心论点、数据与推导，指出证据不足、夸大表述、逻辑漏洞或遗漏点',
    },
  ],
}
const STAGE_LABELS = {
  VIDEO_CONTEXT: '解析语音与画面',
  RETRIEVAL: '检索相关证据',
  AGENT_LOOP: '调查证据与撰稿',
  AGENT_DECISION: '选择工具',
  SEMANTIC_REVIEW: '语义审阅',
}

function createSidebarState() {
  return {
    visible: false,
    type: 'ai',
    mode: 'compose',
    title: '',
    content: '',
    error: '',
    loading: false,
    statusMessage: '',
    streamOffline: false,
    streamRetry: 0,
    mediaId: null,
    goal: '',
    analysisMode: DEFAULT_ANALYSIS_MODE,
    playbackUrl: '',
    playbackLoading: false,
    playbackError: '',
    followUp: '',
    followUpLoading: false,
    evidenceQuery: '',
    evidenceLoading: false,
    evidenceResults: [],
    evidenceError: '',
    history: null,
    documents: null,
    revisionTarget: '',
    actions: [],
    plan: null,
    trace: null,
    evaluation: null,
    feedback: null,
    feedbackLoading: false,
    editingPlan: false,
    planDraft: [],
    rerunLoading: false,
  }
}

export function useAnalysisWorkspace({
  taskStreams,
  showMessage,
  refreshMediaList,
  findMediaItem,
  onAnswerAppended = () => {},
}) {
  const sidebar = ref(createSidebarState())
  let evidenceRequestVersion = 0
  watch(
    () => sidebar.value.evidenceQuery,
    () => {
      evidenceRequestVersion++
      sidebar.value.evidenceResults = []
      sidebar.value.evidenceError = ''
      sidebar.value.evidenceLoading = false
    },
    { flush: 'sync' },
  )
  let historyRequestVersion = 0
  let metadataRequestVersion = 0
  // Keep a generation for view reuse: the same video/goal can be opened twice
  // while an earlier request is still in flight.
  let workspaceVersion = 0
  const captureWorkspace = () => {
    const version = workspaceVersion
    const isCurrentSession = captureAuthSession()
    return () => version === workspaceVersion && isCurrentSession()
  }
  const traceStages = computed(() =>
    Object.entries(sidebar.value.trace?.stageDurationMs || {}).map(([stage, duration]) => [
      STAGE_LABELS[stage] || stage,
      formatDuration(duration),
    ]),
  )
  const renderedMarkdown = computed(() => renderMarkdown(sidebar.value.content))
  const goalChips = computed(() => GOAL_CHIPS_BY_MODE[normalizeMode(sidebar.value.analysisMode)])
  const isCurrentWorkspace = (id, type, goal = null, analysisMode = null) =>
    sidebar.value.mediaId === id &&
    sidebar.value.type === type &&
    (goal === null ||
      resolveEffectiveGoal(sidebar.value.goal, sidebar.value.analysisMode) === goal) &&
    (analysisMode === null || normalizeMode(sidebar.value.analysisMode) === analysisMode)

  const openSidebar = (type, title) => {
    workspaceVersion += 1
    historyRequestVersion += 1
    sidebar.value.visible = true
    sidebar.value.type = type
    sidebar.value.title = title
    sidebar.value.history = null
    sidebar.value.loading = true
    sidebar.value.content = ''
    sidebar.value.error = ''
    sidebar.value.statusMessage = ''
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
  }

  const closeSidebar = () => {
    if (sidebar.value.type === 'ai' && sidebar.value.mediaId) {
      // goal 与 mode 一起持久化:二者共同决定任务身份,重开时必须成对恢复,
      // 否则会用错模式去查状态,导致"上次的分析结果查不到"。
      saveGoalDraft(sidebar.value.mediaId, sidebar.value.goal)
      saveModeDraft(sidebar.value.mediaId, normalizeMode(sidebar.value.analysisMode))
    }
    evidenceRequestVersion += 1
    historyRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.history = null
    sidebar.value.visible = false
  }

  const loadPlayback = async (id) => {
    const panel = sidebar.value
    const isCurrentSession = captureAuthSession()
    const isCurrent = () => sidebar.value === panel && isCurrentSession()
    sidebar.value.playbackLoading = true
    sidebar.value.playbackError = ''
    try {
      const response = await apiRequest(`/media/playback?id=${id}`)
      const url = await response.text()
      if (!response.ok) throw new Error(url || '视频加载失败')
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = url
        sidebar.value.playbackError = ''
      }
    } catch (error) {
      console.warn('Video preview unavailable', error)
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = ''
        sidebar.value.playbackError = error.message || '原视频暂时无法加载'
      }
    } finally {
      if (isCurrent() && sidebar.value.mediaId === id) sidebar.value.playbackLoading = false
    }
  }

  const refreshAgentMeta = async (
    id,
    goal,
    includeEvaluation,
    analysisMode = normalizeMode(sidebar.value.analysisMode),
  ) => {
    const isCurrent = captureWorkspace()
    const version = ++metadataRequestVersion
    const params = new URLSearchParams({ id: String(id), goal, mode: analysisMode })
    const requests = [
      apiRequest(`/analysis/agent-plan?${params}`),
      apiRequest(`/analysis/agent-trace?${params}`),
    ]
    if (includeEvaluation) requests.push(apiRequest(`/analysis/agent-evaluation?${params}`))

    if (includeEvaluation) requests.push(apiRequest(`/analysis/documents?${params}`))
    const settled = await Promise.allSettled(requests)
    const [plan, trace, evaluation, documents] = await Promise.all(settled.map(readSettledJson))
    if (
      !isCurrent() ||
      version !== metadataRequestVersion ||
      !isCurrentWorkspace(id, 'ai', goal, analysisMode)
    )
      return
    if (plan && !sidebar.value.editingPlan) sidebar.value.plan = plan
    if (documents?.versions) sidebar.value.documents = documents
    if (trace) sidebar.value.trace = trace
    if (includeEvaluation && evaluation) sidebar.value.evaluation = evaluation
  }

  const startTaskStream = (id, type, goal = '', analysisMode = DEFAULT_ANALYSIS_MODE) => {
    const isCurrentSession = captureAuthSession()
    const resolvedMode = normalizeMode(analysisMode)
    const scope = type === 'ai' ? analysisScope(goal, resolvedMode) : ''
    const isCurrentTask = () =>
      isCurrentSession() &&
      isCurrentWorkspace(
        id,
        type,
        type === 'ai' ? goal : null,
        type === 'ai' ? resolvedMode : null,
      ) &&
      (type !== 'ai' || sidebar.value.mode === 'result')
    const taskLabel = type === 'ai' ? 'AI 分析' : '文字提取'
    const finish = async (result, failed = false, signal, previous) => {
      if (!isCurrentSession() || signal?.aborted) return
      const watching = sidebar.value.visible && isCurrentTask()
      if (watching) {
        sidebar.value.content = failed ? previous || sidebar.value.content : result
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.error = failed ? result : ''
        if (failed && !sidebar.value.content && type === 'ai') sidebar.value.mode = 'compose'
        if (type === 'ai' && !failed) void refreshAgentMeta(id, goal, true, resolvedMode)
      }
      if (!isCurrentSession() || signal?.aborted) return
      // 用户可能已经关掉面板去看别的视频，带上文件名才知道是哪个任务结束了。
      const filename = watching ? '' : findMediaItem(id)?.filename || ''
      const suffix = filename ? ` · ${filename}` : ''
      showMessage(
        failed
          ? `${taskLabel}失败${suffix}：${result || '请稍后重试'}`
          : `${taskLabel}完成${suffix}`,
        failed,
      )
    }

    const params = new URLSearchParams({ id: String(id) })
    if (type === 'ai') {
      params.set('goal', goal)
      params.set('mode', resolvedMode)
    }
    const path =
      type === 'ai'
        ? `/analysis/analysis-events?${params}`
        : `/analysis/transcription-events?${params}`

    taskStreams.start(
      id,
      type,
      scope,
      path,
      async (status, signal) => {
        if (!isCurrentSession() || signal?.aborted) return
        if (isCurrentTask()) {
          // 收到任何事件都说明连接是通的，先把“重连中”提示撤掉。
          sidebar.value.streamOffline = false
          sidebar.value.streamRetry = 0
          if (status.message && (status.state === 'PROCESSING' || status.state === 'QUEUED')) {
            sidebar.value.statusMessage = status.message
            if (status.stage === 'AGENT_LOOP' && sidebar.value.actions.at(-1) !== status.message) {
              sidebar.value.actions = [...sidebar.value.actions, status.message].slice(-12)
            }
          }
        }
        if (
          type === 'ai' &&
          status.stage === 'PLAN_COMPLETED' &&
          status.state === 'PROCESSING' &&
          isCurrentTask()
        ) {
          void refreshAgentMeta(id, goal, false, resolvedMode)
        }
        if (!isCurrentSession() || signal?.aborted) return
        if (status.state === 'COMPLETED') {
          await finish(status.result || (type === 'ai' ? '分析完成' : ''), false, signal)
          if (isCurrentSession()) void refreshMediaList()
        } else if (status.state === 'FAILED') {
          await finish(status.message || '任务执行失败', true, signal, status.result)
        }
      },
      (error, attempt, terminal = false) => {
        // isCurrentTask 保证用户已切换视频或关闭面板时，旧任务的错误不会写到新页面上。
        if (terminal) {
          console.warn('task event stream stopped', error)
          if (!isCurrentTask()) return
          sidebar.value.streamOffline = false
          sidebar.value.streamRetry = 0
          sidebar.value.loading = false
          sidebar.value.error = error?.message || '任务事件流已断开，请稍后重试'
          sidebar.value.statusMessage = ''
          if (type === 'ai') sidebar.value.mode = 'compose'
          return
        }
        console.warn('task event stream reconnecting', error)
        if (!isCurrentTask()) return
        sidebar.value.streamOffline = true
        sidebar.value.streamRetry = attempt || 1
      },
    )
  }

  const transcribe = async (id) => {
    const item = findMediaItem(id)
    const panelTitle = item?.filename ? `全量文字提取 · ${item.filename}` : '全量文字提取'
    if (taskStreams.has(id, 'text')) {
      openSidebar('text', panelTitle)
      sidebar.value.mediaId = id
      sidebar.value.statusMessage = '文字提取正在后台继续，进度会自动同步'
      return
    }

    openSidebar('text', panelTitle)
    sidebar.value.mediaId = id
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.statusMessage = '提取任务已提交，正在识别语音'
    try {
      const current = await apiRequest(`/analysis/transcription-status?id=${id}`)
      if (!current.ok) throw new Error(await current.text())
      const currentStatus = await current.json()
      if (!isCurrentSession()) return
      if (
        currentStatus.state === 'FAILED' &&
        currentStatus.result &&
        isCurrent() &&
        isCurrentWorkspace(id, 'text')
      )
        sidebar.value.content = currentStatus.result
      if (currentStatus.state === 'COMPLETED') {
        if (isCurrent() && isCurrentWorkspace(id, 'text')) {
          sidebar.value.content = currentStatus.result || ''
          sidebar.value.statusMessage = ''
          sidebar.value.loading = false
        }
        return
      }
      if (currentStatus.state === 'QUEUED' || currentStatus.state === 'PROCESSING') {
        if (isCurrent() && isCurrentWorkspace(id, 'text') && currentStatus.message) {
          sidebar.value.statusMessage = currentStatus.message
        }
        startTaskStream(id, 'text')
        return
      }
      const response = await apiRequest(`/analysis/transcribe?id=${id}`, { method: 'POST' })
      if (!response.ok) throw new Error(await response.text())
      if (!isCurrentSession()) return
      startTaskStream(id, 'text')
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'text')) {
        sidebar.value.content = ''
        sidebar.value.statusMessage = ''
        sidebar.value.error = error.message || '文字提取失败，请稍后重试'
        sidebar.value.loading = false
      }
    }
  }

  const analyze = async (id, goal, mode = DEFAULT_ANALYSIS_MODE) => {
    const isCurrentSession = captureAuthSession()
    const isCurrent = captureWorkspace()
    const resolvedMode = normalizeMode(mode)
    const scope = analysisScope(goal, resolvedMode)
    if (taskStreams.has(id, 'ai', scope)) {
      sidebar.value.mode = 'result'
      sidebar.value.loading = true
      sidebar.value.statusMessage = '这个目标已有分析在进行，正在接管进度'
      return
    }

    sidebar.value.loading = true
    sidebar.value.mode = 'result'
    sidebar.value.content = ''
    sidebar.value.statusMessage = '任务已提交，正在排队进入 Agent 流水线'
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
    try {
      const params = new URLSearchParams({ id: String(id), goal, mode: resolvedMode })
      params.set('requestId', crypto.randomUUID())
      const response = await apiRequest(`/analysis/ai?${params}`, { method: 'POST' })
      const message = await response.text()
      if (!isCurrentSession()) return
      if (response.status === 409) {
        startTaskStream(id, 'ai', goal, resolvedMode)
        refreshAgentMeta(id, goal, false, resolvedMode)
        return
      }
      if (!response.ok) {
        if (isCurrent() && isCurrentWorkspace(id, 'ai', goal, resolvedMode)) {
          showMessage(message, true)
          sidebar.value.loading = false
          sidebar.value.statusMessage = ''
          sidebar.value.documents = null
          sidebar.value.actions = []
          sidebar.value.mode = 'compose'
          sidebar.value.error = message
        }
        return
      }
      startTaskStream(id, 'ai', goal, resolvedMode)
      refreshAgentMeta(id, goal, false, resolvedMode)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'ai', goal, resolvedMode)) {
        sidebar.value.documents = null
        sidebar.value.actions = []
        sidebar.value.mode = 'compose'
        sidebar.value.error = error.message || String(error)
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
      }
    }
  }

  const openAgent = async (item) => {
    workspaceVersion += 1
    const historyVersion = ++historyRequestVersion
    const isCurrent = captureWorkspace()
    evidenceRequestVersion += 1
    const goal = loadGoalDraft(item.id)
    // 恢复上次使用的模式,与 goal 一起构成任务身份;缺省为图文精讲(LEARNING)。
    const analysisMode = loadModeDraft(item.id)
    const effectiveGoal = resolveEffectiveGoal(goal, analysisMode)
    sidebar.value = {
      ...createSidebarState(),
      visible: true,
      title: `Video Agent · ${item.filename}`,
      mediaId: item.id,
      goal,
      analysisMode,
    }

    loadPlayback(item.id)
    try {
      const params = new URLSearchParams({
        id: String(item.id),
        goal: effectiveGoal,
        mode: analysisMode,
      })
      const response = await apiRequest(`/analysis/analysis-status?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw new Error(detail || '历史分析状态加载失败')
      }
      const status = await response.json()
      if (
        !isCurrent() ||
        historyVersion !== historyRequestVersion ||
        sidebar.value.mediaId !== item.id ||
        sidebar.value.goal !== goal ||
        sidebar.value.analysisMode !== analysisMode
      )
        return

      if (status.state === 'COMPLETED') {
        sidebar.value.mode = 'result'
        sidebar.value.content = status.result || ''
        sidebar.value.loading = false
        await refreshAgentMeta(item.id, effectiveGoal, true, analysisMode)
      } else if (status.state === 'QUEUED' || status.state === 'PROCESSING') {
        sidebar.value.mode = 'result'
        sidebar.value.loading = true
        sidebar.value.statusMessage = status.message || '正在恢复上一次未完成的分析任务'
        startTaskStream(item.id, 'ai', effectiveGoal, analysisMode)
        await refreshAgentMeta(item.id, effectiveGoal, false, analysisMode)
      } else if (status.state === 'FAILED') {
        if (status.result) {
          sidebar.value.mode = 'result'
          sidebar.value.content = status.result
        }
        sidebar.value.error = status.message || '上次分析未完成，可以重新提交'
      }
    } catch (error) {
      console.warn('Previous analysis unavailable', error)
      if (
        isCurrent() &&
        historyVersion === historyRequestVersion &&
        sidebar.value.mediaId === item.id &&
        sidebar.value.goal === goal &&
        sidebar.value.analysisMode === analysisMode
      ) {
        sidebar.value.error = error.message || '历史分析状态加载失败，可以重新提交'
      }
    }
  }

  const submitAgent = async () => {
    if (sidebar.value.loading) return
    const draftGoal = sidebar.value.goal.trim()
    const mode = normalizeMode(sidebar.value.analysisMode)
    const effectiveGoal = resolveEffectiveGoal(draftGoal, mode)
    historyRequestVersion += 1
    workspaceVersion += 1
    metadataRequestVersion += 1
    const mediaId = sidebar.value.mediaId
    evidenceRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.evidenceResults = []
    sidebar.value.evidenceError = ''
    // 留空直接提交时保持草稿为空，实际下发给后端与 SSE 的任务目标统一由 resolveEffectiveGoal 归一化。
    sidebar.value.goal = draftGoal
    sidebar.value.analysisMode = mode
    sidebar.value.error = ''
    saveGoalDraft(mediaId, draftGoal)
    saveModeDraft(mediaId, mode)
    Object.assign(sidebar.value, {
      documents: null,
      revisionTarget: '',
      actions: [],
      plan: null,
      trace: null,
      evaluation: null,
      feedback: null,
      followUp: '',
      followUpLoading: false,
      feedbackLoading: false,
      editingPlan: false,
      planDraft: [],
      rerunLoading: false,
    })
    await analyze(mediaId, effectiveGoal, mode)
  }

  const selectAnalysisMode = (mode) => {
    const nextMode = normalizeMode(mode)
    if (sidebar.value.analysisMode === nextMode) return
    sidebar.value.analysisMode = nextMode
    sidebar.value.goal = ''
  }

  const startNewAnalysis = () => {
    historyRequestVersion += 1
    workspaceVersion += 1
    sidebar.value.documents = null
    sidebar.value.actions = []
    sidebar.value.mode = 'compose'
    sidebar.value.loading = false
    sidebar.value.error = ''
  }

  // The preview is independent of the current draft, result and revision target.
  const browseHistory = async (version = null) => {
    const panel = sidebar.value
    const session = captureAuthSession()
    panel.history = {
      entries: version ? panel.history?.entries : null,
      selected: version,
      loading: true,
      markdown: '',
      error: '',
    }
    const request = panel.history
    try {
      const response = await apiRequest(
        `/analysis/documents/${version?.id ?? 'history'}?id=${panel.mediaId}`,
      )
      if (!response.ok) throw new Error(await response.text())
      const data = await response.json()
      if (session() && panel.history === request) {
        if (version) request.markdown = data
        else request.entries = data
      }
    } catch (error) {
      if (session() && panel.history === request) request.error = error.message || '文稿加载失败'
    } finally {
      if (panel.history === request) request.loading = false
    }
  }

  const startPlanEdit = () => {
    sidebar.value.revisionTarget = ''
    sidebar.value.planDraft = ['']
    sidebar.value.editingPlan = true
  }

  const cancelPlanEdit = () => {
    sidebar.value.revisionTarget = ''
    sidebar.value.editingPlan = false
    sidebar.value.planDraft = []
  }

  const addPlanTask = () => {
    if (sidebar.value.planDraft.length < 5) sidebar.value.planDraft.push('')
  }

  const removePlanTask = (index) => {
    if (sidebar.value.planDraft.length > 1) sidebar.value.planDraft.splice(index, 1)
  }

  const rerunWithPlan = async () => {
    if (sidebar.value.rerunLoading) return
    const instructions = sidebar.value.planDraft.map((task) => task.trim()).filter(Boolean)
    if (!instructions.length || instructions.length > 5) {
      showMessage('请填写 1 至 5 条修订要求', true)
      return
    }
    // A revision is a new generation even when media, goal and mode are unchanged.
    workspaceVersion += 1
    historyRequestVersion += 1
    metadataRequestVersion += 1
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.followUpLoading = false
    sidebar.value.feedbackLoading = false
    evidenceRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.evidenceResults = []
    sidebar.value.evidenceError = ''

    const mediaId = sidebar.value.mediaId
    const analysisMode = normalizeMode(sidebar.value.analysisMode)
    const goal = resolveEffectiveGoal(sidebar.value.goal, analysisMode)
    const sectionId = sidebar.value.revisionTarget || null
    const targetChapter = sectionId
      ? sidebar.value.documents?.chapters?.find((chapter) => chapter.id === sectionId)
      : null
    sidebar.value.rerunLoading = true
    try {
      const reviseParams = new URLSearchParams({ mode: analysisMode })
      const response = await apiRequest(`/analysis/agent-revise?${reviseParams}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          mediaId,
          goal,
          correctedTasks: instructions,
          sectionId,
          comment: targetChapter
            ? `用户提交章节「${targetChapter.heading}」修订要求`
            : '用户提交全文修订要求',
        }),
      })
      const message = await response.text()
      if (!response.ok) throw new Error(message || '重新提交失败')
      if (!isCurrentSession()) return
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        sidebar.value.plan = { understoodGoal: goal, tasks: instructions }
        cancelPlanEdit()
        metadataRequestVersion += 1
        sidebar.value.actions = []
        sidebar.value.trace = null
        sidebar.value.evaluation = null
        sidebar.value.feedback = null
        sidebar.value.loading = true
        sidebar.value.statusMessage = targetChapter
          ? `已提交「${targetChapter.heading}」局部修订，正在重新执行`
          : '已提交全文修订，正在重新执行'
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
      }
      startTaskStream(mediaId, 'ai', goal, analysisMode)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        showMessage(error.message || '重新提交失败', true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode))
        sidebar.value.rerunLoading = false
    }
  }

  const submitFollowUp = async () => {
    const isCurrent = captureWorkspace()
    const question = sidebar.value.followUp.trim()
    if (
      !question ||
      sidebar.value.followUpLoading ||
      sidebar.value.loading ||
      sidebar.value.rerunLoading
    )
      return

    const mediaId = sidebar.value.mediaId
    const analysisMode = normalizeMode(sidebar.value.analysisMode)
    const goal = resolveEffectiveGoal(sidebar.value.goal, analysisMode)
    sidebar.value.followUpLoading = true
    try {
      const response = await apiRequest('/analysis/follow-up', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: mediaId, question, goal, mode: analysisMode }),
        timeoutMs: 120000,
      })
      const answer = await response.text()
      if (!response.ok) throw new Error(answer || '追问失败')
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        sidebar.value.content += `\n\n## 追问\n${question}\n\n${answer}`
        if (sidebar.value.followUp.trim() === question) sidebar.value.followUp = ''
        // 答案追加在长文末尾，主动带用户滚过去，否则会以为“点了没反应”。
        onAnswerAppended()
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode))
        sidebar.value.followUpLoading = false
    }
  }

  const searchEvidence = async () => {
    const query = sidebar.value.evidenceQuery.trim()
    if (!query || sidebar.value.evidenceLoading) return
    const requestVersion = ++evidenceRequestVersion
    const mediaId = sidebar.value.mediaId
    const isCurrent = captureWorkspace()
    const canApply = () =>
      isCurrent() && requestVersion === evidenceRequestVersion && sidebar.value.mediaId === mediaId
    sidebar.value.evidenceLoading = true
    sidebar.value.evidenceError = ''
    sidebar.value.evidenceResults = []
    try {
      const params = new URLSearchParams({
        id: String(mediaId),
        query,
      })
      const response = await apiRequest(`/analysis/evidence-search?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw new Error(detail || '视频证据检索失败')
      }
      const results = await response.json()
      if (!canApply()) return
      sidebar.value.evidenceResults = Array.isArray(results) ? results : []
      if (!sidebar.value.evidenceResults.length) {
        sidebar.value.evidenceError = '没有找到匹配的视频证据'
      }
    } catch (error) {
      if (!canApply()) return
      sidebar.value.evidenceResults = []
      sidebar.value.evidenceError = error.message || '视频证据检索失败'
    } finally {
      if (canApply()) {
        sidebar.value.evidenceLoading = false
      }
    }
  }

  const sendFeedback = async (rating) => {
    const isCurrent = captureWorkspace()
    if (sidebar.value.feedbackLoading || sidebar.value.feedback === rating) return
    const mediaId = sidebar.value.mediaId
    const analysisMode = normalizeMode(sidebar.value.analysisMode)
    const goal = resolveEffectiveGoal(sidebar.value.goal, analysisMode)
    sidebar.value.feedbackLoading = true
    try {
      const response = await apiRequest('/analysis/agent-feedback', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mediaId, goal, mode: analysisMode, rating }),
      })
      if (!response.ok) throw new Error(await response.text())
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        sidebar.value.feedback = rating
        showMessage('反馈已记录')
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode))
        sidebar.value.feedbackLoading = false
    }
  }

  const retryPlayback = () => {
    if (sidebar.value.mediaId && !sidebar.value.playbackLoading) {
      loadPlayback(sidebar.value.mediaId)
    }
  }

  const handlePlaybackError = () => {
    if (!sidebar.value.playbackUrl) return
    sidebar.value.playbackUrl = ''
    sidebar.value.playbackError =
      '视频无法播放：可能是播放地址不可用，或视频编码不受当前浏览器支持。请重新加载；链接导入的视频可重新导入后再试。'
  }

  const resetWorkspace = () => {
    workspaceVersion += 1
    historyRequestVersion += 1
    evidenceRequestVersion += 1
    sidebar.value = createSidebarState()
  }

  const discardMediaWorkspace = (mediaId) => {
    taskStreams.stopMedia(mediaId)
    try {
      localStorage.removeItem(goalDraftKey(mediaId))
      localStorage.removeItem(modeDraftKey(mediaId))
      localStorage.removeItem(`vidmind:goal:${draftOwner()}:${mediaId}`)
      localStorage.removeItem(`vidmind:mode:${draftOwner()}:${mediaId}`)
    } catch {
      // Storage being unavailable should not block media deletion.
    }
    if (sidebar.value.mediaId === mediaId) resetWorkspace()
  }

  return {
    sidebar,
    goalChips,
    analysisModes: ANALYSIS_MODES,
    traceStages,
    renderedMarkdown,
    transcribe,
    closeSidebar,
    openAgent,
    selectAnalysisMode,
    submitAgent,
    startNewAnalysis,
    startPlanEdit,
    cancelPlanEdit,
    addPlanTask,
    removePlanTask,
    browseHistory,
    rerunWithPlan,
    submitFollowUp,
    searchEvidence,
    sendFeedback,
    retryPlayback,
    handlePlaybackError,
    resetWorkspace,
    discardMediaWorkspace,
  }
}

async function readSettledJson(result) {
  if (result.status !== 'fulfilled' || !result.value.ok) return null
  try {
    return await result.value.json()
  } catch (error) {
    console.warn('Agent metadata response is invalid', error)
    return null
  }
}

function normalizeMode(mode) {
  return SUPPORTED_MODES.has(mode) ? mode : DEFAULT_ANALYSIS_MODE
}

function resolveEffectiveGoal(rawGoal, mode) {
  const trimmed = typeof rawGoal === 'string' ? rawGoal.trim() : ''
  if (trimmed) return trimmed
  return DEFAULT_GOAL_BY_MODE[normalizeMode(mode)]
}

function analysisScope(goal, mode) {
  return `${normalizeMode(mode)}:${goal}`
}

function formatDuration(value) {
  const milliseconds = Number(value) || 0
  if (milliseconds < 1000) return `${Math.round(milliseconds)} 毫秒`
  return `${(milliseconds / 1000).toFixed(milliseconds < 10_000 ? 1 : 0)} 秒`
}

function draftOwner() {
  try {
    return (
      encodeURIComponent(API_BASE) +
      ':' +
      (JSON.parse(localStorage.getItem('user') || '{}')?.id || 'guest')
    )
  } catch {
    return 'guest'
  }
}
function goalDraftKey(mediaId) {
  return `vidmind:v2:goal:${draftOwner()}:${mediaId}`
}

function loadGoalDraft(mediaId) {
  try {
    return localStorage.getItem(goalDraftKey(mediaId)) || ''
  } catch {
    return ''
  }
}

function saveGoalDraft(mediaId, goal) {
  if (!mediaId) return
  try {
    const trimmed = typeof goal === 'string' ? goal.trim() : ''
    if (!trimmed) {
      localStorage.removeItem(goalDraftKey(mediaId))
    } else {
      localStorage.setItem(goalDraftKey(mediaId), trimmed)
    }
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

function modeDraftKey(mediaId) {
  return `vidmind:v2:mode:${draftOwner()}:${mediaId}`
}

function loadModeDraft(mediaId) {
  try {
    return normalizeMode(localStorage.getItem(modeDraftKey(mediaId)))
  } catch {
    return DEFAULT_ANALYSIS_MODE
  }
}

function saveModeDraft(mediaId, mode) {
  if (!mediaId) return
  try {
    localStorage.setItem(modeDraftKey(mediaId), normalizeMode(mode))
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}
