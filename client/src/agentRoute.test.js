import assert from 'node:assert/strict'
import test from 'node:test'
import {
  buildAgentUrl,
  buildKnowledgeUrl,
  formatAgentDocumentTitle,
  isKnowledgeRoute,
  parseAgentRoute,
} from './agentRoute.js'

test('parseAgentRoute parses valid /agent/:id routes with title and timestamp', () => {
  assert.deepEqual(parseAgentRoute('/agent/32', '?title=Kimi%20Flash.mp4&t=95'), {
    mediaId: 32,
    title: 'Kimi Flash.mp4',
    startSeconds: 95,
  })
  assert.deepEqual(parseAgentRoute('/agent/7/', ''), {
    mediaId: 7,
    title: '',
    startSeconds: null,
  })
  assert.deepEqual(parseAgentRoute('/agent/18', '?t=0'), {
    mediaId: 18,
    title: '',
    startSeconds: 0,
  })
})

test('parseAgentRoute returns null for home and invalid routes', () => {
  assert.equal(parseAgentRoute('/'), null)
  assert.equal(parseAgentRoute('/agent/'), null)
  assert.equal(parseAgentRoute('/agent/abc'), null)
  assert.equal(parseAgentRoute('/agent/0'), null)
  assert.equal(parseAgentRoute('/agent/12/extra'), null)
})

test('parseAgentRoute ignores negative or non-numeric timestamps', () => {
  assert.deepEqual(parseAgentRoute('/agent/9', '?t=-5'), {
    mediaId: 9,
    title: '',
    startSeconds: null,
  })
  assert.deepEqual(parseAgentRoute('/agent/9', '?t=abc'), {
    mediaId: 9,
    title: '',
    startSeconds: null,
  })
})

test('buildAgentUrl encodes filename and optional startSeconds', () => {
  assert.equal(
    buildAgentUrl({ id: 29, filename: '装机教程.mp4' }),
    '/agent/29?title=%E8%A3%85%E6%9C%BA%E6%95%99%E7%A8%8B.mp4',
  )
  assert.equal(
    buildAgentUrl({ id: 29, filename: 'demo.mp4' }, { startSeconds: 123.8 }),
    '/agent/29?title=demo.mp4&t=123',
  )
  assert.equal(buildAgentUrl(29), '/agent/29')
  assert.throws(() => buildAgentUrl({ id: 0 }), /无效的视频 ID/)
})

test('formatAgentDocumentTitle formats standalone agent tab title and restores default', () => {
  assert.equal(formatAgentDocumentTitle(null), 'VidMind · 视频智能体分析平台')
  assert.equal(
    formatAgentDocumentTitle({ mediaId: 32, title: 'Kimi.mp4' }, 'Video Agent · Kimi.mp4'),
    'Kimi.mp4 · Video Agent · VidMind',
  )
  assert.equal(
    formatAgentDocumentTitle({ mediaId: 32, title: '' }, ''),
    '视频 #32 · Video Agent · VidMind',
  )
  assert.equal(formatAgentDocumentTitle(null, '', true), '跨视频知识库 · VidMind')
  assert.equal(isKnowledgeRoute('/kb'), true)
  assert.equal(isKnowledgeRoute('/kb/'), true)
  assert.equal(isKnowledgeRoute('/agent/1'), false)
  assert.equal(buildKnowledgeUrl(), '/kb')
})
