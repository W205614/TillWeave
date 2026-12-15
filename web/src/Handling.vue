<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError } from './api'
import Review from './Review.vue'
import { conclusions, progress, stamp, type Alert } from './report'

interface Entry {
  version:number; evidence:number; actor:string; owner:string; operation:string; status:string
  note:string; effectiveAt:string|null; recorded:string
  deadline:string|null; priorOwner:string|null; priorDeadline:string|null
}
interface Timeline {
  actor:string; canAssign:boolean; canHandle:boolean; handlers:{id:string; login:string}[]
  participants:{id:string; login:string}[]; entries:Entry[]
}
const {company, alert, store, day, start, focus} = defineProps<{
  company:string; alert:Alert; store:string; day:string; start:string; focus?:string
}>()
const emit = defineEmits<{expired:[]; refresh:[]; updated:[status:string,owner:string|null,version:number]}>()
const path = `companies/${company}/declines/${alert.id}/handling`
const abort = new AbortController()
const data = ref<Timeline>()
const latest = computed(() => data.value?.entries[0])
const state = computed(() => latest.value?.status ?? 'OPEN')
const canTake = computed(() => data.value?.canHandle &&
  (!latest.value || latest.value.owner===data.value.actor))
const form = ref<HTMLFormElement>()
const operation = ref('')
const note = ref('')
const owner = ref('')
const effective = ref('')
const deadline = ref('')
const deadlineAction = ref('KEEP')
const assigning = computed(() => operation.value==='ASSIGN')
const requestId = ref('')
const error = ref('')
const busy = ref(false)
const conflict = ref('')
const currentEvidence = ref('')
const original = ref('')
const copyMessage = ref('')
async function copyOriginal() {
  try {
    await navigator.clipboard.writeText(original.value)
    copyMessage.value = '已复制'
  } catch {
    copyMessage.value = '无法访问剪贴板，请选择上方原输入手动复制'
  }
}
const actions:Record<string,string> = {
  ASSIGN:'分派负责人', CONFIRM:'确认异常', DISMISS:'标记误报', RESOLVE:'记录措施', CORRECT:'更正措施'
}
const measure = computed(() => ['RESOLVE','CORRECT'].includes(operation.value))
function name(id:string) {
  return data.value?.participants.find(p=>p.id===id)?.login ?? (id===data.value?.actor ? '本人' : id)
}
function begin(action:string) {
  note.value = owner.value = effective.value = error.value = ''
  deadline.value = ''
  deadlineAction.value = 'KEEP'
  if (action==='ASSIGN' && latest.value && data.value?.handlers.some(h=>h.id===latest.value!.owner)) {
    owner.value = latest.value.owner
  }
  operation.value = action
  requestId.value = crypto.randomUUID()
  nextTick(() => form.value?.scrollIntoView({block:'center'}))
}
function fail(e:unknown) {
  if (abort.signal.aborted) return
  if (e instanceof RequestError && [401,403,404].includes(e.status)) {
    data.value = undefined
    original.value = note.value = operation.value = effective.value = owner.value = deadline.value = ''
    emit('expired')
  }
  else error.value = e instanceof RequestError && e.status===400
    ? (assigning.value ? '请核对负责人和调整理由，指定的截止时间须晚于服务器当前时间。' : '请检查必填项和生效时间。')
    : '未能确认结果，请重新读取处理历史。'
}
async function read(older=false) {
  error.value = ''
  busy.value = true
  try {
    const before = older && data.value?.entries.at(-1)?.version
    const result = await request<Timeline>(path+(before ? '?before='+before : ''),{signal:abort.signal})
    if (older && data.value) data.value.entries.push(...result.entries)
    else {
      if (conflict.value) {
        const [current] = await request<{latestRevision:number;latestConclusion:string}[]>(
          `companies/${company}/declines/${alert.id}/evidence`, {signal:abort.signal})
        if (operation.value==='ASSIGN' ? !result.canAssign : !result.canHandle) {
          original.value = note.value = operation.value = effective.value = owner.value = deadline.value = ''
        }
        currentEvidence.value = '最新证据 #'+current!.latestRevision+
          ' · '+conclusions[current!.latestConclusion]
      }
      data.value = result
      const version = latest.value?.version ?? 0
      if (focus && !result.canHandle) return emit('expired')
      if (version!==alert.version) {
        emit('updated',state.value,latest.value ? name(latest.value.owner) : null,version)
      }
    }
  } catch (e) { fail(e) }
  finally { busy.value = false }
}
async function save() {
  if (busy.value || !data.value) return
  busy.value = true
  error.value = ''
  const version = latest.value?.version ?? 0
  try {
    const body = JSON.stringify({request:requestId.value,evidence:alert.revision,version,
      operation:operation.value,owner:operation.value==='ASSIGN' ? owner.value : data.value.actor,
      deadlineAction:deadlineAction.value,deadline:deadlineAction.value==='SET'
        ? deadline.value+(deadline.value.length===16 ? ':00' : '')+'+08:00' : null,
      note:note.value, effectiveAt:measure.value ? effective.value+(effective.value.length===16 ? ':00' : '')+'+08:00' : null})
    const {token} = await request<{token:string}>('csrf',{signal:abort.signal})
    await request(path,{method:'POST',body,signal:abort.signal,
      headers:{'Content-Type':'application/json','X-CSRF-TOKEN':token}})
    operation.value = ''
    data.value = undefined
    await read()
  } catch (e) {
    if (e instanceof RequestError && [404,409].includes(e.status)) {
      conflict.value = '提交未生效。编辑时人工版本 #'+version+'、证据 #'+alert.revision+' · '+progress[state.value]
      original.value = [actions[operation.value], operation.value==='ASSIGN'
        ? data.value!.handlers.find(h=>h.id===owner.value)?.login : '本人',
        assigning.value && (deadlineAction.value==='SET' ? '截止 '+deadline.value+' 北京时间' :
          deadlineAction.value==='CLEAR' ? '取消期限' : '保留期限'),
        effective.value && effective.value+' 北京时间', note.value].filter(Boolean).join(' · ')
      data.value = undefined
      await read()
    } else fail(e)
  } finally { busy.value = false }
}
onMounted(() => read())
onUnmounted(() => abort.abort())
</script>

