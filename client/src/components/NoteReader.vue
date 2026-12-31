<template>
  <div
    class="vm-ui note-view"
    :class="{ focused, reading, shown }"
    :style="{ '--fs': fontSize + 'px', '--lh': spacing }"
  >
    <header class="note-head">
      <div class="split">
        <div class="row crumbs">
          <VmBrand /><i></i><button @click="home"><VmIcon name="back" />视频资料库</button
          ><VmIcon name="right" /><span>{{ reading ? '图文笔记' : '视频分析' }}</span>
        </div>
        <div class="row actions">
          <template v-if="reading">
            <button class="type-btn" @click="settings.showModal()" aria-label="阅读设置">Aa</button>
            <button class="focus-btn" @click="focused = !focused" :aria-pressed="focused">
              <VmIcon :name="focused ? 'fold' : 'expand'" />{{ focused ? '退出专注' : '专注阅读' }}
            </button>
            <button v-if="canEdit" @click="$emit('revise')" aria-label="修订文稿">
              <VmIcon name="edit" /><span>修订</span>
            </button>
            <button class="vm-main" @click="$emit('export')" title="导出离线 Markdown">
              <VmIcon name="export" />导出
            </button>
          </template>
          <button class="vm-icon" @click="menu.showModal()" aria-label="更多操作">
            <VmIcon name="more" />
          </button>
        </div>
      </div>
    </header>
    <div class="mobile-tabs" v-if="reading">
      <button @click="openPlayer"><VmIcon name="clip" />原视频</button
      ><button @click="showContents"><VmIcon name="list" />章节目录</button
      ><button @click="askAgain"><VmIcon name="spark" />追问</button>
    </div>
    <div class="note-columns">
      <main class="note-paper">
        <h1>{{ pageTitle || name }}</h1>
        <div class="note-meta row">
          <span class="tag">{{ reading ? '图文笔记' : busy ? '分析中' : '视频分析' }}</span>
          <span v-if="duration"><VmIcon name="clock" />{{ timeLabel(duration) }}</span>
          <span v-if="reading && chapters.length"
            ><VmIcon name="read" />{{ chapters.length }} 个章节</span
          >
          <span v-if="reading && images"><VmIcon name="image" />{{ images }} 张插图</span>
        </div>
        <slot v-if="!reading" />
        <template v-else>
          <div
            ref="article"
            class="markdown-content answer-document"
            @click="onDocumentClick"
            v-html="html"
          ></div>
          <slot name="appendix" />
        </template>
      </main>
      <div class="vm-scrim" v-if="shown" @click="closePanel" />
      <section ref="rail" class="note-rail" aria-label="原视频与目录">
        <div class="close-panel split" v-if="shown">
          <strong>原视频与目录</strong
          ><button class="vm-icon" aria-label="收起视频" @click="closePanel">
            <VmIcon name="close" />
          </button>
        </div>
        <slot name="player" />
        <template v-if="reading">
          <div class="rail-tabs">
            <button :class="{ on: !proof }" @click="proof = false">章节目录</button>
            <button :class="{ on: proof }" @click="proof = true">原片定位</button>
            <button v-if="chapters.length" aria-label="回到当前章节" @click="jump(active, false)">
              <VmIcon name="list" />
            </button>
          </div>
          <div class="rail-scroll" ref="scrollArea">
            <nav v-show="!proof">
              <button
                v-for="(entry, i) in chapters"
                :key="i"
                :aria-current="i === active ? 'location' : undefined"
                @click="jump(i, true)"
              >
                <span>{{ String(i + 1).padStart(2, '0') }}</span>{{ entry.title }}
                <time>{{ entry.seconds == null ? '' : timeLabel(entry.seconds) }}</time>
              </button>
              <p v-if="!chapters.length">当前文稿没有章节标题，可在「原片定位」中搜索。</p>
            </nav>
            <div v-show="proof"><slot name="search" /></div>
          </div>
          <slot name="follow" />
        </template>
      </section>
    </div>
    <dialog
      ref="settings"
      class="vm-dialog note-settings"
      aria-label="阅读设置"
      @click.self="settings.close()"
    >
      <header class="split">
        <h2>阅读设置</h2>
        <button class="vm-icon" @click="settings.close()" aria-label="关闭">
          <VmIcon name="close" />
        </button>
      </header>
      <b>正文字号</b>
      <div class="sizes">
        <button
          v-for="(size, i) in [15, 16.5, 18.5]"
          :key="i"
          :aria-pressed="size === fontSize"
          @click="fontSize = size"
        >
          {{ ['小', '标准', '大'][i] }}
        </button>
      </div>
      <b>段落行距</b>
      <div class="sizes">
        <button
          v-for="(s, i) in [1.65, 1.95, 2.2]"
          :key="i"
          :aria-pressed="s === spacing"
          @click="spacing = s"
        >
          {{ ['紧凑', '舒适', '宽松'][i] }}
        </button>
      </div>
      <button class="vm-main" @click="settings.close()">完成</button>
    </dialog>
    <dialog ref="menu" class="vm-dialog note-menu" aria-label="更多操作" @click.self="menu.close()">
      <header class="split">
        <h2>更多操作</h2>
        <button class="vm-icon" @click="menu.close()" aria-label="关闭">
          <VmIcon name="close" />
        </button>
      </header>
      <template v-if="reading">
        <button
          @click="
            () => {
              menu.close()
              $emit('copy')
            }
          "
        >
          <VmIcon name="copy" />复制结果
        </button>
        <button
          @click="
            () => {
              menu.close()
              $emit('restart')
            }
          "
        >
          <VmIcon name="reuse" />更换产物
        </button>
      </template>
      <button
        @click="
          () => {
            menu.close()
            tasks()
          }
        "
      >
        <VmIcon name="timer" />后台任务
      </button>
      <button @click="toggleTheme">
        <VmIcon :name="theme === 'dark' ? 'sun' : 'moon'" />切换明暗主题
      </button>
      <button
        @click="
          () => {
            menu.close()
            logout()
          }
        "
      >
        <VmIcon name="logout" />退出登录
      </button>
    </dialog>
    <dialog
      class="vm-dialog note-zoom"
      ref="zoom"
      aria-label="查看笔记插图"
      @click.self="zoom.close()"
    >
      <img :src="large.src" :alt="large.alt" v-if="large.src" />
      <div class="split">
        <button
          v-if="large.seconds != null"
          @click="
            () => {
              zoom.close()
              $emit('seek', large.seconds)
            }
          "
        >
          <VmIcon name="play" />回看 {{ timeLabel(large.seconds) }}</button
        ><button @click="zoom.close()">关闭</button>
      </div>
    </dialog>
  </div>
