<template>
  <svg class="sky" viewBox="0 0 210 90" aria-hidden="true">
    <defs>
      <linearGradient id="sun" x1=".5" y1="0" x2=".5" y2="1">
        <stop stop-color="#ffb375" />
        <stop offset="1" stop-color="#ffe0a6" />
      </linearGradient>
    </defs>
    <circle cx="105" cy="35" r="20" fill="url(#sun)" />
    <path
      stroke="#203969"
      fill="none"
      stroke-linecap="round"
      stroke-width="1.2"
      d="M26 23q4-2 9 2q3-5 8-4M56 15q4 0 6 3q3-3 7-2M8 33q3-1 5 2q2-3 5-3"
    />
  </svg>
  <svg class="land" viewBox="0 0 720 200" preserveAspectRatio="none" aria-hidden="true">
    <defs>
      <linearGradient id="fade">
        <stop stop-color="#fff" stop-opacity="0" />
        <stop offset=".49" stop-color="#fff" />
      </linearGradient>
      <mask id="soft"><rect width="100%" height="100%" fill="url(#fade)" /></mask>
      <linearGradient id="forest" x1="0" x2=".9" y1="0" y2="1">
        <stop stop-color="#6598db" />
        <stop offset="1" stop-color="#3a64b3" />
      </linearGradient>
      <filter id="noise" x="0" y="0" width="100%" height="100%">
        <feTurbulence type="fractalNoise" baseFrequency=".58" numOctaves="3" stitchTiles="stitch" />
      </filter>
      <path
        id="peak"
        d="M0 159 Q135 169 224 126 C294 93 313 127 385 103 S479 65 531 101 S636 167 720 137"
      />
      <path
        id="hill"
        d="M0 217 Q109 135 218 158 C385 202 427 103 488 112 S581 64 658 69 Q691 73 720 92"
      />
      <path id="front" d="M113 216 C282 138 358 215 447 161 S565 167 619 129 Q682 90 720 93" />
    </defs>
    <g mask="url(#soft)">
      <path
        d="M0 159 Q135 169 224 126 C294 93 313 127 385 103 S479 65 531 101 S636 167 720 137V211H0Z"
        fill="#bcd3f4"
      />
      <g>
        <use
          v-for="n in 38"
          :key="n"
          href="#peak"
          fill="none"
          stroke="#fffcdf"
          stroke-opacity=".42"
          stroke-width=".85"
          :transform="'translate(0 ' + 3.4 * (n - 1) + ')'"
        />
      </g>
      <path
        d="M0 217 Q109 135 218 158 C385 202 427 103 488 112 S581 64 658 69 Q691 73 720 92V211H0Z"
        fill="#90b5e3"
      />
      <g>
        <use
          v-for="n in 38"
          :key="n"
          href="#hill"
          fill="none"
          stroke="#fffcdf"
          stroke-opacity=".42"
          stroke-width=".85"
          :transform="'translate(0 ' + 3.4 * (n - 1) + ')'"
        />
      </g>
      <path
        d="M113 216 C282 138 358 215 447 161 S565 167 619 129 Q682 90 720 93V211H0Z"
        fill="url(#forest)"
      />
      <g>
        <use
          v-for="n in 38"
          :key="n"
          href="#front"
          fill="none"
          stroke="#fffcdf"
          stroke-opacity=".42"
          stroke-width=".85"
          :transform="'translate(0 ' + 3.4 * (n - 1) + ')'"
        />
      </g>
      <path d="M337 210 C446 159 535 211 623 165 Q683 135 720 144V211H337Z" fill="#22488d" />
      <rect width="100%" height="100%" filter="url(#noise)" opacity=".105" />
    </g>
  </svg>
</template>
<style scoped>
.sky,
.land {
  position: absolute;
  top: 0;
  height: 100%;
  pointer-events: none;
}
.sky {
  left: 80%;
  transform: translateX(-50%);
}
.land {
  right: -1px;
  width: 84%;
}
@media (max-width: 680px) {
  .land {
    width: 100%;
  }
  .sky {
    left: 76%;
  }
}
</style>
