import type { ElMessageBox } from 'element-plus'
import type API from '@api'
import type { BaseBook } from '@/book'

export function leaveTrialBook(
  book: BaseBook & { isSeachBook?: boolean },
  confirm: typeof ElMessageBox.confirm,
  deleteBook: typeof API.deleteBook,
  storage: Pick<Storage, 'removeItem'>,
): Promise<boolean>
