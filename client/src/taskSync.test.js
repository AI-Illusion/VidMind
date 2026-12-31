import assert from 'node:assert/strict'
import test from 'node:test'
import { effectiveMediaState, matchesLibraryFilter, mergeBackgroundTasks } from './taskSync.js'

test('effectiveMediaState resolves live task, paused, failed, done and idle states', () => {
  assert.equal(effectiveMediaState({ status: 'PROCESSING' }), 'UPLOADING')
  assert.equal(effectiveMediaState({ status: 'FAILED' }), 'FILE_FAILED')
  assert.equal(
    effectiveMediaState(
      { status: 'COMPLETED', analysisState: 'DONE' },
      { type: 'ai', state: 'QUEUED' },
    ),
    'QUEUED',
  )
  assert.equal(
    effectiveMediaState(
      { status: 'COMPLETED', analysisState: 'IDLE' },
      { type: 'ai', state: 'RUNNING' },
    ),
    'ANALYZING',
  )
  assert.equal(
    effectiveMediaState({ status: 'COMPLETED', activeTask: { type: 'transcription' } }),
    'TRANSCRIBING',
  )
  assert.equal(effectiveMediaState({ status: 'COMPLETED', analysisState: 'PAUSED' }), 'PAUSED')
  assert.equal(effectiveMediaState({ status: 'COMPLETED', analysisState: 'FAILED' }), 'FAILED')
  assert.equal(effectiveMediaState({ status: 'COMPLETED', analysisState: 'DONE' }), 'DONE')
  assert.equal(effectiveMediaState({ status: 'COMPLETED' }), 'IDLE')
})

test('matchesLibraryFilter categorizes items accurately across all tabs', () => {
  const analyzing = { status: 'COMPLETED', analysisState: 'ANALYZING' }
  const done = { status: 'COMPLETED', analysisState: 'DONE', documentCount: 2 }
  const idle = { status: 'COMPLETED', analysisState: 'IDLE' }
  const paused = { status: 'COMPLETED', analysisState: 'PAUSED' }
  const failed = { status: 'COMPLETED', analysisState: 'FAILED' }

  assert.equal(matchesLibraryFilter(analyzing, null, 'BUSY'), true)
  assert.equal(matchesLibraryFilter(analyzing, null, 'DONE'), false)
  assert.equal(matchesLibraryFilter(done, null, 'DONE'), true)
  assert.equal(matchesLibraryFilter(idle, null, 'IDLE'), true)
  assert.equal(matchesLibraryFilter(paused, null, 'ATTENTION'), true)
  assert.equal(matchesLibraryFilter(failed, null, 'ATTENTION'), true)
  assert.equal(matchesLibraryFilter(done, null, 'ATTENTION'), false)
})

test('mergeBackgroundTasks deduplicates server tasks and local streams while preserving upload', () => {
  const merged = mergeBackgroundTasks({
    uploading: true,
    uploadProgress: { percent: 45, filename: 'demo.mp4' },
    serverTasks: [
      { id: 'r1', mediaId: 37, filename: 'kimi.mp4', type: 'ai', state: 'RUNNING', phase: '撰稿' },
    ],
    localStreams: [
      { id: 37, type: 'ai', scope: 'goal' },
      { id: 38, type: 'transcription', scope: '' },
    ],
    mediaById: new Map([['38', { id: 38, filename: 'minimax.mp4' }]]),
  })
  assert.equal(merged.length, 3)
  assert.equal(merged[0].type, 'upload')
  assert.equal(merged[1].id, 'r1')
  assert.equal(merged[1].filename, 'kimi.mp4')
  assert.equal(merged[2].type, 'transcription')
  assert.equal(merged[2].filename, 'minimax.mp4')
})
