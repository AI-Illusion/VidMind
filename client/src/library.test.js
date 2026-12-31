import assert from 'node:assert/strict'
import test from 'node:test'
import { subjectFor, timeLabel, titleFor, matchingParts, groupSources } from './library.js'
test('manual categories take priority over filename hints and remain scoped to one video', () => {
  const v = { id: 9, filename: 'P12 Java 并发编程基础 AQS.mp4' }
  assert.equal(subjectFor(v), 'Java 并发')
  assert.equal(subjectFor(v, { 9: '面试' }), '面试')
  assert.equal(subjectFor({ ...v, id: 12 }, { 9: '面试' }), 'Java 并发')
  assert.equal(subjectFor({ filename: '2026.12.18.mp4' }), '未分类')
  assert.equal(titleFor('2026.12.18.MP4'), '2026.12.18')
})
test('video lengths can be missing or longer than one hour', () => {
  assert.equal(timeLabel(Infinity), '')
  assert.equal(timeLabel(0), '00:00')
  assert.equal(timeLabel(3702.999), '1:01:42')
})
test('grouping citations by video preserves the answer numbering', () => {
  const hits = [
    { mediaId: 4, filename: 'first' },
    { mediaId: 7, filename: 'other' },
    { mediaId: '4', filename: 'first' },
  ]
  const groups = groupSources(hits)
  assert.deepEqual(
    groups.map((g) => g.entries.map((e) => e.number)),
    [[1, 3], [2]],
  )
  assert.equal(groups[0].entries[1].hit, hits[2])
})
test('literal snippet matching handles special characters and preserves the original text', () => {
  const s = '<code>.*[E1].*[E1]</code>'
  const parts = matchingParts(s, '.*[E1]')
  assert.equal(parts.filter((p) => p.match).length, 2)
  assert.equal(parts.map((p) => p.text).join(''), s)
  assert.deepEqual(matchingParts(s, ' '), [{ text: s, match: false }])
})
