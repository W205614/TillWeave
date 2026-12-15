import type { Store } from './api'

export interface Amounts {
  paid: string
  refund: string
  net: string
  orders: number
  ticket: string | null
}

export interface Period {
  version: string
  published: string
  exclusions: string[]
  received: number
  expected: number
  amounts: Amounts | null
}

export interface Alert { id:string; revision:number; conclusion:string; status:string; owner:string|null }
export const progress:Record<string,string> = {
  OPEN:'待核实', CONFIRMED:'已确认', DISMISSED:'误报', RESOLVED:'已处理'
}
export const conclusions: Record<string,string> = {
  active:'有效', pending:'待补数据', withdrawn:'已撤销'
}

export interface Row {
  alert: Alert | null
  store: Store
  current: Period | null
  baseline: Period | null
  difference: string | null
}

export interface Report {
  canExport: boolean
  overLimit: boolean
  trace: string
  refreshed: string
  definition: number
  currency: string
  zone: string
  day: string
  baselineDay: string
  source: string
  start: string
  end: string
  phase: 'scheduled' | 'ongoing' | 'ended'
  rows: Row[]
  authorized: Store[]
  comparable: number
  current: Amounts | null
  baseline: Amounts | null
  difference: string | null
  percent: string | null
  currentTrend: string[]
  baselineTrend: string[]
}

export function clockSeconds(time: string) {
  const [hour, minute, second = 0] = time.split(':').map(Number)
  return hour * 3600 + minute * 60 + second
}

export function clockLabel(seconds: number) {
  if (seconds === 86400) return '次日 00:00'
  return new Date(seconds * 1000).toISOString().slice(11,seconds % 60 ? 19 : 16)
}

export interface Published {
  day: string
  start: string
  end: string
  source: string
  stores: number
}

export interface WindowDirectory {
  today: string
  authorized: Store[]
  windows: Published[]
  more: boolean
}

export function lostAccess(before: Store[], current: Store[]) {
  const allowed = new Set(current.map(s=>s.id))
  return before.some(s=>!allowed.has(s.id))
}

export function windowLabel({start,end}: Pick<Report,'start'|'end'>) {
  return clockLabel(clockSeconds(start)) + '–' + clockLabel(clockSeconds(end) || 86400)
}

const reasons: Record<string, string> = {
  stale: '有新数据，待重算', unknown_calendar: '营业日待核', outside_hours: '非完整营业时段',
  incomplete: '数据未齐', unreconciled_refund: '退款待核'
}

export function status(period: Period | null) {
  if (!period) return '未发布'
  if (!period.exclusions.length) return '完整'
  return period.exclusions.map(key =>
    key === 'incomplete' && period.received < period.expected
      ? `订单仅到 ${period.received}/${period.expected}` : reasons[key]
  ).join('、')
}

export function money(amount?: string | null) {
  if (amount == null) return '—'
  const [whole, fraction] = amount.replace(/^-/, '').split('.')
  return (amount.startsWith('-') ? '−' : '') + '¥' + BigInt(whole).toLocaleString('zh-CN')
    + (fraction === '00' ? '' : '.' + fraction)
}

export function stamp(iso: string) {
  return new Date(iso).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
}
