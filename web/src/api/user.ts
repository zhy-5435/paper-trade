import { http } from '@/utils/http'
import type { Profile, UpdateProfilePayload } from '@/types/api'

export function getProfile(): Promise<Profile> {
  return http.get<Profile>('/user/profile')
}

export function updateProfile(payload: UpdateProfilePayload): Promise<Profile> {
  return http.put<Profile>('/user/profile', payload)
}