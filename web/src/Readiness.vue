<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError } from './api'
import { evidence } from './inventory'
import { shanghaiTime } from './report'

interface Check {
  code: string; name: string; region: string; statisticsStart: string|null
  calendarRevision: number|null; closed: boolean
  importer: boolean; recomputer: boolean; viewer: boolean
  source: string|null; sourceVersion:number|null; evidence:keyof typeof evidence|null; missingParts:boolean
  windows: number; stale: number; posted: number; eligible: number
  baseline: number; baselineStale: number; comparable: number
  catalog: boolean; lines: boolean; mapped: boolean; lineGap: boolean; inventory: boolean
}
const props = defineProps<{company:string}>()
const emit = defineEmits<{expired:[];back:[]}>()
const day = ref(shanghaiTime(new Date().toISOString()).slice(0,10))
const query = ref('')
const page = ref(0)
const rows = ref<Check[]>([])
const busy = ref(false)
const error = ref('')
const checked = ref('')
let active = true

async function load(index = 0) {
  if (busy.value) return
  busy.value = true
  checked.value = error.value = ''
  rows.value = []
  page.value = index
  const params = new URLSearchParams({day:day.value,q:query.value,page:String(index)})
  try {
    const result = await request<Check[]>('companies/'+props.company+'/organization/readiness?'+params)
    if (active) {
      rows.value = result
      checked.value = day.value
    }
  } catch(e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = '未能读取接入状态，请检查日期并重试。'
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
onUnmounted(() => { active = false })
</script>

<template>
  <div class="readiness">
    <header>
      <h2>接入检查</h2>
      <button class="switch" @click="emit('back')">返回组织</button>
    </header>
    <form @submit.prevent="load()" @input="checked=''">
      <label>检查日期（北京时间）
        <input v-model="day" :disabled="busy" type="date" min="0002-01-01" max="9999-12-31" required>
      </label>
      <label>门店编码或名称
        <input v-model.trim="query" :disabled="busy" type="search" maxlength="100" placeholder="全部门店">
      </label>
      <button :disabled="busy">查询</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="busy">正在检查…</p>
    <p v-else-if="!checked">条件已修改，请查询。</p>
    <p v-else-if="!rows.length">未找到门店</p>
    <template v-else>
      <p>检查 {{ checked }} 主来源已发布的窗口。未配置时仅清点各来源窗口，不能据此确认全天覆盖。无上周基准不影响本期日报，缺库存不影响净销售。</p>
      <article v-for="s in rows.slice(0,20)" :key="s.code">
        <header>
          <strong>{{ s.code }} · {{ s.name }}</strong>
          <span>{{ s.calendarRevision ? '当日' : '当前' }}区域 {{ s.region }}</span>
        </header>
        <dl>
          <dt>全天统计</dt>
          <dd>
            <b>管理员</b>
            <template v-if="s.source">主来源 {{ s.source }} · 版本 {{ s.sourceVersion }}</template>
            <template v-else>主来源未配置</template>
            <div>统计起始日 {{ s.statisticsStart ?? '待核' }}</div>
            <div v-if="s.calendarRevision">{{ s.closed?'已确认停业':'已配置营业班次' }} · 修订 {{ s.calendarRevision }}</div>
            <div v-else>日历未配置，请在门店下补齐营业日历。</div>
          </dd>
          <dt>人员授权<small>全天统计</small></dt>
          <dd><b>管理员</b> 导入{{ s.importer?'已':'未' }}授权 · 重算{{ s.recomputer?'已':'未' }}授权 · 经营查看{{ s.viewer?'已':'未' }}授权</dd>
          <dt>首批交付<small>全天统计</small></dt>
          <dd>
            <b>数据员</b>
            <div v-if="s.missingParts">存在缺片交付，请先补齐。</div>
            <template v-if="!s.windows">无已发布窗口{{ s.closed?'，停业无交易时无需交付':'，请核查交付回执' }}</template>
            <template v-else>
              共 {{ s.windows }} 个窗口，{{ s.posted===s.windows?'收付均已入账':'收付已入账且未过期 '+s.posted+' 个' }}
              <div v-if="s.stale">有 {{ s.stale }} 个过期，请先重算。</div>
              <div v-if="s.posted+s.stale<s.windows">收付未齐，请核对分片和入账状态。</div>
              <div v-if="s.eligible<s.posted">核查营业班次、营业外收付与未对账退款。</div>
            </template>
          </dd>
          <dt>同店对比</dt>
          <dd>
            <b>数据员</b>
            <template v-if="!s.windows">等待本期窗口</template>
            <template v-else-if="!s.baseline">无上周对应窗口</template>
            <template v-else>
              同来源同时间段可比 {{ s.comparable }}/{{ s.windows }}
              <div v-if="s.baseline<s.windows">上周缺少 {{ s.windows-s.baseline }} 个对应窗口。</div>
              <div v-if="s.baselineStale">上周 {{ s.baselineStale }} 个窗口过期，请重算。</div>
              <div v-if="s.comparable<s.baseline">请核对两期日历与收付完整性。</div>
            </template>
          </dd>
          <dt>商品解释</dt>
          <dd>
            <b>管理员</b>
            <div v-if="s.evidence">库存声明 · {{ evidence[s.evidence] }}</div>
            <template v-if="!s.catalog">无已生效商品</template>
            <template v-else-if="s.stale">重算后复核商品映射</template>
            <template v-else-if="!s.lines">已有商品目录，暂无商品行可核对</template>
            <template v-else>{{ s.mapped?'商品行已映射':'存在未映射商品行，请核对商品生效时刻' }}</template>
            <div v-if="s.windows && !s.stale">
              <b>数据员</b> {{ s.lineGap?'商品行待核，':'' }}{{ s.inventory?'库存已入账，连续性需另核':'缺少完整库存交付' }}
            </div>
          </dd>
        </dl>
      </article>
      <nav v-if="page || rows.length>20" aria-label="门店翻页">
        <button class="switch" :disabled="!page" @click="load(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="rows.length<=20" @click="load(page+1)">下一页</button>
      </nav>
    </template>
  </div>
</template>
<style scoped>
.readiness { max-width:760px }
.workspace .readiness h2 { margin:24px 0 }
form,nav { display:flex;gap:12px;align-items:end;flex-wrap:wrap;width:100% }
form button { margin:0;width:auto;padding:14px 20px }
label { margin:0;flex:1;min-width:184px }
article { background:white;border:1px solid #e2e5f0;border-radius:12px;padding:18px 22px;margin:16px 0 }
article header { flex-wrap:wrap;gap:6px }
article span { color:#60677d;font-size:14px }
dl { margin:10px 0 0;display:grid;grid-template-columns:6em 1fr;font-size:15px }
dt,dd { margin:0;padding:10px 0;border-top:1px solid #edf0f6 }
dt { font-weight:600 }
small { display:block;color:#60677d;font-weight:400 }
b { color:#403dcc;font-weight:500 }
nav { align-items:center }
@media(max-width:600px) {
  article { padding:14px }
  dl { grid-template-columns:5em 1fr;font-size:14px }
  form button { width:100%;padding:11px }
}
</style>
