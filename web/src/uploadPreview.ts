export interface WindowFields { store:string; source:string; start:string; end:string }

export type Gap = WindowFields & {
  delivery:string; batch:string; revision:number; deadline:string; overdue:boolean; missing:string[]; job:string|null
}

export function interval({start,end}: WindowFields) {
  const next = start.slice(0,10) === end.slice(0,10) ? '' : '次日 '
  return start.slice(0,19).replace('T',' ')+'–'+next+end.slice(11,19)
}

// All valid TillWeave fields are single-line identifiers, timestamps or integers.
// Only total the last column. The Worker checks the entire CSV against its manifest.
async function fileSummary(file:File) {
  const lines = (await file.text()).replace(/(?:\r\n?|\n)$/,'').split(/\r\n?|\n/)
  const rows = lines.length - 1
  if (rows > 100000 || !lines[0]) return '请检查文件格式和行数'
  if (file.name.startsWith('inventory-')) return rows+' 行'
  let total = 0n
  for (let i=1; i<lines.length; i++) {
    const line = lines[i]
    const amount = line.slice(line.lastIndexOf(',')+1)
    if (!/^(?:[0-9]{1,18}|"[0-9]{1,18}")$/.test(amount)) return rows+' 行 · 金额格式待核'
    total += BigInt(amount.replaceAll('"',''))
  }
  return rows+' 行 · '+total.toLocaleString('zh-CN')+' 分'
}

export async function preview(files:File[]) {
  const manifest = files.find(f => f.name==='manifest.json')
  if (!manifest || manifest.size>65536 || files.length>9 ||
      files.reduce((sum,f)=>sum+f.size,0)-manifest.size>16*1024*1024) {
    throw new Error('请核对清单、分片数及文件大小')
  }
  const data = JSON.parse(await manifest.text())
  if (![data?.store,data?.source,data?.start,data?.end].every(v=>typeof v==='string') ||
      !Array.isArray(data.files) || !data.files.length ||
      data.files.some((part:unknown)=>!part || typeof (part as {file:unknown}).file!=='string')) {
    throw new Error('清单缺少门店、来源、时段或分片')
  }
  const byName = new Map(files.map(f=>[f.name,f]))
  const listed = new Set(data.files.map((p:{file:string})=>p.file))
  if (byName.size!==files.length || listed.size!==data.files.length ||
      files.some(f=>f!==manifest && !listed.has(f.name))) {
    throw new Error('文件名重复或分片未列入清单')
  }
  const parts = []
  for (const {file,rows,amount_fen} of data.files) {
    const selected = byName.get(file)
    const amount = amount_fen===null ? '' : Number.isSafeInteger(amount_fen)
      ? ' · '+amount_fen.toLocaleString('zh-CN')+' 分' : ' · 请核对原始金额'
    parts.push({name:String(file),control:rows+' 行'+amount,
      actual:selected ? await fileSummary(selected) : '未选择'})
  }
  return {window:data as WindowFields,batch:data.batch,revision:data.revision,parts}
}
