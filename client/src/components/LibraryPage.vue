<template>
  <div class="vm-ui library-home" @keydown.esc="drawer = false">
    <div class="vm-scrim" v-if="drawer" @click="drawer = false"></div>
    <WorkspaceNav
      class="lib-nav"
      :class="{ shown: drawer }"
      :mobile="narrow"
      :filtered="!!category"
      @close="drawer = false"
      @all="reset"
    >
      <span class="topic-label">课程分类</span>
      <button
        v-for="([name, n], index) in categories"
        :key="name"
        class="nav-action"
        :class="{ selected: name === category }"
        @click="chooseCategory(name)"
      >
        <i :style="{ background: dots[index % dots.length] }"></i><span>{{ name }}</span
        ><small>{{ n }}</small>
      </button>
      <p class="topic-label" v-if="!categories.length">上传视频后自动分类</p>
    </WorkspaceNav>
    <div class="lib-page">
      <div class="lib-top split">
        <VmBrand />
        <div class="row">
          <button @click="ask()"><VmIcon name="chat" />跨视频问答</button
          ><button class="vm-icon" aria-label="打开菜单" @click="drawer = true">
            <VmIcon name="list" />
          </button>
        </div>
      </div>
      <div class="lib-wrap">
        <header class="split lib-header">
          <h1>{{ category || '视频资料库' }}</h1>
          <label class="lib-search"
            ><VmIcon name="search" /><input
              type="search"
              ref="search"
              v-model="query"
              placeholder="搜索视频…"
              aria-label="搜索视频"
            /><kbd>/</kbd></label
          >
          <button class="vm-main" @click="showUpload">
            <VmIcon name="plus" />{{ uploading ? '上传中' : resume ? '继续上传' : '上传视频' }}
          </button>
        </header>
        <div class="lib-banner" aria-hidden="true">
          <BlueLandscape />
        </div>
        <slot name="audio" />
        <div class="split lib-tools">
          <div class="lib-filters row">
            <template v-for="[id, name] in filters" :key="id">
              <button
                v-if="id !== 'ATTENTION' || counts[id] || filter === id"
                :aria-pressed="filter === id"
                @click="filter = id"
              >
                {{ name }} <small>{{ counts[id] }}</small>
              </button>
            </template>
          </div>
          <div class="row lib-sort">
            <button
              @click="oldest = !oldest"
              :title="hasMore ? '按已加载视频的上传时间排序' : '按上传时间排序'"
            >
              <VmIcon name="sort" />{{ oldest ? '最早上传' : '最近上传' }}
            </button>
            <div class="lib-switch row">
              <button
                v-for="layout in ['grid', 'list']"
                :key="layout"
                :aria-label="layout === 'grid' ? '网格视图' : '列表视图'"
                :aria-pressed="layout === view"
                @click="view = layout"
              >
                <VmIcon :name="layout" />
              </button>
            </div>
          </div>
        </div>
        <div class="lib-grid" :class="{ 'is-list': view === 'list' }">
          <MediaCard
            v-for="item in visible"
            :key="item.id"
            :item="item"
            :task="tasks.get(String(item.id))"
            :deleting="deleting === item.id"
            @delete="$emit('delete', item)"
            @download="$emit('download', item)"
            @transcribe="$emit('transcribe', item.id)"
            @analyze="$emit('analyze', item)"
          >
            <template #preview><VideoPreview :item="item" show-time /></template>
            <template #options><button @click="editCategory(item)">修改分类</button></template>
          </MediaCard>
        </div>
        <div class="lib-empty" v-if="!user">
          <p>登录后可上传视频、阅读笔记和跨视频提问。</p>
          <button class="vm-main" @click="login">登录 / 注册</button>
        </div>
        <div class="lib-empty" v-else-if="error">
          <p role="alert">{{ error }}</p>
          <button @click="$emit('refresh')">重新加载</button>
        </div>
        <div class="lib-empty" v-else-if="!visible.length">
          <p v-if="loading">正在读取视频…</p>
          <template v-else-if="query || filter !== 'ALL' || category"
            ><p>当前筛选下暂无视频</p>
            <button @click="reset">重置筛选</button></template
          >
          <template v-else
            ><p>资料库里还没有视频</p>
            <button class="vm-main" @click="showUpload">上传第一个视频</button></template
          >
        </div>
        <div v-if="hasMore" class="load-more-row">
          <button class="secondary-btn" @click="$emit('more')" :disabled="loading">
            {{ loading ? '正在加载…' : '加载更多视频' }}
          </button>
        </div>
      </div>
    </div>
    <dialog
      ref="upload"
      class="vm-dialog lib-upload"
      aria-label="上传视频"
      @click.self="upload.close()"
    >
      <header class="split">
        <h2>上传视频</h2>
        <button class="vm-icon" aria-label="关闭" @click="upload.close()">
          <VmIcon name="close" />
        </button>
      </header>
      <slot />
    </dialog>
    <dialog class="vm-dialog" ref="editor" aria-label="修改分类">
      <form @submit.prevent="saveCategory">
        <div class="split">
          <h2>修改分类</h2>
          <button type="button" class="vm-icon" @click="editor.close()" aria-label="关闭">
            <VmIcon name="close" />
          </button>
        </div>
        <input
          class="vm-field"
          style="margin-block: 18px"
          list="topics"
          v-model="newTopic"
          maxlength="32"
          aria-label="分类名称"
          placeholder="留空恢复自动分类"
        />
        <datalist id="topics">
          <option v-for="[name] in categories" :key="name">{{ name }}</option>
        </datalist>
        <div class="split">
          <small>分类保存在当前浏览器</small><button class="vm-main">保存</button>
        </div>
      </form>
    </dialog>
  </div>
