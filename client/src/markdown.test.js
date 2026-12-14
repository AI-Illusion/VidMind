import assert from 'node:assert/strict'
import test from 'node:test'
import { extractMathPlaceholders, restoreMathPlaceholders } from './markdown.js'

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
