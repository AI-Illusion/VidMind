<template>
  <div
    id="askView"
    class="vm-ui"
    :class="{
      noLeft: !sidebarOpen,
      noRight: !hasRefs || !sourcesOpen,
      showLeft: mobileLeft,
      showRight: mobileRight,
    }"
  >
    <div class="kshade" @click="dismiss"></div>
    <WorkspaceNav id="kleft" kb @close="toggleSidebar" @new="newQuestion">
      <button class="knew" @click="newQuestion"><VmIcon name="plus" />新提问</button>
      <div class="khhead split">
        <span>最近对话</span
        ><button
          class="vm-icon"
          aria-label="搜索历史对话"
          @click="
            () => {
              searching = !searching
              historyFilter = ''
            }
          "
        >
          <VmIcon name="search" />
        </button>
      </div>
      <input
        v-if="searching"
        id="khs"
        type="search"
        placeholder="搜索历史对话"
        v-model="historyFilter"
        aria-label="搜索历史对话"
      />
      <div id="khistory">
        <button
          v-for="s in archiveOpen ? archivedSessions : filteredHistory"
          :key="s.id"
          :title="s.title"
          @click="selectSession(s.id)"
          class="khitem"
          :class="{ on: s.id === currentSessionId }"
        >
          <VmIcon :name="s.turns[0]?.mode === 'search' ? 'search' : 'message'" /><span>{{
            s.title
          }}</span>
        </button>
        <p v-if="!(archiveOpen ? archivedSessions : filteredHistory).length" class="kempty">
          {{ archiveOpen ? '暂无归档' : '暂无历史提问' }}
        </p>
      </div>
      <template #bottom
        ><button class="nav-action" @click="archiveOpen = !archiveOpen">
          <VmIcon name="archive" />{{ archiveOpen ? '返回最近对话' : '已归档' }} ·
          {{ archivedSessions.length }}
        </button></template
      >
    </WorkspaceNav>
    <div id="kcenter">
      <header class="kheader split">
        <div class="row">
          <button class="vm-icon kopen" aria-label="打开侧栏" @click="toggleSidebar">
            <VmIcon name="sidebar" />
          </button>
          <strong>跨视频问答</strong><small v-if="currentSession?.archived">已归档</small>
        </div>
        <div class="row ktools">
          <button class="kmnew vm-icon" aria-label="新提问" @click="newQuestion">
            <VmIcon name="plus" />
          </button>
          <button
            id="kexport"
            v-if="currentSession?.turns.length"
            @click="downloadSessionMarkdown(currentSession)"
            aria-label="导出会话"
          >
            <VmIcon name="export" /><span>导出</span>
          </button>
          <button id="kreveal" v-if="hasRefs" @click="showSources(sourceTurn)">
            <VmIcon name="panel" /><span>来源</span>
          </button>
          <button
            v-if="currentSession"
            class="vm-icon"
            id="kmore"
            @click="openMenu"
            aria-label="会话选项"
          >
            <VmIcon name="more" />
          </button>
        </div>
      </header>
      <main id="kthread" ref="threadRef">
        <div class="kinner" id="kflow">
          <div class="kwelcome" v-if="!currentSession?.turns.length && !loading">
            <div class="kwmark"><VmIcon name="spark" /></div>
            <h1>想从视频中了解什么？</h1>
            <p>
              {{
                currentUser
                  ? '选择几节课，对比讲解或查找原话。默认检索最近上传的 50 个视频。'
                  : '登录后，可选择多部视频联合提问。'
              }}
            </p>
            <button v-if="!currentUser" class="vm-main" @click="emit('login')">登录 / 注册</button>
            <div v-else class="kexamples">
              <button v-for="(preset, i) in presets" :key="preset.label" @click="fill(preset)">
                <VmIcon :name="['compare', 'branch', 'search'][i]" />{{ preset.label
                }}<VmIcon name="go" />
              </button>
            </div>
          </div>
          <article class="kturn" v-for="turn in currentSession?.turns" :key="turn.id">
            <h1>{{ turn.mode === 'search' ? '检索「' + turn.question + '」' : turn.question }}</h1>
            <button
              class="row kmeta"
              v-if="turn.hits.length"
              @click="showSources(turn)"
              :title="turn.scopeLabel"
            >
              <VmIcon name="stack" />{{ new Set(turn.hits.map((h) => h.mediaId)).size }} 个视频<span
                >·</span
              >{{ turn.hits.length }}{{ turn.mode === 'search' ? ' 个片段' : ' 处引用'
              }}<VmIcon name="right" />
            </button>
            <div class="klabel">
              <VmIcon :name="turn.mode === 'search' ? 'search' : 'spark'" />{{
                turn.mode === 'search' ? '原文片段' : '综合回答'
              }}
            </div>
            <template v-if="turn.mode === 'search'">
              <p class="kempty" v-if="!turn.hits.length">
                当前范围内没有匹配的片段，请换个关键词或扩大范围。
              </p>
              <button
                v-for="(hit, i) in turn.hits"
                :key="i"
                class="ksearchrow"
                @click="showSources(turn, i + 1)"
              >
                <VideoPreview :item="{ id: hit.mediaId }" :at="hit.startMs / 1000" />
                <div>
                  <small>{{ hit.filename }}</small><template
                    v-for="(part, p) in matchingParts(hit.snippet, turn.question)"
                    :key="p"
                    ><mark v-if="part.match">{{ part.text }}</mark
                    ><template v-else>{{ part.text }}</template></template
                  >
                  <small>{{ formatKbTimestamp(hit.startMs) }} · {{ hit.source || '原片' }}</small>
                </div>
                <VmIcon name="play" />
              </button>
            </template>
            <div
              v-else
              class="ktext markdown-content"
              @click="handleCitationClick($event, turn)"
              v-html="renderTurnAnswer(turn)"
            ></div>
            <div class="kactions">
              <button v-if="turn.answer" @click="copyTurnAnswer(turn)">
                <VmIcon name="copy" />复制
              </button>
              <button @click="reuseQuestion(turn)"><VmIcon name="reuse" />重问</button>
              <small v-if="turn.stats?.searchedVideos" :title="turn.scopeLabel"
                >已索引 {{ turn.stats.indexedVideos }} / {{ turn.stats.searchedVideos }} ·
                {{ (turn.stats.durationMs / 1000).toFixed(1) }} 秒</small
              >
            </div>
          </article>
          <div v-if="loading" role="status" class="kloading">
            <span class="quantum-loader small" />{{
              queryMode === 'search' ? '正在检索原片…' : '正在查找引用并整理回答…'
            }}<button @click="cancelQuery">停止</button>
          </div>
        </div>
      </main>
      <div id="kbottom" v-if="currentUser">
        <div class="kinner">
          <p v-if="error" role="alert" class="inline-error">{{ error }}</p>
          <div id="khints" v-if="currentSession?.turns.length && !loading && !question.trim()">
            <button v-for="p in suggestions" :key="p" @click="fill({ mode: queryMode, label: p })">
              {{ p }}<VmIcon name="go" />
            </button>
          </div>
          <form class="kcompose" @submit.prevent="submitQuery">
            <textarea
              id="question"
              ref="input"
              v-model="question"
              maxlength="500"
              rows="2"
              :placeholder="
                queryMode === 'search'
                  ? '输入关键词，查找字幕、板书或代码…'
                  : currentSession?.turns.length
                    ? '继续提问，或输入新的问题…'
                    : '输入问题，对比、总结或查找视频内容…'
              "
              aria-label="输入问题"
              @keydown.enter="enterQuestion"
            ></textarea>
            <div class="split kbar">
              <div class="kswitch row" role="group" aria-label="提问模式">
                <button
                  type="button"
                  :disabled="loading"
                  :class="{ on: queryMode === 'ask' }"
                  :aria-pressed="queryMode === 'ask'"
                  @click="queryMode = 'ask'"
                >
                  <VmIcon name="spark" />AI 问答
                </button>
                <button
                  type="button"
                  :disabled="loading"
                  :class="{ on: queryMode === 'search' }"
                  :aria-pressed="queryMode === 'search'"
                  @click="queryMode = 'search'"
                >
                  <VmIcon name="search" />搜原文
                </button>
              </div>
              <div class="row kright">
                <button type="button" id="sourceCount" :title="scopeLabel" @click="scope.open()">
                  <VmIcon name="stack" />{{
                    selectedIds.length ? selectedIds.length + ' 个视频' : '最近 50 个'
                  }}<VmIcon name="down" />
                </button>
                <button class="send" aria-label="发送问题" :disabled="loading || !question.trim()">
                  <VmIcon name="up" />
                </button>
              </div>
            </div>
          </form>
        </div>
      </div>
    </div>
    <section class="ksources" aria-label="引用来源" v-if="hasRefs && sourcesOpen">
      <header class="split">
        <div class="row">
          <strong>{{ sourceTurn.mode === 'search' ? '匹配片段' : '引用来源' }}</strong><span
            id="knrefs"
            >{{ sourceTurn.hits.length }}</span
          >
        </div>
        <button aria-label="收起来源" class="vm-icon" @click="closeSources">
          <VmIcon name="panel" />
        </button>
      </header>
      <div id="klist" ref="sourcePanel">
        <div v-for="group in sources" :key="group.id" class="kgroup">
          <div class="kfilm">
            <VideoPreview
              :key="group.id + ':' + (chosen(group)?.number || 0) + ':' + playing"
              :item="{ id: group.id }"
              :at="(chosen(group) || group.entries[0]).hit.startMs / 1000"
              :player="!!chosen(group) && playing"
              show-time
            />
            <button
              v-if="!chosen(group) || !playing"
              @click="showSources(sourceTurn, (chosen(group) || group.entries[0]).number, true)"
              :aria-label="'播放 ' + group.filename"
            >
              <span><VmIcon name="play" /></span>
            </button>
          </div>
          <button
            class="ksname"
            :title="'打开原视频 · ' + group.filename"
            @click="emit('jump', (chosen(group) || group.entries[0]).hit)"
          >
            {{ titleFor(group.filename) }}<VmIcon name="go" />
          </button>
          <template v-for="{ hit, number } in group.entries" :key="number">
            <button
              class="ksline"
              :class="{ active: activeNumber === number }"
              :data-number="number"
              :title="hit.snippet"
              @click="showSources(sourceTurn, number)"
            >
              <span class="klno">{{ number }}</span><time>{{ formatKbTimestamp(hit.startMs) }}</time
              ><span>{{ hit.snippet || hit.source || '原片片段' }}</span>
            </button>
            <div v-if="activeNumber === number" class="ktrans">
              <small>{{ hit.source || '原片' }} · {{ formatKbTimestamp(hit.startMs) }}</small
              >{{ hit.snippet }}
              <button @click="emit('jump', hit)">在原视频中查看<VmIcon name="go" /></button>
            </div>
          </template>
        </div>
      </div>
    </section>
    <VideoScope
      ref="scope"
      v-model="selectedIds"
      :videos="videos"
      :loading="videosLoading"
      :more="moreVideos"
      @more="emit('load-more')"
      @refresh="emit('refresh-videos')"
    />
    <dialog class="vm-dialog kmenu" aria-label="会话选项" ref="menu" @click.self="menu.close()">
      <header class="split">
        <h2>会话选项</h2>
        <button class="vm-icon" aria-label="关闭" @click="menu.close()">
          <VmIcon name="close" />
        </button>
      </header>
      <template v-if="currentSession">
        <form @submit.prevent="rename" class="row">
          <input
            ref="titleInputRef"
            class="vm-field"
            v-model="titleDraft"
            aria-label="编辑会话标题"
            maxlength="60"
          /><button class="vm-main">保存</button>
        </form>
        <button
          @click="
            () => {
              archiveSession(currentSession.id, !currentSession.archived)
              menu.close()
            }
          "
        >
          {{ currentSession.archived ? '还原到列表' : '归档对话' }}
        </button>
        <button
          :disabled="!currentSession.turns.length"
          @click="
            () => {
              downloadSessionMarkdown(currentSession)
              menu.close()
            }
          "
        >
          导出 Markdown
        </button>
        <button
          class="danger"
          @click="
            () => {
              menu.close()
              removeSession(currentSession)
            }
          "
        >
          删除对话
        </button>
      </template>
    </dialog>
  </div>
