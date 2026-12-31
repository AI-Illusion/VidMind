<template>
  <svg class="vm-i" aria-hidden="true" viewBox="0 0 24 24" v-html="paths[name]"></svg>
</template>
<script setup>
defineProps({ name: { type: String, required: true } })
const paths = {
  sun: '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1"/>',
  moon: '<path d="M20 15a9 9 0 0 1-11-11A9 9 0 1 0 20 15Z"/>',
  logout: '<path d="M11 3H4v18h7M9 12h12m-5-5 5 5-5 5"/>',
  panel: '<rect x="3" y="4" width="18" height="16" rx="3"/><path d="M14 4v16"/>',
  sidebar: '<rect x="3" y="4" width="18" height="16" rx="3"/><path d="M10 4v16"/>',
  archive: '<path d="M3 4h18v5H3zM5 9v11h14V9M10 13h4"/>',
  reuse: '<path d="M4 12a8 8 0 1 1 3 6M4 6v6h6"/>',
  message: '<path d="M21 14a4 4 0 0 1-4 4H9l-6 3V7a4 4 0 0 1 4-4h10a4 4 0 0 1 4 4Z"/>',
  source:
    '<rect x="3" y="3" width="14" height="15" rx="2"/><path d="M21 7v12a2 2 0 0 1-2 2H7M7 8h6m-6 4h4"/>',

  back: '<path d="M20 12H4m7 7-7-7 7-7"/>',
  right: '<path d="m9 5 7 7-7 7"/>',
  read: '<path d="M3 5q4-2 9 1 5-3 9-1v14q-4-2-9 1-5-3-9-1ZM12 6v14"/>',
  edit: '<path d="M13 4H6q-3 0-3 3v11q0 3 3 3h11q3 0 3-3v-6M10 14l1-4 8-8 3 3-8 8Z"/>',
  export: '<path d="M12 3v12m-5-5 5 5 5-5M4 15v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3"/>',
  expand: '<path d="M3 9V4h5M16 4h5v5M21 15v5h-5M3 15v5h5"/>',
  fold: '<path d="M3 9H9V3M21 9h-6V3M3 15h6v6M21 15h-6v6"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 6v6l4 2"/>',
  doc: '<path d="M6 2h8l5 5v13a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V4q0-2 2-2ZM14 2v6h5M8 12h7M8 16h5"/>',
  clip: '<rect x="2.5" y="4.5" width="19" height="15" rx="3"/><path d="M10 9l5 3-5 3Z"/>',
  vol: '<path d="M3 9h4l5-4v14l-5-4H3ZM16 8q4 4 0 8M19 5q6 7 0 14"/>',
  image:
    '<rect x="3" y="3" width="18" height="18" rx="3"/><circle cx="9" cy="9" r="1.8"/><path d="m3 17 5-4 4 4 4-6 5 5"/>',
  copy: '<rect x="8" y="8" width="13" height="13" rx="2"/><path d="M4 16q-1 0-1-2V5q0-2 2-2h9q2 0 2 2"/>',
  chapters: '<path d="M5 6h14M5 12h14M5 18h9"/>',

  stack: '<rect x="3" y="5" width="18" height="15" rx="3"/><path d="M7 2h10M10 10l5 3-5 3Z"/>',
  chat: '<path d="M11 4H7a4 4 0 0 0-4 4v12l5-3h9a4 4 0 0 0 4-4v-2M16.5 1l1.4 4.1L22 6.5l-4.1 1.4-1.4 4.1-1.4-4.1L11 6.5l4.1-1.4Z"/>',
  timer: '<path d="M20 13a8 8 0 1 1-16 0 8 8 0 0 1 16 0ZM12 9v4l3 2M9 2h6M18 7l2-2"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  search: '<circle cx="10.5" cy="10.5" r="7"/><path d="m16 16 5 5"/>',
  grid: '<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
  list: '<path d="M8 5h13M8 12h13M8 19h13M3 5h.3M3 12h.3M3 19h.3"/>',
  sort: '<path d="M6 4v16M3 17l3 3 3-3M11 5h10M11 10h7M11 15h4"/>',
  spark:
    '<path d="M10 5c1.5 6 2.5 7 8 8.5-5.5 1.5-6.5 2.5-8 8.5-1.5-6-2.5-7-8-8.5C7.5 12 8.5 11 10 5ZM18 1v7M14.5 4.5h7"/>',
  down: '<path d="m6 9 6 6 6-6"/>',
  up: '<path d="M12 20V4m-7 7 7-7 7 7"/>',
  arrow: '<path d="M4 12h16m-7-7 7 7-7 7"/>',
  go: '<path d="M5 19 19 5H7m12 0v12"/>',
  more: '<path d="M4 12h.01M12 12h.01M20 12h.01" stroke-width="3.35"/>',
  play: '<path fill="currentColor" d="M7 4.5l12 7.5-12 7.5Z"/>',
  close: '<path d="M5 5l14 14M19 5 5 19"/>',
  check: '<path d="m5 12 5 5L20 7"/>',
  quote: '<path d="M9 5H4v7h5v-1q0 6-5 8M20 5h-5v7h5v-1q0 6-5 8"/>',
  branch:
    '<rect x="9" y="3" width="6" height="5" rx="1"/><path d="M12 8v4M5 16v-4h14v4"/><rect x="2" y="16" width="6" height="5" rx="1"/><rect x="16" y="16" width="6" height="5" rx="1"/>',
  compare: '<path d="M3 6h17l-4-4m5 16H4l4 4M3 10v4m18-4v4"/>',
  upload: '<path d="M12 16V3M7 8l5-5 5 5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/>',
}
</script>
<style>
.vm-i {
  width: 18px;
  height: 18px;
  flex: none;
  vertical-align: middle;
  stroke: currentColor;
  fill: none;
  stroke-width: 1.75;
  stroke-linecap: round;
  stroke-linejoin: round;
}
</style>
