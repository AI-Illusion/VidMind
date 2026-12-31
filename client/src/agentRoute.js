const AGENT_PATH_RE = /^\/agent\/(\d+)\/?$/
const KB_PATH_RE = /^\/kb\/?$/
const DEFAULT_DOCUMENT_TITLE = 'VidMind · 视频智能体分析平台'

export function isKnowledgeRoute(pathname = '/') {
  return KB_PATH_RE.test(String(pathname || ''))
}

export function buildKnowledgeUrl() {
  return '/kb'
}

export function parseAgentRoute(pathname = '/', search = '') {
  const match = String(pathname || '').match(AGENT_PATH_RE)
  if (!match) return null
  const mediaId = Number(match[1])
  if (!Number.isSafeInteger(mediaId) || mediaId <= 0) return null
  const params = new URLSearchParams(search || '')
  const title = (params.get('title') || '').trim()
  const rawTime = params.get('t')
  const parsedTime = rawTime !== null && rawTime !== '' ? Number(rawTime) : NaN
  const startSeconds = Number.isFinite(parsedTime) && parsedTime >= 0 ? parsedTime : null
  return { mediaId, title, startSeconds }
}

export function buildAgentUrl(item, { startSeconds = null } = {}) {
  const id = typeof item === 'object' && item !== null ? item.id : item
  const numericId = Number(id)
  if (!Number.isSafeInteger(numericId) || numericId <= 0) {
    throw new Error('无效的视频 ID')
  }
  const params = new URLSearchParams()
  const filename = typeof item === 'object' && item !== null ? (item.filename || '').trim() : ''
  if (filename) params.set('title', filename)
  if (Number.isFinite(startSeconds) && startSeconds > 0) {
    params.set('t', String(Math.floor(startSeconds)))
  }
  const query = params.toString()
  return query ? `/agent/${numericId}?${query}` : `/agent/${numericId}`
}

export function formatAgentDocumentTitle(route, sidebarTitle = '', kbActive = false) {
  if (kbActive) return '跨视频知识库 · VidMind'
  if (!route) return DEFAULT_DOCUMENT_TITLE
  const cleaned = String(sidebarTitle || '')
    .replace(/^Video Agent\s*·\s*/i, '')
    .trim()
  const label = cleaned || route.title || `视频 #${route.mediaId}`
  return `${label} · Video Agent · VidMind`
}
