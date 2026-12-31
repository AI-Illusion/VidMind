import katex from 'katex'
import { marked } from 'marked'
import { linkTimestampTokens } from './videoTimestamps.js'

const ALLOWED_TAGS = new Set([
  'H1',
  'H2',
  'H3',
  'H4',
  'H5',
  'H6',
  'P',
  'BR',
  'HR',
  'BLOCKQUOTE',
  'UL',
  'OL',
  'LI',
  'STRONG',
  'EM',
  'DEL',
  'CODE',
  'PRE',
  'A',
  'IMG',
  'FIGURE',
  'FIGCAPTION',
  'DETAILS',
  'SUMMARY',
  'TABLE',
  'THEAD',
  'TBODY',
  'TR',
  'TH',
  'TD',
])

/** 保护代码块外的 LaTeX 公式（$$...$$ 与 $...$），避免被 Markdown 解析器拆碎。 */
export function extractMathPlaceholders(markdown) {
  const mathItems = []
  const codeSegments = []
  const withoutCode = markdown.replace(/```[\s\S]*?```|`[^`\n]+`/g, (match) => {
    const idx = codeSegments.push(match) - 1
    return `VIDMINDCODEBLOCK${idx}END`
  })

  const makeToken = (expr, displayMode) => {
    const idx = mathItems.push({ expr: expr.trim(), displayMode }) - 1
    return `VIDMINDMATHTOKEN${idx}END`
  }

  let protectedText = withoutCode.replace(/\$\$([\s\S]+?)\$\$/g, (_, expr) => makeToken(expr, true))
  protectedText = protectedText.replace(/(?<!\\)\$(?!\s)([^$\n]+?)(?<!\s)\$/g, (match, expr) => {
    if (/^\d+(?:[.,]\d+)?$/.test(expr.trim())) return match
    return makeToken(expr, false)
  })

  const restoredCode = protectedText.replace(
    /VIDMINDCODEBLOCK(\d+)END/g,
    (_, idx) => codeSegments[Number(idx)],
  )
  return { text: restoredCode, mathItems }
}

export function restoreMathPlaceholders(html, mathItems) {
  if (!mathItems.length) return html
  return html.replace(/VIDMINDMATHTOKEN(\d+)END/g, (_, idx) => {
    const item = mathItems[Number(idx)]
    if (!item) return ''
    try {
      return katex.renderToString(item.expr, {
        displayMode: item.displayMode,
        throwOnError: false,
        strict: false,
        trust: false,
      })
    } catch {
      return item.expr
    }
  })
}

// Older notes sometimes end in a generated source classification table. Fold only
// this appendix, leaving regular comparisons, code examples and chapter tables intact.
export function foldNoteAppendix(markdown) {
  if (!markdown?.includes('笔记解读') || !markdown.includes('待核实')) return markdown
  const text = markdown.replace(/\r\n?/g, '\n')
  const blocks = marked.lexer(text).filter((block) => block.type !== 'space')
  const index = blocks.findLastIndex(
    (block) =>
      block.type === 'paragraph' &&
      block.text.replace(/\s/g, '') === '**原片/笔记解读/待核实一览**',
  )
  if (index < 1 || blocks[index - 1].type !== 'hr') return markdown
  const table = blocks[index + 1]
  const footer = blocks[index + 2]
  if (
    table?.type !== 'table' ||
    table.header.map((cell) => cell.text).join('|') !== '内容|归类' ||
    footer?.type !== 'html' ||
    !footer.raw.startsWith('<details>\n<summary>')
  )
    return markdown

  const start = text.lastIndexOf(blocks[index - 1].raw, text.lastIndexOf(blocks[index].raw))
  const end = text.indexOf(footer.raw, start)
  if (start < 0 || end < 0) return markdown
  const review =
    /<details>\n<summary>(?:展开查看：待确认说明|待核实内容（\d+ 项）)<\/summary>\n([\s\S]*?)<\/details>/
  const tail = text.slice(end)
  const notes = tail.match(review)?.[1].trim()
  const contents = [notes, blocks[index].raw.trim(), table.raw.trim()].filter(Boolean).join('\n\n')
  return (
    [
      text.slice(0, start).trimEnd(),
      '<details>\n<summary>待核实内容与原片归类</summary>',
      contents,
      '</details>',
      tail.replace(review, '').trim(),
    ]
      .filter(Boolean)
      .join('\n\n') + '\n'
  )
}

export function renderMarkdown(markdown) {
  if (!markdown) return ''

  let cleanText = markdown.replace(/<think>[\s\S]*?<\/think>/gi, '')
  if (cleanText.includes('</think>')) cleanText = cleanText.split('</think>').pop()
  cleanText = cleanText.replace(/<think>[\s\S]*$/i, '')
  if (!cleanText.trim()) return '未生成可显示的正文'

  const { text: prepared, mathItems } = extractMathPlaceholders(foldNoteAppendix(cleanText))
  const template = document.createElement('template')
  template.innerHTML = marked.parser(linkTimestampTokens(marked.lexer(prepared)))
  template.content.querySelectorAll('*').forEach(sanitizeNode)
  enhanceVideoFrames(template.content)
  return restoreMathPlaceholders(template.innerHTML, mathItems)
}

function sanitizeNode(node) {
  if (!ALLOWED_TAGS.has(node.tagName)) {
    node.replaceWith(document.createTextNode(node.textContent || ''))
    return
  }

  for (const attribute of [...node.attributes]) {
    const isAllowedLinkAttr =
      node.tagName === 'A' && (attribute.name === 'href' || attribute.name === 'title')
    const isAllowedImageAttr =
      node.tagName === 'IMG' &&
      (attribute.name === 'src' || attribute.name === 'alt' || attribute.name === 'title')
    if (!isAllowedLinkAttr && !isAllowedImageAttr) {
      node.removeAttribute(attribute.name)
    }
  }

  if (node.tagName === 'IMG') {
    const src = (node.getAttribute('src') || '').trim()
    if (!/^(https?:\/\/|\/)/i.test(src)) {
      node.remove()
      return
    }
    node.setAttribute('loading', 'lazy')
    return
  }

  if (node.tagName !== 'A') return

  const href = node.getAttribute('href') || ''
  if (!/^(https?:|mailto:|\/|#)/i.test(href)) node.removeAttribute('href')
  node.setAttribute('rel', 'noopener noreferrer')
  if (!href.startsWith('#video-t=')) node.setAttribute('target', '_blank')
}

function enhanceVideoFrames(root) {
  root.querySelectorAll('a[href^="#video-t="]').forEach((anchor) => {
    const img = anchor.querySelector('img')
    if (!img) return
    anchor.classList.add('video-frame-card')
    const captionText = (img.getAttribute('alt') || '关键画面').trim()
    const caption = document.createElement('span')
    caption.className = 'video-frame-caption'
    caption.textContent = `▶ ${captionText} · 点击跳转播放`
    anchor.appendChild(caption)
  })
}
