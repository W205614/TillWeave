export class RequestError extends Error {
  constructor(readonly status: number) {
    super('HTTP ' + status)
  }
}

export async function request<T>(path: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch('/api/' + path, { cache: 'no-store', ...options })
  if (!response.ok) throw new RequestError(response.status)
  return response.status === 204 ? undefined as T : response.json()
}

export async function post<T>(path: string, body?: URLSearchParams | FormData): Promise<T> {
  const { token } = await request<{ token: string }>('csrf')
  return request<T>(path, { method: 'POST', body, headers: { 'X-CSRF-TOKEN': token } })
}

export async function postJson<T>(path: string, body: object): Promise<T> {
  const { token } = await request<{ token: string }>('csrf')
  return request<T>(path, {
    method: 'POST', body: JSON.stringify(body),
    headers: { 'X-CSRF-TOKEN': token, 'Content-Type': 'application/json' },
  })
}

export interface Company { id: string; name: string }
export interface Store extends Company { code: string }
export interface Scope { company: string; role: string; stores: Store[]; canRecompute: boolean; canImport: boolean; canConfigureRules: boolean; canPublishTargets: boolean; canSelectWindows: boolean; canHandle: boolean }
export interface Account { login: string; accountId: string }
