import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { useAnalysisWorkspace } from './useAnalysisWorkspace.js'
import { clearAuthToken, setAuthToken } from './api.js'

const item = { id: 7, filename: 'sample.mp4' }
const json = (data) => Response.json({ code: 0, message: 'success', data })
const deferred = () => {
  let resolve
  const promise = new Promise((done) => {
    resolve = done
  })
  return { promise, resolve }
}

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
  }
  setAuthToken('token')
})

function setup() {
  const starts = []
  const workspace = useAnalysisWorkspace({
    taskStreams: { has: () => false, start: (...args) => starts.push(args), stopMedia() {} },
    showMessage() {},
    refreshMediaList: async () => {},
    findMediaItem: () => item,
  })
  return { ...workspace, starts }
}

test('late history cannot replace a new submission and old metadata is cleared', async () => {
  const history = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/analysis-status')) return history.promise
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  const opening = workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['old plan'] }
  workspace.sidebar.value.evaluation = { structuredValid: true, citations: 2 }
  workspace.sidebar.value.feedback = 1
  await workspace.submitAgent()
  history.resolve(json({ state: 'COMPLETED', result: 'old result' }))
  await opening
  assert.equal(workspace.sidebar.value.mode, 'result')
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.evaluation, null)
  assert.equal(workspace.sidebar.value.feedback, null)
  assert.equal(workspace.sidebar.value.plan, null)
  assert.equal(workspace.starts.length, 1)
})

test('logout during submission cannot restart task streams', async () => {
  const submission = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/ai?') ? submission.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  const submitting = workspace.submitAgent()
  clearAuthToken()
  workspace.resetWorkspace()
  submission.resolve(json(null))
  await submitting
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('terminal stream errors return the analysis panel to a visible retry state', async () => {
  globalThis.fetch = async () => json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onError = workspace.starts[0][5]
  onError(new Error('没有权限读取任务'), 1, true)
  assert.equal(workspace.sidebar.value.loading, false)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '没有权限读取任务')
})

test('closing an evidence search releases its busy state and discards the late result', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/evidence-search') ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'queue'
  const searching = workspace.searchEvidence()
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'late result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('revising the same media invalidates its previous evidence search and releases busy state', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/evidence-search')) return evidence.promise
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'old evidence'
  const searching = workspace.searchEvidence()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'old evidence' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
  assert.equal(workspace.sidebar.value.evidenceError, '')
})

