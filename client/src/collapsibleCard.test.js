import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { createRenderer, h, nextTick, ref } from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'

const source = await readFile(new URL('./components/CollapsibleCard.vue', import.meta.url), 'utf8')
const { descriptor } = parse(source)
const compiled = compileScript(descriptor, {
  id: 'collapsible-card-test',
  inlineTemplate: true,
}).content.replace(/from (['"])vue\1/g, `from ${JSON.stringify(import.meta.resolve('vue'))}`)
const { default: CollapsibleCard } = await import(
  `data:text/javascript;base64,${Buffer.from(compiled).toString('base64')}`
)

function host() {
  const element = (type, text = '') => ({ type, text, props: {}, children: [], parent: null })
  const remove = (node) => {
    if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1)
  }
  const insert = (node, parent, anchor = null) => {
    remove(node)
    node.parent = parent
    const index = anchor ? parent.children.indexOf(anchor) : -1
    parent.children.splice(index < 0 ? parent.children.length : index, 0, node)
  }
  const renderer = createRenderer({
    createElement: element,
    createText: (text) => element('text', text),
    createComment: (text) => element('comment', text),
    setText: (node, text) => {
      node.text = text
    },
    setElementText: (node, text) => {
      node.text = text
      node.children = []
    },
    patchProp: (node, key, _previous, value) => {
      node.props[key] = value
    },
    parentNode: (node) => node.parent,
    nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] || null,
    setScopeId: () => {},
    insertStaticContent: (content, parent, anchor) => {
      const node = element('static', content)
      insert(node, parent, anchor)
      return [node, node]
    },
    insert,
    remove,
  })
  return { ...renderer, root: element('root') }
}

const descendants = (node) => [node, ...node.children.flatMap(descendants)]
const textOf = (node) =>
  descendants(node)
    .map((n) => n.text)
    .join('')

test('CollapsibleCard expands and collapses via header and footer and survives live updates', async () => {
  const badge = ref('2 节 · 约 1.8k 字')
  const preview = ref('第一章 核心架构')
  const bodyText = ref('草稿正文内容 v1')

  const view = host()
  const app = view.createApp({
    render: () =>
      h(
        CollapsibleCard,
        {
          title: '当前草稿',
          badge: badge.value,
          preview: preview.value,
          scrollable: true,
          collapseLabel: '收起草稿',
        },
        { default: () => h('p', { class: 'draft-content' }, bodyText.value) },
      ),
  })
  app.mount(view.root)

  const headerBtn = () =>
    descendants(view.root).find(
      (n) => n.type === 'button' && String(n.props.class || '').includes('collapsible-header'),
    )
  const footerBtn = () =>
    descendants(view.root).find(
      (n) =>
        n.type === 'button' && String(n.props.class || '').includes('collapsible-collapse-btn'),
    )

  // Initially collapsed: shows title, badge, preview and 展开; hides slot content.
  assert.equal(headerBtn().props['aria-expanded'], 'false')
  assert.ok(textOf(view.root).includes('当前草稿'))
  assert.ok(textOf(view.root).includes('第一章 核心架构'))
  assert.ok(textOf(view.root).includes('展开'))
  assert.ok(!textOf(view.root).includes('草稿正文内容 v1'))
  assert.equal(footerBtn(), undefined)

  // Click header -> expands and shows content + footer collapse button.
  headerBtn().props.onClick()
  await nextTick()
  assert.equal(headerBtn().props['aria-expanded'], 'true')
  assert.ok(textOf(view.root).includes('草稿正文内容 v1'))
  assert.ok(textOf(view.root).includes('收起草稿'))
  assert.ok(footerBtn())

  // Simulate live 3s polling update while open -> stays open and updates content.
  badge.value = '3 节 · 约 2.9k 字'
  bodyText.value = '草稿正文内容 v2'
  await nextTick()
  assert.equal(headerBtn().props['aria-expanded'], 'true')
  assert.ok(textOf(view.root).includes('草稿正文内容 v2'))
  assert.ok(textOf(view.root).includes('3 节 · 约 2.9k 字'))

  // Click bottom collapse button -> collapses cleanly.
  footerBtn().props.onClick()
  await nextTick()
  assert.equal(headerBtn().props['aria-expanded'], 'false')
  assert.ok(!textOf(view.root).includes('草稿正文内容 v2'))
  assert.equal(footerBtn(), undefined)

  // Expand again then collapse via header toggle.
  headerBtn().props.onClick()
  await nextTick()
  assert.equal(headerBtn().props['aria-expanded'], 'true')
  headerBtn().props.onClick()
  await nextTick()
  assert.equal(headerBtn().props['aria-expanded'], 'false')

  app.unmount()
})
