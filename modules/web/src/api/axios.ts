import axios from 'axios'
import { ElMessageBox } from 'element-plus'
import { handleUnauthorized } from './session'

sessionStorage.removeItem('sourceApiToken')
sessionStorage.removeItem('sourceApiEndpoint')
localStorage.removeItem('apiToken')
localStorage.removeItem('remoteUrl')

const strictPaths = new Set([
  '/backup',
  '/restoreBackup',
  '/restoreBackupFromUrl',
  '/deleteBook',
  '/deleteBookSources',
  '/deleteRssSources',
  '/deleteReplaceRule',
])

const ajax = axios.create({ baseURL: location.origin, timeout: 120_000 })

ajax.interceptors.request.use(async config => {
  const url = new URL(ajax.getUri(config), location.origin)
  if (url.origin !== location.origin) throw new Error('请直接打开目标设备的 Web 服务')
  if (
    strictPaths.has(url.pathname) ||
    (url.pathname === '/saveBookSources' && url.searchParams.get('mode') === 'replace')
  ) {
    const { value } = await ElMessageBox.prompt(
      '此操作需要再次验证当前访问令牌',
      '确认操作',
      { inputType: 'password', inputValidator: value => !!value.trim() },
    )
    config.headers.set('X-Legado-Token', value.trim())
  }
  return config
})

ajax.interceptors.response.use(
  response => response,
  error => {
    handleUnauthorized(error.response?.status)
    throw error
  },
)

export default ajax