</template>
<script setup>
import { computed, inject, ref, onMounted, onUnmounted, watch } from 'vue'
import MediaCard from './MediaCard.vue'
import VideoPreview from './VideoPreview.vue'
import WorkspaceNav from './WorkspaceNav.vue'
import VmIcon from './VmIcon.vue'
import VmBrand from './VmBrand.vue'
import BlueLandscape from './BlueLandscape.vue'
import { matchesLibraryFilter } from '../taskSync.js'
import { subjectFor } from '../library.js'
const props = defineProps({
  videos: Array,
  tasks: Map,
  loading: Boolean,
  hasMore: Boolean,
  error: String,
  deleting: [Number, String],
  uploading: Boolean,
  resume: Boolean,
})
defineEmits(['more', 'refresh', 'transcribe', 'delete', 'download', 'analyze'])
const query = defineModel({ type: String, default: '' })
const { user, login, ask, notify } = inject('workspace')
const drawer = ref(false),
  upload = ref(),
  editor = ref(),
  search = ref()
const view = ref('grid'),
  filter = ref('ALL'),
  oldest = ref(false)
const category = ref(''),
  custom = ref({}),
  editId = ref(),
  newTopic = ref('')
const dots = ['#539382', '#d7a04f', '#7f85cd', '#588fcf', '#d08589', '#5dbaa9']
const filters = [
  ['ALL', '全部'],
  ['DONE', '已出稿'],
  ['BUSY', '处理中'],
  ['IDLE', '待分析'],
  ['ATTENTION', '暂停 / 异常'],
]
const storageKey = computed(
  () => 'vidmind:categories:' + (user.value?.id || user.value?.username || ''),
)
watch(
  storageKey,
  () => {
    category.value = ''
    custom.value = {}
    try {
      const stored = JSON.parse(localStorage.getItem(storageKey.value))
      if (stored && typeof stored === 'object') custom.value = stored
    } catch {}
    if (!user.value) {
      upload.value?.close()
      editor.value?.close()
    }
  },
  { immediate: true },
)
const categories = computed(() => {
  const counts = new Map()
  for (const item of props.videos) {
    const name = subjectFor(item, custom.value)
    counts.set(name, (counts.get(name) || 0) + 1)
  }
  return [...counts]
})
function editCategory(item) {
  editId.value = item.id
  newTopic.value = subjectFor(item, custom.value)
  editor.value.showModal()
}
function saveCategory() {
  const value = newTopic.value.trim()
  if (value) custom.value[editId.value] = value
  else delete custom.value[editId.value]
  try {
    localStorage.setItem(storageKey.value, JSON.stringify(custom.value))
  } catch {
    notify('浏览器无法保存分类', true)
  }
  editor.value.close()
  category.value = ''
}
function chooseCategory(name) {
  category.value = name
  filter.value = 'ALL'
  drawer.value = false
}
function reset() {
  query.value = ''
  chooseCategory('')
}
const matches = computed(() =>
  props.videos.filter(
    (item) =>
      (!category.value || subjectFor(item, custom.value) === category.value) &&
      item.filename?.toLowerCase().includes(query.value.trim().toLowerCase()),
  ),
)
function isMatch(item, id) {
  return matchesLibraryFilter(item, props.tasks.get(String(item.id)), id)
}
const counts = computed(() =>
  Object.fromEntries(
    filters.map(([id]) => [id, matches.value.filter((v) => isMatch(v, id)).length]),
  ),
)
const visible = computed(() => {
  const rows = matches.value.filter((item) => isMatch(item, filter.value))
  return oldest.value ? rows.reverse() : rows
})
function showUpload() {
  if (!user.value) login()
  else upload.value.showModal()
}
function hotkey(e) {
  if (
    e.key === '/' &&
    !e.target.closest('input,textarea,select,[contenteditable]') &&
    !document.querySelector('dialog[open]')
  ) {
    e.preventDefault()
    search.value?.focus()
  }
}
const compact = matchMedia('(max-width:900px)'),
  narrow = ref(compact.matches)
