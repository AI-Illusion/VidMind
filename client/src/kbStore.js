const STORAGE_PREFIX = 'vidmind:kb:sessions:v1:'
const MAX_SESSIONS = 80

function storageKey(userId) {
  return `${STORAGE_PREFIX}${userId || 'guest'}`
}

function makeId(prefix = 'kb') {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return `${prefix}-${crypto.randomUUID()}`
  }
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
}

export function createKbSession(title = '新提问') {
  const now = Date.now()
  return {
    id: makeId('session'),
    title: String(title || '新提问').trim() || '新提问',
    archived: false,
    createdAt: now,
    updatedAt: now,
    turns: [],
  }
}

export function loadKbSessions(userId, storage = globalThis.localStorage) {
  if (!userId || !storage) return []
  try {
    const raw = storage.getItem(storageKey(userId))
    if (!raw) return []
    const parsed = JSON.parse(raw)
    if (!Array.isArray(parsed)) return []
    return parsed
      .filter((item) => item && typeof item === 'object' && typeof item.id === 'string')
      .map((item) => ({
        id: item.id,
        title: String(item.title || '未命名提问').trim() || '未命名提问',
        archived: Boolean(item.archived),
        createdAt: Number(item.createdAt) || Date.now(),
        updatedAt: Number(item.updatedAt) || Number(item.createdAt) || Date.now(),
        turns: Array.isArray(item.turns) ? item.turns : [],
      }))
      .sort((a, b) => b.updatedAt - a.updatedAt)
  } catch {
    return []
  }
}

export function saveKbSessions(userId, sessions, storage = globalThis.localStorage) {
  if (!userId || !storage) return false
  const trimmed = [...(sessions || [])]
    .sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0))
    .slice(0, MAX_SESSIONS)
  try {
    storage.setItem(storageKey(userId), JSON.stringify(trimmed))
    return true
  } catch {
    return false
  }
}

export function summarizeQuestionTitle(question) {
  const clean = String(question || '')
    .replace(/\s+/g, ' ')
    .trim()
  if (!clean) return '新提问'
  return clean.length > 26 ? `${clean.slice(0, 26)}…` : clean
}

export function appendKbTurn(sessions, sessionId, turn) {
  const now = Date.now()
  const entry = {
    id: turn.id || makeId('turn'),
    mode: turn.mode === 'search' ? 'search' : 'ask',
    question: String(turn.question || '').trim(),
    scopeLabel: String(turn.scopeLabel || '全部视频'),
    mediaIds: Array.isArray(turn.mediaIds) ? [...turn.mediaIds] : [],
    answer: String(turn.answer || ''),
    hits: Array.isArray(turn.hits) ? turn.hits : [],
    stats: turn.stats || null,
    createdAt: Number(turn.createdAt) || now,
  }

  let matched = false
  const next = (sessions || []).map((session) => {
    if (session.id !== sessionId) return session
    matched = true
    const isDefaultTitle =
      session.turns.length === 0 &&
      (!session.title || session.title === '新提问' || session.title === '未命名提问')
    return {
      ...session,
      title: isDefaultTitle ? summarizeQuestionTitle(entry.question) : session.title,
      updatedAt: now,
      turns: [...session.turns, entry],
    }
  })

  if (!matched) {
    const created = {
      ...createKbSession(summarizeQuestionTitle(entry.question)),
      id: sessionId || makeId('session'),
      updatedAt: now,
      turns: [entry],
    }
    next.unshift(created)
  }

  return {
    sessions: next.sort((a, b) => b.updatedAt - a.updatedAt),
    turn: entry,
  }
}

export function setSessionArchived(sessions, sessionId, archived) {
  const now = Date.now()
  return (sessions || []).map((session) =>
    session.id === sessionId
      ? { ...session, archived: Boolean(archived), updatedAt: now }
      : session,
  )
}

export function renameKbSession(sessions, sessionId, title) {
  const clean = String(title || '').trim()
  if (!clean) return sessions || []
  return (sessions || []).map((session) =>
    session.id === sessionId ? { ...session, title: clean } : session,
  )
}

export function deleteKbSession(sessions, sessionId) {
  return (sessions || []).filter((session) => session.id !== sessionId)
}

export function formatKbTimestamp(ms) {
  const total = Math.max(0, Math.floor(Number(ms || 0) / 1000))
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  const seconds = total % 60
  const base = `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
  return hours ? `${String(hours).padStart(2, '0')}:${base}` : base
}

export function exportSessionMarkdown(session) {
  if (!session) return ''
  const lines = [`# ${session.title || '跨视频知识库问答'}`]
  const meta = []
  if (session.archived) meta.push('已归档')
  meta.push(`导出时间：${new Date().toLocaleString('zh-CN')}`)
  lines.push('', `> ${meta.join(' · ')}`)

  for (const [index, turn] of (session.turns || []).entries()) {
    lines.push(
      '',
      '---',
      '',
      `## Q${index + 1}：${turn.question}`,
      '',
      `> ${turn.mode === 'search' ? '搜原文' : 'AI 问答'} · 范围：${turn.scopeLabel || '全部视频'}`,
      '',
    )
    if (turn.answer) lines.push(turn.answer, '')
    if (turn.hits?.length) {
      lines.push('### 溯源证据', '')
      turn.hits.forEach((hit, hitIndex) => {
        const time = formatKbTimestamp(hit.startMs)
        const score = Number.isFinite(hit.score) ? ` · ${Math.round(hit.score * 100)}%` : ''
        lines.push(
          `- **[E${hitIndex + 1}] ${hit.filename || `视频 #${hit.mediaId}`}（${time} · ${hit.source || '证据'}${score}）**：${String(hit.snippet || '').replace(/\s+/g, ' ')}`,
        )
      })
      lines.push('')
    }
  }
  return lines.join('\n').trim() + '\n'
}

export function linkifyKbCitations(html, turnId, maxEvidence = 0) {
  if (!html || !maxEvidence) return html || ''
  const safeTurnId = String(turnId || '').replace(/[^a-zA-Z0-9_-]/g, '')
  const tokens = String(html).split(/(<[^>]+>)/g)
  let codeDepth = 0
  return tokens
    .map((part) => {
      if (!part) return part
      if (part.startsWith('<')) {
        if (/^<(a|code|pre)\b/i.test(part)) codeDepth += 1
        else if (/^<\/(a|code|pre)\s*>/i.test(part)) codeDepth = Math.max(0, codeDepth - 1)
        return part
      }
      if (codeDepth > 0) return part
      return part.replace(
        /\[E(\d+)(?: · [^\[\]<>\r\n]{1,512} · \d+:\d{2}(?::\d{2})?)?\]/g,
        (match, rawNum) => {
          const num = Number(rawNum)
          if (!Number.isInteger(num) || num < 1 || num > maxEvidence) return match
          return `<button type="button" class="kb-cite-chip" data-kb-turn="${safeTurnId}" data-kb-evidence="${num}" title="定位证据 E${num}">${match}</button>`
        },
      )
    })
    .join('')
}
