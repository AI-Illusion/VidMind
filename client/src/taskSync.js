const CHANNEL_NAME = 'vidmind-tasks'

export function notifyTaskChange(detail = {}) {
  if (typeof BroadcastChannel === 'undefined') return
  try {
    const channel = new BroadcastChannel(CHANNEL_NAME)
    channel.postMessage({ type: 'task-changed', at: Date.now(), ...detail })
    channel.close()
  } catch {
    // Ignore environments that restrict BroadcastChannel.
  }
}

export function subscribeTaskChanges(onChange) {
  if (typeof BroadcastChannel === 'undefined' || typeof onChange !== 'function') {
    return () => {}
  }
  try {
    const channel = new BroadcastChannel(CHANNEL_NAME)
    channel.onmessage = (event) => {
      onChange(event.data || {})
    }
    return () => {
      try {
        channel.close()
      } catch {
        // Ignore close errors.
      }
    }
  } catch {
    return () => {}
  }
}

export function effectiveMediaState(item, liveTask = null) {
  if (!item) return 'IDLE'
  if (item.status === 'PROCESSING') return 'UPLOADING'
  if (item.status === 'FAILED') return 'FILE_FAILED'
  if (item.status && item.status !== 'COMPLETED') return 'PENDING'

  const task = liveTask || item.activeTask || null
  if (task) {
    if (task.type === 'transcription') return 'TRANSCRIBING'
    if (task.state === 'QUEUED') return 'QUEUED'
    return 'ANALYZING'
  }

  const state = String(item.analysisState || '').toUpperCase()
  if (['QUEUED', 'ANALYZING', 'TRANSCRIBING', 'PAUSED', 'FAILED', 'DONE', 'IDLE'].includes(state)) {
    return state
  }
  return 'IDLE'
}

export function matchesLibraryFilter(item, liveTask, filter) {
  if (!filter || filter === 'ALL') return true
  const state = effectiveMediaState(item, liveTask)
  if (filter === 'BUSY') {
    return ['UPLOADING', 'QUEUED', 'ANALYZING', 'TRANSCRIBING'].includes(state)
  }
  if (filter === 'DONE') return state === 'DONE'
  if (filter === 'IDLE') return state === 'IDLE'
  if (filter === 'ATTENTION') {
    return ['PAUSED', 'FAILED', 'FILE_FAILED'].includes(state)
  }
  return true
}

export function mergeBackgroundTasks({
  serverTasks = [],
  localStreams = [],
  mediaById = new Map(),
  uploading = false,
  uploadProgress = null,
} = {}) {
  const merged = []
  const seen = new Set()

  if (uploading) {
    const pct = Number.isFinite(uploadProgress?.percent) ? uploadProgress.percent : null
    merged.push({
      id: 'local-upload',
      mediaId: null,
      filename: uploadProgress?.filename || '正在上传本地视频',
      type: 'upload',
      state: 'RUNNING',
      goal: '',
      phase: uploadProgress?.stage || (pct !== null ? `分片上传中 ${pct}%` : '正在上传与校验分片'),
      percent: pct,
    })
  }

  for (const task of serverTasks || []) {
    if (!task) continue
    const key = task.mediaId != null ? `${task.type}:${task.mediaId}` : String(task.id)
    if (seen.has(key)) continue
    seen.add(key)
    merged.push(task)
  }

  for (const stream of localStreams || []) {
    if (!stream || stream.id == null) continue
    const key = `${stream.type}:${stream.id}`
    if (seen.has(key)) continue
    seen.add(key)
    const media = mediaById.get(String(stream.id))
    merged.push({
      id: `stream-${key}`,
      mediaId: stream.id,
      filename: media?.filename || `视频 #${stream.id}`,
      type: stream.type,
      state: 'RUNNING',
      goal: stream.scope || '',
      phase: stream.type === 'ai' ? '正在执行 Video Agent 分析' : '正在提取语音文字',
      percent: null,
    })
  }

  return merged
}
