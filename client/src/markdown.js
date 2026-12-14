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

export function renderMarkdown(markdown) {
  if (!markdown) return ''

  let cleanText = markdown.replace(/<think>[\s\S]*?<\/think>/gi, '')
  if (cleanText.includes('</think>')) cleanText = cleanText.split('</think>').pop()
  cleanText = cleanText.replace(/<think>[\s\S]*$/i, '')
  if (!cleanText.trim()) return '未生成可显示的正文'

  const { text: prepared, mathItems } = extractMathPlaceholders(cleanText)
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
