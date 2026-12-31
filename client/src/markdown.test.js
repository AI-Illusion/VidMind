import assert from 'node:assert/strict'
import test from 'node:test'
import { marked } from 'marked'
import { extractMathPlaceholders, foldNoteAppendix, restoreMathPlaceholders } from './markdown.js'

test('extracts display and inline LaTeX math while preserving code spans and currency', () => {
  const source =
    '价格 $100 不应转换，行内公式 $\\sqrt{d_k}$ 和块级公式：\n\n$$\\text{Attention}(Q,K,V)$$\n\n代码 `$x+y$` 保持原样。'
  const { text, mathItems } = extractMathPlaceholders(source)
  assert.equal(mathItems.length, 2)
  assert.equal(mathItems[0].displayMode, true)
  assert.equal(mathItems[1].displayMode, false)
  assert.match(text, /\$100/)
  assert.match(text, /`\$x\+y\$`/)

  const rendered = restoreMathPlaceholders(text, mathItems)
  assert.match(rendered, /katex/)
  assert.match(rendered, /Attention/)
})

const appendix =
  '---\n\n**原片 / 笔记解读 / 待核实 一览**\n\n| 内容 | 归类 |\n|---|---|\n| 前驱节点 | 笔记解读 |'
const evidence =
  '<details>\n<summary>展开查看：视频时间线与原始证据（1 条原始引文）</summary>\n\n[01:09] 原文\n\n</details>'

test('current notes and history fold a legacy classification table into a single review section', () => {
  for (const title of ['展开查看：待确认说明', '待核实内容（1 项）']) {
    const review = '<details>\n<summary>' + title + '</summary>\n\n- 术语存疑\n\n</details>'
    const note = [
      '完整正文',
      appendix,
      ...(title.startsWith('展开') ? [evidence, review] : [review, evidence]),
    ].join('\n\n')
    const result = foldNoteAppendix(note)
    assert.equal(foldNoteAppendix(result), result)
    const html = marked.parse(result)
    assert.equal(html.match(/<details>/g).length, 2)
    assert.match(
      html,
      /正文<\/p>\s*<details>\s*<summary>待核实内容与原片归类<\/summary>[\s\S]+<table>[\s\S]+<\/table>\s*<\/details>/,
    )
    assert.equal(html.match(/术语存疑/g).length, 1)
    assert.equal(html.match(/前驱节点/g).length, 1)
    assert.ok(result.includes(evidence))
  }
})

test('ordinary comparisons, fenced examples and non-footer tables stay in the body', () => {
  for (const text of [
    appendix.replace('原片 / 笔记解读 / 待核实 一览', '公平锁与非公平锁'),
    appendix.replace('归类', '复杂度'),
    appendix + '\n\n## 下一章',
    '~~~md\n' + appendix + '\n~~~',
  ]) {
    const source = '正文\n\n' + text + '\n\n' + evidence
    assert.equal(foldNoteAppendix(source), source)
  }
})
