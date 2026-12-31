// Embed only signed VidMind frame objects. Never send the API token with an image request.
const frames = /!\[[^\]\n]*\]\((https?:\/\/[^\s)]+) "video-frame:\d+"\)/g
export async function offlineMarkdown(text, host = location.hostname, read = readFrame) {
  const cache = new Map()
  let bytes = 0
  for (const match of text.matchAll(frames)) {
    const source = match[1]
    if (cache.has(source)) continue
    const url = new URL(source)
    const local = ['localhost', '127.0.0.1', '[::1]']
    if (
      !(url.hostname === host || (local.includes(host) && local.includes(url.hostname))) ||
      url.username ||
      url.password ||
      !/^\/[^/]+\/evidence-frames\/[A-Za-z0-9_./-]+\.jpe?g$/i.test(url.pathname) ||
      !url.searchParams.has('X-Amz-Signature')
    )
      throw new Error('无法确认配图来源，导出已停止')
    if (cache.size >= 80) throw new Error('配图数量超过离线导出上限')
    const data = await read(url)
    bytes += data.length
    if (bytes > 48 * 1024 * 1024) throw new Error('配图过大，无法导出')
    cache.set(source, data)
  }
  return text.replace(frames, (item, src) => item.replace(src, cache.get(src)))
}
async function readFrame(url) {
  const response = await fetch(url, {
    credentials: 'omit',
    redirect: 'error',
    referrerPolicy: 'no-referrer',
    signal: AbortSignal.timeout(20000),
  })
  if (!response.ok) throw new Error('配图已失效，请重新打开文稿后导出')
  const blob = await response.blob()
  if (blob.size > 5 * 1024 * 1024 || blob.size < 3) throw new Error('配图大小异常')
  const bytes = new Uint8Array(await blob.slice(0, 3).arrayBuffer())
  if (bytes[0] !== 255 || bytes[1] !== 216 || bytes[2] !== 255) throw new Error('配图文件格式异常')
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = () => reject(new Error('配图读取失败'))
    reader.readAsDataURL(blob.slice(0, blob.size, 'image/jpeg'))
  })
}
