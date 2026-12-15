<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError, type Store } from './api'
import ScopePicker from './ScopePicker.vue'

const props = defineProps<{ company:string }>()
const emit = defineEmits<{ expired:[]; back:[] }>()
const path = 'companies/'+props.company+'/members'
const titles = { HQ:'总部运营', REGION:'区域经理', ANALYST:'分析师', MANAGER:'店长', DATA:'数据管理员', AUDITOR:'审计员' }
const flags = {
  canExport:'导出报表', canAssign:'分派任务', canHandle:'处理告警', canRecompute:'重算窗口',
  canImport:'导入数据', canConfigureRules:'配置全企业告警规则', canSelectWindows:'核定重叠窗口', canPublishTargets:'发布目标'
}
type Role = keyof typeof titles
type Permission = keyof typeof flags
interface Grant extends Partial<Record<Permission,boolean>> { role:Role; regions:Store[]; stores:Store[] }
interface Member extends Grant { id:string; login:string; version:number; active:boolean }
const operations: Permission[] = ['canExport','canAssign','canHandle']
const allowed: Record<Role,Permission[]> = {
  HQ:[...operations,'canPublishTargets'], REGION:operations, ANALYST:operations,
  MANAGER:['canExport'], DATA:['canImport','canRecompute','canConfigureRules','canSelectWindows'], AUDITOR:[]
}
function summarize(grant:Grant) {
  return [titles[grant.role],...grant.regions.map(r=>'区域 '+r.code+' · '+r.name),
    ...grant.stores.map(s=>'门店 '+s.code+' · '+s.name),...allowed[grant.role].filter(f=>grant[f]).map(f=>flags[f]),
    ...(grant.role==='MANAGER'?['处理告警']:[])]
}

const mode = ref<'create'|'link'|'replace'|'revoke'>()
const selected = ref<Member>()
const draft = ref<Grant>({role:'MANAGER',regions:[],stores:[]})
const login = ref('')
const password = ref('')
const existing = ref('')
const confirmation = ref('')
const original = computed(()=>selected.value?.active ? summarize(selected.value) : [])
const next = computed(()=>mode.value==='revoke' ? [] : summarize(draft.value))
const delta = computed(()=>[
  {label:'原权限',values:original.value},
  {label:'将新增',values:next.value.filter(v=>!original.value.includes(v))},
  {label:'将收回',values:original.value.filter(v=>!next.value.includes(v))}
])
const q = ref('')
const page = ref(0)
const rows = ref<Member[]>([])
const busy = ref(false)
const error = ref('')
const notice = ref('')
let active = true

function begin(action?:typeof mode.value,member?:Member) {
  mode.value = action
  selected.value = member
  confirmation.value = login.value = password.value = existing.value = error.value = notice.value = ''
  draft.value = member ? {...member,regions:[...member.regions],stores:[...member.stores]} : {role:'MANAGER',regions:[],stores:[]}
}

function preview() {
  const g = draft.value
  if (mode.value!=='revoke' && ((g.role==='MANAGER' && !g.stores.length) || (g.role==='REGION' && !g.regions.length))) {
    error.value = g.role==='MANAGER' ? '请至少选择一家门店。' : '请至少选择一个区域。'
    return
  }
  error.value = ''
  confirmation.value = crypto.randomUUID()
}

async function submit() {
  const g = draft.value
  const assignment = {
    role:g.role,regions:g.regions.map(r=>r.id),stores:g.stores.map(s=>s.id),
    ...Object.fromEntries(allowed[g.role].map(k=>[k,!!g[k]]))
  }
  const id = '?requestId='+confirmation.value
  if (selected.value) {
    const action = mode.value==='revoke' ? 'revoke' : 'access'
    await postJson(path+'/'+selected.value.id+'/'+action+id+'&version='+selected.value.version,action==='revoke' ? {} : assignment)
    return selected.value.id
  }
  const enrollment = mode.value==='create' ? {login:login.value,password:password.value} : {existingAccount:existing.value}
  return (await postJson<{accountId:string}>(path+id,{...enrollment,assignment})).accountId
}

async function load(index=0, save=false) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    if (save) {
      try {
        const id = await submit()
        if (!active) return
        const version = (selected.value?.version ?? 0)+1
        begin()
        q.value = id
        notice.value = '已保存 · 版本 '+version
      } catch (e) {
        if (!(e instanceof RequestError) || e.status!==409) throw e
        q.value = selected.value?.id ?? (login.value || existing.value)
        begin()
        error.value = '账号已存在或授权版本已变化，请核对最新记录后重新操作。'
      }
    }
    rows.value = []
    const params = new URLSearchParams({q:q.value,page:String(index)})
    const list = await request<Member[]>(path+'?'+params)
    if (!active) return
    rows.value = list
    page.value = index
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else if (e instanceof RequestError && e.status===404) error.value = '账户或所选范围不可用，请核实后重试。'
    else if (e instanceof RequestError && e.status===400) error.value = '请核对账号、密码、UUID 和授权范围。'
    else error.value = '未能确认结果，请重试或重新查询。'
  } finally {
    busy.value = false
  }
}
onMounted(()=>load())
onUnmounted(()=>{active=false})
</script>