test('an auth session change discards old evidence even without a workspace reset', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/evidence-search') ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'old user evidence'
  const searching = workspace.searchEvidence()
  setAuthToken('new-session')
  workspace.sidebar.value.evidenceResults = [{ snippet: 'new session result' }]
  evidence.resolve(json([{ snippet: 'old session result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [{ snippet: 'new session result' }])
})

test('switching panels while transcription is submitted keeps its background stream', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise((resolve) => {
    submitted = resolve
  })
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  await workspace.openAgent({ id: 8, filename: 'another.mp4' })
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.equal(workspace.starts.length, 1)
  assert.equal(workspace.starts[0][0], 7)
  assert.equal(workspace.starts[0][1], 'text')
})

test('a late follow-up from the previous plan cannot append to a revision of the same goal', async () => {
  const answer = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/follow-up')) return answer.promise
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, 'old report')
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})

test('editing the evidence query invalidates a pending result', async () => {
  const pending = deferred()
  globalThis.fetch = () => pending.promise
  const w = setup()
  w.sidebar.value.mediaId = 7
  w.sidebar.value.evidenceQuery = '甲'
  const request = w.searchEvidence()
  w.sidebar.value.evidenceQuery = '乙'
  pending.resolve(json([{ snippet: '甲' }]))
  await request
  assert.deepEqual(w.sidebar.value.evidenceResults, [])
  assert.equal(w.sidebar.value.evidenceLoading, false)
})
test('follow-up uses JSON and preserves a newer draft', async () => {
  const pending = deferred()
  globalThis.fetch = (url, options) => {
    assert.equal(url, '/analysis/follow-up/stream')
    assert.equal(JSON.parse(options.body).question, '第一问')
    return pending.promise
  }
  const w = setup()
  Object.assign(w.sidebar.value, {
    type: 'ai',
    mediaId: 7,
    mode: 'result',
    visible: true,
    goal: '目标',
    followUp: '第一问',
  })
  const request = w.submitFollowUp()
  assert.equal(w.sidebar.value.followUpLoading, true)
  w.sidebar.value.followUp = '第二问'
  pending.resolve(
    new Response('data: {"state":"COMPLETED","result":"第一答"}\n\n', {
      headers: { 'Content-Type': 'text/event-stream' },
    }),
  )
  await request
  assert.equal(w.sidebar.value.followUp, '第二问')
  assert.match(w.sidebar.value.content, /第一答/)
  assert.equal(w.sidebar.value.followUpLoading, false)
})

test('follow-up progress stops on failure and the question remains editable', async () => {
  const pending = deferred()
  globalThis.fetch = () => pending.promise
  const w = setup()
  Object.assign(w.sidebar.value, {
    type: 'ai',
    mediaId: 7,
    mode: 'result',
    visible: true,
    goal: '目标',
    followUp: '为什么？',
  })
  const request = w.submitFollowUp()
  assert.equal(w.sidebar.value.followUpLoading, true)
  pending.resolve(new Response('连接中断', { status: 503 }))
  await request
  assert.equal(w.sidebar.value.followUpLoading, false)
  assert.equal(w.sidebar.value.followUp, '为什么？')
})

function startStream() {
  let stream,
    signal,
    count = 0
  const body = new ReadableStream({
    start(controller) {
      stream = controller
    },
  })
  globalThis.fetch = async (url, request) => {
    count++
    signal = request.signal
    return new Response(body, { headers: { 'Content-Type': 'text/event-stream;charset=UTF-8' } })
  }
  const w = setup()
  const panel = w.sidebar.value
  Object.assign(panel, {
    type: 'ai',
    mediaId: 7,
    mode: 'result',
    visible: true,
    goal: '目标',
    followUp: '问题',
    content: '原笔记',
  })
  const send = (data) => {
    const bytes = new TextEncoder().encode('data: ' + JSON.stringify(data) + '\n\n')
    for (const byte of bytes) stream.enqueue(Uint8Array.of(byte))
  }
  return {
    w,
    panel,
    send,
    request: w.submitFollowUp(),
    close: () => stream.close(),
    aborted: () => signal.aborted,
    calls: () => count,
  }
}

test('streams the draft separately and commits only the final rendered answer once', async () => {
  const { w, panel, send, request, calls } = startStream()
  send({ state: 'PROCESSING', message: '查阅已有笔记' })
  send({ state: 'PROCESSING', delta: '第一段' })
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(panel.followUpDraft, '第一段')
  assert.equal(panel.content, '原笔记')
  await w.submitFollowUp()
  assert.equal(calls(), 1)
  send({ state: 'PROCESSING', message: '检索视频证据' })
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(panel.followUpDraft, '')
  assert.equal(panel.followUpPhase, '检索视频证据')
  send({ state: 'PROCESSING', delta: '结论[E2]' })
  send({ state: 'COMPLETED', result: '结论[01:00]' })
  await request
  assert.equal(panel.content, '原笔记\n\n## 追问\n问题\n\n结论[01:00]')
  assert.equal(panel.followUpDraft, '')
  assert.equal(panel.followUp, '')
  assert.equal(panel.followUpLoading, false)
})

test('manual stop, workspace close, failure and broken streams never save partial content', async () => {
  for (const end of ['stop', 'close', 'failed', 'eof']) {
    const { w, panel, request, send, close, aborted, calls } = startStream()
    send({ state: 'PROCESSING', delta: '半句' })
    await new Promise((resolve) => setImmediate(resolve))
    assert.equal(panel.followUpDraft, '半句')
    if (end === 'stop') w.stopFollowUp()
    if (end === 'close') w.closeSidebar()
    if (end === 'failed') send({ state: 'FAILED', message: '超时' })
    if (end === 'eof') close()
    await request
    assert.equal(aborted(), true)
    assert.equal(panel.followUpLoading, false)
    assert.equal(panel.followUpDraft, '')
    assert.equal(panel.followUp, '问题')
    assert.equal(panel.content, '原笔记')
    assert.equal(calls(), 1)
  }
})

test('submit uses the typed goal, including keywords, punctuation and line breaks', async () => {
  const goals = []
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/ai?'))
      goals.push(new URL(url, 'http://localhost').searchParams.get('goal'))
    return json({ state: 'NOT_STARTED' })
  }
  const w = setup()
  await w.openAgent(item)
  const goal = '只讲 volatile & 原子性，解释 num++。\n给出 2 个例子，保留 100% 的代码。'
  w.sidebar.value.goal = '  ' + goal + '  '
  await w.submitAgent()
  assert.deepEqual(goals, [goal])
  assert.equal(w.sidebar.value.goal, goal)
})

test('blank goals request complete notes without a mode or routing call', async () => {
  const requests = []
  globalThis.fetch = async (url) => {
    requests.push(url)
    return json({ state: 'NOT_STARTED' })
  }
  const w = setup()
  await w.openAgent(item)
  await w.submitAgent()
  const params = new URLSearchParams(
    requests.find((url) => url.startsWith('/analysis/ai?')).split('?')[1],
  )
  assert.equal(params.has('mode'), false)
  assert.match(params.get('goal'), /知识密度/)
  assert.equal(w.sidebar.value.goal, '')
})
test('recommendations come from the current video and never replace typed goals', async () => {
  const w = setup()
  globalThis.fetch = async (url) =>
    json(
      url.includes('/insight')
        ? { insight: { summary: '主题', suggestions: ['线程对比'] } }
        : { state: 'NOT_STARTED' },
    )
  await w.openAgent(item)
  w.sidebar.value.goal = '保留草稿'
  await w.preview()
  assert.deepEqual(w.sidebar.value.insight.suggestions, ['线程对比'])
  assert.equal(w.sidebar.value.goal, '保留草稿')
})