function resize() {
  narrow.value = compact.matches
  drawer.value = false
}
onMounted(() => {
  window.addEventListener('keydown', hotkey)
  compact.addEventListener('change', resize)
})
onUnmounted(() => {
  window.removeEventListener('keydown', hotkey)
  compact.removeEventListener('change', resize)
})
</script>
<style>
.library-home {
  --nav-w: 224px;
}
.lib-nav {
  width: var(--nav-w);
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 41;
}
.lib-page {
  margin-left: var(--nav-w);
}
.lib-wrap {
  padding: 34px clamp(30px, 3.65vw, 68px) 60px;
  max-width: 1380px;
  margin: auto;
}
.lib-page .lib-top {
  display: none;
}
.lib-header h1 {
  font-size: 27px;
  line-height: 1.35;
  letter-spacing: -0.65px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  min-width: 0;
}
.lib-search {
  margin-left: auto;
  border: 1px solid var(--line);
  border-radius: 10px;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 0 10px 0 13px;
  color: var(--sub);
  width: 230px;
  height: 39px;
  cursor: text;
}
.lib-search input {
  outline: none;
  min-width: 0;
  flex: 1;
  color: var(--ink);
  font-size: 13px;
}
.lib-search kbd {
  font: 12px/19px 'Segoe UI';
  border: 1px solid var(--edge);
  border-radius: 5px;
  width: 23px;
  text-align: center;
}
.lib-search:focus-within {
  box-shadow: 0 0 0 3px var(--weak);
  border-color: var(--accent);
}
.lib-banner {
  position: relative;
  isolation: isolate;
  overflow: hidden;
  border-radius: 15px;
  height: 88px;
  margin: 20px 0 22px;
  background: linear-gradient(111deg, #e4edff, #eff6ff 56%, #fff0dc 104%);
  border: 1px solid #d4e1fc;
}
[data-theme='dark'] .lib-banner {
  background: linear-gradient(112deg, #192747, #243456 55%, #685247);
  border-color: #334561;
}
.lib-tools {
  margin-bottom: 18px;
}
.lib-filters {
  gap: 5px;
  flex-wrap: wrap;
}
.lib-filters button {
  font-size: 13.5px;
  color: var(--sub);
  padding: 7px 13px;
  border-radius: 8px;
  gap: 5px;
}
.lib-filters button:hover {
  background: var(--paper);
}
.lib-filters button[aria-pressed='true'] {
  background: var(--ink);
  color: var(--card);
  font-weight: 600;
}
.lib-filters small {
  font-size: 11.5px;
  opacity: 0.8;
}
.lib-sort {
  gap: 17px;
  font-size: 13px;
  color: var(--sub);
}
.lib-switch {
  background: var(--paper);
  border: 1px solid var(--edge);
  border-radius: 10px;
  padding: 3px;
}
.lib-switch button {
  width: 33px;
  height: 27px;
  border-radius: 7px;
}
.lib-switch button[aria-pressed='true'] {
  color: var(--accent);
  background: var(--card);
  box-shadow: 0 1px 4px #17282119;
}
.lib-switch .vm-i {
  width: 16px;
}
.lib-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 22px 20px;
}
.lib-grid.is-list {
  display: block;
}
.lib-empty {
  text-align: center;
  padding: 64px 5px;
  color: var(--sub);
}
.lib-empty button {
  margin-top: 14px;
}
.lib-upload {
  width: min(640px, 95vw);
}
.topic-label {
  padding: 0 12px 7px;
  color: var(--sub);
  font-size: 12.5px;
}
.lib-nav .nav-action {
  font-size: 13.5px;
  min-height: 38px;
}
.nav-action i {
  width: 9px;
  height: 9px;
  border-radius: 3px;
  flex: none;
}
.nav-action span {
  overflow: hidden;
  text-overflow: ellipsis;
}
.nav-action small {
  color: var(--sub);
  margin-left: auto;
}
@media (min-width: 1680px) {
  .lib-grid {
    grid-template-columns: repeat(4, minmax(0, 1fr));
  }
}
@media (max-width: 1190px) {
  .library-home {
    --nav-w: 203px;
  }
  .lib-wrap {
    padding-inline: 26px;
  }
  .lib-grid {
    gap: 16px;
  }
  .lib-filters button {
    padding-inline: 9px;
  }
}
@media (max-width: 1090px) {
  .lib-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 900px) {
  .lib-page {
    margin: 0;
  }
  .lib-nav {
    display: none;
    width: min(86vw, 255px);
  }
  .lib-nav.shown {
    display: flex;
  }
  .lib-page .lib-top {
    display: flex;
    padding: 14px 20px;
    border-bottom: 1px solid var(--edge);
  }
  .lib-top .row {
    gap: 15px;
  }
  .lib-wrap {
    padding: 22px 20px;
  }
  .lib-top .vm-brand {
    font-size: 20px;
  }
}
@media (max-width: 680px) {
  .lib-wrap {
    padding: 17px 15px;
  }
  .lib-header {
    flex-wrap: wrap;
  }
  .lib-header h1 {
    font-size: 22px;
    max-width: 60%;
  }
  .lib-search {
    width: 100%;
    order: 3;
  }
  .lib-banner {
    height: 66px;
    margin: 16px 0 13px;
    border-radius: 14px;
  }
  .lib-tools {
    flex-wrap: wrap;
    justify-content: flex-end !important;
  }
  .lib-sort {
    justify-content: space-between;
    width: 100%;
  }
  .lib-filters {
    order: 2;
    width: 100%;
    justify-content: space-between;
    gap: 0;
  }
  .lib-filters button {
    font-size: 12px;
    padding: 6px 8px;
  }
  .lib-grid {
    grid-template-columns: 1fr;
  }
  .lib-header .vm-main {
    font-size: 13px;
    padding: 0 11px;
    height: 35px;
  }
  .lib-page .lib-top {
    padding-inline: 14px;
  }
}
</style>
