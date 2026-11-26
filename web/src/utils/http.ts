import axios, { type AxiosError, type AxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiResult } from '@/types/api'
import { resolveErrorMessage } from '@/types/errorCode'
import { AUTH_STORAGE_KEY } from './constants'

export class ApiError extends Error {
  readonly code: number
  readonly silent: boolean

  constructor(code: number, message: string, silent = false) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.silent = silent
  }
}

const service = axios.create({
  baseURL: '/api',
  timeout: 15000,
})

let unauthorizedHandler: (() => void) | null = null

export function setUnauthorizedHandler(handler: () => void): void {
  unauthorizedHandler = handler
}

function currentToken(): string {
  try {
    const raw = localStorage.getItem(AUTH_STORAGE_KEY)
    if (!raw) return ''
    const parsed = JSON.parse(raw) as { token?: string }
    return parsed.token ?? ''
  } catch {
    return ''
  }
}

service.interceptors.request.use((config) => {
  const token = currentToken()
  if (token && !config.headers.Authorization) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

function rejectBusiness(body: ApiResult<unknown>, silent: boolean): Promise<never> {
  const message = resolveErrorMessage(body.code, body.message)
  if (body.code === 1002) {
    unauthorizedHandler?.()
  } else if (!silent) {
    ElMessage.error(message)
  }
  return Promise.reject(new ApiError(body.code, message, silent))
}

service.interceptors.response.use(
  (response) => {
    const body = response.data as ApiResult<unknown>
    const silent = Boolean(response.config.silent)
    if (body && typeof body.code === 'number') {
      if (body.code === 0) return body.data as never
      return rejectBusiness(body, silent)
    }
    return body as never
  },
  (error: AxiosError<ApiResult<unknown>>) => {
    const silent = Boolean(error.config?.silent)
    const body = error.response?.data
    if (body && typeof body.code === 'number' && body.code !== 0) {
      return rejectBusiness(body, silent)
    }
    if (!silent) {
      const message =
        error.code === 'ECONNABORTED' ? '请求超时，请稍后重试' : '网络异常，请确认后端服务已启动'
      ElMessage.error(message)
    }
    return Promise.reject(new ApiError(-1, error.message, silent))
  },
)

export const http = {
  get<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
    return service.get(url, config) as unknown as Promise<T>
  },
  post<T>(url: string, data?: unknown, config?: AxiosRequestConfig): Promise<T> {
    return service.post(url, data, config) as unknown as Promise<T>
  },
  put<T>(url: string, data?: unknown, config?: AxiosRequestConfig): Promise<T> {
    return service.put(url, data, config) as unknown as Promise<T>
  },
}