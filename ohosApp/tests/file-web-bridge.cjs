// Run with node ohosApp/tests/file-web-bridge.cjs. Uses DevEco's bundled TypeScript.
const assert = require('node:assert/strict')
const load = require('./load-ets.cjs')

async function testFiles() {
  const events = []
  let granted = true
  let truncated = false
  let failClose = false
  const size = 512 * 1024 * 1024
  const io = {
    OpenMode: { READ_ONLY: 1, WRITE_ONLY: 2, READ_WRITE: 3, CREATE: 4, TRUNC: 8 },
    mkdir: async () => {},
    open: async fd => ({ fd }),
    stat: async fd => ({ size: fd !== 'src' && truncated ? size - 1 : size }),
    copyFile: async (src, dst) => events.push('copy ' + src + ' ' + dst),
    close: async file => {
      events.push('close ' + file.fd)
      if (failClose && file.fd === 'dest') throw Error('close failed')
    },
    unlinkSync: () => events.push('unlink'),
    rmdirSync: () => events.push('rmdir')
  }
  const api = load('FilePickerBridgeHandler', {
    './BridgeDispatch': load('BridgeDispatch'),
    '@ohos.file.fs': { default: io },
    './PermissionBridgeHandler': { ensurePermissionGranted: async () => granted },
    '@kit.MediaLibraryKit': { photoAccessHelper: {
      PhotoType: { IMAGE: 1 },
      getPhotoAccessHelper: () => ({
        createAsset: async () => { events.push('create'); return 'photo' },
        release: async () => events.push('release')
      })
    } }
  })
  api.initFilePickerBridge({})
  let id = 0
  function send(action, payload, cb) {
    api.handleFilePickerRequest(JSON.stringify({ requestId: ++id, gen: 1, action, payload: JSON.stringify(payload) }),
      (_, json) => cb(JSON.parse(json)))
  }
  const copy = () => new Promise(resolve =>
    send('copyDocumentTo', { uri: 'src', destPath: 'dest', destDir: 'dir' }, resolve))
  const save = (length = size) => new Promise(resolve =>
    send('saveImageToAlbum', { extension: 'jpg', srcPath: 'src', size: length }, resolve))
  assert.equal((await copy()).ok, true)
  assert.deepEqual(events.splice(0), ['copy src dest', 'close dest', 'close src'])
  for (const fault of ['short', 'close']) {
    truncated = fault === 'short'
    failClose = fault === 'close'
    assert.equal((await copy()).ok, false)
    assert.deepEqual(events.splice(0), ['copy src dest', 'close dest', 'close src', 'unlink', 'rmdir'])
  }
  failClose = false
  granted = false
  assert.equal((await save()).ok, false)
  granted = true
  const saving = save()
  const running = id
  const queued = copy()
  send('cancel', { requestId: id })
  send('cancel', { requestId: running })
  assert.equal((await saving).cancelled, true)
  assert.equal((await queued).cancelled, true)
  assert.deepEqual(events, [])
  assert.equal((await save(1)).ok, false)
  assert.deepEqual(events.splice(0), ['close src'])
  assert.equal((await save()).ok, true)
  assert.deepEqual(events.splice(0), ['create', 'copy src photo', 'close photo', 'close src', 'release'])
  const stale = save()
  api.invalidateFilePickerSource(2)
  assert.equal((await stale).cancelled, true)
  assert.deepEqual(events, [])
  assert.deepEqual(api.pendingFilePickerRequestIds(), [])
}

function testWeb() {
  const api = load('WebViewBridgeHandler', {}, 'export { foregroundRecords, emitForegroundEvent }')
  const received = []
  for (const id of ['a', 'b']) {
    api.foregroundRecords.set(id, {
      controller: { accessBackward: () => id === 'a', getUrl: () => 'https://' + id },
      eventCallback: (request, json) => { assert.equal(request, 0); received.push(JSON.parse(json)) }
    })
    api.emitForegroundEvent(id, { ok: true, event: 'onReceivedTitle' })
  }
  assert.deepEqual(received.map(x => [x.instanceId, x.url, x.canGoBack]),
    [['a', 'https://a', true], ['b', 'https://b', false]])
  api.foregroundRecords.delete('a')
  api.emitForegroundEvent('a', { ok: true, event: 'onPageFinished' })
  assert.equal(received.length, 2)
}

const timer = setTimeout(() => { throw Error('bridge timeout') }, 5000)
testFiles().then(testWeb).then(() => console.log('File and WebView bridge tests passed'))
  .finally(() => clearTimeout(timer))
