// 搜索试读前已经保存了书籍，只有用户明确选择不加入时才请求移除。
export async function leaveTrialBook(book, confirm, deleteBook, storage) {
  let error
  while (true) {
    try {
      await confirm(
        error
          ? `${error} 关闭弹窗可继续阅读。`
          : `是否将《${book.name}》放入书架？`,
        error ? '未能确认移除结果' : '放入书架',
        {
          confirmButtonText: error ? '保留现状并退出' : '放入书架',
          cancelButtonText: error ? '重试移除' : '不加入',
          type: error ? 'warning' : 'info',
          distinguishCancelAndClose: true,
          closeOnHashChange: false,
        },
      )
      break
    } catch (action) {
      if (action !== 'cancel') return false
    }

    try {
      const { data } = await deleteBook(book)
      if (data.isSuccess === true) break
      error = data.errorMsg || '未能从书架移除该书。'
    } catch (reason) {
      if (reason === 'cancel' || reason === 'close') return false
      error = '移除请求出错，请检查网络及阅读服务。'
    }
  }
  book.isSeachBook = false
  storage.removeItem('isSeachBook')
  return true
}
