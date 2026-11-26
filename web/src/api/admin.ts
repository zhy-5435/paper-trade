import { http } from '@/utils/http'
import type { CreateStockPayload, SettlementResult, Stock, UpdateStockPayload } from '@/types/api'

export function createStock(payload: CreateStockPayload): Promise<Stock> {
  return http.post<Stock>('/admin/stocks', payload)
}

export function updateStock(payload: UpdateStockPayload): Promise<Stock> {
  return http.put<Stock>('/admin/stocks', payload)
}

export function updateStockStatus(code: string, status: number): Promise<void> {
  return http.put<void>(`/admin/stocks/${code}/status`, { status })
}

export function refreshQuotes(): Promise<number> {
  return http.post<number>('/admin/quotes/refresh')
}

export function runSettlement(): Promise<SettlementResult> {
  return http.post<SettlementResult>('/admin/settlement/run')
}