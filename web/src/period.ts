import type { Store } from './api'
import { status } from './daily'
import { money } from './report'

export type Period = 'DAY'|'WEEK'|'MONTH'
type Gaps = Record<string, number>
interface Totals {
  expected:number; complete:number|null; targeted:number; unresolved:number; gaps:Gaps
  actual:string|null; target:string|null; knownTarget:string|null; difference:string|null; rate:string|null
}
export interface Summary { progress:Totals|null; plan:Totals; futureGaps:Gaps }
export interface RegionRow {
  region:Store|null; stores:string[]; summary:Summary; rank:number|null; limited:boolean
}
export interface Report {
  regions:RegionRow[]; canExport:boolean; definition:number; zone:string
  trace:string; generated:string; today:string; period:Period; start:string; end:string; cutoff:string|null
  authorized:Store[]; total:Summary; stores:{store:Store;summary:Summary}[]
}
export interface CalendarDay {
  day:string; region:Store|null; status:keyof typeof status; net:string|null
  target:string|null; targetRevision:number|null; conflict:boolean
}
export interface Calendar { page:number; pages:number; days:CalendarDay[] }

const reasons:Record<string,string> = { ...status, NO_TARGET:'未设目标', TARGET_CONFLICT:'已发目标与停业日历冲突' }
export function gaps(items:Gaps) {
  return Object.entries(items).map(([key,count])=>reasons[key]+' '+count).join('、')
}
export function amount(value?:string|null) {
  return money(value)+(value?.endsWith('.00')?'.00':'')
}
export function target(total:Totals) {
  return total.knownTarget!==null ? '已知目标小计 '+amount(total.knownTarget) : '目标 '+amount(total.target)
}
export function rate(total:Totals) {
  return total.rate===null ? '—' : total.rate+'%'
}