</template>
<script setup>
import { ref, computed, inject, onMounted, onUnmounted, watch, nextTick } from 'vue'
import VmIcon from './VmIcon.vue'
import VmBrand from './VmBrand.vue'
import { timeLabel, titleFor } from '../library.js'
const props = defineProps({
  title: String,
  html: String,
  reading: Boolean,
  canEdit: Boolean,
  duration: Number,
  busy: Boolean,
})
const emit = defineEmits(['revise', 'restart', 'export', 'copy', 'seek'])
const { home, theme, toggleTheme, tasks, logout } = inject('workspace')
const article = ref(),
  rail = ref(),
  scrollArea = ref(),
  settings = ref(),
  menu = ref(),
  zoom = ref(),
  large = ref({})
const fontSize = ref(16.5),
  spacing = ref(1.95),
  focused = ref(false),
  shown = ref(false),
  proof = ref(false)
const name = computed(() => titleFor(props.title?.replace(/^Video Agent\s*·\s*/i, '')))
const pageTitle = ref(''),
  chapters = ref([]),
  images = ref(0),
  active = ref(0)
let nodes = [],
  tick = 0
const compact = matchMedia('(max-width:900px)')
function closePanel() {
  shown.value = false
}
function openPlayer() {
  focused.value = false
  if (compact.matches && props.reading) shown.value = true
}
function showContents() {
  proof.value = false
  openPlayer()
  nextTick(reveal)
}
function askAgain() {
  openPlayer()
  nextTick(() => rail.value?.querySelector('textarea')?.focus())
}
function jump(i, play) {
  const target = nodes[i]
  if (!target) return
  proof.value = false
  target.scrollIntoView({ block: 'start' })
  active.value = i
  if (play && chapters.value[i].seconds != null) emit('seek', chapters.value[i].seconds)
  closePanel()
}
function reveal() {
  const row = scrollArea.value?.querySelector('[aria-current]')
  if (!row || proof.value) return
  const b = row.getBoundingClientRect(),
    parent = scrollArea.value.getBoundingClientRect()
  if (b.top < parent.top || b.bottom > parent.bottom)
    scrollArea.value.scrollTop += b.top - parent.top - 10
}
function updateActive() {
  tick = 0
  if (!nodes.length) return
  let i = nodes.findLastIndex((node) => node.getBoundingClientRect().top <= 154)
  if (
    window.scrollY > 0 &&
    window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 4
  )
    i = nodes.length - 1
  i = Math.max(0, i)
  if (active.value !== i) {
    active.value = i
    nextTick(reveal)
  }
}
function onScroll() {
  if (!tick) tick = requestAnimationFrame(updateActive)
}
const timeOf = (a) => (a ? Number(a.hash.slice('#video-t='.length)) : null)
function indexDocument() {
  const root = article.value
  nodes = []
  chapters.value = []
  images.value = 0
  pageTitle.value = ''
  active.value = 0
  if (!root || !props.reading) return
  const first = root.firstElementChild
  if (
    first?.tagName === 'H1' &&
    !first.querySelector('a,img') &&
    root.querySelectorAll(':scope > h1').length === 1
  ) {
    pageTitle.value = first.textContent.trim()
    first.hidden = true
  }
  const intro = pageTitle.value ? first.nextElementSibling : first
  if (intro?.tagName === 'P' && !intro.querySelector('img,code') && intro.textContent.length < 320)
    intro.classList.add('note-lead')
  images.value = root.querySelectorAll('img').length
  for (const level of ['h1', 'h2', 'h3', 'h4']) {
    nodes = [...root.querySelectorAll(':scope > ' + level)].filter((n) => !n.hidden)
    if (nodes.length) break
  }
  chapters.value = nodes.map((node, i) => {
    let link = null
    for (let p = node; p && p !== nodes[i + 1]; p = p.nextElementSibling) {
      link = p.querySelector('a[href^="#video-t="]')
      if (link) break
    }
    const text = node.cloneNode(true)
    text.querySelectorAll('a[href^="#video-t="]').forEach((a) => a.remove())
    const label = text.textContent.trim()
    const title = label.replace(
      /^(?:第[一二三四五六七八九十百零\d]+[章节]|[一二三四五六七八九十百零\d]+[、.．](?!\d))\s*/,
      '',
    )
    if (title === label && !/^\d+\s/.test(label) && label !== '追问')
      node.dataset.order = String(i + 1).padStart(2, '0')
    node.classList.add('chapter-start')
    return { title: title || label || '正文', seconds: timeOf(link) }
  })
  onScroll()
}
function onDocumentClick(e) {
  const a = e.target.closest('a[href^="#video-t="]')
  const img = e.target.closest('img')
  if (!img && !a) return
  e.preventDefault()
  if (img) {
    large.value = { src: img.src, alt: img.alt, seconds: timeOf(a) }
    zoom.value.showModal()
  } else emit('seek', timeOf(a))
}
function resize() {
  focused.value = false
  closePanel()
  onScroll()
}
function escape(e) {
  if (e.key === 'Escape' && !document.querySelector('dialog[open]')) {
    if (shown.value) closePanel()
    else focused.value = false
  }
}
watch([() => props.html, () => props.reading], indexDocument, { flush: 'post' })
watch(
  () => props.reading,
  () => {
    resize()
    proof.value = false
  },
)
watch(focused, (on) => {
  if (on) rail.value?.querySelector('video')?.pause()
})
onMounted(() => {
  indexDocument()
  window.addEventListener('scroll', onScroll, { passive: true })
  window.addEventListener('keydown', escape)
  compact.addEventListener('change', resize)
})
onUnmounted(() => {
  cancelAnimationFrame(tick)
  window.removeEventListener('scroll', onScroll)
  window.removeEventListener('keydown', escape)
  compact.removeEventListener('change', resize)
})
defineExpose({ openPlayer, closePanel })
</script>

