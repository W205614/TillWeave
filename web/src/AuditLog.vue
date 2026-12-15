<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError } from './api'
import { stamp } from './report'

interface Event {
  id:string; time:string; actor:string; action:string; target:string; request:string|null; result:string|null
}
const {company} = defineProps<{company:string}>()
const emit = defineEmits<{expired:[]}>()
const log = ref<Event[]>([])
const busy = ref(false)
const hasMore = ref(false)
const error = ref('')
const action = ref('')
const target = ref('')
const trace = ref('')
const start = ref('')
const end = ref('')
const controller = new AbortController()
const actions:Record<string,string> = {
  WINDOW_SELECTION:'核定重叠窗口',PRIMARY_SOURCE_SET:'设置主来源',
  TARGETS_PUBLISHED:'发布门店日目标',NOTICE_READ:'查收通知',
  INQUIRY_OPENED:'创建调查',DECLINE_ASSIGN:'分派告警',DECLINE_CONFIRM:'确认异常',DECLINE_DISMISS:'标记误报',
  DECLINE_RESOLVE:'记录措施',DECLINE_CORRECT:'更正措施',DECLINE_RULE_SCHEDULED:'安排规则',
  RECOMPUTE_REQUESTED:'提交重算',UPLOAD_REQUESTED:'提交导入',UPLOAD_DUPLICATE:'重复导入',
  OVERVIEW_EXPORTED:'导出总览',PERIOD_EXPORTED:'导出周期报表',MEMBER_ENROLLED:'添加成员',MEMBER_CHANGED:'修改授权',
  MEMBER_REVOKED:'撤销授权',STORE_CREATED:'创建门店',REGION_CREATED:'创建区域',
  SKU_VERSION_CREATED:'登记商品',CALENDAR_UPDATED:'更新营业日历',TENANT_CREATED:'开通企业',
  ADMIN_ASSIGNED:'指定管理员',TENANT_DISABLED:'停用企业'
}
const results:Record<string,string> = {
  complete:'调查完成',gap:'数据未齐',cancelled:'已取消',timeout:'调查超时',not_configured:'模型未配置',
  provider:'模型服务异常',invalid_output:'响应校验失败',unavailable:'调查服务不可用',
  access_or_version_changed:'授权或版本已变化',committed:'已提交',queued:'排队中', running:'执行中', succeeded:'成功', rejected:'已拒绝',
  waiting:'待补齐', stale:'已过期', failed:'失败'
}
let applied = new URLSearchParams()
async function load(more=false) {
  busy.value = true
  error.value = ''
  if (!more) {
    log.value = []
    hasMore.value = false
    applied = new URLSearchParams()
    if (action.value) applied.set('action',action.value)
    if (trace.value) applied.set('trace',trace.value)
    if (target.value) applied.set('target',target.value)
    if (start.value) applied.set('start',start.value+':00+08:00')
    if (end.value) applied.set('end',end.value+':00+08:00')
  }
  const query = new URLSearchParams(applied)
  if (more) {
    const last = log.value.at(-1)!
    query.set('cursor',last.id)
    query.set('before',last.time)
  }
  try {
    const items = await request<Event[]>(`companies/${company}/audit?${query}`,{signal:controller.signal})
    hasMore.value = items.length>20
    log.value.push(...items.slice(0,20))
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = e instanceof RequestError && e.status===400
      ? '请检查起止时间和编号格式（UUID）。' : '读取审计记录失败，请重试。'
  } finally { busy.value = false }
}
onMounted(() => load())
onUnmounted(() => controller.abort())
</script>

<template>
  <div class="overview">
    <h2>操作审计</h2>
    <small>北京时间 · 包含开始时刻，不含结束时刻。任务显示当前执行状态。</small>
    <form class="controls" @submit.prevent="load()">
      <label>开始<input type="datetime-local" v-model="start"></label>
      <label>结束<input type="datetime-local" v-model="end"></label>
      <label>操作类型<select v-model="action">
        <option value="">全部操作</option>
        <option v-for="(label,code) in actions" :key="code" :value="code">{{ label }}</option>
      </select></label>
      <label>对象编号<input type="text" v-model.trim="target" maxlength="36"></label>
      <label>追踪编号<input type="text" v-model.trim="trace" maxlength="36"></label>
      <button :disabled="busy" type="submit">查询记录</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!busy && !log.length">没有符合条件的记录</p>
    <article v-for="event in log" class="panel" :key="event.id">
      <header><strong>{{ actions[event.action] ?? event.action }}</strong>{{ event.result ? results[event.result] ?? event.result : '状态不可用' }}</header>
      <small>{{ stamp(event.time) }} · {{ event.action }}</small>
      <details><summary>查看编号</summary>
        <div>审计 {{ event.id }}</div>
        <div>对象 {{ event.target }}</div>
        <div>操作者 {{ event.actor }}</div>
        <div v-if="event.request">请求 {{ event.request }}</div>
      </details>
    </article>
    <button v-if="hasMore" class="switch" :disabled="busy" @click="load(true)">更早记录</button>
  </div>
</template>

<style scoped>
.controls {display:grid;grid-template-columns:repeat(auto-fit,minmax(min(210px,100%),1fr));margin-bottom:24px}
.controls input,.controls select {min-width:0}
details {margin-top:10px}
</style>
