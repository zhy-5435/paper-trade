import type { AxiosRequestConfig } from 'axios'
import { http } from '@/utils/http'
import type {
  AccountSummary,
  FundFlow,
  FundFlowQueryParams,
  MoneyPayload,
  PageResult,
} from '@/types/api'

export function getAccount(config?: AxiosRequestConfig): Promise<AccountSummary> {
  return http.get<AccountSummary>('/account', config)
}

export function deposit(payload: MoneyPayload): Promise<FundFlow> {
  return http.post<FundFlow>('/account/deposit', payload)
}

export function withdraw(payload: MoneyPayload): Promise<FundFlow> {
  return http.post<FundFlow>('/account/withdraw', payload)
}

export function listFlows(
  params: FundFlowQueryParams,
  config?: AxiosRequestConfig,
): Promise<PageResult<FundFlow>> {
  return http.get<PageResult<FundFlow>>('/account/flows', { ...config, params })
}