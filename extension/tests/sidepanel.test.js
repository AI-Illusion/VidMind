import assert from 'node:assert/strict'
import test from 'node:test'

// Exercise the real event handlers with only Chrome and DOM I/O replaced.
class Element {
  constructor() {
    this.value = ''
    this.hidden = true
    this.disabled = false
    this.className = ''
    this.children = []
    this.dataset = {}
    this.handlers = new Map()
    this.classList = {
      toggle: (name, enabled) => {
        const names = new Set(this.className.split(' ').filter(Boolean))
        if (enabled) names.add(name)
        else names.delete(name)
        this.className = [...names].join(' ')
      },
      add: (...names) => names.forEach((name) => this.classList.toggle(name, true)),
      remove: (...names) => names.forEach((name) => this.classList.toggle(name, false)),
    }
  }
  addEventListener(name, handler) {
    this.handlers.set(name, handler)
  }
  replaceChildren(...children) {
    this.children = children
  }
  append(...children) {
    this.children.push(...children)
  }
}

const flush = () => new Promise((resolve) => setImmediate(resolve))

test('401 during import or analysis submission keeps the login view and stops submission', async () => {
  for (const failAt of ['upload', 'submit']) {
    const elements = new Map()
    const element = (id) => {
      if (!elements.has(id)) elements.set(id, new Element())
      return elements.get(id)
    }
    globalThis.document = { getElementById: element, createElement: () => new Element() }
    let token = 'expired-token'
    globalThis.chrome = {
      storage: {
        local: {
          get: async () => ({ authToken: token }),
          set: async (values) => {
            if ('authToken' in values) token = values.authToken
          },
          remove: async () => {
            token = null
          },
        },
      },
      tabs: { query: async () => [] },
    }
    const requests = []
    globalThis.fetch = async (url, options) => {
      requests.push(url)
      if (url.includes('/media/upload-url')) {
        assert.equal(options.body.get('url'), 'https://vimeo.com/1234')
        if (failAt === 'upload') return new Response('expired', { status: 401 })
        return Response.json({ code: 0, message: 'success', data: { id: 7 } })
      }
      if (url.includes('/analysis/ai?')) {
        assert.equal(url.includes('/analysis/route'), false)
        const params = new URLSearchParams(url.split('?')[1])
        assert.equal(params.get('mode'), 'LEARNING')
        assert.equal(params.get('goal'), '按视频内容类型生成结构化图文精讲')
        return new Response('expired', { status: 401 })
      }
      throw new Error(`unexpected request: ${url}`)
    }
    await import(`../sidepanel.js?auth-case=${failAt}`)
    await flush()
    element('video-url').value = 'vimeo.com/1234'
    element('goal').value = ''
    element('mode').value = 'LEARNING'
    await element('submit-btn').handlers.get('click')()
    assert.equal(element('login-view').hidden, false)
    assert.equal(element('ready-view').hidden, true)
    assert.equal(element('running-view').hidden, true)
    assert.equal(element('submit-btn').disabled, false)
    assert.equal(element('result').className, 'result')
    assert.equal(token, null)
    assert.equal(
      requests.some((url) => url.includes('/analysis/route')),
      false,
    )
    if (failAt === 'upload') {
      assert.equal(
        requests.some((url) => url.includes('/analysis/ai?')),
        false,
      )
    }
  }
})