</template>
<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { apiRequest, captureAuthSession } from '../api.js'
import { renderMarkdown } from '../markdown.js'
import {
  appendKbTurn,
  createKbSession,
  deleteKbSession,
  exportSessionMarkdown,
  formatKbTimestamp,
  linkifyKbCitations,
  loadKbSessions,
  renameKbSession,
  saveKbSessions,
  setSessionArchived,
} from '../kbStore.js'
import VmIcon from './VmIcon.vue'
import VideoPreview from './VideoPreview.vue'
import VideoScope from './VideoScope.vue'
import WorkspaceNav from './WorkspaceNav.vue'
import { groupSources, matchingParts, titleFor } from '../library.js'

const props = defineProps({
  currentUser: { type: Object, default: null },
  videos: { type: Array, default: () => [] },
  moreVideos: Boolean,
  videosLoading: { type: Boolean, default: false },
})

const emit = defineEmits(['back', 'jump', 'login', 'refresh-videos', 'load-more', 'notify'])

const sidebarOpen = ref(true),
  mobileLeft = ref(false),
  mobileRight = ref(false),
  sourcesOpen = ref(true)
const sourcePanel = ref(null),
  scope = ref(null),
  menu = ref(null),
  input = ref(null)
const sourceTurnId = ref(''),
  activeNumber = ref(0),
  playing = ref(false)
