import type { AxiosRequestConfig } from 'axios'
import { http } from '@/utils/http'
import type { Deal, DealQueryParams, PageResult } from '@/types/api'

export function listDeals(
  params: DealQueryParams,
  config?: AxiosRequestConfig,
): Promise<PageResult<Deal>> {
  return http.get<PageResult<Deal>>('/deals', { ...config, params })
}