test('history opens on demand and is cleared when returning to goal entry', async () => {
  const entry = { id: 19 }
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/analysis-status?'))
      return json({ state: 'COMPLETED', result: 'current' })
    if (url === '/analysis/documents/history?id=7') return json([entry])
    if (url === '/analysis/documents/19?id=7') return json('archived')
    return json({ state: 'NOT_STARTED' })
  }
  const w = setup()
  await w.openAgent(item)
  assert.equal(w.sidebar.value.mode, 'result')
  assert.equal(w.sidebar.value.history, null)
  w.sidebar.value.goal = 'new topic'
  await w.browseHistory()
  assert.deepEqual(w.sidebar.value.history.entries, [entry])
  await w.browseHistory(entry)
  assert.equal(w.sidebar.value.history.markdown, 'archived')
  assert.equal(w.sidebar.value.goal, 'new topic')
  assert.equal(w.sidebar.value.content, 'current')
  w.startNewAnalysis()
  assert.equal(w.sidebar.value.history, null)
  assert.equal(w.sidebar.value.mode, 'compose')
  assert.equal(w.starts.length, 0)
})

test('a slow document preview cannot replace a later selection', async () => {
  const slow = deferred()
  globalThis.fetch = async (url) => (url.includes('/documents/1?') ? slow.promise : json('second'))
  const w = setup()
  const first = w.browseHistory({ id: 1 })
  await w.browseHistory({ id: 2 })
  slow.resolve(json('first'))
  await first
  assert.equal(w.sidebar.value.history.markdown, 'second')
})

test('startPlanEdit starts with an empty revision prompt even when a long video has over 5 chapters', async () => {
  const payloads = []
  let reviseCalls = 0
  globalThis.fetch = async (url, options) => {
    if (url.startsWith('/analysis/agent-revise')) {
      reviseCalls += 1
      payloads.push(JSON.parse(options.body))
      return new Response(JSON.stringify({ code: 200, data: null }), {
        status: 202,
        headers: {
          'Content-Type': 'application/json',
          'X-Run-Id': `revise-run-${reviseCalls}-0000-0000-000000000000`,
        },
      })
    }
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'COMPLETED', result: 'long report' })
    return json(null)
  }
  const w = setup()
  await w.openAgent(item)
  w.sidebar.value.runId = 'stale-old-run-id'
  w.sidebar.value.steering = '旧补充'
  w.sidebar.value.plan = {
    understoodGoal: 'goal',
    tasks: ['第一章', '第二章', '第三章', '第四章', '第五章', '第六章', '第七章'],
  }
  w.sidebar.value.documents = {
    versions: [{ id: 10 }],
    chapters: [
      { id: 'c1', heading: '第一章' },
      { id: 'c2', heading: '第二章' },
      { id: 'c3', heading: '第三章' },
      { id: 'c4', heading: '第四章' },
      { id: 'c5', heading: '第五章' },
      { id: 'c6', heading: '第六章' },
      { id: 'c7', heading: '第七章' },
    ],
  }

  w.startPlanEdit()
  assert.deepEqual(w.sidebar.value.planDraft, [''])
  assert.equal(w.sidebar.value.revisionTarget, '')

  w.sidebar.value.planDraft = ['补充公式推导步骤']
  await w.rerunWithPlan()
  assert.equal(payloads.length, 1)
  assert.deepEqual(payloads[0].correctedTasks, ['补充公式推导步骤'])
  assert.equal(payloads[0].sectionId, null)
  assert.equal(w.sidebar.value.runId, 'revise-run-1-0000-0000-000000000000')
  assert.equal(w.sidebar.value.steering, '')
  assert.match(w.sidebar.value.statusMessage, /全文修订/)

  w.sidebar.value.loading = false
  w.startPlanEdit()
  w.sidebar.value.revisionTarget = 'c6'
  w.sidebar.value.planDraft = ['精简本节案例']
  await w.rerunWithPlan()
  assert.equal(payloads.length, 2)
  assert.deepEqual(payloads[1].correctedTasks, ['精简本节案例'])
  assert.equal(payloads[1].sectionId, 'c6')
  assert.equal(w.sidebar.value.runId, 'revise-run-2-0000-0000-000000000000')
  assert.match(w.sidebar.value.statusMessage, /第六章/)
})

