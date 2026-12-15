<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError, type Scope, type Store } from './api'
import { lostAccess, stamp } from './report'

const { scope } = defineProps<{scope:Scope}>()
const emit = defineEmits<{expired:[]}>()
const path = 'companies/'+scope.company+'/targets'
const states = {
  unknown_start:'请先登记统计起始日', before_start:'早于统计起始日', unknown_calendar:'请先维护营业日历',
  conflict:'已发布后改为停业，日历冲突', closed:'确认停业', locked:'已锁定', editable:'可填写'
}
type Cell = {store:string; day:string; revision:number; amount:string|null; status:keyof typeof states}
type Row = Cell & { label:string; draft:string }
type Plan = {authorized:Store[]; today:string; cells:Cell[]}
type Version = {revision:number; amount:string; publisher:string; login:string|null; published:string; reason:string}
const selected = ref(scope.stores.slice(0,1).map(s=>s.id))
const start = ref('')
const end = ref('')
const today = ref('')
const open = ref(false)
const busy = ref(false)
const rows = ref<Row[]>([])
const fill = ref('')
const reason = ref('')
const confirmation = ref('')
const error = ref('')
const notice = ref('')
const history = ref<{row:Row; versions:Version[]; page:number}>()
const controller = new AbortController()
onUnmounted(() => controller.abort())

function fen(value:string) {
  if (!/^[0-9]{1,17}([.][0-9]{1,2})?$/.test(value)) return
  const [whole,part=''] = value.split('.')
  const result = BigInt(whole+part.padEnd(2,'0'))
  if (result>0n && result<=9223372036854775807n) return result
}

function yuan(value:bigint) {
  return '¥'+(value/100n).toLocaleString('zh-CN')+'.'+String(value%100n).padStart(2,'0')
}

const edits = computed(() => rows.value.filter(row=>row.draft))
const valid = computed(() => edits.value.length>0 && edits.value.every(row=>fen(row.draft)!==undefined))
const total = computed(() => edits.value.reduce((sum,row)=>sum+fen(row.draft)!,0n))
const existing = computed(() => edits.value.filter(row=>row.amount!==null))
const previous = computed(() => existing.value.reduce((sum,row)=>sum+fen(row.amount!)!,0n))

function failed(e:unknown) {
  if (controller.signal.aborted) return
  if (e instanceof RequestError) {
    if ([401,403,404].includes(e.status)) return emit('expired')
    if (e.status===409) return error.value='本批未发布。版本、营业日历或日期已变化，请重新读取范围。'
    if (e.status===400) return error.value='请检查门店、日期范围、金额和变更原因。每批最多 1,000 格。'
  }
  error.value='暂时无法确认结果，请重试或重新读取范围。'
}

function reset() {
  confirmation.value = reason.value = fill.value = error.value = notice.value = ''
  rows.value = []
  history.value = undefined
}

async function load() {
  reset()
  busy.value = true
  try {
    const data = await postJson<Plan>(path+'/plan',{
      stores:selected.value,start:start.value || null,end:end.value || null
    })
    if (controller.signal.aborted) return
    if (lostAccess(scope.stores,data.authorized)) return emit('expired')
    today.value = data.today
    start.value = data.cells[0].day
    end.value = data.cells[data.cells.length-1].day
    const stores = new Map(data.authorized.map(s=>[s.id,s.name+' · '+s.code]))
    rows.value = data.cells.map(cell=>({...cell,label:stores.get(cell.store)!+' · '+cell.day,draft:''}))
  } catch(e) { failed(e) }
  finally { busy.value = false }
}

async function versions(row:Row,page=0) {
  busy.value = true
  error.value = ''
  try {
    const data = await request<{authorized:Store[]; versions:Version[]}>(
      path+'/'+row.store+'/'+row.day+'?page='+page,{signal:controller.signal})
    if (lostAccess(scope.stores,data.authorized)) return emit('expired')
    history.value = {row,versions:data.versions,page}
  } catch(e) { failed(e) }
  finally { busy.value = false }
}

function apply() {
  for (const row of rows.value) if (row.status==='editable') row.draft = fill.value
}

function preview() {
  confirmation.value = crypto.randomUUID()
  error.value = notice.value = ''
  history.value = undefined
}

async function publish() {
  busy.value = true
  error.value = ''
  try {
    const cells = edits.value.map(({store,day,revision,draft})=>({store,day,revision,amount:draft}))
    const result = await postJson<{count:number}>(path+'?requestId='+confirmation.value,{cells,reason:reason.value})
    if (controller.signal.aborted) return
    await load()
    notice.value = '已发布 '+result.count+' 项门店日目标'
  } catch(e) { failed(e) }
  finally { busy.value = false }
}
</script>

