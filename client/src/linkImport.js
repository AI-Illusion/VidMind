const PENDING_STATES = new Set(['QUEUED', 'RUNNING', 'PROCESSING'])

// Stop polling if the user switches accounts or leaves the current operation.
export async function importVideo(
  request,
  body,
  active,
  { pollIntervalMs = 1500, timeoutMs = 20 * 60 * 1000 } = {},
) {
  const path = '/media/upload-url/jobs'
  let job = await request(path, { method: 'POST', body })
  const deadline = Date.now() + timeoutMs
  while (PENDING_STATES.has(job?.state)) {
    if (!job?.id) throw new Error('导入任务缺少编号，请稍后重试')
    if (Date.now() >= deadline) throw new Error('导入超时，请先检查资料库')
    if (!active()) throw new DOMException('cancelled', 'AbortError')
    await new Promise((resolve) => setTimeout(resolve, pollIntervalMs))
    if (!active()) throw new DOMException('cancelled', 'AbortError')
    job = await request(path + '/' + encodeURIComponent(job.id))
  }
  if (job?.state === 'FAILED') throw new Error('视频导入失败，请确认链接和下载服务可用')
  if (job?.state !== undefined) {
    if (job.state !== 'COMPLETED' || !job.media) {
      throw new Error('视频导入未完成，请先检查资料库')
    }
    return job.media
  }
  return job?.media ?? job
}
