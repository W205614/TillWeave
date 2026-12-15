<script setup lang="ts">
import { computed, ref } from 'vue'
import { money, progress, status, type Row } from './report'

const { rows } = defineProps<{rows: Row[]}>()
const emit = defineEmits<{ open:[row:Row] }>()
const expanded = ref(false)
const minimum = ref('')
const step = ref('')
const owner = ref('')
const alerts = computed(() => rows.filter(r => r.alert?.conclusion==='active' && r.difference!==null))
const gaps = computed(() => rows.filter(r => r.difference===null))
const owners = computed(() => [...new Set(alerts.value.map(r => r.alert!.owner).filter((name): name is string => name!==null))].sort())
const valid = computed(() => /^\d{1,18}(\.\d{1,2})?$/.test(minimum.value) || minimum.value==='')

function cents(amount:string) {
  const [yuan='0',fen=''] = amount.replace(/^-/, '').split('.')
  return BigInt(yuan+fen.padEnd(2,'0'))
}
const matches = computed(() => {
  if (!valid.value) return []
  const lower = cents(minimum.value)
  return alerts.value.filter(r => (!step.value || r.alert!.status===step.value) &&
    (!owner.value || (r.alert!.owner ?? '*')===owner.value) && cents(r.difference!)>=lower)
})
</script>

<template>
  <div class="follow">
    <button type="button" class="switch" :aria-expanded="expanded" @click="expanded=!expanded">
      跟进清单 · 经营告警 {{ alerts.length }} · 数据缺口 {{ gaps.length }}
      <span aria-hidden="true">{{ expanded ? '−' : '+' }}</span>
    </button>
    <div v-if="expanded" class="panel">
      <h2>经营告警</h2>
      <div class="controls">
        <label>下降金额下限（元）<input v-model.trim="minimum" type="text" inputmode="decimal" maxlength="21" placeholder="0.00"></label>
        <label>人工进度<select v-model="step">
          <option value="">全部进度</option><option v-for="(label,key) in progress" :key="key" :value="key">{{ label }}</option>
        </select></label>
        <label>按负责人筛选<select v-model="owner">
          <option value="">全部负责人</option><option value="*">未分派</option>
          <option v-for="login in owners" :key="login" :value="login">{{ login }}</option>
        </select></label>
      </div>
      <p v-if="!valid" role="alert">请输入非负金额，最多两位小数。</p>
      <p v-else-if="!matches.length">当前筛选没有匹配的经营告警</p>
      <button type="button" class="case" v-for="row in matches" :key="row.store.id" @click="emit('open',row)">
        <strong>{{ row.store.name }} · {{ money(row.difference) }}</strong>
        <span>{{ progress[row.alert!.status] }} · {{ row.alert!.owner ?? '未分派' }} ›</span>
      </button>
      <h2>数据缺口</h2>
      <small>此处保留查询范围内全部不可比门店，不参与告警筛选。</small>
      <p v-if="!gaps.length">两期数据均可比较</p>
      <div class="case" v-for="row in gaps" :key="row.store.id">
        <strong>{{ row.store.name }}</strong>
        <span>本期{{ status(row.current) }} · 上周{{ status(row.baseline) }}</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.follow {margin:12px 0}
.follow > button {width:100%;display:flex;align-items:center;justify-content:space-between;min-height:44px}
.panel {margin-top:8px}
.controls {display:grid;grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr));margin-bottom:8px}
.case {display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;
  width:100%;text-align:left;padding:14px 4px;border-top:1px solid #e8eaf2;margin-top:6px}
button.case {background:white;color:#403dcc;overflow-wrap:anywhere}
button.case:hover {background:#f4f3ff}
.follow .panel h2:not(:first-child) {margin-top:22px}
</style>
