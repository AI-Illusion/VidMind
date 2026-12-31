import assert from 'node:assert/strict'
import test from 'node:test'
import {
  appendKbTurn,
  createKbSession,
  deleteKbSession,
  exportSessionMarkdown,
  linkifyKbCitations,
  loadKbSessions,
  renameKbSession,
  saveKbSessions,
  setSessionArchived,
} from './kbStore.js'

function memoryStorage() {
  const map = new Map()
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: (key) => map.delete(key),
  }
}

test('kbStore saves sessions per user and supports one-click archive, restore, rename and export', () => {
  const storage = memoryStorage()
  const s1 = createKbSession()
  const { sessions: withTurn } = appendKbTurn([s1], s1.id, {
    mode: 'ask',
    question: '对比两期视频里提到的推理成本',
    scopeLabel: '已选 2 个视频',
    mediaIds: [37, 38],
    answer: '核心差距在于激活参数与缓存定价 [E1]。',
    hits: [
      {
        mediaId: 37,
        filename: 'kimi.mp4',
        startMs: 125000,
        source: 'ASR',
        score: 0.92,
        snippet: '缓存命中更便宜',
      },
    ],
  })
  assert.equal(withTurn[0].title, '对比两期视频里提到的推理成本')

  const renamed = renameKbSession(withTurn, s1.id, '推理成本对比')
  const archived = setSessionArchived(renamed, s1.id, true)
  assert.equal(saveKbSessions(42, archived, storage), true)
  assert.equal(loadKbSessions(99, storage).length, 0)

  const loaded = loadKbSessions(42, storage)
  assert.equal(loaded.length, 1)
  assert.equal(loaded[0].title, '推理成本对比')
  assert.equal(loaded[0].archived, true)

  const md = exportSessionMarkdown(loaded[0])
  assert.match(md, /# 推理成本对比/)
  assert.match(md, /\[E1\] kimi\.mp4（02:05 · ASR · 92%）/)

  const restored = setSessionArchived(loaded, s1.id, false)
  assert.equal(restored[0].archived, false)
  assert.equal(deleteKbSession(restored, s1.id).length, 0)
})

test('linkifyKbCitations converts inline citations while preserving code blocks', () => {
  const html = '<p>见结论 [E1] 与 [E9]</p><pre><code>arr[E1]</code></pre>'
  const linked = linkifyKbCitations(html, 'turn-1', 2)
  assert.ok(linked.includes('data-kb-turn="turn-1" data-kb-evidence="1"'))
  assert.ok(linked.includes('与 [E9]</p>'))
  assert.ok(linked.includes('<pre><code>arr[E1]</code></pre>'))
})

test('backend formatted citations retain labels and links are not nested', () => {
  const html = '<p>[E2 · 会议.mp4 · 01:23:45] [E1 · 发布.mp4 · 00:01]</p><a href="#link">[E2]</a>'
  const linked = linkifyKbCitations(html, 'a', 2)
  assert.equal((linked.match(/data-kb-evidence=/g) || []).length, 2)
  assert.ok(linked.includes('data-kb-evidence="2"'))
  assert.ok(linked.includes('[E2 · 会议.mp4 · 01:23:45]</button>'))
  assert.ok(linked.endsWith('<a href="#link">[E2]</a>'))
})
test('a full browser store must not replace the history with a shorter list', () => {
  let attempts = 0
  assert.equal(
    saveKbSessions(1, [createKbSession()], {
      setItem() {
        attempts++
        throw new Error('quota')
      },
    }),
    false,
  )
  assert.equal(attempts, 1)
})
