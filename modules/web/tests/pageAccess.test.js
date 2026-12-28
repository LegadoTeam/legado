import assert from 'node:assert/strict'
import test from 'node:test'
import { assertServiceSocket, createPageAccess, socketProtocols } from '../src/api/pageAccess.js'

test('open and unified login modes never request a page token', async () => {
  for (const mode of ['open', 'login']) {
    const page = createPageAccess(async () => mode, () => assert.fail('unexpected prompt'))
    assert.equal(await page.canPoll(), true)
    assert.equal(await page.getToken(), undefined)
    assert.deepEqual(socketProtocols(await page.getToken()), ['legado'])
  }
})

test('protected requests share one prompt and a canceled prompt never starts polling', async () => {
  let calls = 0
  const page = createPageAccess(async () => 'token', async () => {
    if (++calls === 1) throw 'cancel'
    return '令牌'
  })
  assert.equal(await page.canPoll(), false)
  assert.equal(calls, 0)
  const canceled = await Promise.allSettled([page.getToken(), page.getToken()])
  assert.deepEqual(canceled.map(result => result.reason), ['cancel', 'cancel'])
  assert.equal(await page.canPoll(), false)
  assert.equal(calls, 1)
  assert.deepEqual(socketProtocols(await page.getToken()), ['legado', 'legado.token.5Luk54mM'])
  assert.equal(await page.canPoll(), true)
  assert.equal(await page.getToken(), '令牌')
  assert.equal(calls, 2)
  page.invalidate('older')
  assert.equal(await page.canPoll(), true)
  page.invalidate('令牌')
  assert.equal(await page.canPoll(), false)
})

test('failed settings fetch retries and changing access mode stops prompting', async () => {
  let mode
  const page = createPageAccess(async () => {
    if (!mode) throw new Error('offline')
    return mode
  }, async () => 'example')
  await assert.rejects(page.getToken(), /offline/)
  mode = 'token'
  assert.equal(await page.getToken(), 'example')
  page.invalidate('example')
  mode = 'open'
  assert.equal(await page.getToken(), undefined)
})

test('only the service socket at the next port can receive tokens', () => {
  const page = new URL('http://localhost:9527/')
  assertServiceSocket(new URL('ws://localhost:9528/searchBook'), page)
  assertServiceSocket(new URL('wss://example.org:444/rssSourceDebug'), new URL('https://example.org'))
  for (const endpoint of [
    'ws://localhost:9527/',
    'ws://localhost:9529/',
    'wss://localhost:9528/',
    'ws://other:9528/',
    'ws://user@localhost:9528/',
  ]) {
    assert.throws(() => assertServiceSocket(new URL(endpoint), page))
  }
})
