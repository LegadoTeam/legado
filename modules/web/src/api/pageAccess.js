// One instance per page. Never persist a token or reuse it for strict operations.
export const createPageAccess = (readMode, prompt) => {
  let mode
  let token
  let pending

  const getMode = () => {
    mode ??= readMode().catch(error => {
      mode = undefined
      throw error
    })
    return mode
  }

  return {
    getMode,
    async canPoll() {
      return (await getMode()) !== 'token' || !!token
    },
    async getToken() {
      if ((await getMode()) !== 'token') return
      if (token) return token
      pending ??= prompt()
        .then(value => (token = value))
        .finally(() => { pending = undefined })
      return pending
    },
    invalidate(rejectedToken) {
      if (rejectedToken === token) token = undefined
      mode = undefined
    },
  }
}

export const assertServiceSocket = (url, page) => {
  const secure = page.protocol === 'https:'
  const defaultPort = secure ? 443 : 80
  if (
    url.protocol !== (secure ? 'wss:' : 'ws:') ||
    url.hostname !== page.hostname ||
    Number(url.port || defaultPort) !== Number(page.port || defaultPort) + 1 ||
    url.username || url.password
  ) throw new Error('请直接打开目标设备的 Web 服务')
}

export const socketProtocols = token => {
  if (!token) return ['legado']
  let binary = ''
  for (const byte of new TextEncoder().encode(token)) {
    binary += String.fromCharCode(byte)
  }
  const encoded = btoa(binary)
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
  return ['legado', `legado.token.${encoded}`]
}