<template>
  <button class="switch" :aria-expanded="open" :disabled="busy"
          @click="open=!open; if (open && selected.length) load(); else reset()">
    门店日目标 {{ open ? '−' : '+' }}
  </button>
  <section v-if="open" aria-label="门店日目标" class="panel targets">
    <h3>净销售目标 · 人民币元</h3>
    <small>北京时间{{ today ? ' '+today : '' }} · 目标日零点锁定。空白不提交。更改范围、重新读取或关闭会清空草稿。</small>
    <p v-if="!scope.stores.length">暂无授权门店</p>
    <template v-else>
      <fieldset :disabled="busy" v-if="!confirmation">
        <legend>选择授权门店</legend>
        <label v-for="s in scope.stores" :key="s.id">
          <input type="checkbox" v-model="selected" :value="s.id" @change="reset">{{ s.name }} · {{ s.code }}
        </label>
        <div class="line">
          <label>开始日期<input type="date" v-model="start" @change="reset"></label>
          <label>结束日期<input type="date" v-model="end" @change="reset"></label>
          <button class="switch" :disabled="!selected.length" @click="load">读取范围</button>
        </div>
      </fieldset>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="rows.length">
        <div v-if="confirmation">
          <h3>发布前核对 · {{ edits.length }} 项</h3>
          <div><span v-if="existing.length">原已设 {{ existing.length }} 项小计 {{ yuan(previous) }}</span>
            <span v-else>原目标均未设置</span> → 新合计 {{ yuan(total) }}</div>
          <p>变更原因 · {{ reason }}</p>
        </div>
        <div v-else class="line">
          <label>统一金额<input inputmode="decimal" v-model.trim="fill" :disabled="busy"></label>
          <button class="switch" :disabled="busy || !fen(fill)" @click="apply">填入全部可编辑格</button>
        </div>
        <div v-for="row in confirmation ? edits : rows" :key="row.store+row.day" class="target">
          <div>
            <b>{{ row.label }}</b>
            <div>原目标 {{ row.amount ? '¥'+row.amount+' · 版本 '+row.revision : '未设置' }}</div>
            <button v-if="row.revision && !confirmation" :disabled="busy" class="switch" @click="versions(row)">发布历史</button>
          </div>
          <strong v-if="confirmation">新目标 {{ yuan(fen(row.draft)!) }} · 版本 {{ row.revision+1 }}</strong>
          <label v-else-if="row.status==='editable'">
            新目标
            <input inputmode="decimal" :aria-label="'新目标 '+row.label" v-model.trim="row.draft" :disabled="busy">
            <span class="loss" v-if="row.draft && !fen(row.draft)">请输入正金额，最多两位小数且不超出分值范围</span>
          </label>
          <span v-else class="gap">{{ states[row.status] }}</span>
          <div v-if="history?.row===row" class="versions">
            <div v-for="v in history.versions.slice(0,20)" :key="v.revision">
              版本 {{ v.revision }} · ¥{{ v.amount }} · {{ v.login ?? v.publisher }} · {{ stamp(v.published) }}
              <div>{{ v.reason }}</div>
            </div>
            <button class="switch" :disabled="busy || !history.page" @click="versions(row,history.page-1)">上一页</button>
            <button class="switch" :disabled="busy || history.versions.length<=20" @click="versions(row,history.page+1)">下一页</button>
            <button class="switch" @click="history=undefined">收起</button>
          </div>
        </div>
        <div v-if="confirmation" class="line">
          <button class="switch" :disabled="busy" @click="confirmation=''">返回修改</button>
          <button class="switch" :disabled="busy" @click="load">重新读取范围</button>
          <button class="primary" :disabled="busy" @click="publish">确认发布</button>
        </div>
        <div v-else class="line">
          <label>变更原因<input maxlength="500" v-model.trim="reason" :disabled="busy"></label>
          <b v-if="valid">{{ edits.length }} 项 · 新合计 {{ yuan(total) }}</b>
          <button class="primary" :disabled="busy || !valid || !reason" @click="preview">核对目标</button>
        </div>
      </template>
    </template>
  </section>
</template>

<style scoped>
.targets { margin-top:12px; overflow-wrap:anywhere }
h3 { margin:6px 0 }
fieldset { margin:12px 0; padding:10px; border:1px solid #e4e7f1; border-radius:10px; min-width:0 }
label { display:inline-block; margin:0; font-weight:500; max-width:100% }
input { margin-top:6px; padding:9px; width:158px; max-width:100% }
input[type=checkbox] { display:inline; width:auto; margin:6px; accent-color:#514ee3 }
.line { display:flex; align-items:end; flex-wrap:wrap; gap:10px; margin:12px 0 }
.target { display:grid; grid-template-columns:1fr minmax(165px,1fr); gap:8px; padding:14px 0; border-top:1px solid #e4e7f1 }
.target div { margin-top:5px }
.versions { grid-column:1/-1; padding:10px; background:#f6f7ff }
.versions button { margin:8px 6px 0 0 }
.primary { background:#514ee3; color:white; padding:12px }
@media(max-width:760px) { .target { grid-template-columns:1fr } }
</style>
