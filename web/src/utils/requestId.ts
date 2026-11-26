export function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const rand = Math.random().toString(16).slice(2)
  return `${Date.now()}-${rand}-${Math.random().toString(16).slice(2)}`
}