test('pause targets the active run and stale terminal events cannot stop it', async () => {
  const w = setup()
  const controls = []
  globalThis.fetch = async (url, options) => {
    if (url.startsWith('/analysis/analysis-status')) {
      const res = json({ state: 'PROCESSING' })
      res.headers.set('X-Run-Id', 'run-7')
      return res
    }
    if (url.startsWith('/analysis/control?'))
      controls.push([new URL(url, 'http://localhost').searchParams, options.method])
    return json(null)
  }
  await w.openAgent(item)
  const event = w.starts[0][4]
  await event({ state: 'CANCELLED', runId: 'prior' })
  assert.equal(w.sidebar.value.loading, true)
  await w.control('PAUSE')
  assert.equal(controls[0][0].get('action'), 'PAUSE')
  assert.equal(controls[0][0].get('runId'), 'run-7')
  assert.equal(controls[0][1], 'POST')
  await event({ state: 'PAUSED', runId: 'run-7', message: 'paused' })
  assert.equal(w.sidebar.value.loading, false)
  assert.equal(w.sidebar.value.mode, 'compose')
  assert.equal(w.sidebar.value.resumeGoal, controls[0][0].get('goal'))
  assert.equal(w.sidebar.value.controlling, false)
})

test('preparation shows real segment counts and stops polling on model failure', async () => {
  const w = setup()
  let state = { state: 'NOT_STARTED' }
  globalThis.fetch = async (url) =>
    json(url.startsWith('/analysis/insight') ? state : { state: 'NOT_STARTED' })
  await w.openAgent(item)
  state = {
    state: 'PROCESSING',
    pending: true,
    progress: { phase: '识别', counts: { asrTotal: 62, asrDone: 7, ocrTotal: 80, ocrDone: 6 } },
  }
  await w.preview(true)
  assert.equal(w.sidebar.value.insightProgress.counts.asrDone, 7)
  assert.equal(w.sidebar.value.preparing, true)
  state = { state: 'FAILED', pending: false, message: '内存不足，已停止推理' }
  await w.preview()
  assert.equal(w.sidebar.value.preparing, false)
  assert.equal(w.sidebar.value.insightProgress, null)
  assert.match(w.sidebar.value.insightError, /内存/)
})
test('an older preparation read cannot replace a newer video status', async () => {
  const w = setup()
  const pending = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/insight?id=7') ? pending.promise : json({ state: 'NOT_STARTED' })
  await w.openAgent(item)
  await w.openAgent({ ...item, id: 8 })
  pending.resolve(json({ state: 'FAILED', message: '旧任务失败' }))
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(w.sidebar.value.insightError, '')
  assert.equal(w.sidebar.value.mediaId, 8)
})

test('normal analysis polls counts only for this run and ignores a late response after closing', async () => {
  const pending = deferred()
  const read = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/analysis-status')) {
      const r = json({ state: 'PROCESSING' })
      r.headers.set('X-Run-Id', 'current')
      return r
    }
    if (url.startsWith('/analysis/media-progress')) {
      read.resolve(url)
      return pending.promise
    }
    return json(null)
  }
  const w = setup()
  await w.openAgent(item)
  const params = new URL(await read.promise, 'http://localhost').searchParams
  assert.equal(params.get('runId'), 'current')
  assert.equal(params.get('id'), '7')
  w.closeSidebar()
  pending.resolve(json({ phase: '旧进度', counts: { asrDone: 4 } }))
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(w.sidebar.value.mediaProgress, null)
})

test('resuming a paused goal preserves existing draft and tasks while reconnecting', async () => {
  const savedWorkspace = {
    runId: '',
    draft: '# 第一章\n已保存的草稿内容',
    tasks: [{ id: 't1', title: '主题一', status: 'DONE' }],
    directions: [],
  }
  const postPending = deferred()
  globalThis.fetch = async (url, init = {}) => {
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'PARTIAL', message: '已保留进度' })
    }
    if (url.startsWith('/analysis/workspace')) {
      return json(savedWorkspace)
    }
    if (url.startsWith('/analysis/ai') && init.method === 'POST') {
      return postPending.promise
    }
    return json(null)
  }
  const w = setup()
  await w.openAgent(item)
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(w.sidebar.value.progress?.draft, savedWorkspace.draft)

  const submitPromise = w.submitAgent()
  assert.equal(w.sidebar.value.progress?.draft, savedWorkspace.draft)
  assert.equal(w.sidebar.value.stage, 'AGENT_LOOP')
  assert.match(w.sidebar.value.statusMessage, /恢复已保存草稿/)

  const okResp = new Response('accepted', { status: 202, headers: { 'X-Run-Id': 'run-2' } })
  postPending.resolve(okResp)
  await submitPromise
  assert.equal(w.sidebar.value.progress?.draft, savedWorkspace.draft)
})
