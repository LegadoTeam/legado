import assert from 'node:assert/strict'
import test from 'node:test'
import { leaveTrialBook } from '../src/utils/leaveTrialBook.js'

async function exit(actions, responses) {
  const book = { name: '试读', isSeachBook: true }
  const removed = []
  const dialogs = []
  const confirm = async (message, title, options) => {
    dialogs.push({
      message,
      ...options,
      trial: book.isSeachBook,
      cleared: removed.length,
    })
    const action = actions.shift()
    if (action !== 'confirm') throw action
  }
  let requests = 0
  const deleteBook = async () => {
    requests++
    const result = responses.shift()
    if (result instanceof Error || typeof result === 'string') throw result
    return { data: result }
  }
  const leave = await leaveTrialBook(book, confirm, deleteBook, {
    removeItem: key => removed.push(key),
  })
  assert.equal(book.isSeachBook, !leave)
  assert.deepEqual(removed, leave ? ['isSeachBook'] : [])
  assert.ok(dialogs.every(dialog => dialog.trial && !dialog.cleared))
  return { leave, requests, dialogs }
}

const denied = { isSuccess: false, errorMsg: '危险操作开关未开启' }
const success = { isSuccess: true, data: '' }

test('keeping a trial book skips removal entirely', async () => {
  const { leave, requests } = await exit(['confirm'], [])
  assert.equal(leave, true)
  assert.equal(requests, 0)
})

test('a rejected removal keeps the reader open until the user decides', async () => {
  const { leave, requests, dialogs } = await exit(['cancel', 'close'], [denied])
  assert.equal(leave, false)
  assert.equal(requests, 1)
  assert.ok(dialogs[1].message.includes(denied.errorMsg))
  assert.equal(dialogs[1].cancelButtonText, '重试移除')
  assert.equal(dialogs[1].confirmButtonText, '保留现状并退出')
})

test('the user can explicitly leave the book in place after a refusal', async () => {
  const { leave, requests } = await exit(['cancel', 'confirm'], [denied])
  assert.equal(leave, true)
  assert.equal(requests, 1)
})

test('a network failure allows a retry without clearing the trial first', async () => {
  const { leave, requests, dialogs } = await exit(
    ['cancel', 'cancel'],
    [new Error('offline'), success],
  )
  assert.equal(leave, true)
  assert.equal(requests, 2)
  assert.match(dialogs[1].message, /网络/)
})

test('successful removal completes navigation without a second prompt', async () => {
  const { leave, requests, dialogs } = await exit(['cancel'], [success])
  assert.equal(leave, true)
  assert.equal(requests, 1)
  assert.equal(dialogs.length, 1)
})

test('closing the dialog or canceling a token prompt preserves the trial', async () => {
  const closed = await exit(['close'], [])
  assert.equal(closed.dialogs[0].distinguishCancelAndClose, true)
  assert.equal(closed.leave, false)
  assert.equal(closed.requests, 0)
  const canceled = await exit(['cancel'], ['cancel'])
  assert.equal(canceled.leave, false)
  assert.equal(canceled.dialogs.length, 1)
})