<template>
  <div class="handling">
    <p v-if="error" role="alert">{{ error }} <button class="switch" @click="if (!conflict) operation=''; read()">重新读取</button></p>
    <template v-if="data">
      <header><strong>人工进度 · {{ progress[state] }}</strong>
        <span>{{ latest ? '负责人 '+name(latest.owner) : '尚未分派' }}</span></header>
      <p v-if="latest?.deadline">截止 {{ stamp(latest.deadline) }} 北京时间</p>
      <p v-if="latest && data.canAssign && ['OPEN','CONFIRMED'].includes(state) &&
               !data.handlers.some(h=>h.id===latest!.owner)">当前负责人已无处理权，请转派。</p>
      <div v-if="conflict" role="alert">{{ conflict }}。{{ currentEvidence }}。
        当前人工版本 #{{ latest?.version ?? 0 }} · {{ progress[state] }} ·
        {{ latest ? '负责人 '+name(latest.owner) : '尚未分派' }}。
        <template v-if="original">
          <p class="original">原输入 · {{ original }}</p>
          <button class="switch" @click="copyOriginal">复制原输入</button>
          <span role="status">{{ copyMessage }}</span>
        </template>
        <button class="switch" @click="emit('refresh')">刷新总览</button>
      </div>
      <template v-if="!conflict && alert.conclusion==='active'">
        <form ref="form" v-if="operation" @submit.prevent="save">
          <strong>{{ actions[operation] }} · {{ store }}</strong>
          <div>{{ day }} · 证据 #{{ alert.revision }} · 人工版本 #{{ latest?.version ?? 0 }}</div>
          <template v-if="assigning">
            <label>负责人
              <select v-model="owner" required><option value="">选择处理人</option>
                <option v-for="h in data.handlers" :key="h.id" :value="h.id">{{ h.login }}</option>
              </select>
            </label>
            <label>处理期限
              <select v-model="deadlineAction">
                <option value="KEEP">{{ latest?.deadline ? '沿用原期限' : '不设期限' }}</option>
                <option value="SET">指定期限</option>
                <option v-if="latest?.deadline" value="CLEAR">取消期限</option>
              </select>
            </label>
            <label v-if="deadlineAction==='SET'">截止时间（北京时间，须晚于当前时间）
              <input v-model="deadline" type="datetime-local" step="1" required>
            </label>
          </template>
          <div v-else>负责人 · 本人</div>
          <label>{{ assigning && latest ? '转派或调整理由' : measure ? '处理措施' : operation==='DISMISS' ? '误报理由' : '核实备注（选填）' }}
            <textarea v-model.trim="note" maxlength="500" :required="measure || operation==='DISMISS' || (assigning && !!latest)"></textarea>
          </label>
          <template v-if="measure">
            <label>生效时间（北京时间）
              <input v-model="effective" type="datetime-local" step="1" required :min="day+'T'+start">
            </label>
            <small>仅观察生效后的完整时段，复盘时并列次日和同星期数据。</small>
          </template>
          <div class="actions">
            <button class="switch" type="button" :disabled="busy" @click="operation=''">取消</button>
            <button :disabled="busy" type="submit">提交{{ actions[operation] }}</button>
          </div>
        </form>
        <div v-else class="actions">
          <button v-if="data.canAssign && ['OPEN','CONFIRMED'].includes(state)" @click="begin('ASSIGN')">{{ latest ? '转派或调整期限' : '分派负责人' }}</button>
          <template v-if="canTake">
            <button v-if="state==='OPEN'" @click="begin('CONFIRM')">确认异常</button>
            <button v-if="state==='CONFIRMED'" @click="begin('RESOLVE')">记录措施</button>
            <button v-if="state==='RESOLVED'" @click="begin('CORRECT')">更正措施</button>
            <button v-if="['OPEN','CONFIRMED'].includes(state)" class="switch" @click="begin('DISMISS')">标记误报</button>
          </template>
        </div>
      </template>
      <Review v-if="latest && state==='RESOLVED' && !operation && !conflict" :key="latest.version"
              :focus="focus" :company="company" :alert="alert.id" :version="latest.version" :revision="alert.revision"
              @expired="emit('expired')" @refresh="emit('refresh')"/>
      <div v-for="entry in data.entries" :key="entry.version" class="event">
        <strong>#{{ entry.version }} {{ actions[entry.operation] }} · {{ name(entry.actor) }}</strong>
        <div v-if="entry.operation==='ASSIGN'">
          {{ entry.priorOwner ? name(entry.priorOwner) : '未分派' }} → {{ name(entry.owner) }}
          <br>期限 {{ entry.priorDeadline ? stamp(entry.priorDeadline) : '未设' }} →
          {{ entry.deadline ? stamp(entry.deadline) : '未设' }}（北京时间）
        </div>
        <div>{{ entry.note }}</div>
        <div v-if="entry.effectiveAt">生效 {{ stamp(entry.effectiveAt) }} 北京时间</div>
        <small>负责人 {{ name(entry.owner) }} · 证据 #{{ entry.evidence }} · {{ stamp(entry.recorded) }}</small>
      </div>
      <button v-if="(data.entries.at(-1)?.version ?? 1)>1" :disabled="busy" class="switch" @click="read(true)">更早记录</button>
    </template>
  </div>
</template>

<style scoped>
.handling {padding:16px 0;border-top:1px solid #e4e7f1;line-height:1.7}
header,.actions {display:flex;flex-wrap:wrap;gap:8px}
.actions:not(:empty) {margin-top:14px}
.actions button {margin:0;width:auto;padding:10px 14px}
.actions button:not(.switch) {background:#514ee3;color:white}
.event {border-left:3px solid #cfceff;margin:16px 0;padding-left:12px}
form {background:#f5f6fb;border-radius:10px;padding:14px;margin:12px 0;width:100%;scroll-margin-top:76px}
label {margin:10px 0}
textarea,select {font:inherit;display:block;width:100%;border-radius:8px;padding:10px;border:1px solid #ccd1dc}
.original {white-space:pre-wrap;overflow-wrap:anywhere;user-select:text}
form .switch {background:white}
</style>
