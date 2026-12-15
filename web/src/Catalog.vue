<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError } from './api'
import { stamp } from './report'
import StaleWindows from './StaleWindows.vue'

interface Revision { name:string; category:string; effectiveAt:string; onSale:boolean }
interface Item extends Revision { code:string }
const props = defineProps<{ company:string }>()
const emit = defineEmits<{ back:[]; expired:[] }>()
const path = 'companies/'+props.company+'/organization/skus'
const query = ref('')
const page = ref(0)
const items = ref<Item[]>([])
const history = ref<Revision[]>()
const code = ref('')
const name = ref('')
const category = ref('')
const effectiveAt = ref('')
const onSale = ref(true)
const confirmation = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')
let active = true

function report(e:unknown) {
  if (!active) return
  if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
  else if (e instanceof RequestError && e.status===400) error.value = '请核对编码、商品资料和生效时刻。'
  else error.value = '未能确认商品记录，请重试。'
}
async function list(index=0) {
  busy.value = true
  history.value = undefined
  code.value = confirmation.value = message.value = error.value = ''
  items.value = []
  try {
    const params = new URLSearchParams({page:String(index),q:query.value})
    const rows = await request<Item[]>(path+'?'+params)
    if (!active) return
    items.value = rows
    page.value = index
  } catch (e) {
    report(e)
  } finally {
    busy.value = false
  }
}

async function inspect(save=false) {
  if (busy.value) return
  busy.value = true
  message.value = error.value = ''
  const endpoint = path+'/'+encodeURIComponent(code.value)
  try {
    if (save) {
      try {
        const version = await postJson<Revision>(endpoint+'?requestId='+confirmation.value,{
          effectiveAt:effectiveAt.value+'+08:00',name:name.value,category:category.value,onSale:onSale.value
        })
        message.value = '已保存版本 · '+stamp(version.effectiveAt)
      } catch (e) {
        if (!(e instanceof RequestError) || e.status!==409) throw e
        error.value = '该生效时刻已有版本，请核对最新历史，不能覆盖。'
      }
      if (!active) return
      confirmation.value = ''
    }
    const result = await request<Revision[]>(endpoint)
    if (!active) return
    history.value = result
    effectiveAt.value = name.value = category.value = ''
    onSale.value = true
  } catch (e) {
    report(e)
  } finally {
    busy.value = false
  }
}

function preview() {
  error.value = ''
  confirmation.value = crypto.randomUUID()
}
onMounted(()=>list())
onUnmounted(()=>{active=false})
</script>

<template>
  <div class="catalog">
    <header>
      <h2>商品管理</h2>
      <button class="switch" :disabled="busy" @click="history ? list(page) : emit('back')">{{ history?'返回商品列表':'返回组织' }}</button>
    </header>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="!history">
      <form class="row" @submit.prevent="list()">
        <input type="search" aria-label="商品编码或名称" placeholder="商品编码或名称" v-model.trim="query" maxlength="100" :disabled="busy">
        <button :disabled="busy">查询</button>
      </form>
      <form class="row" @submit.prevent="inspect()">
        <input v-model.trim="code" required pattern="[A-Za-z0-9_\-]{1,80}" maxlength="80" :disabled="busy"
          aria-label="登记商品编码" placeholder="输入完整编码">
        <button :disabled="busy" class="switch">登记商品</button>
      </form>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="!items.length && !error">未找到商品，可输入完整编码登记。</p>
      <template v-else>
        <p>按生效时间最晚的一版显示，可能包含未来安排。时间均为北京时间。</p>
        <ul>
          <li v-for="item in items.slice(0,20)" :key="item.code">
            <div>
              <strong>{{ item.code }} · {{ item.name }}</strong>
              <small>{{ item.category }} · {{ item.onSale?'上架':'下架' }} · {{ stamp(item.effectiveAt) }} 生效</small>
            </div>
            <button class="switch" @click="code=item.code; inspect()">版本历史</button>
          </li>
        </ul>
      </template>
      <header v-if="page || items.length>20">
        <button class="switch" :disabled="busy || !page" @click="list(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="busy || items.length<=20" @click="list(page+1)">下一页</button>
      </header>
    </template>
    <template v-else>
      <h3>{{ code }} · {{ history.length?'追加版本':'首次登记' }}</h3>
      <form class="editor" @submit.prevent="confirmation ? inspect(true) : preview()">
        <template v-if="!confirmation">
          <label>商品名称<input v-model.trim="name" maxlength="100" required></label>
          <label>商品类目<input v-model.trim="category" maxlength="100" required></label>
          <label>生效时刻（北京时间）<input v-model="effectiveAt" type="datetime-local" step="1" required></label>
          <label>在售状态
            <select v-model="onSale"><option :value="true">上架</option><option :value="false">下架</option></select>
          </label>
        </template>
        <template v-else>
          <strong>{{ name }} · {{ category }} · {{ onSale?'上架':'下架' }}</strong>
          <p>{{ effectiveAt.replace('T',' ') }} 起生效（北京时间）</p>
          <p>适用于本企业使用该商品的门店。旧版保留，回补可能使相关门店的已发布窗口待重算。</p>
        </template>
        <div class="row">
          <button type="submit" :disabled="busy">{{ confirmation?'确认保存':'核对变更' }}</button>
          <button v-if="confirmation" class="switch" type="button" :disabled="busy" @click="confirmation=''">返回修改</button>
        </div>
      </form>
      <h3>版本历史 · 北京时间</h3>
      <p v-if="!history.length">暂无版本</p>
      <ul>
        <li v-for="revision in history" :key="revision.effectiveAt">
          <strong>{{ revision.name }} · {{ revision.category }} · {{ revision.onSale?'上架':'下架' }}</strong>
          <span>{{ stamp(revision.effectiveAt) }} 生效</span>
        </li>
      </ul>
      <StaleWindows v-if="!busy" :company="company" @expired="emit('expired')"/>
    </template>
  </div>
</template>
<style scoped>
.catalog { max-width:760px }
.catalog p { margin:16px 0 }
[role=status] { color:#403dcc }
.editor { background:white;border:1px solid #e2e5f0;border-radius:12px;padding:20px;width:min(100%,520px) }
.editor label { margin:12px 0 }
.editor input { min-width:0;max-width:100% }
select { font:inherit;padding:8px;margin-left:10px }
.row { width:100%;display:flex;align-items:center;gap:12px;margin:16px 0 }
.row input { margin:0;min-width:0 }
.row button { margin:0;white-space:nowrap;width:auto;padding:12px 16px }
li { justify-content:space-between;flex-wrap:wrap;gap:8px }
small { display:block;color:#60677d;margin-top:4px }
</style>
