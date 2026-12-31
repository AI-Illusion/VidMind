<template>
  <dialog ref="dialog" class="vm-dialog" aria-label="选择参考视频" @click.self="close()">
    <div class="split">
      <h2>选择参考视频</h2>
      <button class="vm-icon" @click="close" aria-label="关闭"><VmIcon name="close" /></button>
    </div>
    <input
      class="vm-field"
      type="search"
      v-model="q"
      placeholder="搜索已加载的视频…"
      aria-label="搜索视频"
    />
    <div class="scope-bar">
      <span>{{
        pending.length ? '已选 ' + pending.length + ' / 50' : '默认最近 50 个'
      }}</span><button @click="pending = []">默认范围</button
      ><button @click="useDone">仅已出稿</button
      ><button @click="$emit('refresh')" :disabled="loading">刷新</button>
    </div>
    <div class="scope-list">
      <button
        v-for="v in filtered"
        :key="v.id"
        class="pick"
        :aria-pressed="pending.includes(v.id)"
        @click="toggle(v.id)"
      >
        <span><VmIcon name="check" v-if="pending.includes(v.id)" /></span>
        <div>{{ v.filename }}</div>
        <small>{{ state(v) }}</small>
      </button>
      <p v-if="!filtered.length">{{ loading ? '正在读取…' : '没有匹配的视频' }}</p>
      <button v-if="more" :disabled="loading" @click="$emit('more')">加载更早的视频</button>
    </div>
    <p role="status">{{ warning }}</p>
    <button class="vm-main" @click="confirm">确定</button>
  </dialog>
</template>
<script setup>
import { ref, computed } from 'vue'
import VmIcon from './VmIcon.vue'
import { effectiveMediaState } from '../taskSync.js'
const props = defineProps({ videos: Array, loading: Boolean, more: Boolean })
defineEmits(['refresh', 'more'])
const selected = defineModel({ type: Array, default: () => [] })
const dialog = ref(null),
  q = ref(''),
  pending = ref([]),
  warning = ref('')
const filtered = computed(() =>
  props.videos.filter((v) => v.filename?.toLowerCase().includes(q.value.trim().toLowerCase())),
)
const state = (v) =>
  ({
    DONE: '已出稿',
    ANALYZING: '分析中',
    TRANSCRIBING: '转写中',
    QUEUED: '排队中',
    PAUSED: '暂停',
    FAILED: '失败',
    FILE_FAILED: '异常',
    UPLOADING: '上传中',
  })[effectiveMediaState(v, null)] || '待分析'
function open() {
  q.value = ''
  warning.value = ''
  pending.value = [...selected.value]
  dialog.value.showModal()
}
function close() {
  dialog.value.close()
}
function toggle(id) {
  warning.value = ''
  if (pending.value.includes(id)) pending.value = pending.value.filter((i) => i !== id)
  else if (pending.value.length >= 50) warning.value = '最多可选择 50 个视频'
  else pending.value.push(id)
}
function useDone() {
  const done = props.videos
    .filter((v) => effectiveMediaState(v, null) === 'DONE')
    .slice(0, 50)
    .map((v) => v.id)
  warning.value = done.length ? '' : '已加载的列表中没有已出稿视频'
  if (done.length) pending.value = done
}
function confirm() {
  selected.value = [...pending.value]
  close()
}
defineExpose({ open })
</script>
<style scoped>
input {
  margin: 16px 0 10px;
}
.scope-list {
  max-height: 44dvh;
  overflow: auto;
  padding-block: 3px;
}
.scope-bar,
.pick {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}
.scope-bar {
  padding-block: 8px;
  flex-wrap: wrap;
  color: var(--sub);
}
.scope-bar span {
  margin-right: auto;
}
.scope-bar button,
.scope-list > button:not(.pick) {
  color: var(--accent);
}
.pick {
  width: 100%;
  padding: 13px 5px;
  border-bottom: 1px solid var(--edge);
  font-size: 14px;
  text-align: left;
}
.pick div {
  flex: 1;
  white-space: normal;
  overflow-wrap: anywhere;
}
.pick:hover {
  background: var(--paper);
}
.pick span {
  display: grid;
  place-items: center;
  width: 17px;
  height: 17px;
  border-radius: 5px;
  border: 1px solid var(--line);
  color: white;
}
.pick[aria-pressed='true'] span {
  background: #365cc8;
}
.pick .vm-i {
  width: 13px;
  height: 13px;
}
.pick small,
p {
  color: var(--sub);
}
.vm-main {
  margin-top: 14px;
  width: 100%;
}
</style>
