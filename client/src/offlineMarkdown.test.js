import test from 'node:test'
import assert from 'node:assert/strict'
import { offlineMarkdown } from './offlineMarkdown.js'
const source = 'http://localhost:19000/media/evidence-frames/guide-1-1s.jpg?X-Amz-Signature=abc'
const frame = '[![示意图 · 00:01](' + source + ' "video-frame:1")](#video-t=1)'
test('offline frames replace expiring links once and preserve captions and anchors', async () => {
  let calls = 0
  const result = await offlineMarkdown(frame + '\n' + frame, '127.0.0.1', async () => {
    calls++
    return 'data:image/jpeg;base64,AA'
  })
  assert.equal(calls, 1)
  assert.equal(result.includes('Signature'), false)
  assert.equal(result.split('data:image/jpeg').length, 3)
  assert.match(result, /示意图/)
  assert.match(result, /#video-t=1/)
})
test('do not follow arbitrary URLs in generated text', async () => {
  for (const bad of [
    frame.replace('localhost', 'other.invalid'),
    frame.replace('X-Amz-Signature', 'abc'),
    frame.replace('evidence-frames', 'other'),
  ]) {
    await assert.rejects(
      offlineMarkdown(bad, 'localhost', () => assert.fail('unexpected request')),
      /来源/,
    )
  }
})
