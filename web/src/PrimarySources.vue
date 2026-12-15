<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError, type Store } from './api'
import { shanghaiTime } from './report'
import { evidence } from './inventory'

interface Revision { version:number; effectiveDate:string; source:string; inventory:keyof typeof evidence; createdAt:string }
const props = defineProps<{company:string; store:Store}>()
const emit = defineEmits<{expired:[];back:[]}>()
const path = 'companies/'+props.company+'/organization/stores/'+props.store.id+'/primary-sources'
const revisions = ref<Revision[]>([])
const page = ref(0)
const source = ref('')
const inventory = ref<keyof typeof evidence>('NONE')
const date = ref('')
const busy = ref(false)
const loaded = ref(false)
const error = ref('')
const saved = ref('')
const requestId = ref('')
let active = true

async function load(index=0,save=false) {
  if (busy.value) return
  busy.value = true
  error.value = saved.value = ''
  try {
    if (save) {
      try {
        const receipt = await postJson<{version:number}>(path,{
          version:revisions.value[0]?.version??0,requestId:requestId.value,source:source.value,
          effectiveDate:date.value,inventory:inventory.value
        })
        if (!active) return
        saved.value = '主来源已登记 · 版本 '+receipt.version
      } catch(e) {
        if (!(e instanceof RequestError) || e.status!==409) throw e
        error.value = '版本已变化、生效日冲突或未选未来日期，请核对最新修订。'
      }
    }
    loaded.value = false
    requestId.value = date.value = source.value = ''
    inventory.value = 'NONE'
    page.value = index
    revisions.value = []
    const result = await request<Revision[]>(path+'?page='+index)
    if (active) {
      revisions.value = result
      loaded.value = true
    }
  } catch(e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = requestId.value?'未能确认变更，请核对后重试。':'未能读取修订记录，请重试。'
  } finally {
    busy.value = false
  }
}
function submit() {
  if (requestId.value) load(0,true)
  else requestId.value = crypto.randomUUID()
}
onMounted(() => load())
onUnmounted(() => {active=false})
</script>

<template>
  <div class="source">
    <header>
      <h2>主来源</h2>
      <button class="switch" :disabled="busy" @click="emit('back')">返回门店</button>
    </header>
    <strong>{{ store.code }} · {{ store.name }}</strong>
    <p role="status" v-if="saved">{{ saved }}</p>
    <p role="alert" v-if="error">{{ error }}</p>
    <button v-if="!loaded && !busy" class="switch" @click="load()">重新读取</button>
    <form v-if="loaded && !page" @submit.prevent="submit">
      <template v-if="!requestId">
        <label>来源编码
          <input v-model.trim="source" required maxlength="80" pattern="[A-Za-z0-9_\-]{1,80}" placeholder="与导入清单的 source 一致">
        </label>
        <label>生效日（北京时间）
          <input v-model="date" type="date" min="0001-01-01" max="9999-12-31" required>
        </label>
        <label>库存证据类型
          <select v-model="inventory">
            <option v-for="(label,key) in evidence" :key="key" :value="key">{{ label }}</option>
          </select>
        </label>
        <p>{{ revisions.length?'变更只可从未来日期生效。':'首次登记可以覆盖尚未核定的历史日期。' }}同一生效日只能登记一次。</p>
      </template>
      <template v-else>
        <p>从 {{ date }} 起，{{ store.code }} · {{ store.name }} 采用 {{ source }}，库存证据为{{ evidence[inventory] }}。持续至下一生效日。</p>
        <p v-if="!revisions.length">今天或更早生效将使本店已发布窗口过期，请联系有权数据员重算。</p>
        <p v-if="inventory==='CHANGES'">须提供期初和完整变动证据。配置前的普通快照不会变成连续记录。</p>
      </template>
      <div class="actions">
        <button :disabled="busy">{{ requestId?'确认保存':'核对变更' }}</button>
        <button v-if="requestId" type="button" :disabled="busy" class="switch" @click="requestId=''">返回修改</button>
      </div>
    </form>
    <h2>修订记录</h2>
    <p v-if="busy">读取中…</p>
    <p v-else-if="loaded && !revisions.length">主来源未配置</p>
    <ul v-else>
      <li v-for="rev in revisions.slice(0,20)" :key="rev.version">
        <strong>{{ rev.source }} · 版本 {{ rev.version }}</strong>
        <div>{{ rev.effectiveDate }} 生效 · {{ evidence[rev.inventory] }}</div>
        <small>登记时间 {{ shanghaiTime(rev.createdAt).replace('T',' ') }}（北京时间）</small>
      </li>
    </ul>
    <nav v-if="page || revisions.length>20" aria-label="修订翻页">
      <button class="switch" :disabled="busy || !page" @click="load(page-1)">上一页</button>
      第 {{ page+1 }} 页
      <button class="switch" :disabled="busy || revisions.length<=20" @click="load(page+1)">下一页</button>
    </nav>
  </div>
</template>
<style scoped>
.source { max-width:760px }
.workspace .source h2 { margin:24px 0 }
.source p { margin:14px 0 }
[role=status] { color:#403dcc }
form { background:white;border:1px solid #e2e5f0;padding:20px;border-radius:12px;width:min(100%,480px);margin-top:18px }
form label:first-child { margin:0 }
select { width:100%;margin-top:9px;padding:13px;border:1px solid #c9cddd;background:white;border-radius:9px;font:inherit }
nav,.actions { display:flex;gap:12px;align-items:center;flex-wrap:wrap }
.actions { margin-top:18px }
form button { width:auto;padding:12px 18px;margin:0 }
li { display:block }
li small { color:#60677d }
</style>
