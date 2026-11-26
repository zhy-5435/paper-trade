import { http } from '@/utils/http'
import type { LoginPayload, LoginResponse, RegisterPayload, RegisterResponse } from '@/types/api'

export function login(payload: LoginPayload): Promise<LoginResponse> {
  return http.post<LoginResponse>('/auth/login', payload)
}

export function register(payload: RegisterPayload): Promise<RegisterResponse> {
  return http.post<RegisterResponse>('/auth/register', payload)
}