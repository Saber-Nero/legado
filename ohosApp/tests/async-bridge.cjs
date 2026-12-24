// Run with node ohosApp/tests/async-bridge.cjs after stageOhosNativeLibraries (macOS).
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'legado-async-'))
const cpp = path.resolve(__dirname, '../entry/src/main/cpp')
const addon = path.join(tmp, 'bridge.node')
try {
  fs.mkdirSync(path.join(tmp, 'napi'))
  fs.writeFileSync(path.join(tmp, 'napi/native_api.h'), '#include <node_api.h>\n')
  execFileSync('clang++', ['-std=c++17', '-bundle', '-undefined', 'dynamic_lookup',
    '-I', path.resolve(path.dirname(process.execPath), '../include/node'),
    '-I', tmp, '-I', cpp, '-I', path.join(cpp, 'include/arm64-v8a'),
    path.join(__dirname, 'async-bridge.cpp'), '-o', addon])
  const bridge = require(addon)
  async function run() {
    let ticked = false
    setImmediate(() => { ticked = true })
    const shelf = bridge.bookshelfListAsync()
    assert(shelf instanceof Promise)
    assert.equal(await shelf, '[]')
    assert(ticked)
    assert.equal(await bridge.importBookSourceAsync('[]'), 0)
    await assert.rejects(bridge.importBookSourceAsync('{'), { code: 'E_SOURCE_JSON' })
    assert.equal(await bridge.loadChapterAsync('书', 7), '书\0正文')
    assert.equal(await bridge.loadChapterAsync('书', 8), '')
    assert.equal(await bridge.chapterListAsync('书'), '[]')
    assert.equal(await bridge.buildMarkdownViewerHtmlAsync(), '<html/>')
    for (const index of [-1, 0.5, NaN, Infinity, 2147483648, '1']) {
      await assert.rejects(bridge.loadChapterAsync('书', index), { code: 'E_ARGUMENT' })
    }
    await assert.rejects(bridge.searchBookAsync('a\0b'), { code: 'E_ARGUMENT' })
    await assert.rejects(bridge.chapterListAsync(), { code: 'E_ARGUMENT' })
    await assert.rejects(bridge.bookshelfListAsync('extra'), { code: 'E_ARGUMENT' })
    const inputs = Array.from({ length: 500 }, (_, i) => '测试📚' + i)
    const batch = Array.from({ length: 2 }, () => bridge.bookshelfListAsync())
    const queued = bridge.importBookSourceAsync('[]')
    batch.push(...inputs.slice(0, 7).map(q => bridge.searchBookAsync(q)))
    const excess = bridge.searchBookAsync('overflow')
    const rejected = assert.rejects(queued, { code: 'E_CANCELLED' })
    assert.equal(bridge.cancelAsync(queued.then(() => {}, () => {})), false)
    assert.equal(bridge.cancelAsync(queued), true)
    assert.equal(bridge.cancelAsync(queued), false)
    batch.push(bridge.chapterListAsync('replacement'))
    await assert.rejects(excess, { code: 'E_BUSY' })
    await rejected
    assert.deepEqual(await Promise.all(batch), ['[]', '[]', ...inputs.slice(0, 7), '[]'])
    assert.equal(bridge.stats()[4], 2) // 排队取消的导入没有调用 Kotlin。
    assert.equal(bridge.cancelAsync(shelf), false)

    const read = bridge.searchBookAsync('slow')
    const write = bridge.importBookSourceAsync('slow')
    const until = Date.now() + 1000
    while ((bridge.stats()[0] !== 2 || bridge.stats()[4] !== 3) && Date.now() < until) {
      await new Promise(resolve => setTimeout(resolve, 1))
    }
    assert.equal(bridge.stats()[0], 2)
    assert.equal(bridge.cancelAsync(write), false)
    assert.equal(bridge.cancelAsync(read), true)
    assert.equal(bridge.cancelAsync(read), false)
    await assert.rejects(read, { code: 'E_CANCELLED' })
    assert.equal(await write, 0)
    // 同一 JS 调用栈内突发 500 项。Complete 还不能回到 JS 线程，容量应精确为 10。
    const burst = await Promise.allSettled(inputs.map(q => bridge.searchBookAsync(q)))
    assert.deepEqual(burst.slice(0, 10), inputs.slice(0, 10).map(value => ({ status: 'fulfilled', value })))
    assert(burst.slice(10).every(r => r.status === 'rejected' && r.reason.code === 'E_BUSY'))
    assert.deepEqual(bridge.stats(), [0, 2, 0, 1, 3, 0])
    for (let i = 0; i < inputs.length; i += 10) {
      const chunk = inputs.slice(i, i + 10)
      assert.deepEqual(await Promise.all(chunk.map(q => bridge.searchBookAsync(q))), chunk)
    }
    assert.deepEqual(bridge.stats(), [0, 2, 0, 1, 3, 0])
    console.log('PASS async bridge')
  }
  run().catch(error => { console.error(error); process.exitCode = 1 })
} finally {
  fs.rmSync(tmp, { recursive: true, force: true })
}