const archiveOpen = ref(false),
  searching = ref(false),
  historyFilter = ref('')
const selectedIds = ref([]),
  sessions = ref([]),
  currentSessionId = ref('')
const queryMode = ref('ask'),
  question = ref(''),
  loading = ref(false),
  error = ref('')
const titleDraft = ref(''),
  titleInputRef = ref(null),
  threadRef = ref(null)
const presets = [
  { mode: 'ask', label: '对比所选视频，分别列出共同点和不同点。' },
  { mode: 'ask', label: '汇总每节课的核心原理，整理成一份复习提纲。' },
  { mode: 'search', label: '查找字幕或板书中的关键词' },
]
const suggestions = computed(() =>
  queryMode.value === 'search'
    ? []
    : selectedIds.value.length === 1
      ? ['梳理这节课的关键步骤', '整理成一段面试回答']
      : ['这些视频有哪些共同点？', '对比各节课的侧重点'],
)
const userKey = computed(() => props.currentUser?.id || props.currentUser?.username || '')

const persistSessions = (next) => {
  sessions.value = next
  if (userKey.value && !saveKbSessions(userKey.value, next))
    emit('notify', { message: '浏览器存储空间不足，当前会话未保存', isError: true })
}

let pendingQuery = null
const cancelQuery = () => {
  pendingQuery?.controller.abort()
  pendingQuery = null
  loading.value = false
}
const initSessions = () => {
  cancelQuery()
  menu.value?.close()
  scope.value?.close()
  historyFilter.value = ''
  queryMode.value = 'ask'
  question.value = ''
  error.value = ''
  selectedIds.value = []

  titleDraft.value = ''

  archiveOpen.value = false

  if (!userKey.value) {
    sessions.value = []
    currentSessionId.value = ''
    return
  }
  const loaded = loadKbSessions(userKey.value)
  if (loaded.length > 0) {
    sessions.value = loaded
    const first = loaded.find((s) => !s.archived) || loaded[0]
    currentSessionId.value = first.id
    if (first.archived) archiveOpen.value = true
  } else {
    const fresh = createKbSession()
    sessions.value = [fresh]
    currentSessionId.value = fresh.id
  }
}

const currentSession = computed(
  () => sessions.value.find((s) => s.id === currentSessionId.value) || null,
)
const activeSessions = computed(() => sessions.value.filter((s) => !s.archived))
const archivedSessions = computed(() => sessions.value.filter((s) => s.archived))

const scopeLabel = computed(() => {
  if (!selectedIds.value.length) return '最近 50 个视频'
  return `已选 ${selectedIds.value.length} 个`
})

const filteredHistory = computed(() =>
  activeSessions.value.filter(
    (s) =>
      s.turns.length &&
      s.title.toLocaleLowerCase().includes(historyFilter.value.trim().toLocaleLowerCase()),
  ),
)
const sourceTurn = computed(
  () =>
    currentSession.value?.turns.find((turn) => turn.id === sourceTurnId.value) ||
    currentSession.value?.turns.at(-1),
)
const hasRefs = computed(() => Boolean(sourceTurn.value?.hits.length))
const sources = computed(() => groupSources(sourceTurn.value?.hits))
const chosen = (group) => group.entries.find((item) => item.number === activeNumber.value)
const compact = matchMedia('(max-width:1080px)'),
  stacked = matchMedia('(max-width:870px)')
function dismiss() {
  mobileLeft.value = false
  mobileRight.value = false
  if (stacked.matches) playing.value = false
}
function toggleSidebar() {
  if (compact.matches) {
    mobileRight.value = false
    mobileLeft.value = !mobileLeft.value
  } else sidebarOpen.value = !sidebarOpen.value
}
function closeSources() {
  sourcesOpen.value = false
  playing.value = false
  mobileRight.value = false
}
function resetRefs() {
  sourceTurnId.value = ''
  activeNumber.value = 0
  playing.value = false
  sourcesOpen.value = true
  dismiss()
  if (sourcePanel.value) sourcePanel.value.scrollTop = 0
}
async function showSources(turn, num = 0, play = false) {
  if (!turn?.hits?.length) return
  sourceTurnId.value = turn.id
  activeNumber.value = num
  playing.value = play
  sourcesOpen.value = true
  mobileRight.value = stacked.matches
  await nextTick()
  const node = sourcePanel.value?.querySelector('.ksline.active')
  if (node) node.closest('.kgroup')?.scrollIntoView({ block: 'nearest' })
  else if (sourcePanel.value) sourcePanel.value.scrollTop = 0
}
function handleCitationClick(event, turn) {
  const n = Number(event.target.closest('[data-kb-evidence]')?.dataset.kbEvidence)
  if (Number.isInteger(n) && n > 0 && n <= turn.hits.length) showSources(turn, n)
}
function keydown(event) {
  if (event.key === 'Escape' && !document.querySelector('dialog[open]')) dismiss()
}
onMounted(() => {
  window.addEventListener('keydown', keydown)
  stacked.addEventListener('change', dismiss)
  compact.addEventListener('change', dismiss)
})
onUnmounted(() => {
  cancelQuery()
  window.removeEventListener('keydown', keydown)
  stacked.removeEventListener('change', dismiss)
  compact.removeEventListener('change', dismiss)
})
function selectSession(id) {
  if (id !== currentSessionId.value) cancelQuery()
  currentSessionId.value = id
  question.value = ''
  error.value = ''
  dismiss()
}
watch(
  currentSessionId,
  () => {
    resetRefs()
    const last = currentSession.value?.turns.at(-1)
    selectedIds.value = [...(last?.mediaIds || [])]
    queryMode.value = last?.mode === 'search' ? 'search' : 'ask'
    if (threadRef.value) threadRef.value.scrollTop = 0
  },
  { flush: 'sync' },
)
function newQuestion() {
  cancelQuery()
  dismiss()
  archiveOpen.value = false
  historyFilter.value = ''
  startNewSession()
  question.value = ''
  selectedIds.value = []
  queryMode.value = 'ask'
  nextTick(() => input.value?.focus())
}
function openMenu() {
  titleDraft.value = currentSession.value.title
  menu.value.showModal()
  titleInputRef.value?.select()
}
function rename() {
  const title = titleDraft.value.trim()
  if (!title) return
  persistSessions(renameKbSession(sessions.value, currentSessionId.value, title))
  menu.value.close()
}
const startNewSession = () => {
  const empty = activeSessions.value.find((s) => s.turns.length === 0)
  if (empty) {
    currentSessionId.value = empty.id
    error.value = ''
    return
  }
  const fresh = createKbSession()
  persistSessions([fresh, ...sessions.value])
  currentSessionId.value = fresh.id
  error.value = ''
}

