export const AUTH_STORAGE_KEY = 'stocksim.auth'

export const DEMO_ACCOUNTS = [
  { username: 'user01', password: '123456', label: 'user01', desc: '买方演示账户' },
  { username: 'user02', password: '123456', label: 'user02', desc: '卖方演示账户' },
  { username: 'admin', password: 'admin123', label: 'admin', desc: '管理员控制台' },
] as const

export type DemoUsername = (typeof DEMO_ACCOUNTS)[number]['username']

export const DEMO_PASSWORD = Object.fromEntries(
  DEMO_ACCOUNTS.map((account) => [account.username, account.password]),
) as Record<DemoUsername, string>

export function homePathForRole(role: number): string {
  return role === 2 ? '/admin/stocks' : '/trade'
}