import type { AxiosRequestConfig } from 'axios'
import { http } from '@/utils/http'
import type { PageResult, Position, PositionFlow, PositionFlowQueryParams } from '@/types/api'

export function listPositions(config?: AxiosRequestConfig): Promise<Position[]> {
  return http.get<Position[]>('/positions', config)
}

export function listPositionFlows(
  params: PositionFlowQueryParams,
  config?: AxiosRequestConfig,
): Promise<PageResult<PositionFlow>> {
  return http.get<PageResult<PositionFlow>>('/positions/flows', { ...config, params })
}