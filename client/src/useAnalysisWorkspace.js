import { computed, ref, watch } from 'vue'
import { API_BASE, apiRequest, captureAuthSession } from './api.js'
import { renderMarkdown } from './markdown.js'
import { consumeTaskStream } from './sseParser.js'
import { notifyTaskChange } from './taskSync.js'

const DEFAULT_GOAL =
  '根据全片实际内容和知识密度生成完整图文笔记。按主题组织，保留关键细节、配图和证据，明确区分原片和扩展。'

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
    stage: '',
    statusMessage: '',
    streamOffline: false,
    streamRetry: 0,
    mediaId: null,
    goal: '',
    insight: null,
    insightError: '',
    insightProgress: null,
    insightMessage: '',
    mediaProgress: null,
    preparing: false,
    progress: null,
    controlling: false,
    resumeGoal: null,
    playbackUrl: '',
    playbackLoading: false,
    playbackError: '',
    followUp: '',
    followUpLoading: false,
    followUpPhase: '',
    followUpDraft: '',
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
  let followUpRequest = null
  const stopFollowUp = () => {
    followUpRequest?.abort()
    followUpRequest = null
    sidebar.value.followUpLoading = false
    sidebar.value.followUpPhase = ''
    sidebar.value.followUpDraft = ''
  }
  const invalidateWorkspace = () => {
    stopFollowUp()
    workspaceVersion += 1
  }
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
  const isCurrentWorkspace = (id, type, goal = null) =>
    sidebar.value.mediaId === id &&
    sidebar.value.type === type &&
    (goal === null || resolveEffectiveGoal(sidebar.value.goal) === goal)

  let previewTimer,
    previewVersion = 0,
    progressVersion = 0
  const preview = async (prepare = false) => {
    const w = sidebar.value
    const session = captureAuthSession()
    const version = ++previewVersion
    const current = () =>
      session() && sidebar.value === w && w.visible && version === previewVersion
    clearTimeout(previewTimer)
    w.insightError = ''
    try {
      if (prepare) {
        w.insightProgress = null
        w.insightMessage = '正在提交推荐任务'
        w.preparing = true
        const res = await apiRequest('/analysis/prepare?id=' + w.mediaId, { method: 'POST' })
        if (!res.ok && res.status !== 409) throw Error(await res.text())
        if (!current()) return
      }
      const res = await apiRequest('/analysis/insight?id=' + w.mediaId)
      if (!res.ok) throw Error(await res.text())
      const data = await res.json()
      if (!current()) return
      w.insight = data?.insight
      w.insightProgress = data?.progress ?? null
      w.insightMessage = data?.message || '等待视频解析'
      if (!w.insight && ['FAILED', 'PARTIAL', 'CANCELLED', 'PAUSED'].includes(data?.state)) {
        w.insightError = data.message || '推荐任务已停止，请稍后重试'
      }
      w.preparing = Boolean(data?.pending && !w.insight)
      if (w.preparing)
        previewTimer = setTimeout(() => {
          if (current()) void preview()
        }, 3000)
      else if (prepare && !w.insight && !w.insightError)
        w.insightError = '概览还未就绪，可以直接提交任务。'
    } catch (err) {
      if (current()) {
        w.preparing = false
        w.insightError = err.message || '推荐暂不可用'
      }
    }
  }

  // Media counts are much smaller than the draft. Do not fetch the whole draft on a timer.
  watch(
    () => {
      const w = sidebar.value
      return w.visible && w.type === 'ai' && w.mode === 'result' && w.loading
        ? [w, w.mediaId, resolveEffectiveGoal(w.goal), w.runId]
        : null
    },
    (identity, _, onCleanup) => {
      if (!identity) return
      const [w, id, goal, runId] = identity
      const session = captureAuthSession()
      let active = true,
        timer
      onCleanup(() => {
        active = false
        clearTimeout(timer)
      })
      const current = () =>
        active && session() && sidebar.value === w && w.visible && w.loading && runId === w.runId
      w.mediaProgress = null
      const refresh = async () => {
        if (!current()) return
        try {
          const params = new URLSearchParams({ id, goal })
          if (runId) params.set('runId', runId)
          const res = await apiRequest('/analysis/media-progress?' + params)
          if (res.ok) {
            const data = await res.json()
            if (current()) w.mediaProgress = data?.phase ? data : null
          }
        } catch {
          /* A transient progress read must not interrupt the SSE stream. */
        }
        if (current()) {
          timer = setTimeout(refresh, 3000)
          timer.unref?.()
        }
      }
      void refresh()
    },
  )

  const progress = async () => {
    const w = sidebar.value,
      goal = resolveEffectiveGoal(w.goal),
      version = ++progressVersion
    const current = captureWorkspace()
    try {
      const params = new URLSearchParams({ id: w.mediaId, goal })
      const res = await apiRequest('/analysis/workspace?' + params)
      if (!res.ok) return
      const data = await res.json()
      if (
        !current() ||
        sidebar.value !== w ||
        version !== progressVersion ||
        !data ||
        goal !== resolveEffectiveGoal(w.goal)
      )
        return
      if (data.runId && w.runId && w.runId !== data.runId) return
      if (data.runId) w.runId = data.runId
      w.progress = data
    } catch {
      /* Snapshot is optional. SSE remains authoritative. */
    }
  }

  const control = async (action) => {
    const w = sidebar.value
    if (!w.runId || w.controlling) return
    if (action === 'CANCEL' && !globalThis.confirm('取消将清除本次未发布的进度，确定继续吗？'))
      return
    w.controlling = true
    try {
      const params = new URLSearchParams({
        id: w.mediaId,
        goal: resolveEffectiveGoal(w.goal),
        runId: w.runId,
        action,
      })
      const res = await apiRequest('/analysis/control?' + params, { method: 'POST' })
      if (!res.ok) throw Error(await res.text())
      w.statusMessage = '已收到请求，当前操作结束后生效'
      notifyTaskChange({ mediaId: w.mediaId, action })
    } catch (err) {
      w.controlling = false
      showMessage(err.message, true)
    }
  }

  const stopped = (status) => {
    const w = sidebar.value
    w.loading = false
    w.mode = 'compose'
    w.stage = ''
    w.controlling = false
    w.resumeGoal = status.state === 'CANCELLED' ? null : resolveEffectiveGoal(w.goal)
    w.statusMessage = status.message
    w.runId = ''
    if (status.state === 'CANCELLED') {
      progressVersion++
      w.progress = null
    } else void progress()
    notifyTaskChange({ mediaId: w.mediaId, state: status.state })
  }

  const openSidebar = (type, title) => {
    invalidateWorkspace()
    historyRequestVersion += 1
    sidebar.value.visible = true
    sidebar.value.type = type
    sidebar.value.title = title
    sidebar.value.history = null
    sidebar.value.loading = true
    sidebar.value.content = ''
    sidebar.value.error = ''
    sidebar.value.stage = ''
    sidebar.value.statusMessage = ''
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
  }

  const closeSidebar = () => {
    stopFollowUp()
    if (sidebar.value.type === 'ai' && sidebar.value.mediaId) {
      saveGoalDraft(sidebar.value.mediaId, sidebar.value.goal)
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

  const refreshAgentMeta = async (id, goal, includeEvaluation) => {
    const isCurrent = captureWorkspace()
    const version = ++metadataRequestVersion
    const params = new URLSearchParams({ id: String(id), goal })
    const requests = [
      apiRequest(`/analysis/agent-plan?${params}`),
      apiRequest(`/analysis/agent-trace?${params}`),
    ]
    if (includeEvaluation) requests.push(apiRequest(`/analysis/agent-evaluation?${params}`))

    if (includeEvaluation) requests.push(apiRequest(`/analysis/documents?${params}`))
    const settled = await Promise.allSettled(requests)
    const [plan, trace, evaluation, documents] = await Promise.all(settled.map(readSettledJson))
    if (!isCurrent() || version !== metadataRequestVersion || !isCurrentWorkspace(id, 'ai', goal))
      return
    if (plan && !sidebar.value.editingPlan) sidebar.value.plan = plan
    if (documents?.versions) sidebar.value.documents = documents
    if (trace) sidebar.value.trace = trace
    if (includeEvaluation && evaluation) sidebar.value.evaluation = evaluation
  }

  const startTaskStream = (id, type, goal = '') => {
    const isCurrentSession = captureAuthSession()
    const scope = type === 'ai' ? goal : ''
    const isCurrentTask = () =>
      isCurrentSession() &&
      isCurrentWorkspace(id, type, type === 'ai' ? goal : null) &&
      (type !== 'ai' || sidebar.value.mode === 'result')
    const taskLabel = type === 'ai' ? 'AI 分析' : '文字提取'
    const finish = async (result, failed = false, signal, previous) => {
      if (!isCurrentSession() || signal?.aborted) return
      const watching = sidebar.value.visible && isCurrentTask()
      if (watching) {
        sidebar.value.content = failed ? previous || sidebar.value.content : result
        sidebar.value.loading = false
        sidebar.value.stage = ''
        sidebar.value.statusMessage = ''
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.error = failed ? result : ''
        if (failed && !sidebar.value.content && type === 'ai') sidebar.value.mode = 'compose'
        if (type === 'ai' && !failed) void refreshAgentMeta(id, goal, true)
      }
      notifyTaskChange({ mediaId: id, taskType: type, state: failed ? 'FAILED' : 'COMPLETED' })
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
    }
    const path =
      type === 'ai'
        ? `/analysis/analysis-events?${params}`
        : `/analysis/transcription-events?${params}`

    notifyTaskChange({ mediaId: id, taskType: type, state: 'STARTED' })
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
          if (
            type === 'ai' &&
            status.runId &&
            sidebar.value.runId &&
            status.runId !== sidebar.value.runId
          )
            return
          if (type === 'ai' && status.runId && !sidebar.value.runId)
            sidebar.value.runId = status.runId
          if (status.stage && (status.state === 'PROCESSING' || status.state === 'QUEUED')) {
            sidebar.value.stage = status.stage
          }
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
          void refreshAgentMeta(id, goal, false)
        }
        if (!isCurrentSession() || signal?.aborted) return
        if (
          type === 'ai' &&
          isCurrentTask() &&
          ['PAUSED', 'CANCELLED', 'PARTIAL'].includes(status.state)
        ) {
          stopped(status)
          return
        }
        if (
          type === 'ai' &&
          isCurrentTask() &&
          (status.kind === 'tool.completed' || status.kind === 'steering.received')
        )
          void progress()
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

  const sendSteering = async () => {
    const workspace = sidebar.value
    const note = workspace.steering?.trim()
    if (!note || workspace.steeringBusy || !workspace.runId) return
    const payload = {
      id: workspace.mediaId,
      goal: resolveEffectiveGoal(workspace.goal),
      runId: workspace.runId,
      note,
    }
    const current = captureWorkspace()
    workspace.steeringBusy = true
    try {
      const res = await apiRequest('/analysis/steer', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (!res.ok) throw new Error((await res.text()) || '任务已结束')
      if (current()) showMessage('补充要求已保存，将在下一轮决策时读取')
    } catch (error) {
      if (current()) showMessage(error.message, true)
    } finally {
      workspace.steeringBusy = false
    }
  }

  const analyze = async (id, goal) => {
    const isCurrentSession = captureAuthSession()
    const isCurrent = captureWorkspace()
    const scope = goal
    if (taskStreams.has(id, 'ai', scope)) {
      sidebar.value.mode = 'result'
      sidebar.value.loading = true
      sidebar.value.statusMessage = '这个目标已有分析在进行，正在接管进度'
      return
    }

    const resuming = Boolean(
      sidebar.value.resumeGoal && sidebar.value.resumeGoal === goal && sidebar.value.progress,
    )
    sidebar.value.loading = true
    sidebar.value.mode = 'result'
    sidebar.value.content = ''
    sidebar.value.stage = resuming ? 'AGENT_LOOP' : 'QUEUED'
    sidebar.value.controlling = false
    sidebar.value.resumeGoal = null
    if (!resuming) sidebar.value.progress = null
    sidebar.value.runId = ''
    sidebar.value.steering = ''
    sidebar.value.statusMessage = resuming
      ? '正在恢复已保存草稿并继续分析'
      : '任务已提交，正在排队进入 Agent 流水线'
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
    try {
      const params = new URLSearchParams({ id: String(id), goal })
      params.set('requestId', crypto.randomUUID())
      const response = await apiRequest(`/analysis/ai?${params}`, { method: 'POST' })
      const message = await response.text()
      if (!isCurrentSession()) return
      if (isCurrent() && isCurrentWorkspace(id, 'ai', goal))
        sidebar.value.runId = response.headers?.get?.('X-Run-Id') || ''
      if (response.status === 409) {
        void progress()
        startTaskStream(id, 'ai', goal)
        refreshAgentMeta(id, goal, false)
        return
      }
      if (!response.ok) {
        if (isCurrent() && isCurrentWorkspace(id, 'ai', goal)) {
          showMessage(message, true)
          sidebar.value.loading = false
          sidebar.value.statusMessage = ''
          sidebar.value.documents = null
          sidebar.value.actions = []
          sidebar.value.mode = 'compose'
          if (resuming) sidebar.value.resumeGoal = goal
          sidebar.value.error = message
        }
        return
      }
      void progress()
      startTaskStream(id, 'ai', goal)
      refreshAgentMeta(id, goal, false)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'ai', goal)) {
        sidebar.value.documents = null
        sidebar.value.actions = []
        sidebar.value.mode = 'compose'
        if (resuming) sidebar.value.resumeGoal = goal
        sidebar.value.error = error.message || String(error)
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
      }
    }
  }

  const openAgent = async (item) => {
    invalidateWorkspace()
    const historyVersion = ++historyRequestVersion
    const isCurrent = captureWorkspace()
    evidenceRequestVersion += 1
    const goal = loadGoalDraft(item.id)
    const effectiveGoal = resolveEffectiveGoal(goal)
    sidebar.value = {
      ...createSidebarState(),
      visible: true,
      title: `Video Agent · ${item.filename}`,
      mediaId: item.id,
      goal,
    }

    loadPlayback(item.id)
    void preview()
    try {
      const params = new URLSearchParams({
        id: String(item.id),
        goal: effectiveGoal,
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
        sidebar.value.goal !== goal
      )
        return

      if (status.state === 'COMPLETED') {
        sidebar.value.mode = 'result'
        sidebar.value.content = status.result || ''
        sidebar.value.loading = false
        await refreshAgentMeta(item.id, effectiveGoal, true)
      } else if (status.state === 'QUEUED' || status.state === 'PROCESSING') {
        sidebar.value.mode = 'result'
        sidebar.value.loading = true
        sidebar.value.runId = response.headers?.get?.('X-Run-Id') || ''
        sidebar.value.statusMessage = status.message || '正在恢复上一次未完成的分析任务'
        void progress()
        startTaskStream(item.id, 'ai', effectiveGoal)
        await refreshAgentMeta(item.id, effectiveGoal, false)
      } else if (['PAUSED', 'CANCELLED', 'PARTIAL'].includes(status.state)) {
        stopped(status)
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
        sidebar.value.goal === goal
      ) {
        sidebar.value.error = error.message || '历史分析状态加载失败，可以重新提交'
      }
    }
  }

  const submitAgent = async () => {
    if (sidebar.value.loading) return
    const draftGoal = sidebar.value.goal.trim()
    const effectiveGoal = resolveEffectiveGoal(draftGoal)
    historyRequestVersion += 1
    invalidateWorkspace()
    metadataRequestVersion += 1
    const mediaId = sidebar.value.mediaId
    evidenceRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.evidenceResults = []
    sidebar.value.evidenceError = ''
    // 留空直接提交时保持草稿为空，实际下发给后端与 SSE 的任务目标统一由 resolveEffectiveGoal 归一化。
    sidebar.value.goal = draftGoal
    sidebar.value.error = ''
    saveGoalDraft(mediaId, draftGoal)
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
    await analyze(mediaId, effectiveGoal)
  }

  const startNewAnalysis = () => {
    historyRequestVersion += 1
    invalidateWorkspace()
    sidebar.value.documents = null
    sidebar.value.history = null
    sidebar.value.actions = []
    sidebar.value.mode = 'compose'
    sidebar.value.goal = ''
    sidebar.value.resumeGoal = null
    sidebar.value.statusMessage = ''
    sidebar.value.progress = null
    void preview()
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
    // A revision is a new generation even when media and goal are unchanged.
    invalidateWorkspace()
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
    const goal = resolveEffectiveGoal(sidebar.value.goal)
    const sectionId = sidebar.value.revisionTarget || null
    const targetChapter = sectionId
      ? sidebar.value.documents?.chapters?.find((chapter) => chapter.id === sectionId)
      : null
    sidebar.value.rerunLoading = true
    try {
      const reviseParams = new URLSearchParams({
        requestId: crypto.randomUUID(),
      })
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
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal)) {
        sidebar.value.plan = { understoodGoal: goal, tasks: instructions }
        cancelPlanEdit()
        metadataRequestVersion += 1
        sidebar.value.actions = []
        sidebar.value.trace = null
        sidebar.value.evaluation = null
        sidebar.value.feedback = null
        sidebar.value.runId = response.headers?.get?.('X-Run-Id') || ''
        sidebar.value.steering = ''
        sidebar.value.stage = 'QUEUED'
        sidebar.value.loading = true
        sidebar.value.statusMessage = targetChapter
          ? `已提交「${targetChapter.heading}」局部修订，正在重新执行`
          : '已提交全文修订，正在重新执行'
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
      }
      startTaskStream(mediaId, 'ai', goal)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal)) {
        showMessage(error.message || '重新提交失败', true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal)) sidebar.value.rerunLoading = false
    }
  }

  const submitFollowUp = async () => {
    const w = sidebar.value
    const question = w.followUp.trim()
    if (!question || w.followUpLoading || w.loading || w.rerunLoading) return
    const isCurrent = captureWorkspace()
    const mediaId = w.mediaId
    const goal = resolveEffectiveGoal(w.goal)
    const request = new AbortController()
    followUpRequest = request
    const current = () =>
      followUpRequest === request &&
      isCurrent() &&
      sidebar.value === w &&
      isCurrentWorkspace(mediaId, 'ai', goal)
    w.followUpLoading = true
    w.followUpPhase = '正在连接'
    w.followUpDraft = ''
    try {
      const response = await apiRequest('/analysis/follow-up/stream', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream, application/json',
        },
        body: JSON.stringify({ id: mediaId, question, goal }),
        signal: request.signal,
        timeoutMs: 75000,
      })
      if (!response.ok) throw new Error((await response.text()) || '追问失败')
      if (!response.body || !response.headers.get('content-type')?.startsWith('text/event-stream'))
        throw new Error('未收到追问流，请刷新后重试')
      let answer = ''
      const complete = await consumeTaskStream(
        response.body,
        (event) => {
          if (!current()) return
          if (event.state === 'FAILED') throw new Error(event.message || '追问失败')
          if (event.state === 'COMPLETED') {
            answer = event.result
            return
          }
          if (event.message) {
            w.followUpPhase = event.message
            w.followUpDraft = ''
          }
          if (event.delta) {
            w.followUpPhase = '正在回答'
            w.followUpDraft += event.delta
          }
        },
        request.signal,
      )
      if (!current()) return
      if (!complete || !answer?.trim()) throw new Error('追问连接已中断，未收到完整回答')
      w.content += '\n\n## 追问\n' + question + '\n\n' + answer
      if (w.followUp.trim() === question) w.followUp = ''
      onAnswerAppended()
    } catch (error) {
      if (current())
        showMessage(
          error.name === 'TimeoutError' ? '追问等待超时，请缩小问题范围' : error.message,
          true,
        )
    } finally {
      if (followUpRequest === request) stopFollowUp()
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
    const goal = resolveEffectiveGoal(sidebar.value.goal)
    sidebar.value.feedbackLoading = true
    try {
      const response = await apiRequest('/analysis/agent-feedback', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mediaId, goal, rating }),
      })
      if (!response.ok) throw new Error(await response.text())
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal)) {
        sidebar.value.feedback = rating
        showMessage('反馈已记录')
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal))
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
    invalidateWorkspace()
    historyRequestVersion += 1
    evidenceRequestVersion += 1
    sidebar.value = createSidebarState()
  }

  const discardMediaWorkspace = (mediaId) => {
    taskStreams.stopMedia(mediaId)
    try {
      localStorage.removeItem(goalDraftKey(mediaId))
      localStorage.removeItem(`vidmind:goal:${draftOwner()}:${mediaId}`)
    } catch {
      // Storage being unavailable should not block media deletion.
    }
    if (sidebar.value.mediaId === mediaId) resetWorkspace()
  }

  return {
    sidebar,
    preview,
    control,
    traceStages,
    renderedMarkdown,
    transcribe,
    closeSidebar,
    openAgent,
    submitAgent,
    sendSteering,
    startNewAnalysis,
    startPlanEdit,
    cancelPlanEdit,
    addPlanTask,
    removePlanTask,
    browseHistory,
    rerunWithPlan,
    submitFollowUp,
    stopFollowUp,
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

function resolveEffectiveGoal(rawGoal) {
  return rawGoal?.trim() || DEFAULT_GOAL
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
  return `vidmind:v3:goal:${draftOwner()}:${mediaId}`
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
