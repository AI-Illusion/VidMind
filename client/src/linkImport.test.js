import assert from 'node:assert/strict'
import test from 'node:test'
import { importVideo } from './linkImport.js'

test('importVideo keeps polling across QUEUED and RUNNING until COMPLETED returns media', async () => {
  const responses = [
    { id: 'job-uuid-1', state: 'QUEUED', media: null },
    { id: 'job-uuid-1', state: 'RUNNING', media: null },
    { id: 'job-uuid-1', state: 'QUEUED', media: null },
    { id: 'job-uuid-1', state: 'RUNNING', media: null },
    { id: 'job-uuid-1', state: 'COMPLETED', media: { id: 20, filename: 'WEB_demo.mp4' } },
  ]
  const calls = []
  const media = await importVideo(
    async (path, options) => {
      calls.push({ path, method: options?.method ?? 'GET' })
      return responses.shift()
    },
    new FormData(),
    () => true,
    { pollIntervalMs: 1 },
  )

  assert.deepEqual(media, { id: 20, filename: 'WEB_demo.mp4' })
  assert.equal(calls.length, 5)
  assert.deepEqual(calls[0], { path: '/media/upload-url/jobs', method: 'POST' })
  assert.deepEqual(calls[1], { path: '/media/upload-url/jobs/job-uuid-1', method: 'GET' })
  assert.deepEqual(calls[4], { path: '/media/upload-url/jobs/job-uuid-1', method: 'GET' })
})

test('importVideo throws when job transitions from RUNNING to FAILED', async () => {
  const responses = [
    { id: 'job-uuid-2', state: 'QUEUED', media: null },
    { id: 'job-uuid-2', state: 'RUNNING', media: null },
    { id: 'job-uuid-2', state: 'FAILED', media: null },
  ]
  await assert.rejects(
    () =>
      importVideo(
        async () => responses.shift(),
        new FormData(),
        () => true,
        { pollIntervalMs: 1 },
      ),
    /视频导入失败/,
  )
})

test('importVideo rejects COMPLETED job missing media instead of returning job wrapper', async () => {
  const responses = [
    { id: 'job-uuid-3', state: 'RUNNING', media: null },
    { id: 'job-uuid-3', state: 'COMPLETED', media: null },
  ]
  await assert.rejects(
    () =>
      importVideo(
        async () => responses.shift(),
        new FormData(),
        () => true,
        { pollIntervalMs: 1 },
      ),
    /视频导入未完成/,
  )
})

test('importVideo aborts when caller becomes inactive during RUNNING polling', async () => {
  let active = true
  let count = 0
  await assert.rejects(
    () =>
      importVideo(
        async () => {
          count += 1
          if (count === 2) active = false
          return { id: 'job-uuid-4', state: 'RUNNING', media: null }
        },
        new FormData(),
        () => active,
        { pollIntervalMs: 1 },
      ),
    { name: 'AbortError' },
  )
  assert.equal(count, 2)
})
