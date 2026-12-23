import { ElMessageBox } from 'element-plus'
import { ref } from 'vue'
import { createPageAccess } from './pageAccess'

export const webLoginEnabled = ref(false)

export const isPromptCanceled = (reason: unknown) =>
  reason === 'cancel' || reason === 'close'

export const ignorePromptCancel = (reason: unknown) => {
  if (!isPromptCanceled(reason)) throw reason
}

export const handleUnauthorized = (status?: number) => {
  if (status === 401) location.replace('/login')
}

export const pageAccess = createPageAccess(
  async () => {
    const response = await fetch('/getJsSourceApiTokenRequired', {
      cache: 'no-store',
      mode: 'same-origin',
      redirect: 'error',
    })
    handleUnauthorized(response.status)
    if (!response.ok) throw new Error('获取 Web 访问设置失败')
    const result = await response.json()
    if (result.isSuccess !== true || typeof result.data !== 'boolean') {
      throw new Error('Web 访问设置格式错误')
    }
    webLoginEnabled.value = response.headers.get('X-Legado-Web-Login') === 'true'
    if (webLoginEnabled.value) return 'login'
    return result.data ? 'token' : 'open'
  },
  async () => {
    const { value } = await ElMessageBox.prompt(
      '请输入阅读应用中配置的访问令牌，仅在当前页面使用',
      'Web 与 MCP 访问令牌',
      { inputType: 'password', inputValidator: value => !!value.trim() },
    )
    return value.trim()
  },
)

export const checkSession = async () => {
  try {
    await pageAccess.getMode()
  } catch {
    // Leave the shelf usable. Protected actions retry the settings request.
  }
}
