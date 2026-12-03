#!/usr/bin/env node
// Loads the immutable PWA controller and its real schema/signature validators from source.
// Only the bridge transport is replaced by local ACK callbacks; no PWA files are written.
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const {createRequire} = require('node:module')
const assert = require('node:assert/strict')

const pwa = process.env.V4_PWA_ROOT
const si = process.env.CONET_SI_ROOT
if (!pwa || !si) throw Error('V4_PWA_ROOT and CONET_SI_ROOT are required')
const siRequire = createRequire(path.join(si, 'package.json'))
const ts = siRequire('typescript')
const modules = new Map()
const fixture = JSON.parse(fs.readFileSync(path.join(__dirname,
  '../app/src/test/resources/voice-v4/vectors/wire/offer-accept.json'), 'utf8'))
const {offer, accept} = fixture
const now = offer.createdAt + 2000

function load(file) {
  const absolute = path.resolve(file)
  if (modules.has(absolute)) return modules.get(absolute).exports
  const module = {exports:{}}
  modules.set(absolute, module)
  const js = ts.transpileModule(fs.readFileSync(absolute, 'utf8'), {compilerOptions:{
    allowJs:true, module:ts.ModuleKind.CommonJS, target:ts.ScriptTarget.ES2022,
    esModuleInterop:true,
  }}).outputText
  const localRequire = name => name.startsWith('.')
    ? load(path.resolve(path.dirname(absolute), name) + (path.extname(name) ? '' : '.ts'))
    : siRequire(name)
  const wrapper = vm.runInNewContext('(function(require,module,exports){' + js + '\n})', {
    Buffer, TextEncoder, TextDecoder, console,
    Date: class extends Date { static now() { return now } },
    setTimeout, clearTimeout,
  }, {filename:absolute})
  wrapper(localRequire, module, module.exports)
  return module.exports
}

async function main() {
  const {NativeVoiceV4Bridge} = load(path.join(pwa, 'src/services/nativeVoiceV4Bridge.ts'))
  const caller = new NativeVoiceV4Bridge()
  const callee = new NativeVoiceV4Bridge()
  const callerGen = 'a'.repeat(32)
  const calleeGen = 'b'.repeat(32)
  assert.equal(caller.noteReady({eoa:offer.from,ready:true},offer.from),true)
  assert.equal(caller.retainOutgoing(offer,offer.from),true)
  assert.equal(caller.bindCaller({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.from,
    generation:callerGen,offerSig:offer.sig},offer.from),true)
  assert.equal(callee.noteReady({eoa:offer.to,ready:true},offer.to),true)
  const request={callId:offer.callId,sessionId:offer.sessionId,eoa:offer.to,
    generation:calleeGen,remainingMs:58_000,phase:'load'}
  assert.equal(callee.noteUnlock(request,now),true)
  assert.equal(callee.bindPendingUnlock(offer,offer.to,now),true)
  assert.equal(callee.takeShown(offer.to,true,now)?.generation,calleeGen)
  assert.equal(callee.takeShown(offer.to,true,now),null)
  callee.noteUiReady(offer.to)
  assert.equal(await callee.resumeAnswer(offer.to, async () => ({ok:true,generation:'0'.repeat(32),
    result:{phase:'answer_authorized'}}),now),false)
  assert.equal(await callee.resumeAnswer(offer.to, async () => ({ok:true,generation:calleeGen,
    result:{phase:'answer_authorized'}}),now),true)
  assert.equal(await callee.acceptReady({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.to,
    generation:calleeGen,offerSigSha256:siRequire('ethers').sha256(siRequire('ethers').toUtf8Bytes(offer.sig)).slice(2),
    accept},async () => true,now),true)
  assert.equal(await caller.acceptReceived(accept,async () => ({ok:true,generation:callerGen,
    result:{phase:'verified_accept'}}),now),true)
  assert.equal(caller.notePhase({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.from,
    generation:callerGen,phase:'active'}),true)
  assert.equal(callee.notePhase({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.to,
    generation:calleeGen,phase:'active'}),true)
  assert.equal(caller.noteTerminal({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.from,
    generation:callerGen,cause:'local_hangup'}),'local_hangup')
  assert.equal(callee.noteTerminal({callId:offer.callId,sessionId:offer.sessionId,eoa:offer.to,
    generation:calleeGen,cause:'authenticated_peer_end'}),'authenticated_peer_end')
  console.log(JSON.stringify({result:'PASS',pwaController:'source',directions:2,
    accepted:2,terminal:2,bridge:'local ACK callbacks'}))
}
main().catch(e => {console.error(e.stack);process.exitCode=1})