const archiveSession = (id, archived) => {
  persistSessions(setSessionArchived(sessions.value, id, archived))
  if (archived) {
    archiveOpen.value = true
    emit('notify', { message: '已归档，可在左下角「已归档」查看', isError: false })
  } else {
    emit('notify', { message: '已还原到历史列表', isError: false })
  }
}

const removeSession = (session) => {
  if (!globalThis.confirm(`删除“${session.title}”？`)) return
  if (pendingQuery?.targetId === session.id) cancelQuery()
  const next = deleteKbSession(sessions.value, session.id)
  if (!next.length) {
    const fresh = createKbSession()
    persistSessions([fresh])
    currentSessionId.value = fresh.id
    return
  }
  persistSessions(next)
  if (currentSessionId.value === session.id) {
    const fallback = next.find((s) => !s.archived) || next[0]
    currentSessionId.value = fallback.id
  }
}

const downloadSessionMarkdown = (session) => {
  if (!session?.turns?.length) return
  const md = exportSessionMarkdown(session)
  const safeName = (session.title || 'vidmind-kb').replace(/[\\/:*?"<>|]/g, '_').trim()
  const blob = new Blob([md], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${safeName}.md`
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  setTimeout(() => URL.revokeObjectURL(url), 0)
  emit('notify', { message: `已导出 ${link.download}`, isError: false })
}

const renderTurnAnswer = (turn) =>
  linkifyKbCitations(renderMarkdown(turn.answer || ''), turn.id, turn.hits?.length || 0)

const copyTurnAnswer = async (turn) => {
  try {
    await navigator.clipboard.writeText(turn.answer || '')
    emit('notify', { message: '已复制回答', isError: false })
  } catch {
    emit('notify', { message: '复制失败，请手动复制', isError: true })
  }
}

const reuseQuestion = (turn) => {
  queryMode.value = turn.mode === 'search' ? 'search' : 'ask'
  selectedIds.value = [...(turn.mediaIds || [])]
  question.value = turn.question
  input.value?.focus()
}

function fill(preset) {
  queryMode.value = preset.mode
  question.value = preset.mode === 'ask' ? preset.label : ''
  input.value?.focus()
}
function enterQuestion(event) {
  if (event.isComposing || event.shiftKey) return
  event.preventDefault()
  submitQuery()
}
const submitQuery = async () => {
  const q = question.value.trim()
  if (!q || loading.value || !props.currentUser) return
  if (selectedIds.value.length > 50) {
    error.value = '一次最多选择 50 个视频'
    return
  }

  let targetId = currentSessionId.value
  if (!targetId || !sessions.value.some((s) => s.id === targetId)) {
    const fresh = createKbSession()
    persistSessions([fresh, ...sessions.value])
    targetId = fresh.id
    currentSessionId.value = fresh.id
  }

  const mode = queryMode.value
  const mediaIds = selectedIds.value.length ? [...selectedIds.value] : null
  const scope = scopeLabel.value
  const request = {
    targetId,
    controller: new AbortController(),
    owner: userKey.value,
    current: captureAuthSession(),
  }
  pendingQuery = request
  const valid = () =>
    pendingQuery === request &&
    request.owner === userKey.value &&
    request.current() &&
    sessions.value.some((s) => s.id === targetId)
  loading.value = true
  nextTick(() => threadRef.value?.querySelector('.kloading')?.scrollIntoView({ block: 'nearest' }))
  error.value = ''

  try {
    const endpoint = mode === 'search' ? '/analysis/kb/search' : '/analysis/kb/ask'
    const response = await apiRequest(endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question: q, mediaIds }),
      signal: request.controller.signal,
      timeoutMs: 190000,
    })
    if (!response.ok) {
      throw new Error((await response.text()) || '知识库请求失败')
    }
    const data = await response.json()
    if (!valid()) return
    const payload =
      mode === 'search'
        ? {
            mode: 'search',
            question: q,
            scopeLabel: scope,
            mediaIds: mediaIds || [],
            answer: '',
            hits: Array.isArray(data) ? data : [],
            stats: null,
          }
        : {
            mode: 'ask',
            question: q,
            scopeLabel: scope,
            mediaIds: mediaIds || [],
            answer: data?.answer || '',
            hits: Array.isArray(data?.hits) ? data.hits : [],
            stats: {
              searchedVideos: data?.searchedVideos ?? 0,
              indexedVideos: data?.indexedVideos ?? 0,
              qdrantHits: data?.qdrantHits ?? 0,
              durationMs: data?.durationMs ?? 0,
            },
          }
    const { sessions: updated } = appendKbTurn(sessions.value, targetId, payload)
    persistSessions(updated)
    if (currentSessionId.value !== targetId) return
    if (question.value.trim() === q) question.value = ''
    resetRefs()
    await nextTick()
    threadRef.value?.querySelector('.kturn:last-of-type')?.scrollIntoView({ block: 'start' })
  } catch (e) {
    if (valid() && currentSessionId.value === targetId) error.value = e?.message || '知识库请求失败'
  } finally {
    if (pendingQuery === request) {
      pendingQuery = null
      loading.value = false
    }
  }
}

watch(userKey, initSessions, { immediate: true })
</script>
<style>
#askView {
  --left: clamp(215px, 16.8vw, 260px);
  --right: clamp(314px, 25vw, 392px);
  --kh: 69px;
  --accent: #345fcd;
  --weak: #e5edff;
  --k1: var(--ink);
  --k2: var(--text-body);
  --k3: var(--sub);
  --kb: var(--edge);
  display: grid;
  grid-template-columns: var(--left) minmax(0, 1fr) var(--right);
  height: 100vh;
  height: 100dvh;
  min-height: 0;
  background: var(--bg);
  color: var(--k1);
  width: 100%;
  position: relative;
}
#askView.noLeft {
  --left: 0px;
}
#askView.noRight {
  --right: 0px;
}
#kleft,
#kcenter,
.ksources {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
}
#kleft {
  background: #f6f8fc;
  border-right: 1px solid var(--kb);
  padding: 0 16px 20px;
  overflow: auto;
  scrollbar-width: thin;
}
#askView.noLeft #kleft,
#askView.noRight .ksources {
  visibility: hidden;
  padding: 0;
  overflow: hidden;
  border: 0;
}
.knew {
  background: #fff;
  border: 1px solid #d5deef;
  box-shadow: 0 1px 3px #29446c05;
  height: 41px;
  color: var(--accent);
  border-radius: 10px;
  font-size: 14px;
  font-weight: 600;
  flex: none;
}
.knew:hover {
  background: #eff4ff;
  border-color: #bccdf3;
}
.khhead {
  padding: 0 7px 0 10px;
  margin: 24px 0 8px;
  color: #74829a;
  font-size: 12.5px;
}
.khhead .vm-i {
  width: 16px;
  height: 16px;
}
#khistory {
  display: grid;
  gap: 3px;
  padding-bottom: 22px;
}
.khitem {
  border-radius: 8px;
  display: flex;
  height: 40px;
  align-items: center;
  min-width: 0;
  color: #475870;
  font-size: 13.5px;
  gap: 8px;
  justify-content: flex-start;
  padding: 0 11px;
  text-align: left;
  overflow: hidden;
}
.khitem span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.khitem .vm-i {
  width: 15.5px;
  height: 15.5px;
  color: #8191a9;
}
.khitem.on {
  background: #e8eef9;
  color: #244ea9;
  font-weight: 550;
}
.khitem.on .vm-i {
  color: var(--accent);
}
.khitem:not(.on):hover {
  background: #eef2f9;
}
#khs {
  width: 100%;
  background: white;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 8px 10px;
  margin-bottom: 10px;
}
.kheader,
.ksources > header {
  height: var(--kh);
  flex: none;
  border-bottom: 1px solid var(--kb);
  padding-inline: clamp(24px, 2.55vw, 46px);
}
.kheader strong,
.ksources strong {
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.2px;
}
.kheader > .row,
.ksources > header > .row {
  gap: 10px;
}
.ktools button {
  font-size: 13.5px;
  color: #4e607b;
  gap: 6px;
  border-radius: 8px;
  padding: 6px 8px;
}
.ktools button:hover {
  background: var(--hover);
}
.ktools .vm-i {
  width: 17px;
  height: 17px;
}
.kopen,
.kmnew,
#kreveal,
.kshade {
  display: none;
}
.noLeft .kopen,
.noRight #kreveal {
  display: inline-flex;
}
#kthread {
  flex: 1;
  overflow-y: auto;
  overscroll-behavior: contain;
  min-height: 0;
  scrollbar-width: thin;
  scrollbar-color: #dae1ed transparent;
  outline: none;
}
.kinner {
  width: min(calc(100% - clamp(58px, 6.4vw, 122px)), 800px);
  margin: auto;
}
#kflow {
  padding: clamp(29px, 3vw, 50px) 0 23px;
}
.kturn {
  scroll-margin-top: 23px;
}
.kturn + .kturn {
  margin-top: 31px;
  border-top: 1px solid var(--kb);
  padding-top: 30px;
}
.kturn h1 {
  font-size: clamp(24px, 1.96vw, 31px);
  letter-spacing: -0.55px;
  line-height: 1.5;
  font-weight: 700;
  overflow-wrap: anywhere;
}
.kmeta {
  font-size: 13px;
  color: var(--k3);
  gap: 7px;
  margin-top: 13px;
}
.kmeta .vm-i {
  width: 15px;
  height: 15px;
}
.kmeta:hover {
  color: var(--accent);
}
.kmeta > span:not(.kfaces) {
  color: #afbbca;
}
.kmeta .vm-i {
  margin-left: -3px;
}
.klabel {
  color: var(--accent);
  font-size: 15px;
  font-weight: 630;
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 27px 0 10px;
}
.klabel .vm-i {
  width: 21px;
  height: 21px;
}
.ktext {
  font-size: 16px;
  line-height: 1.95;
  letter-spacing: 0.006em;
  color: var(--k2);
  overflow-wrap: anywhere;
}
.ktext p {
  margin-bottom: 11px;
}
.ktext strong,
.ktext h3 {
  font-weight: 650;
  color: var(--k1);
}
.ktext h3 {
  font-size: 18px;
  margin: 23px 0 11px;
  line-height: 1.6;
}
.ktext code {
  font:
    500 0.91em Consolas,
    monospace;
  background: #f1f4f9;
  border: 1px solid #e4ebf3;
  border-radius: 5px;
  padding: 1px 5px;
  color: #2c486d;
}
.kb-cite-chip,
.klno {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 19px;
  min-width: 19px;
  border-radius: 6px;
  background: #e9f0ff;
  color: #315cc6;
  font:
    600 12px/1 'Segoe UI',
    sans-serif;
  text-align: center;
  flex: none;
}
.kb-cite-chip {
  margin-left: 5px;
  vertical-align: 2px;
  position: relative;
}
.kb-cite-chip:hover,
.kb-cite-chip.hilite,
.kb-cite-chip.current,
.ksline.active .klno,
.ksline.lit .klno {
  background: var(--accent);
  color: white;
}
.kactions {
  display: flex;
  gap: 4px;
  align-items: center;
  margin: 18px 0 0 -6px;
}
.kactions button {
  height: 30px;
  color: #697994;
  font-size: 13px;
  gap: 6px;
  padding: 0 8px;
  border-radius: 7px;
}
.kactions .vm-i {
  width: 16px;
  height: 16px;
}
.kactions button:hover {
  background: #f3f6fc;
  color: var(--accent);
}
#kbottom {
  padding: 11px 0 clamp(20px, 2vw, 34px);
  position: relative;
  background: white;
  flex: none;
}
#kbottom:before {
  content: '';
  height: 20px;
  position: absolute;
  top: -20px;
  left: 0;
  right: 4px;
  background: linear-gradient(transparent, #fff);
  pointer-events: none;
}
#khints {
  display: flex;
  gap: 8px;
  overflow: auto;
  scrollbar-width: none;
}
#khints:not(:empty) {
  padding: 2px 0 14px;
}
#khints button {
  border: 1px solid #e0e7f3;
  padding: 6px 11px;
  font-size: 12.5px;
  border-radius: 20px;
  color: #486184;
  gap: 5px;
}
#khints button:hover {
  background: #f5f8ff;
  color: var(--accent);
}
#khints .vm-i {
  width: 14px;
  height: 14px;
  color: #6886c7;
}
.kcompose {
  background: #fff;
  border: 1px solid #c9d6ec;
  border-radius: 17px;
  padding: 14px 15px 12px;
  box-shadow:
    0 3px 18px #3150890c,
    0 1px 3px #12306306;
}
.kcompose:focus-within {
  border-color: #89a9e8;
  box-shadow: 0 0 0 3px #eff4ff;
}
#question {
  display: block;
  resize: none;
  width: 100%;
  height: 49px;
  font-size: 15px;
  line-height: 1.6;
  outline: none;
  padding: 0 3px;
  color: var(--k1);
}
#question::placeholder {
  color: #8592a9;
}
.kbar {
  margin-top: 6px;
  gap: 9px;
}
.kswitch {
  gap: 3px;
  background: #f2f5fa;
  padding: 3px;
  border-radius: 10px;
}
.kswitch button {
  height: 29px;
  padding: 0 10px;
  font-size: 13px;
  color: #61718a;
  gap: 5px;
  font-weight: 500;
  border-radius: 8px;
}
.kswitch button.on {
  background: #fff;
  box-shadow: 0 1px 4px #17356817;
  color: var(--accent);
  font-weight: 650;
}
.kswitch button .vm-i,
#sourceCount .vm-i {
  width: 16px;
  height: 16px;
}
.kright {
  gap: 16px;
}
#sourceCount {
  gap: 6px;
  color: #526580;
  font-size: 13px;
  height: 32px;
}
#sourceCount .vm-i:last-child {
  width: 14px;
}
#sourceCount:hover {
  color: var(--accent);
}
#askView .send {
  border-radius: 11px;
  width: 36px;
  height: 36px;
}
#askView .send .vm-i {
  width: 21px;
  height: 21px;
}
.ksources {
  background: #f8faff;
  border-left: 1px solid var(--kb);
}
.ksources > header {
  padding-inline: clamp(17px, 1.7vw, 28px);
}
#knrefs {
  display: grid;
  place-content: center;
  height: 21px;
  min-width: 23px;
  border-radius: 7px;
  background: #e6edfa;
  color: #4f6383;
  font:
    600 12px 'Segoe UI',
    sans-serif;
}
#klist {
  padding: 25px clamp(17px, 1.7vw, 28px) 20px;
  overflow-y: auto;
  min-height: 0;
  scrollbar-width: thin;
  scrollbar-color: #d3dbeb transparent;
  overscroll-behavior: contain;
}
.kgroup + .kgroup {
  margin-top: 21px;
  padding-top: 23px;
  border-top: 1px solid #e0e7f2;
}
.kfilm {
  display: block;
  position: relative;
  width: 100%;
  aspect-ratio: 16/8.5;
  overflow: hidden;
  border-radius: 12px;
  background: #17253c;
  box-shadow: 0 0 0 1px #1a395512;
}
.kfilm img,
.kfilm video {
  width: 100%;
  height: 100%;
  object-fit: cover;
  position: absolute;
  inset: 0;
  display: block;
}
.kfilm > button {
  display: flex;
  position: absolute;
  inset: 0;
  width: 100%;
  color: white;
  background: linear-gradient(0deg, #030a1d77, transparent 37%);
  align-items: flex-end;
  justify-content: space-between;
  padding: 10px 12px;
}
.kfilm > button span {
  width: 30px;
  height: 30px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: #0b1a31a6;
  backdrop-filter: blur(6px);
  border: 1px solid #ffffff4d;
}
.kfilm > button:hover span {
  background: var(--accent);
}
.kfilm time {
  font:
    550 12px/1.5 'Segoe UI',
    sans-serif;
  border-radius: 5px;
  background: #070c19b3;
  padding: 1px 6px;
}
.kfilm > button .vm-i {
  width: 15px;
  height: 15px;
}
.ksname {
  color: var(--k1);
  font-size: 14px;
  font-weight: 650;
  line-height: 1.6;
  display: flex;
  align-items: baseline;
  gap: 7px;
  margin: 13px 0 8px;
}
.ksname small {
  font: 600 12px 'Segoe UI';
  color: #677b99;
}
.ksline {
  display: flex;
  width: calc(100% + 14px);
  font-size: 13.5px;
  line-height: 1.55;
  align-items: center;
  padding: 9px 7px;
  color: #465a75;
  border-radius: 8px;
  gap: 9px;
  justify-content: flex-start;
  white-space: normal;
  text-align: left;
  margin: 0 -7px;
}
.ksline time {
  color: var(--accent);
  font: 550 12.5px 'Segoe UI';
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.ksline.lit,
.ksline.active,
.ksline:hover {
  color: #264e9d;
  background: #eaf1ff;
}
.kfilm video {
  object-fit: contain;
}
.ksline .klno {
  background: #e3ebfc;
}
.ktrans {
  font-size: 13px;
  line-height: 1.7;
  padding: 11px;
  margin-top: 6px;
  background: white;
  border: 1px solid var(--kb);
  border-radius: 9px;
  color: var(--k2);
}
.ktrans small {
  display: block;
  color: var(--k3);
  margin-bottom: 3px;
}
.ksearchrow {
  display: flex;
  width: 100%;
  gap: 15px;
  padding: 18px 0;
  border-bottom: 1px solid var(--kb);
  align-items: center;
  justify-content: flex-start;
  white-space: normal;
  text-align: left;
  font-size: 15px;
  color: var(--k2);
}
.ksearchrow .vm-preview {
  height: 76px;
  width: 132px;
  border-radius: 8px;
  object-fit: cover;
  flex: none;
}
.ksearchrow div:not(.vm-preview) {
  min-width: 0;
  overflow-wrap: anywhere;
  flex: 1;
}
.ksearchrow small {
  display: block;
  color: var(--k3);
  font-size: 12.5px;
  margin: 5px 0;
}
.ksearchrow mark {
  background: #e5edff;
  color: #254ea8;
  border-radius: 3px;
  padding: 1px 3px;
}
.ksearchrow:hover {
  background: #f8faff;
}
.ksearchrow .vm-i {
  color: #7184a1;
  width: 16px;
}
.kwelcome {
  padding-top: clamp(15px, 10vh, 140px);
  margin: auto;
  max-width: 655px;
}
.kwelcome h1 {
  font-size: clamp(24px, 2.15vw, 34px);
  letter-spacing: -0.8px;
  margin: 14px 0 12px;
}
.kwelcome p {
  color: var(--k3);
  line-height: 1.8;
  font-size: 15px;
}
.kwmark {
  display: grid;
  place-items: center;
  color: var(--accent);
  background: #ecf3ff;
  border-radius: 15px;
  width: 50px;
  height: 50px;
}
.kwmark .vm-i {
  width: 28px;
  height: 28px;
}
.kexamples {
  margin-top: 34px;
}
.kexamples button {
  width: 100%;
  border-bottom: 1px solid var(--kb);
  justify-content: flex-start;
  white-space: normal;
  text-align: left;
  gap: 14px;
  padding: 15px 0;
  font-size: 15px;
  color: var(--k2);
}
.kexamples .vm-i {
  color: var(--accent);
}
.kexamples button:hover {
  color: var(--accent);
}
.kexamples .vm-i:last-child {
  margin-left: auto;
  color: #778caa;
}

@media (max-height: 820px) and (min-width: 701px) {
  #askView {
    --kh: 60px;
  }
  #kflow {
    padding-top: 25px;
  }
  .klabel {
    margin-top: 20px;
  }
  .ktext h3 {
    margin-top: 16px;
  }
  .ktext {
    font-size: 15.5px;
    line-height: 1.85;
  }
  .kbrand {
    margin-bottom: 12px;
  }
  .kdiv {
    margin-block: 14px;
  }
  .khhead {
    margin-top: 15px;
  }
  #kbottom {
    padding-block: 6px 16px;
  }
  #question {
    height: 37px;
  }
  .kcompose {
    padding-block: 12px 10px;
  }
  #khints:not(:empty) {
    padding-bottom: 10px;
  }
  #klist {
    padding-top: 16px;
  }
  .kgroup + .kgroup {
    margin-top: 14px;
    padding-top: 16px;
  }
  .ksline {
    padding-block: 7px;
  }
  .ksname {
    margin: 9px 0 4px;
  }
}
@media (max-width: 1200px) {
  #askView {
    --left: 197px;
    --right: 300px;
  }
  .kinner {
    width: calc(100% - 54px);
  }
  #kleft {
    padding-inline: 11px;
  }
  .kbrand {
    gap: 7px;
  }
  .kbrand .mark {
    font-size: 20px;
  }
  .ktext {
    font-size: 15.5px;
  }
  .ksline {
    font-size: 13px;
    gap: 7px;
  }
  .ktext li {
    padding-left: 22px;
  }
  .kswitch button {
    padding: 0 8px;
  }
  .kright {
    gap: 10px;
  }
}
@media (max-width: 1080px) {
  #askView {
    grid-template-columns: minmax(0, 1fr) var(--right);
  }
  #kcenter {
    grid-column: 1;
  }
  .kopen,
  .kmnew {
    display: inline-flex;
  }
  #askView #kleft {
    position: fixed;
    left: 0;
    top: 0;
    bottom: 0;
    z-index: 21;
    display: none;
    width: 250px;
    visibility: visible;
    padding: 0 16px 18px;
    overflow: auto;
  }
  #askView.showLeft #kleft {
    display: flex;
  }
  #askView.showLeft .kshade {
    display: block;
    position: fixed;
    inset: 0;
    background: #09162d52;
    z-index: 20;
  }
}
@media (max-width: 870px) {
  #askView {
    grid-template-columns: minmax(0, 1fr);
    --kh: 58px;
  }
  #askView .ksources {
    visibility: visible;
    display: none;
    position: fixed;
    inset: 0 0 0 auto;
    z-index: 21;
    width: min(88vw, 390px);
  }
  #askView.showRight .ksources {
    display: flex;
  }
  #askView.showRight .kshade {
    display: block;
    position: fixed;
    inset: 0;
    background: #09162d52;
    z-index: 20;
  }
  #kreveal {
    display: inline-flex;
  }
  #kexport span {
    display: none;
  }
  #klist {
    padding: 18px 21px;
  }
  .ksources > header {
    padding-inline: 20px;
  }
}
@media (max-width: 600px) {
  .kinner {
    width: calc(100% - 36px);
  }
  .kheader {
    padding-inline: 13px;
  }
  .kheader > .row {
    gap: 5px;
  }
  .kheader .ktools {
    gap: 2px;
  }
  .kheader strong {
    font-size: 15px;
  }
  #kexport {
    display: none;
  }
  .ktools button {
    padding-inline: 5px;
    font-size: 13px;
  }
  .ktools #kreveal {
    gap: 3px;
  }
  .kturn h1 {
    font-size: 22px;
    line-height: 1.45;
  }
  .kmeta {
    font-size: 12px;
    margin-top: 10px;
  }
  .klabel {
    margin: 21px 0 8px;
    font-size: 14px;
  }
  .ktext {
    font-size: 15px;
    line-height: 1.89;
  }
  .ktext h3 {
    font-size: 16.5px;
    margin: 18px 0 7px;
  }
  #kflow {
    padding: 23px 0 17px;
  }
  .ktext li {
    padding-left: 21px;
  }
  .ktable {
    font-size: 13.5px;
  }
  .ktable > div {
    grid-template-columns: 26% 1fr;
  }
  .ktable > div > * {
    padding: 9px 10px;
  }
  #kbottom {
    padding: 5px 0 max(12px, env(safe-area-inset-bottom));
  }
  #kbottom .kinner {
    width: calc(100% - 24px);
  }
  .kcompose {
    padding: 11px;
    border-radius: 15px;
  }
  #question {
    height: 37px;
    font-size: 14px;
  }
  #khints {
    display: none;
  }
  .kswitch button {
    font-size: 12px;
    padding-inline: 7px;
    gap: 4px;
  }
  .kswitch button .vm-i {
    width: 14px;
  }
  .kright {
    gap: 8px;
  }
  #sourceCount {
    gap: 3px;
    font-size: 12px;
  }
  #sourceCount .vm-i:first-child {
    display: none;
  }
  #askView .send {
    width: 33px;
    height: 33px;
  }
  .kbar {
    gap: 5px;
  }
  .ksearchrow {
    gap: 9px;
    font-size: 14px;
  }
  .ksearchrow .vm-preview {
    height: 54px;
    width: 84px;
  }
  .ksearchrow small {
    font-size: 11.5px;
  }
  .ksearchrow > .vm-i {
    display: none;
  }
  .kwelcome {
    padding-top: 35px;
  }
}
@media (max-width: 365px) {
  .kswitch button .vm-i {
    display: none;
  }
  .kdemo {
    display: none;
  }
}

.withref {
  display: inline;
  white-space: nowrap;
}
.ktext li,
.ktext p,
.ktable span {
  text-wrap: pretty;
}
#klist .kgroup {
  scroll-margin-block: 12px;
}
.ksearchrow div {
  line-height: 1.65;
}
.ksearchrow time {
  color: var(--accent);
}

#askView .vm-nav {
  background: var(--paper);
}
#askView .nav-middle {
  gap: 0;
}
#kleft .nav-logo {
  height: var(--kh);
  flex: none;
  margin: 0 5px 24px 9px;
}
@media (min-width: 1081px) {
  #kleft {
    grid-area: 1 / 1;
  }
  #kcenter {
    grid-area: 1 / 2;
  }
  .ksources {
    grid-area: 1 / 3;
  }
}
#askView .kfilm .vm-preview {
  width: 100%;
  height: 100%;
}
#askView .kfilm button {
  z-index: 2;
}
.ksname {
  width: 100%;
  white-space: normal;
  text-align: left;
  justify-content: space-between;
}
.ksname:hover {
  color: var(--accent);
}
.ksname .vm-i {
  width: 14px;
}
.ksline span:last-child {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}
.ktrans {
  white-space: pre-line;
  overflow-wrap: anywhere;
}
.ktrans button {
  display: flex;
  color: var(--accent);
  margin-top: 8px;
}
.ktrans .vm-i {
  width: 13px;
}
#askView .send {
  color: white;
  background: #365cc8;
  flex: none;
}
.ktext .kb-cite-chip {
  font-size: 0;
  vertical-align: middle;
  height: 19px;
  border-radius: 5px;
  margin-left: 4px;
  gap: 0;
}
.ktext .kb-cite-chip:after {
  content: attr(data-kb-evidence);
  font:
    600 12px/1 'Segoe UI',
    sans-serif;
}
.ktext.markdown-content {
  font-size: 16px;
  color: var(--k2);
  line-height: 1.95;
}
.ktext.markdown-content :is(h1, h2, h3) {
  font-size: 18px;
  margin: 22px 0 10px;
  line-height: 1.5;
  border: 0;
  padding: 0;
  letter-spacing: 0;
}
.ktext.markdown-content table {
  font-size: 14px;
}
.ktext.markdown-content ol {
  padding-left: 24px;
}
.ktext.markdown-content li {
  margin: 7px 0;
}
.ktext.markdown-content li::marker {
  color: var(--accent);
  font-weight: 650;
}
.ktext.markdown-content p {
  margin: 0 0 10px;
}
.kmenu button:not(.vm-icon, .vm-main) {
  display: flex;
  justify-content: flex-start;
  width: 100%;
  padding: 12px 10px;
  border-radius: 7px;
}
.kmenu .row {
  gap: 10px;
  margin-bottom: 15px;
}
.kmenu button:hover:not(.vm-main) {
  background: var(--hover);
}
.kmenu .danger {
  color: var(--danger);
}
.kloading {
  padding: 25px 0;
  color: var(--sub);
  display: flex;
  align-items: center;
  gap: 12px;
}
.kloading button {
  color: var(--accent);
}
.kactions small {
  margin-left: auto;
  color: var(--sub);
  text-align: right;
}
.kwelcome .vm-main {
  margin-top: 18px;
}
.ksearchrow div {
  line-height: 1.65;
}
.kempty {
  color: var(--k3);
  font-size: 14px;
  line-height: 1.85;
  padding: 10px;
}
#klist .kgroup {
  scroll-margin-block: 12px;
}
#askView #question,
#askView #khs {
  color: var(--ink);
}
@media (max-width: 1080px) {
  #askView #kleft {
    padding-top: 0;
  }
  #askView.showLeft #kleft {
    visibility: visible;
  }
}
@media (max-width: 650px) {
  .ktext.markdown-content {
    font-size: 15px;
  }
  .kactions small {
    font-size: 11px;
  }
  .kheader strong {
    white-space: nowrap;
  }
}
[data-theme='dark'] #askView {
  --accent: #9bb6fc;
}
[data-theme='dark'] #askView :is(.kcompose, .knew, .ktrans, #kbottom, .kswitch button.on, #khs) {
  background: var(--bg);
  border-color: var(--line);
}
[data-theme='dark']
  #askView
  :is(.ktools button, .khitem, #sourceCount, .ksline, #khints button, .kswitch button) {
  color: var(--sub);
}
[data-theme='dark']
  #askView
  :is(.ksources, .kswitch, .ksline:hover, .ksearchrow:hover, .ktools button:hover, .khitem:hover) {
  background: var(--paper);
}
[data-theme='dark']
  #askView
  :is(
    .khitem.on,
    .ksline.active,
    .klno,
    .kb-cite-chip,
    .knew:hover,
    .kwmark,
    .kswitch button.on,
    .ktext code,
    #knrefs,
    #khints button:hover
  ) {
  color: var(--accent);
  background: var(--weak);
}
[data-theme='dark'] #askView #kbottom:before {
  background: none;
}
[data-theme='dark'] #askView :is(.khitem, .ksline, .kgroup, .ksources, #khints button) {
  border-color: var(--edge);
}
</style>
