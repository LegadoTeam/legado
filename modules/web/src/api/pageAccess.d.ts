type AccessMode = 'open' | 'token' | 'login'

export function createPageAccess(
  readMode: () => Promise<AccessMode>,
  prompt: () => Promise<string>,
): {
  getMode(): Promise<AccessMode>
  canPoll(): Promise<boolean>
  getToken(): Promise<string | undefined>
  invalidate(rejectedToken?: string): void
}

export function assertServiceSocket(url: URL, page: Location): void
export function socketProtocols(token?: string): string[]
