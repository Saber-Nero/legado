const fs = require('node:fs')
const path = require('node:path')
const sdk = process.env.DEVECO_SDK_HOME || '/Applications/DevEco-Studio.app/Contents/sdk'
const ts = require(path.join(sdk, 'default/openharmony/ets/build-tools/ets-loader/node_modules/typescript'))
function load(name, mocks = {}, extra = '', logger = console) {
  const source = fs.readFileSync(path.join(__dirname, '../entry/src/main/ets/bridge', name + '.ets'), 'utf8')
  const js = ts.transpileModule(source + '\n' + extra, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 }
  }).outputText
  const api = {}
  Function('require', 'exports', 'canIUse', 'console', js)(id => mocks[id] || {}, api, () => true, logger)
  return api
}

module.exports = load
