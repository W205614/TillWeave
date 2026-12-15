<script setup lang="ts">
import { onMounted, ref } from 'vue'
import Organization from './Organization.vue'
import AuditLog from './AuditLog.vue'
import Overview from './Overview.vue'
import Recompute from './Recompute.vue'
import DeclineRules from './DeclineRules.vue'
import Imports from './Imports.vue'
import WindowSelections from './WindowSelections.vue'
import { post, request, RequestError, type Account, type Company, type Scope } from './api'

const account = ref<Account>()
const companies = ref<Company[]>([])
const current = ref<Company>()
const scope = ref<Scope>()
const username = ref('')
const password = ref('')
const busy = ref(false)
const loading = ref(true)
const error = ref('')
const showReport = ref(false)
const roles: Record<string,string> = {
  MANAGER: '店长', ADMIN: '企业管理员', REGION: '区域经理', ANALYST: '分析师',
  HQ: '总部运营', DATA: '数据管理员', AUDITOR: '审计员'
}

function clear() {
  account.value = undefined
  companies.value = []
  current.value = undefined
  scope.value = undefined
  password.value = ''
}

async function run(action: () => Promise<void>, login = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (e) {
    if (e instanceof RequestError && e.status === 401) {
      clear()
      if (!loading.value) error.value = login ? '账号或密码错误，请重新输入' : '会话已过期，请重新登录'
    } else if (e instanceof RequestError && e.status === 403) {
      clear()
      error.value = '权限或会话已变化，请重新登录'
    } else if (e instanceof RequestError && e.status === 429) {
      error.value = '登录次数过多，请稍后再试'
    } else {
      error.value = '暂时无法连接服务，请重试'
    }
  } finally {
    busy.value = false
    loading.value = false
  }
}

async function restore() {
  const me = await request<Account>('session')
  const list = await request<Company[]>('companies')
  account.value = me
  companies.value = list
}

function login() {
  run(async () => {
    const form = new URLSearchParams({ username: username.value, password: password.value })
    password.value = ''
    await post('login', form)
    await restore()
  }, true)
}

function choose(company: Company) {
  run(async () => {
    scope.value = await post<Scope>('session/companies/' + company.id)
    current.value = company
    showReport.value = ['HQ','REGION','MANAGER','ANALYST'].includes(scope.value.role)
  })
}

function logout() {
  run(async () => {
    await post('logout')
    clear()
    username.value = ''
  })
}

onMounted(() => run(restore))
</script>

<template>
  <main :class="{ workspace: account }">
    <aside>
      <div class="brand">
        <svg width="44" height="30" viewBox="0 0 44 30" fill="none" aria-hidden="true">
          <path d="M5 7L16 23L27 7" stroke="#8889FF" stroke-width="9" stroke-linecap="round" stroke-linejoin="round"/>
          <path d="M18 7L29 23L40 7" stroke="#B7BBFF" stroke-width="8" stroke-linecap="round" stroke-linejoin="round"/>
        </svg>
        TillWeave
      </div>
      <template v-if="!account">
        <div class="intro">
          <p>门店经营分析</p>
          <h2>核对销售变化，<br>追溯每笔交易。</h2>
        </div>
        <svg class="weave" viewBox="0 0 640 420" preserveAspectRatio="none" aria-hidden="true">
          <g fill="none" v-for="i in 24" :key="i">
            <path :d="`M-20 ${150 + i*8} C180 370 260 ${35+i*4} 402 ${176+i*7} S650 ${260-i*8} 700 ${70-i*5}`" stroke="#7478ff" stroke-width="2"/>
            <path :d="`M-20 ${380-i*5} C250 ${210-i*7} 310 460 510 ${155-i*4} S660 ${90-i*3} 690 30`" stroke="#b1b6ff" stroke-width="1"/>
          </g>
        </svg>
      </template>
      <template v-else>
        <div class="nav">{{ showReport && current ? '经营总览' : scope?.role==='AUDITOR' ? '操作审计' : scope?.canConfigureRules ? '告警规则' : scope?.canSelectWindows ? '核定窗口' : scope?.canRecompute || scope?.canImport ? '数据接入' : '企业与门店' }}</div>
        <footer>
          <strong>{{ account.login }}</strong>
          <small v-if="scope">{{ roles[scope.role] }}</small>
          <button type="button" :disabled="busy" @click="logout">退出登录</button>
        </footer>
      </template>
    </aside>
    <section v-if="loading" aria-live="polite">正在获取会话…</section>
    <section v-else-if="!account" class="login">
      <form @submit.prevent="login">
        <h1>登录</h1>
        <p>使用企业分配的账号进入工作区</p>
        <label>账号<input v-model.trim="username" autocomplete="username" placeholder="请输入账号" maxlength="64" required></label>
        <label>密码<input v-model="password" type="password" autocomplete="current-password" placeholder="请输入密码" required></label>
        <p v-if="error" role="alert">{{ error }}</p>
        <button type="submit" :disabled="busy">{{ busy ? '登录中…' : '登录' }}</button>
      </form>
    </section>
    <section v-else :class="{ dashboard: current && showReport }">
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="current && scope">
        <header>
          <h1>{{ current.name }}</h1>
          <button class="switch" :disabled="busy" @click="current = scope = undefined">切换企业</button>
        </header>
        <Overview v-if="showReport" :scope="scope" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
        <Organization v-else-if="scope.role==='ADMIN'" :company="scope.company" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
        <AuditLog v-else-if="scope.role==='AUDITOR'" :company="scope.company" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
        <template v-else-if="scope.canImport || scope.canRecompute || scope.canConfigureRules || scope.canSelectWindows">
          <WindowSelections v-if="scope.canSelectWindows" :scope="scope" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
          <DeclineRules v-if="scope.canConfigureRules" :company="scope.company" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
          <Imports v-if="scope.canImport" :scope="scope" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
          <Recompute v-if="scope.canRecompute" :scope="scope" @expired="clear(); error = '权限或会话已变化，请重新登录'"/>
        </template>
        <template v-else>
        <h2>授权门店 <span>{{ scope.stores.length }}</span></h2>
        <p v-if="!scope.stores.length">暂无门店访问权限</p>
        <ul>
          <li v-for="store in scope.stores" :key="store.id">
            <span class="code">{{ store.code }}</span><strong>{{ store.name }}</strong>
          </li>
        </ul>
        </template>
      </template>
      <template v-else>
        <h1>选择企业</h1>
        <p v-if="!companies.length">暂无可访问的企业，请联系管理员。</p>
        <button v-for="company in companies" :key="company.id" class="company"
                :disabled="busy" @click="choose(company)">{{ company.name }}<span aria-hidden="true">›</span></button>
      </template>
    </section>
  </main>
</template>
