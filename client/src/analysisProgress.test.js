import assert from 'node:assert/strict'
import test from 'node:test'
import { computeAnalysisProgress } from './analysisProgress.js'

test('computeAnalysisProgress immediately shows visible queued progress before media counts arrive', () => {
  const result = computeAnalysisProgress({
    snapshot: null,
    stage: 'QUEUED',
    statusMessage: '任务已提交，正在排队进入 Agent 流水线',
  })
  assert.equal(result.activeStep, 0)
  assert.equal(result.percent, undefined)
  assert.equal(result.steps.length, 4)
  assert.equal(result.steps[0].state, 'active')
  assert.equal(result.rows.length, 0)
})

test('computeAnalysisProgress shows separate ASR and OCR progress accurately', () => {
  const result = computeAnalysisProgress({
    snapshot: {
      phase: '并行识别语音与画面',
      counts: {
        asrTotal: 10,
        asrDone: 5,
        asrRetries: 1,
        ocrTotal: 20,
        ocrDone: 10,
        ocrCacheHits: 4,
      },
    },
    stage: 'VIDEO_CONTEXT',
  })
  assert.equal(result.activeStep, 1)
  assert.equal(result.percent, undefined)
  assert.equal(result.steps[0].state, 'done')
  assert.equal(result.steps[1].state, 'active')
  assert.equal(result.rows.length, 2)
  assert.equal(result.rows[0].percent, 50)
  assert.equal(result.rows[0].retries, 1)
  assert.equal(result.rows[1].hits, 4)
})

test('computeAnalysisProgress advances cleanly into Agent stage when context is reused', () => {
  const result = computeAnalysisProgress({
    snapshot: { phase: '调查证据与撰写文稿', counts: {} },
    stage: 'AGENT_LOOP',
    statusMessage: '第 5 步 · writeSection 已完成',
    actions: ['第 1 步 · searchEvidence', '第 5 步 · writeSection 已完成'],
    tasks: [
      { id: 't1', status: 'DONE' },
      { id: 't2', status: 'DONE' },
      { id: 't3', status: 'OPEN' },
      { id: 't4', status: 'OPEN' },
    ],
  })
  assert.equal(result.activeStep, 3)
  assert.equal(result.percent, undefined)
  assert.equal(result.steps[2].state, 'done')
  assert.equal(result.steps[3].state, 'active')
  assert.equal(result.stepLabel, '第 5 步')
  assert.equal(result.rows.length, 1)
  assert.equal(result.rows[0].key, 'tasks')
  assert.equal(result.rows[0].done, 2)
  assert.equal(result.rows[0].total, 4)
})

test('computeAnalysisProgress supports 3-stage prepare mode for video insight', () => {
  const result = computeAnalysisProgress({
    snapshot: { phase: '生成概览与推荐', counts: { asrTotal: 4, asrDone: 4 } },
    mode: 'prepare',
  })
  assert.equal(result.steps.length, 3)
  assert.equal(result.activeStep, 2)
  assert.equal(result.percent, undefined)
})

test('tool steps do not imply completion and unresolved work never counts as done', () => {
  const state = computeAnalysisProgress({
    stage: 'AGENT_LOOP',
    snapshot: {
      counts: {
        agentSteps: 333,
        chapters: 3,
        chunkDone: 999,
        chunkTotal: 1000,
        tasksTotal: 4,
        tasksDone: 1,
        tasksExcluded: 1,
        tasksUnresolved: 1,
      },
    },
  })
  assert.equal(state.percent, undefined)
  assert.equal(state.rows[0].percent, 99)
  assert.equal(state.rows[1].percent, 25)
  assert.equal(state.rows[1].unresolved, 1)
  assert.equal(state.stepLabel, '已写 3 章 · 第 333 步')
})
test('resumed tasks do not override media processing', () => {
  const state = computeAnalysisProgress({
    snapshot: { phase: '识别语音', counts: { asrTotal: 3 } },
    tasks: [{ status: 'DONE' }],
    actions: ['第 20 步'],
  })
  assert.equal(state.activeStep, 1)
  assert.equal(state.rows.length, 1)
})

test('chunk creation takes priority over a stale loop event', () => {
  const state = computeAnalysisProgress({
    stage: 'AGENT_LOOP',
    snapshot: { phase: '整理知识目录与证据', counts: { chunkTotal: 9, chunkDone: 3 } },
  })
  assert.equal(state.activeStep, 2)
  assert.equal(state.rows[0].percent, 33)
})
