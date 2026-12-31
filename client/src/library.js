const subjects = [
  ['Java 并发', /AQS|并发|JMM|线程|volatile|synchronized|锁机制/i],
  ['数学基础', /线性代数|微积分|高等数学|概率论|数学|线代/i],
  ['访谈与分享', /访谈|圆桌|对谈|播客|分享会/i],
  ['机器学习', /学习模型|机器学习|深度学习|神经网络|线性回归|transformer|大模型|pytorch/i],
  ['计算机科学', /CS\d+|算法|计算机|数据库|编程|Java|Python|C语言|Redis|Linux|SQL|Spring/i],
]
export function subjectFor(item, overrides = {}) {
  return (
    overrides[item.id] ||
    subjects.find(([, pattern]) => pattern.test(item.filename))?.[0] ||
    '未分类'
  )
}
export function timeLabel(seconds) {
  if (!Number.isFinite(seconds) || seconds < 0) return ''
  const two = (v) => String(Math.floor(v) % 60).padStart(2, '0')
  return (
    (seconds >= 3600 ? Math.floor(seconds / 3600) + ':' : '') +
    two(seconds / 60) +
    ':' +
    two(seconds)
  )
}
export function titleFor(file = '') {
  return (file || '').replace(/\.(mp4|mkv|avi|webm|m4v|mov)$/i, '')
}
export function groupSources(hits = []) {
  const groups = new Map()
  hits.forEach((hit, index) => {
    const id = String(hit.mediaId)
    if (!groups.has(id))
      groups.set(id, { id, filename: hit.filename || '视频 #' + id, entries: [] })
    groups.get(id).entries.push({ hit, number: index + 1 })
  })
  return [...groups.values()]
}
export function matchingParts(text, query) {
  const needle = query?.trim() || ''
  if (!needle) return [{ text, match: false }]
  const result = []
  const value = text || ''
  let start = 0
  for (let i = value.indexOf(needle); i !== -1; i = value.indexOf(needle, start)) {
    if (i > start) result.push({ text: value.slice(start, i), match: false })
    result.push({ text: needle, match: true })
    start = i + needle.length
  }
  if (start < value.length) result.push({ text: value.slice(start), match: false })
  return result
}