<style>
.note-view {
  --rh: 68px;
  --rail: clamp(360px, 33.4vw, 476px);
  color: var(--ink);
}
.note-head {
  position: sticky;
  top: 0;
  z-index: 9;
  background: var(--bg-glass);
  backdrop-filter: blur(15px);
  border-bottom: 1px solid var(--edge);
}
.note-head > .split {
  height: calc(var(--rh) - 1px);
  max-width: 1620px;
  margin: auto;
  padding: 0 clamp(22px, 3vw, 52px);
}
.note-head .crumbs {
  gap: 11px;
  color: var(--sub);
}
.note-head .crumbs i {
  height: 20px;
  width: 1px;
  background: var(--edge);
  margin: 0 10px;
}
.note-head .crumbs > span {
  color: var(--text-body);
}
.note-head .crumbs > .vm-i {
  width: 14px;
  opacity: 0.7;
}
.note-head .crumbs > button:not(.vm-brand) .vm-i {
  display: none;
}
.note-head .actions {
  gap: 9px;
}
.note-head .actions button {
  height: 36px;
  padding-inline: 11px;
  border-radius: 9px;
}
.note-head .actions button:not(.vm-main) {
  color: var(--text-body);
}
.note-head button:not(.vm-main):hover,
.note-head .actions .focus-btn[aria-pressed='true'] {
  color: var(--accent);
  background: var(--hover);
}
.note-head .actions .type-btn {
  font:
    600 18px Georgia,
    serif;
}
.note-head .actions .vm-main {
  padding-inline: 16px;
}
.note-columns {
  display: grid;
  grid-template-columns: minmax(0, 1fr) var(--rail);
  margin: auto;
  max-width: 1560px;
}
.note-paper {
  width: min(calc(100% - clamp(80px, 11vw, 190px)), 790px);
  padding: clamp(40px, 3.6vw, 62px) 0 110px;
  min-width: 0;
  margin: 0 auto;
  overflow-wrap: anywhere;
}
.note-paper > h1 {
  color: var(--ink);
  font-size: clamp(28px, 2.45vw, 37px);
  line-height: 1.35;
  letter-spacing: -0.75px;
}
.note-meta {
  margin: 15px 0 30px;
  gap: 20px;
  row-gap: 8px;
  font-size: 13px;
  color: var(--sub);
  flex-wrap: wrap;
}
.note-meta span {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.note-meta .vm-i {
  width: 16px;
  height: 16px;
}
.note-meta .tag {
  font-size: 12px;
  background: var(--weak);
  color: var(--accent);
  padding: 2px 9px;
  border-radius: 6px;
}
.note-view .answer-document {
  font-size: var(--fs);
  line-height: var(--lh);
}
.note-view .answer-document .note-lead {
  border-radius: 12px;
  margin: 0 0 35px;
  padding: 17px 22px 18px 48px;
  background: linear-gradient(
    100deg,
    color-mix(in srgb, var(--weak) 77%, var(--card)),
    var(--paper)
  );
  color: var(--text-body);
  font-size: calc(var(--fs) - 1px);
  line-height: 1.86;
  position: relative;
}
.note-lead:before {
  content: '✧';
  position: absolute;
  left: 19px;
  top: 10px;
  color: var(--accent);
  font-size: 24px;
}
.note-view .answer-document .chapter-start {
  font-size: calc(var(--fs) + 7px);
  font-weight: 675;
  letter-spacing: -0.36px;
  line-height: 1.48;
  border: none;
  padding: 0;
  margin: 35px 0 16px;
  scroll-margin-top: calc(var(--rh) + 30px);
}
.note-view .answer-document .chapter-start[data-order]:before {
  content: attr(data-order);
  margin-right: 12px;
  color: var(--accent);
  font-variant-numeric: tabular-nums;
}
.note-view .answer-document h3 {
  font-size: 1.12em;
}
.note-view .answer-document a[href^='#video-t=']:not(.video-frame-card) {
  border: none;
  font-size: 12px;
  padding: 1px 6px;
  vertical-align: 1px;
  color: var(--accent);
  margin-inline: 3px;
}
.note-view .answer-document a[href^='#video-t=']:not(.video-frame-card):hover {
  color: var(--button);
  background: #365cc8;
}
.note-view .markdown-content img {
  max-width: 100%;
  border-radius: 10px;
  cursor: zoom-in;
}
.note-view .answer-document .video-frame-card img {
  max-height: 540px;
  border-radius: 0;
}
.note-view .answer-document .video-frame-caption {
  text-align: center;
  background: var(--paper);
  font-size: 13px;
  color: var(--sub);
}
.note-view .answer-document .video-frame-caption:hover {
  color: var(--accent);
}
.note-view .answer-document details,
.note-view .agent-inspector {
  font-size: 14px;
  margin: 20px 0;
  overflow-wrap: anywhere;
}
.note-rail {
  position: sticky;
  top: var(--rh);
  max-height: calc(100dvh - var(--rh));
  height: calc(100dvh - var(--rh));
  display: flex;
  flex-direction: column;
  min-width: 0;
  background: var(--paper);
  border-left: 1px solid var(--edge);
  padding: clamp(20px, 2.2vw, 34px) clamp(20px, 2vw, 32px) 25px;
  overflow: auto;
}
.note-rail .video-evidence {
  flex: none;
  margin: 0;
  border-radius: 14px;
}
.note-rail .rail-tabs {
  display: flex;
  align-items: center;
  gap: 27px;
  margin-top: 18px;
  border-bottom: 1px solid var(--line);
}
.rail-tabs button {
  font-size: 15px;
  font-weight: 500;
  height: 49px;
  color: var(--sub);
  border-bottom: 2px solid transparent;
}
.rail-tabs button.on {
  color: var(--accent);
  font-weight: 620;
  border-bottom-color: var(--accent);
}
.rail-tabs button:last-child {
  margin-left: auto;
}
.rail-scroll {
  flex: 1;
  overflow: auto;
  overscroll-behavior: contain;
  min-height: 108px;
  scrollbar-width: thin;
  padding-top: 15px;
}
.rail-scroll nav {
  display: grid;
  gap: 5px;
}
.rail-scroll nav button {
  min-height: 48px;
  justify-content: flex-start;
  gap: 12px;
  padding: 10px 13px;
  border-radius: 10px;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  color: var(--text-body);
  font-size: 14.5px;
}
.rail-scroll nav span,
.rail-scroll time {
  color: var(--sub);
  font:
    550 13px 'Segoe UI',
    sans-serif;
}
.rail-scroll time {
  margin-left: auto;
  white-space: nowrap;
}
.rail-scroll nav button:hover {
  background: var(--hover);
}
.rail-scroll nav button[aria-current] {
  color: var(--accent);
  background: var(--weak);
  font-weight: 640;
}
.rail-scroll [aria-current] :is(time, span) {
  color: inherit;
}
.rail-scroll .evidence-search {
  margin: 0;
}
.rail-scroll .evidence-search-form {
  display: flex;
  gap: 6px;
}
.rail-scroll .evidence-search-form input {
  min-width: 0;
  flex: 1;
}
.rail-scroll .evidence-search-results {
  overflow: visible;
  max-height: none;
}
.note-rail .follow-up-box {
  position: relative;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 9px;
  background: var(--card);
  border: 1px solid var(--line);
  padding: 10px 11px 10px 15px;
  border-radius: 14px;
  margin-top: 17px;
  color: var(--accent);
  box-shadow: 0 4px 13px #334b7c08;
}
.note-rail .follow-up-box:focus-within {
  border-color: var(--accent-border);
  box-shadow: 0 0 0 3px var(--weak);
}
.note-rail .follow-up-box textarea {
  border: 0;
  color: var(--ink);
  outline: none;
  background: none;
  box-shadow: none;
  resize: none;
  font: inherit;
  font-size: 14px;
  padding: 6px 0;
  min-height: 34px;
  height: 34px;
  field-sizing: content;
  max-height: 120px;
}
.note-rail .follow-up-box textarea:focus {
  height: 74px;
}
.note-rail .follow-up-box button {
  width: auto;
  min-width: 34px;
  height: 34px;
  align-self: center;
  padding: 0 8px;
  color: white;
  border-radius: 9px;
}
.note-rail .follow-up-preview {
  color: var(--ink);
  background: var(--card);
  font-size: 14px;
  border: 0;
  padding: 0;
  max-height: 24dvh;
}
.note-rail .follow-up-progress {
  gap: 6px;
}
.follow-up-progress [role='status'] {
  max-width: 68%;
}
.note-settings .sizes {
  display: flex;
  gap: 8px;
  margin: 12px 0 18px;
}
.note-settings .sizes button {
  flex: 1;
  border: 1px solid var(--edge);
  height: 40px;
  border-radius: 9px;
}
.note-settings button[aria-pressed='true'] {
  background: var(--weak);
  color: var(--accent);
}
.note-menu > button {
  width: 100%;
  justify-content: flex-start;
  gap: 12px;
  padding: 12px;
  border-radius: 8px;
}
.note-menu > button:hover {
  background: var(--paper);
}
.note-zoom {
  width: min(94vw, 1150px);
  padding: 12px;
}
.note-zoom img {
  width: 100%;
  max-height: 75dvh;
  object-fit: contain;
}
.note-zoom .split {
  padding: 8px;
}
.mobile-tabs {
  display: none;
}
.focused .note-columns {
  grid-template-columns: 1fr;
}
.focused .note-rail {
  display: none;
}
@media (max-height: 760px) and (min-width: 901px) {
  .note-rail {
    padding-block: 15px;
  }
  .note-rail .rail-tabs {
    margin-top: 7px;
  }
  .rail-tabs button {
    height: 42px;
  }
  .rail-scroll nav button {
    min-height: 38px;
    padding-block: 8px;
  }
  .rail-scroll nav {
    gap: 2px;
  }
}
@media (max-width: 1100px) {
  .note-view {
    --rail: 342px;
  }
  .note-paper {
    width: calc(100% - 68px);
  }
  .rail-scroll nav button {
    gap: 9px;
    font-size: 14px;
    padding: 10px;
  }
}
@media (max-width: 900px) {
  .note-view {
    --rh: 58px;
  }
  .note-head > .split {
    padding-inline: 16px;
  }
  .note-head .actions {
    gap: 4px;
  }
  .note-head .actions button {
    padding-inline: 7px;
  }
  .note-head .crumbs > span,
  .note-head .crumbs > .vm-i,
  .note-head .focus-btn,
  .note-head .actions button span {
    display: none;
  }
  .note-columns {
    display: flex;
    flex-direction: column;
  }
  .note-paper {
    width: min(100% - 42px, 700px);
    padding: 28px 0 80px;
  }
  .note-rail {
    position: static;
    height: auto;
    padding: 16px;
    order: -1;
    width: 100%;
    border: none;
  }
  .note-view.reading .note-rail {
    display: none;
  }
  .note-view.shown .note-rail {
    display: flex;
    position: fixed;
    top: auto;
    bottom: 0;
    right: 0;
    width: min(100%, 465px);
    z-index: 42;
    max-height: 94dvh;
    height: 90dvh;
    padding: 9px 18px 15px;
    border-radius: 17px 17px 0 0;
  }
  .close-panel {
    margin-bottom: 9px;
  }
  .mobile-tabs {
    display: flex;
    align-items: center;
    gap: 6vw;
    justify-content: center;
    font-size: 13px;
    color: var(--sub);
    height: 43px;
    position: sticky;
    top: var(--rh);
    background: var(--paper);
    z-index: 8;
    border-bottom: 1px solid var(--edge);
  }
  .note-view .answer-document .chapter-start {
    scroll-margin-top: 117px;
  }
  .note-rail .rail-tabs {
    margin-top: 5px;
  }
  .rail-tabs button {
    height: 40px;
  }
  .rail-scroll {
    padding-top: 9px;
  }
  .rail-scroll nav button {
    min-height: 40px;
  }
}
@media (max-width: 615px) {
  .note-head .crumbs .vm-brand,
  .note-head .crumbs i {
    display: none;
  }
  .note-head .crumbs > button:not(.vm-brand) .vm-i {
    display: inline;
  }
  .note-head .actions .vm-main {
    padding: 0 10px;
    height: 33px;
  }
  .note-paper > h1 {
    font-size: 25px;
  }
  .note-meta {
    margin: 13px 0 23px;
    font-size: 12px;
    gap: 10px;
  }
  .note-view .answer-document .chapter-start {
    font-size: calc(var(--fs) + 4px);
    margin: 25px 0 13px;
  }
  .note-view .answer-document .note-lead {
    padding: 13px 14px 13px 39px;
    font-size: calc(var(--fs) - 1.5px);
  }
  .note-lead:before {
    top: 7px;
    left: 11px;
  }
}
@media (max-width: 900px) and (max-height: 560px) {
  .shown .note-rail video {
    max-height: 30dvh;
  }
}
</style>
