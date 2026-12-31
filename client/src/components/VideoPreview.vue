<template>
  <div ref="host" class="vm-preview" :class="{ 'is-player': player }">
    <VmIcon name="clip" class="fallback" />
    <img v-if="cover" :src="cover" alt="" loading="lazy" @error="coverFailed = true" />
    <video
      v-else-if="url"
      :src="url"
      :muted="!player"
      :controls="player"
      playsinline
      preload="metadata"
      disablepictureinpicture
      :class="{ ready }"
      @loadedmetadata="metadata"
      @loadeddata="ready = true"
      @seeked="ready = true"
      @error="url = ''"
    ></video>
    <time v-if="showTime && duration">{{ timeLabel(duration) }}</time>
  </div>
</template>
<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { apiRequest } from '../api.js'
import { timeLabel } from '../library.js'
import VmIcon from './VmIcon.vue'
const props = defineProps({
  item: { type: Object, required: true },
  at: Number,
  showTime: Boolean,
  player: Boolean,
})
const host = ref(null),
  visible = ref(false),
  coverFailed = ref(false),
  url = ref(''),
  duration = ref(0),
  ready = ref(false)
const cover = computed(
  () => !coverFailed.value && !props.player && props.at == null && props.item.coverUrl,
)
let observer
onMounted(() => {
  if (!window.IntersectionObserver) {
    visible.value = true
    return
  }
  observer = new IntersectionObserver(
    ([entry]) => {
      visible.value = entry.isIntersecting
    },
    { rootMargin: '120px' },
  )
  observer.observe(host.value)
})
onUnmounted(() => observer?.disconnect())
watch(
  [visible, () => props.item.id, () => props.item.status, cover],
  async ([active, id, status, poster], _, cleanup) => {
    url.value = ''
    ready.value = false
    duration.value = Number(props.item.durationMs || 0) / 1000
    if ((!active && !props.player) || !id || poster || (status && status !== 'COMPLETED')) return
    const ac = new AbortController()
    cleanup(() => ac.abort())
    try {
      const res = await apiRequest('/media/playback?id=' + encodeURIComponent(id), {
        signal: ac.signal,
      })
      if (!res.ok) return
      const src = await res.json()
      if (!ac.signal.aborted && typeof src === 'string') url.value = src
    } catch {
      /* 播放地址不可用时保留占位图，卡片仍可操作。 */
    }
  },
)
function metadata(event) {
  const player = event.currentTarget
  duration.value = Number.isFinite(player.duration) ? player.duration : 0
  if (duration.value)
    player.currentTime = Math.min(
      props.at ?? Math.min(duration.value * 0.15, 90),
      Math.max(0, duration.value - 0.1),
    )
  if (props.player) player.play().catch(() => {})
}
</script>
<style scoped>
.vm-preview {
  position: relative;
  overflow: hidden;
  aspect-ratio: 16/9;
  width: 100%;
  background: linear-gradient(145deg, var(--weak), var(--paper));
  isolation: isolate;
}
.vm-preview .fallback {
  position: absolute;
  left: 50%;
  top: 50%;
  transform: translate(-50%, -50%);
  color: var(--accent);
  opacity: 0.45;
  width: 20%;
  height: 24%;
}
.vm-preview img,
.vm-preview video {
  display: block;
  position: absolute;
  inset: 0;
  object-fit: cover;
  width: 100%;
  height: 100%;
  pointer-events: none;
}
.vm-preview video:not(.ready) {
  opacity: 0;
}
time {
  position: absolute;
  right: 9px;
  bottom: 9px;
  z-index: 1;
  color: white;
  background: #0a0d12ce;
  font:
    550 12px 'Segoe UI',
    sans-serif;
  padding: 3px 6px;
  border-radius: 5px;
}
.vm-preview.is-player video {
  pointer-events: auto;
  object-fit: contain;
  background: black;
  opacity: 1;
}
</style>
