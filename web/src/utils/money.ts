import type { Amount } from '@/types/api'

export function toNumber(value: Amount | null | undefined): number {
  if (value === null || value === undefined || value === '') return 0
  const num = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(num) ? num : 0
}

export function fmtAmount(value: Amount | null | undefined, digits = 2): string {
  return toNumber(value).toLocaleString('zh-CN', {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  })
}

export function fmtPrice(value: Amount | null | undefined): string {
  return toNumber(value).toFixed(2)
}

export function fmtSigned(value: Amount | null | undefined, digits = 2): string {
  const num = toNumber(value)
  const sign = num > 0 ? '+' : ''
  return `${sign}${fmtAmount(num, digits)}`
}

/** 后端比率是小数（0.0123 = 1.23%） */
export function fmtPct(ratio: Amount | null | undefined, digits = 2): string {
  const num = toNumber(ratio) * 100
  const sign = num > 0 ? '+' : ''
  return `${sign}${num.toFixed(digits)}%`
}

export function signClass(value: Amount | null | undefined): 'profit' | 'loss' | 'flat' {
  const num = toNumber(value)
  if (num > 0) return 'profit'
  if (num < 0) return 'loss'
  return 'flat'
}

export function fmtCompact(value: Amount | null | undefined): string {
  const num = toNumber(value)
  const abs = Math.abs(num)
  if (abs >= 100_000_000) return `${(num / 100_000_000).toFixed(2)}亿`
  if (abs >= 10_000) return `${(num / 10_000).toFixed(2)}万`
  return num.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
}

/** 股数 → 手数展示 */
export function fmtHands(shares: Amount | null | undefined): string {
  return `${fmtCompact(toNumber(shares) / 100)}手`
}