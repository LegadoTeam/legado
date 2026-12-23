export const handleUnauthorized = (status?: number) => {
  if (status === 401) location.replace('/login')
}

export const checkSession = async () => {
  try {
    const response = await fetch('/getJsSourceApiTokenRequired', {
      cache: 'no-store',
    })
    handleUnauthorized(response.status)
  } catch {
    return
  }
}