<template>
  <div class="members">
    <header>
      <h2>成员权限</h2>
      <button type="button" :disabled="busy" class="switch" @click="emit('back')">返回组织</button>
    </header>
    <p role="alert" v-if="error">{{ error }}</p>
    <p role="status" v-if="notice">{{ notice }}</p>
    <template v-if="!mode">
      <div class="actions">
        <button class="switch" :disabled="busy" @click="begin('create')">新建成员</button>
        <button class="switch" :disabled="busy" @click="begin('link')">关联已有账户</button>
      </div>
      <form class="search" @submit.prevent="load()">
        <input type="search" v-model.trim="q" :disabled="busy" maxlength="64" aria-label="成员账号或 UUID" placeholder="本企业成员账号或 UUID">
        <button :disabled="busy">查询</button>
      </form>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="!rows.length && !error">未找到可管理成员</p>
      <ul>
        <li v-for="member in rows.slice(0,20)" :key="member.id">
          <strong>{{ member.login }} · {{ member.active ? titles[member.role] : '已撤权' }} · 版本 {{ member.version }}</strong>
          <small>{{ member.id }}</small>
          <p v-if="member.active">{{ summarize(member).slice(1).join('，') || '未分配范围或附加权限' }}</p>
          <div class="actions">
            <button class="switch" @click="begin('replace',member)">{{ member.active?'修改授权':'恢复授权' }}</button>
            <button class="revoke" v-if="member.active" @click="begin('revoke',member)">撤回授权</button>
          </div>
        </li>
      </ul>
      <div v-if="page || rows.length>20" class="actions">
        <button class="switch" :disabled="busy || !page" @click="load(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="busy || rows.length<=20" @click="load(page+1)">下一页</button>
      </div>
    </template>
    <form v-else class="edit" @submit.prevent="confirmation ? load(0,true) : preview()">
      <strong v-if="selected">{{ selected.login }} · 版本 {{ selected.version }}</strong>
      <template v-if="confirmation">
        <strong v-if="!selected">{{ login || existing }}</strong>
        <div v-for="item in delta" :key="item.label">
          <h3>{{ item.label }}</h3>
          <p>{{ item.values.join('，') || '无' }}</p>
        </div>
      </template>
      <template v-else>
        <template v-if="mode==='create'">
          <label>新账号<input required v-model.trim="login" pattern="[a-z0-9_.\-]{3,64}" maxlength="64" autocomplete="off"></label>
          <small>3–64 位小写字母、数字、点、下划线或连字符</small>
          <label>初始密码<input type="password" v-model="password" required minlength="12" autocomplete="new-password"></label>
          <small>至少 12 个字符，UTF-8 编码不超过 72 字节</small>
        </template>
        <label v-if="mode==='link'">已有账户 UUID<input required v-model.trim="existing" maxlength="36" autocomplete="off"></label>
        <p v-if="selected">原权限 · {{ original.join('，') || '无' }}</p>
        <template v-if="mode!=='revoke'">
          <label>角色
            <select v-model="draft.role" @change="draft={role:draft.role,regions:[],stores:[]}">
              <option v-for="(name,role) in titles" :key="role" :value="role">{{ name }}</option>
            </select>
          </label>
          <small>切换角色后请重新勾选范围与权限。</small>
          <div class="actions">
            <label v-for="key in allowed[draft.role]" :key="key">
              <input type="checkbox" v-model="draft[key]"> {{ flags[key] }}
            </label>
          </div>
          <p v-if="draft.role==='MANAGER'">店长可处理授权门店的告警。</p>
          <ScopePicker v-if="draft.role!=='MANAGER'" v-model="draft.regions" :company="company" kind="regions" @expired="emit('expired')"/>
          <ScopePicker v-if="draft.role!=='REGION'" v-model="draft.stores" :company="company" kind="stores" @expired="emit('expired')"/>
        </template>
      </template>
      <p v-if="mode==='revoke'" class="warning">立即收回本企业全部权限。未结任务须由有分派权的人员转派。</p>
      <div class="actions">
        <button type="submit" :disabled="busy">{{ confirmation ? '确认保存' : '核对变更' }}</button>
        <button type="button" class="switch" :disabled="busy" @click="confirmation ? confirmation='' : begin()">
          {{ confirmation ? '返回修改' : '取消' }}
        </button>
      </div>
    </form>
  </div>
</template>
<style scoped>
.members { max-width:760px }
.workspace .members h2 { margin:24px 0 }
.members p, h3 { margin:12px 0 }
[role=status] { color:#403dcc }
.actions,.search { display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin-top:16px }
.search { width:100%;flex-wrap:nowrap }
.search input { margin:0;min-width:0 }
.edit { background:white;border:1px solid #e2e5f0;padding:20px;border-radius:12px;width:100% }
.edit label { margin:12px 0 0 }
.actions label { margin:0 }
input[type=checkbox] { display:inline-block;width:auto;margin:0 }
select { font:inherit;margin-left:12px;padding:8px }
.members form button { margin:0;padding:12px 18px;white-space:nowrap;width:auto }
li { display:block }
small { display:block;color:#60677d;margin-top:4px }
.revoke { color:#9e332e;padding:10px;background:#fff0ef }
.warning { color:#9e332e }
</style>
