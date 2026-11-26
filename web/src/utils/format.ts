import dayjs from 'dayjs'

export interface StatusMeta {
  label: string
  className: string
}

export const ORDER_STATUS: Record<number, StatusMeta> = {
  1: { label: '待成交', className: 'st-pending' },
  2: { label: '部分成交', className: 'st-partial' },
  3: { label: '全部成交', className: 'st-filled' },
  4: { label: '已撤单', className: 'st-canceled' },
  5: { label: '部分撤单', className: 'st-part-canceled' },
  6: { label: '已过期', className: 'st-expired' },
}

export function orderStatusMeta(status: number): StatusMeta {
  return ORDER_STATUS[status] ?? { label: `状态 ${status}`, className: 'st-canceled' }
}

export function stockStatusMeta(status: number): StatusMeta {
  if (status === 0) return { label: '停牌', className: 'st-off' }
  if (status === 2) return { label: '退市', className: 'st-delisted' }
  return { label: '上市', className: 'st-on' }
}

export const FLOW_TYPE_LABELS: Record<number, string> = {
  1: '入金',
  2: '出金',
  3: '冻结',
  4: '解冻',
  5: '买入扣款',
  6: '卖出入账',
  7: '手续费',
  8: '清算调整',
}

export const BIZ_TYPE_LABELS: Record<number, string> = {
  1: '订单',
  2: '成交',
  3: '清算',
  4: '人工',
}

export const POSITION_CHANGE_LABELS: Record<number, string> = {
  1: '买入',
  2: '卖出',
  3: '清算调整',
  4: '冻结',
  5: '解冻',
}

export const MARKET_LABELS: Record<number, string> = {
  1: '沪市',
  2: '深市',
  3: '北交所',
}

export const BOARD_LABELS: Record<number, string> = {
  1: '主板',
  2: '创业板',
  3: '科创板',
  4: '北交所',
}

export function directionLabel(direction: number): string {
  return direction === 1 ? '买入' : '卖出'
}

export function directionClass(direction: number): string {
  return direction === 1 ? 'profit' : 'loss'
}

export function formatDateTime(value?: string | null): string {
  if (!value) return '--'
  const d = dayjs(value)
  return d.isValid() ? d.format('YYYY-MM-DD HH:mm:ss') : value
}

export function formatTime(value?: string | null): string {
  if (!value) return '--'
  const d = dayjs(value)
  return d.isValid() ? d.format('HH:mm:ss') : value
}

export function formatDate(value?: string | null): string {
  if (!value) return '--'
  const d = dayjs(value)
  return d.isValid() ? d.format('YYYY-MM-DD') : value
}

export function today(): string {
  return dayjs().format('YYYY-MM-DD')
}