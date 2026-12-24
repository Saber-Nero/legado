// Run with node ohosApp/tests/lifecycle.cjs. Only the device and Kotlin APIs are mocked.
const assert = require('node:assert/strict')
const load = require('./load-ets.cjs')
const logger = { info() {}, error() {} }

function testCrashArchive() {
  let saved = false
  const events = []
  const stat = name => ({
    size: name === 'large' ? 1024 * 1024 + 1 : 4,
    ino: name === 'changed' ? 2n : 1n, mtime: 1, ctime: 1, isFile: () => true
  })
  const io = {
    OpenMode: { READ_ONLY: 1 },
    statSync: name => typeof name === 'string' ? stat(name) : { ...stat(name.path), ino: 1n },
    openSync: path => {
      if (path === 'missing') throw Error('missing')
      return { fd: { path } }
    },
    closeSync() {},
    readSync(fd, buffer) {
      const data = new Uint8Array(buffer)
      data.fill(65)
      if (fd.path === 'binary') data[0] = 0
      if (fd.path === 'invalid') data[0] = 255
      return fd.path === 'short' ? 2 : data.length
    },
    unlinkSync: path => events.push('delete ' + path)
  }
  let detail
  const api = load('SystemCrashBridge', {
    '@kit.ArkTS': { util: { TextDecoder: { create: () => ({
      decodeToString: bytes => new TextDecoder().decode(bytes)
    }) } } },
    '@ohos.file.fs': { default: io },
    'liblegado_napi.so': { default: {
      reportHostException(kind, text) {
        detail = text
        events.push('save ' + kind)
        if (saved instanceof Error) throw saved
        return saved
      }
    } }
  }, '', logger)
  const report = (...paths) => api.reportSystemCrash({ params: { external_log: paths } })
  for (saved of [false, undefined, Error('disk full')]) {
    report('good')
    assert.deepEqual(events.splice(0), ['save ohos-system-crash'])
  }
  saved = true
  report('good', 'missing', 'large', 'short', 'invalid', 'binary', 'changed', 'good2')
  assert.deepEqual(events, ['save ohos-system-crash', 'delete good', 'delete good2'])
  assert.match(detail, /fault_log_path=good\nfault_log_content:\nAAAA/)
  assert.match(detail, /fault_log_path=short\nfault_log_partial:\nAA\n/)
  assert(!detail.includes('\0'))
}

async function testMarkdown() {
  const tasks = [], cancelled = [], loads = []
  const api = load('MarkdownBridgeHandler', {
    'liblegado_napi.so': { default: {
      buildMarkdownViewerHtmlAsync() {
        const task = Promise.withResolvers()
        tasks.push(task)
        return task.promise
      },
      cancelAsync(task) { cancelled.push(task); return true }
    } }
  }, '', logger)
  api.initMarkdownBridge({ loadData: html => loads.push(html) }, () => {})
  const open = () => { api.handlePageBegin(); api.handlePageEnd() }
  open()
  api.handlePageEnd()
  assert.equal(tasks.length, 1)
  api.handleMarkdownDisappear()
  open()
  assert.deepEqual(cancelled, [tasks[0].promise])
  assert.equal(tasks.length, 2)
  tasks[0].resolve('late')
  await Promise.resolve()
  assert.deepEqual(loads, [])
  api.handleMarkdownDisappear()
  assert.deepEqual(cancelled, tasks.map(t => t.promise))
  tasks[1].reject(Object.assign(Error(), { code: 'E_CANCELLED' }))
  open()
  tasks[2].resolve('current')
  await Promise.resolve()
  api.handleMarkdownDisappear()
  open()
  assert.deepEqual(loads, ['current', 'current'])
  assert.equal(tasks.length, 3)
}

testCrashArchive()
testMarkdown().then(() => console.log('PASS crash retention and Markdown cancellation'))
