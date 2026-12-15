<script setup lang="ts">
import { computed, ref } from 'vue'
import { money, type Report } from './report'

const { report } = defineProps<{ report: Report }>()
const count = report.currentTrend.length - 1
const point = ref(count)
const all = [...report.currentTrend, ...report.baselineTrend].map(Number)
const min = Math.min(...all)
const max = Math.max(...all) || (min === 0 ? 1 : 0)
const left = computed(() => 100 * Math.min(point.value * 10, duration) / duration + '%')

function elapsed(time: string) {
  const [hours, minutes] = time.split(':').map(Number)
  return hours * 60 + minutes
}
const duration = elapsed(report.end) - elapsed(report.start)
function time(i: number) {
  const m = elapsed(report.start) + Math.min(i * 10, duration)
  return String(Math.floor(m/60)).padStart(2,'0') + ':' + String(m%60).padStart(2,'0')
}

function line(values: string[]) {
  return values.map((v,i) =>
    `${1000 * Math.min(i*10, duration)/duration},${180 * (max - Number(v))/(max-min)}`
  ).join(' ')
}

function locate(event: PointerEvent) {
  const box = (event.currentTarget as HTMLElement).getBoundingClientRect()
  const minutes = duration * (event.clientX-box.left)/box.width
  point.value = minutes >= (duration+(count-1)*10)/2 ? count : Math.max(0, Math.round(minutes/10))
}
</script>

<template>
  <article class="panel trend">
    <header>
      <h2>累计净销售额</h2>
      <small>每 10 分钟 · 元</small>
    </header>
    <div class="legend">
      <b>{{ time(point) }}</b>
      <span>本期 {{ money(report.currentTrend[point]) }}</span>
      <span>上周 {{ money(report.baselineTrend[point]) }}</span>
    </div>
    <div class="graph">
      <div class="ticks">
        <small v-for="i in 3" :key="i">{{ (max - (i-1)*(max-min)/2).toLocaleString('zh-CN') }}</small>
      </div>
      <div class="plot" @pointermove="locate" @pointerdown="locate">
        <svg viewBox="0 0 1000 180" preserveAspectRatio="none" aria-hidden="true">
          <defs>
            <linearGradient id="area" x1="0" x2="0" y1="0" y2="1">
              <stop stop-color="#5754e9" stop-opacity=".20"/>
              <stop offset="1" stop-color="#5754e9" stop-opacity=".01"/>
            </linearGradient>
          </defs>
          <path v-for="i in 5" :key="i" :d="`M0 ${(i-1)*45}H1000`" stroke="#dfe3ed" stroke-dasharray="6 6"/>
          <polygon :points="`0,180 ${line(report.currentTrend)} 1000,180`" fill="url(#area)"/>
          <polyline :points="line(report.baselineTrend)" stroke="#7389a3" stroke-dasharray="6 5"/>
          <polyline :points="line(report.currentTrend)" stroke="#5754e9"/>
        </svg>
        <i :style="{left}"></i>
        <div class="axis"><small>{{ time(0) }}</small><small>{{ time(count) }}</small></div>
        <input type="range" min="0" :max="count" v-model.number="point" aria-label="累计净销售时刻"
               :aria-valuetext="`${time(point)} 本期 ${report.currentTrend[point]} 元，上周 ${report.baselineTrend[point]} 元`">
      </div>
    </div>
  </article>
</template>

<style scoped>
.legend,.axis,.ticks,.graph { display:flex; justify-content:space-between }
.legend { justify-content:flex-start; gap:16px; margin:12px 0 20px; flex-wrap:wrap; font-size:14px }
.legend span::before { content:''; display:inline-block; width:20px; margin:0 6px 4px 0; border-top:3px solid #5754e9 }
.legend span:last-child::before { border-top:3px dashed #7389a3 }
.graph { gap:14px; margin:0 4px 26px 0 }
.ticks { flex-direction:column; text-align:right; margin:-10px 0 }
.plot { position:relative; flex:1; height:178px; min-width:0 }
svg { width:100%; height:100%; overflow:visible; display:block }
polyline { fill:none; stroke-linejoin:round; stroke-width:3; vector-effect:non-scaling-stroke }
i { position:absolute; top:0; bottom:0; border-left:1px solid #5754e9; pointer-events:none }
.axis { margin-top:6px }
input { opacity:0; cursor:crosshair; position:absolute; inset:0; height:100%; margin:0; padding:0 }
.plot:focus-within { outline:2px solid #5754e9; outline-offset:4px }
@media(max-width:540px) {
  .legend { gap:6px 12px; font-size:13px }
  .plot { height:136px }
}
</style>
