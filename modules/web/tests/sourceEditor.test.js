import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const readSource = path =>
  readFileSync(new URL(`../src/${path}`, import.meta.url), 'utf8')

test('keeps the source editor usable without opening hotkeys on load', () => {
  const editor = readSource('views/SourceEditor.vue')
  const toolbar = readSource('components/ToolBar.vue')

  assert.match(editor, /segmented\/style\/css/)
  assert.match(editor, /max-width: 900px/)
  assert.match(toolbar, /hotkeysDialogVisible = ref\(false\)/)
  assert.match(toolbar, /ElMessageBox\.confirm/)
  assert.match(toolbar, /\[0, 1, 2, 3, 4, 7, 8\]/)
  assert.doesNotMatch(toolbar, /撤销操作|重做操作/)
})

test('uses bounded labels and stable source list rows', () => {
  const form = readSource('components/SourceTabForm.vue')
  const list = readSource('components/SourceList.vue')

  assert.match(form, /label-width="140px"/)
  assert.match(list, /:data-key="getSourceUniqueKey"/)
  assert.match(list, /class="source-list-panel"/)
  assert.doesNotMatch(list, /calc\(100% - 75px\)/)
})

test('measures source textareas only while their tab is visible', () => {
  const form = readSource('components/SourceTabForm.vue')
  const editor = readSource('views/SourceEditor.vue')

  assert.match(form, /<el-tabs id="source-edit" v-model="activeTab">/)
  assert.match(form, /:name="name"/)
  assert.match(form, /v-if="activeTab === name"/)
  assert.match(editor, /\.right \{\s*flex: 1/)
  assert.doesNotMatch(editor, /flex: 0 0 360px/)
})

test('keeps the JavaScript source toolbar balanced on narrow screens', () => {
  const editor = readSource('components/JsSourceEditor.vue')

  assert.match(editor, /max-width: 600px/)
  assert.match(editor, /grid-template-columns: repeat\(3, minmax\(0, 1fr\)\)/)
  assert.match(editor, /grid-column: 1 \/ -1/)
})

test('starts new JavaScript sources from the App template', () => {
  const editor = readSource('components/JsSourceEditor.vue')
  const sourceUtils = readSource('utils/souce.ts')
  const vite = readFileSync(
    new URL('../vite.config.ts', import.meta.url),
    'utf8',
  )

  assert.match(editor, /fetchJsSourceTemplate\(\)/)
  assert.match(sourceUtils, /fetch\('js_source_template\.js'\)/)
  assert.match(vite, /copy-js-source-template/)
  assert.match(vite, /app\/src\/main\/assets\/js_source_template\.js/)
})

test('keeps source editor state and mobile controls reachable', () => {
  const editor = readSource('components/JsSourceEditor.vue')
  const view = readSource('views/SourceEditor.vue')
  const tools = readSource('components/SourceTabTools.vue')
  const json = readSource('components/SourceJson.vue')
  const config = readSource('config/bookSourceEditConfig.ts')

  assert.match(editor, /store\.currentSource !== source/)
  assert.match(editor, /let restoringCurrentSource = false/)
  assert.match(editor, /const previousSource = previous\?\.\[1\]/)
  assert.match(editor, /store\.changeCurrentSource\(previousSource\)/)
  assert.match(editor, /source\.bookSourceName.*source\.bookSourceUrl/)
  assert.match(view, /height: 100dvh/)
  assert.match(view, /height: calc\(100dvh - 48px\)/)
  assert.match(
    view,
    /grid-template-rows: minmax\(0, 1fr\) auto minmax\(0, 1fr\)/,
  )
  assert.doesNotMatch(view, /min-height: 520px/)
  assert.match(tools, /set: val => store\.changeTabName\(val\)/)
  assert.doesNotMatch(json, /margin-bottom: 4px/)
  assert.match(config, /返回 -1 表示章评，1 开始表示正文段落/)
  assert.match(
    config,
    /id: 'replyContentRule',[\s\S]*hint: 'text\/replyToName\/img\/audio\/time\/likeCount'/,
  )
})

test('search and debugging use the same checked socket and release loading on cancellation', () => {
  const debugView = readSource('components/SourceDebug.vue')
  const api = readSource('api/api.ts')
  const shelf = readSource('views/BookShelf.vue')

  assert.match(debugView, /await API\.saveSource[\s\S]*await API\.debug/)
  assert.match(debugView, /await API\.debug[\s\S]*catch \(e\) \{\s*store\.debugFinish\(\)/)
  assert.match(shelf, /API\.search\([\s\S]*\.catch\(error => \{\s*closeLoading\(\)\s*isSearching.value = false/)
  assert.equal(api.match(/await openSocket\(/g).length, 2)
  assert.match(api, /assertServiceSocket\(url, location\)[\s\S]*await pageAccess.getToken\(\)[\s\S]*new WebSocket\(url, socketProtocols\(token\)\)/)
  assert.match(api, /pageAccess\.invalidate[\s\S]*checkSession\(\)/)
})

test('checks settings on demand and keeps strict operations separate from page tokens', () => {
  const session = readSource('api/session.ts')
  const axios = readSource('api/axios.ts')
  const shelf = readSource('views/BookShelf.vue')

  assert.match(session, /headers.get\('X-Legado-Web-Login'\) === 'true'/)
  assert.match(session, /if \(webLoginEnabled.value\) return 'login'/)
  assert.match(session, /status === 401.*location\.replace\('\/login'\)/)
  assert.match(axios, /url.origin !== location.origin/)
  assert.match(axios, /strictPaths.has\(url.pathname\)[\s\S]*ElMessageBox.prompt[\s\S]*else if \(tokenPaths.has\(url.pathname\)\)/)
  assert.match(axios, /'\/deleteRssSources'/)
  assert.match(axios, /'\/saveRssSource'/)
  assert.match(axios, /mode: 'same-origin', redirect: 'error'/)
  assert.match(axios, /config.headers.set\('X-Legado-Token'/)
  assert.doesNotMatch(axios + session + readSource('api/pageAccess.js'), /Storage\.setItem/)
  assert.match(shelf, /v-if="webLoginEnabled" method="post" action="\/logout"/)
  assert.match(shelf, /location.assign\(`\$\{url.origin\}\/`\)/)
  assert.match(readSource('components/SourceCheckControls.vue'), /!report && !\(await pageAccess.canPoll\(\)\)/)
  assert.doesNotMatch(readSource('views/SourceEditor.vue'), /requestSourceApiToken/)
})
