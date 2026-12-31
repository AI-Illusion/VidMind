import test from 'node:test'
import assert from 'node:assert/strict'
import { ref } from 'vue'
import { useVideoUpload } from './useVideoUpload.js'

function setup(currentUser) {
  const log = []
  const upload = useVideoUpload({
    currentUser: ref(currentUser),
    openAuthModal: () => log.push('login'),
    showMsg: (msg) => log.push(msg),
    fetchList: () => log.push('refresh'),
    openAgent: () => log.push('open'),
  })
  return { ...upload, log }
}

test('guards both entry points while logged out', async () => {
  const upload = setup(null)
  await upload.startUpload({ name: 'sample.mp4' })
  upload.videoUrl.value = 'https://example.org/sample'
  await upload.handleUrlUpload()
  assert.equal(upload.log.filter((x) => x === 'login').length, 2)
  assert.equal(upload.uploading.value, false)
})

test('rejects invalid input before upload or link polling', async () => {
  const upload = setup({ id: 1 })
  await upload.startUpload({ name: 'empty.mp4', size: 0 })
  upload.videoUrl.value = 'invalid'
  await upload.handleUrlUpload()
  assert.equal(upload.log.length, 2)
  assert.equal(upload.uploading.value, false)
  assert.equal(upload.uploadAbort.value, null)
})

test('a previous session cannot complete after reset', async (t) => {
  const upload = setup({ id: 1 })
  const pending = Promise.withResolvers()
  const storage = globalThis.localStorage
  globalThis.localStorage = { getItem: () => 'fixture' }
  t.after(() => {
    if (storage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = storage
  })
  t.mock.method(globalThis, 'fetch', () => pending.promise)
  upload.videoUrl.value = 'https://example.org/test'
  const done = upload.handleUrlUpload()
  assert.equal(upload.uploading.value, true)
  await upload.handleUrlUpload()
  assert.equal(globalThis.fetch.mock.calls.length, 1)
  upload.resetUpload()
  pending.resolve(Response.json({ code: 0, data: { media: { id: 9 } } }))
  await done
  assert.equal(upload.log.includes('refresh'), false)
  assert.equal(upload.log.includes('open'), false)
  assert.equal(upload.videoUrl.value, '')
  assert.equal(upload.uploadProgress.value.filename, '')
  assert.equal(upload.uploading.value, false)
})

test('URL import waits through RUNNING and opens Agent with the completed media item', async (t) => {
  const opened = []
  const log = []
  const upload = useVideoUpload({
    currentUser: ref({ id: 15 }),
    openAuthModal: () => log.push('login'),
    showMsg: (msg) => log.push(msg),
    fetchList: async () => log.push('refresh'),
    openAgent: (media) => opened.push(media),
  })
  const storage = globalThis.localStorage
  globalThis.localStorage = { getItem: () => 'fixture' }
  t.after(() => {
    if (storage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = storage
  })
  t.mock.method(globalThis, 'setTimeout', (fn) => {
    queueMicrotask(fn)
    return 0
  })
  const responses = [
    { id: 'c65aef29-458e-4c65-8de0-29a77d5bf3f4', state: 'QUEUED', media: null },
    { id: 'c65aef29-458e-4c65-8de0-29a77d5bf3f4', state: 'RUNNING', media: null },
    {
      id: 'c65aef29-458e-4c65-8de0-29a77d5bf3f4',
      state: 'COMPLETED',
      media: { id: 20, filename: 'WEB_demo.mp4' },
    },
  ]
  t.mock.method(globalThis, 'fetch', async () =>
    Response.json({ code: 0, message: 'success', data: responses.shift() }),
  )

  upload.videoUrl.value = 'https://www.bilibili.com/video/BV1BRSFzuEUs/'
  await upload.handleUrlUpload()

  assert.equal(globalThis.fetch.mock.calls.length, 3)
  assert.deepEqual(opened, [{ id: 20, filename: 'WEB_demo.mp4' }])
  assert.equal(upload.uploading.value, false)
  assert.equal(upload.videoUrl.value, '')
})

test('accept one subtitle before the video and reject ambiguous pairs', async (t) => {
  const upload = setup({ id: 5 })
  const video = new File(['sample'], 'lesson.mp4')
  const sub = new File(['WEBVTT\n'], 'sub.vtt')
  await upload.startUpload([video, sub, sub])
  assert.match(upload.log[0], /一份/)
  const store = new Map()
  const previous = globalThis.localStorage
  globalThis.localStorage = {
    getItem: (k) => store.get(k) ?? null,
    setItem: (k, v) => store.set(k, v),
    removeItem: (k) => store.delete(k),
  }
  t.after(() => {
    globalThis.localStorage = previous
  })
  let filename
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url.startsWith('/media/complete-upload')) filename = options.body.get('subtitle').name
    return Response.json({
      code: 0,
      data: url.startsWith('/media/init-upload') ? 'session' : { id: 12 },
    })
  })
  await upload.startUpload([sub, video])
  assert.equal(filename, 'sub.vtt')
  assert.ok(upload.log.includes('open'))
})
