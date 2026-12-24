const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'legado-tsfn-'))
const cpp = path.resolve(__dirname, '../entry/src/main/cpp')
const addon = path.join(tmp, 'bridge.node')
try {
  fs.mkdirSync(path.join(tmp, 'napi'))
  fs.writeFileSync(path.join(tmp, 'napi/native_api.h'), '#include <node_api.h>\n')
  execFileSync('clang++', ['-std=c++17', '-bundle', '-undefined', 'dynamic_lookup',
    '-I', path.resolve(path.dirname(process.execPath), '../include/node'),
    '-I', tmp, '-I', cpp, '-I', path.join(cpp, 'include/arm64-v8a'),
    path.join(__dirname, 'tsfn.cpp'), '-o', addon])
  const bridge = require(addon)
  const seen = []
  const timeout = setTimeout(() => { throw Error('TSFN timeout') }, 3000)
  bridge.start(value => {
    seen.push(value)
    if (value === '1') throw Error('simulated callback failure')
    if (value === '32') bridge.close()
  })
  const expected = ['499', 'barrier', 'restore', ...Array.from({ length: 32 }, (_, i) => String(i + 1))]
  function verify() {
    if (!bridge.errors().includes('1/35/')) return setImmediate(verify)
    assert.deepEqual(seen, expected)
    assert.equal(bridge.errors().trim(), '1/33/E_BUSY 2/34/E_CHANNEL_CLOSED 1/1/E_CALLBACK 1/35/E_CHANNEL_CLOSED')
    clearTimeout(timeout)
    console.log('PASS TSFN queue')
  }
  setImmediate(verify)
} finally {
  fs.rmSync(tmp, { recursive: true, force: true })
}
