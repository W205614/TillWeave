import { shanghaiTime } from './report'
import type { Store } from './api'

export const status = {
  UNKNOWN_START:'统计起始日待核', BEFORE_START:'尚未纳入统计', NO_CALENDAR:'营业日历待核',
  CLOSED:'已确认停业', CLOSED_CONFLICT:'停业日有收付，请复核', NO_SOURCE:'主来源未配置',
  OUTSIDE:'营业外有收付，请复核', ONGOING:'营业尚未结束', STALE:'窗口已过期，请重算',
  UNRECONCILED:'收付对账不符，请核对源端', OVERLAP:'窗口重叠，待数据员核定',
  REVIEW:'原核定需复核', PARTIAL:'未完整覆盖营业时间', COMPLETE:'全天完整',
}
export const state = {
  STALE:'待重算', ONGOING:'进行中', OUTSIDE:'跨越营业范围',
  INCOMPLETE:'收付未完整入账', UNRECONCILED:'待对账', ELIGIBLE:'可用',
}
export interface Interval { start:string; end:string }
export interface Window extends Interval { version:string; state:keyof typeof state; selected:boolean }
export interface Details {
  store:Store; day:string; statisticsStart:string|null; region:Store|null
  calendarRevision:number|null; source:string|null; sourceVersion:number|null
  expected:Interval[]; covered:Interval[]; gaps:Interval[]; status:keyof typeof status
  selectionVersion:number|null; windows:Window[]; paid:string|null; refund:string|null; net:string|null
}

export function label(interval:Interval) {
  const start = shanghaiTime(interval.start)
  const end = shanghaiTime(interval.end)
  return start.slice(11)+' – '+(start.slice(0,10)!==end.slice(0,10)?'次日 ':'')+end.slice(11)
}
