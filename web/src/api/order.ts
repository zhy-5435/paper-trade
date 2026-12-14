import type { AxiosRequestConfig } from 'axios'
import { http } from '@/utils/http'
import type { CreateOrderPayload, Order, OrderQueryParams, PageResult } from '@/types/api'

export function createOrder(payload: CreateOrderPayload): Promise<Order> {
  return http.post<Order>('/orders', payload)
}

export function listOrders(
  params: OrderQueryParams,
  config?: AxiosRequestConfig,
): Promise<PageResult<Order>> {
  return http.get<PageResult<Order>>('/orders', { ...config, params })
}

export function listOpenOrders(limit = 50, config?: AxiosRequestConfig): Promise<Order[]> {
  return http.get<Order[]>('/orders/open', { ...config, params: { limit } })
}

export function getOrder(orderNo: string, config?: AxiosRequestConfig): Promise<Order> {
  return http.get<Order>(`/orders/${orderNo}`, config)
}

export function cancelOrder(orderNo: string): Promise<Order> {
  return http.post<Order>(`/orders/${orderNo}/cancel`)
}