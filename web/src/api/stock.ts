import type { AxiosRequestConfig } from 'axios'
import { http } from '@/utils/http'
import type { PageResult, Quote, Stock } from '@/types/api'

export function listStocks(
  params: { page: number; size: number },
  config?: AxiosRequestConfig,
): Promise<PageResult<Stock>> {
  return http.get<PageResult<Stock>>('/stocks', { ...config, params })
}

export function batchQuotes(codes: string[], config?: AxiosRequestConfig): Promise<Quote[]> {
  return http.get<Quote[]>('/quotes', { ...config, params: { codes: codes.join(',') } })
}