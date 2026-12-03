#!/usr/bin/env node
// Run the selected PWA's real bridge handlers against the Android host test process.
// JSON lines carry Android WebMessage traffic in place of the system WebView.
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const readline = require('node:readline')
const {createRequire} = require('node:module')
const {webcrypto} = require('node:crypto')
const assert = require('node:assert/strict')

const pwa = process.env.V4_PWA_ROOT
const si = process.env.CONET_SI_ROOT
if (!pwa || !si) throw Error('V4_PWA_ROOT and CONET_SI_ROOT are required')
const deps = createRequire(path.join(si, 'package.json'))
const ts = deps('typescript')
const modules = new Map()
const emit = data => process.stdout.write(JSON.stringify(data) + '\n')
const window = new EventTarget()
window.top = window.self = window
window.setTimeout = setTimeout
window.clearTimeout = clearTimeout
window.location = new URL('https://appassets.androidplatform.net/')
let hangupTrace
window.BeamioShell = {postMessage(raw) {
  const body = JSON.parse(raw)
  if (body.action === 'voiceV4Hangup') hangupTrace?.push({action:body.action,args:body.args})
  emit({channel:'shell',body})
}}
window.BeamioChat = {postMessage(raw) { emit({channel:'chat',body:JSON.parse(raw)}) }}
const context = vm.createContext({
  window, CustomEvent, Event, Buffer, TextEncoder, TextDecoder, crypto:webcrypto,
  Uint8Array, ArrayBuffer, DataView,
  AbortController, ReadableStream, WritableStream, TransformStream, atob, btoa,
  process:{env:{}}, navigator:{userAgent:'Android WebView'},
  setTimeout, clearTimeout, setInterval, clearInterval,
  console:{info(){},warn(){},error(){}},
})

function load(base) {
  const file = [base, base + '.ts', base + '.tsx', path.join(base,'index.ts')].find(name =>
    fs.existsSync(name) && fs.statSync(name).isFile())
  if (!file) throw Error('Missing PWA module ' + path.relative(pwa,base))
  if (modules.has(file)) return modules.get(file).exports
  const module = {exports:{}}
  modules.set(file,module)
  const js = ts.transpileModule(fs.readFileSync(file,'utf8'), {compilerOptions:{
    allowJs:true, module:ts.ModuleKind.CommonJS, target:ts.ScriptTarget.ES2022, esModuleInterop:true,
  }}).outputText
  const localRequire = name => {
    if (name.startsWith('@/')) return load(path.join(pwa,'src',name.slice(2)))
    if (name.startsWith('.')) return load(path.resolve(path.dirname(file),name))
    return deps(name)
  }
  vm.runInContext('(function(require,module,exports){' + js + '\n})', context, {filename:file})(localRequire,module,module.exports)
  return module.exports
}

const service = name => load(path.join(pwa,'src/services',name))
const {nativeVoiceV4Bridge:bridge,installNativeVoiceV4ReadyListener} = service('nativeVoiceV4Bridge')
const {createNativeVoiceV4Offer,nativeV4DialPayload,nativeV4IncomingPayload,requestNativeV4Command,requestNativeVoiceBridge} =
  service('nativeVoiceV4Handoff')
const {verifyOfferV4} = service('voiceV4Verification')
const {encryptForPeerTemporary,createOfferV4,createAcceptV4,decryptForOwnTemporary} = service('voiceV4Flow')
const {createBrowserVoiceEphemeralV4} = service('voiceEphemeralV4')
const {decodeProtectedV4} = service('voiceV4Inbox')
const {encryptVoiceOfferEnvelope,postVoiceV4Offer} = service('voiceV4OfferDelivery')
const {finishVoiceCallLocally} = service('voiceCallTeardown')
const {afterUiUnlock,confirmV4AnswerUnlock} = service('passcode/uiUnlockNative')
const {requestNativeAck} = service('nativeChatRouteRegister')
const {decrypt,readKey,readMessage,readPrivateKey} = deps('openpgp')
const {Wallet,verifyMessage} = deps('ethers')
const {installBeamioShellReceiver,requestBeamioShell} = load(path.join(pwa,'src/utils/beamioShellChannel'))
const {installBeamioChatReceiver} = load(path.join(pwa,'src/utils/androidChatChannel'))
const {installNativeCallHangupWatcher,handleShellNativeCallHangup,setConnectedCall,sendNativeV4HangupIntent} =
  load(path.join(pwa,'src/utils/nativeCallHangup'))
let pageAccount
installNativeVoiceV4ReadyListener()
installBeamioShellReceiver()
installBeamioChatReceiver()
installNativeCallHangupWatcher(payload => handleShellNativeCallHangup(payload,pageAccount))

let held
let browser
const sendUnlock = async command => {
  const answer = await requestNativeAck(command,8_000,command.reqId)
  assert.equal(answer.kind,'payload',`No ${command.type} reply`)
  return answer.payload
}
const sendResume = args => requestNativeV4Command('voiceV4ResumeAnswer',args)

async function openEnvelope(armor, key) {
  const message = await readMessage({armoredMessage:armor})
  const opened = await decrypt({message,decryptionKeys:await readPrivateKey({armoredKey:key}),format:'binary'})
  const envelope = JSON.parse(Buffer.from(Buffer.from(opened.data).toString('utf8'),'base64').toString('utf8'))
  assert.equal(verifyMessage(envelope.text,envelope.signMessage).toLowerCase(),envelope.from)
  return envelope
}

async function postOffer(data) {
  const offer = data.browser ? browser.offer : held
  const wallet = new Wallet(data.testKey)
  const offerArmor = await encryptVoiceOfferEnvelope(offer,data.peerPgp,text => wallet.signMessage(text))
  const previousFetch = context.fetch
  let posts = 0
  context.fetch = (url,options) => {
    assert.equal(url,'https://isolated-entry.conet.network/post')
    assert.match(data.url,/^http:\/\/127\.0\.0\.1:[0-9]+\/post$/)
    posts++
    return fetch(data.url,options)
  }
  try {
    const ok = await postVoiceV4Offer({offer,offerArmor,peerPgp:data.peerPgp,
      ownRoute:data.mailbox,calleeRoute:data.mailbox,canSend:() => true,nodes:[
        {domain:'isolated-mailbox',ip_addr:'127.0.0.1',armoredPublicKey:data.mailbox},
        {domain:'isolated-entry',ip_addr:'127.0.0.2',armoredPublicKey:data.entry},
      ]})
    return {ok,offerArmor,posts}
  } finally { context.fetch = previousFetch }
}

async function prepareBrowser(data, role) {
  const wallet = new Wallet(data.testKey)
  const store = createBrowserVoiceEphemeralV4()
  const eoa = wallet.address.toLowerCase()
  let offer, accept
  if (role === 'caller') offer = await createOfferV4(wallet,data.other,store)
  else {
    const outer = await openEnvelope(data.armor,data.recipientKey)
    offer = JSON.parse(outer.text)
    assert.equal(outer.from,offer.from)
    accept = await createAcceptV4(wallet,offer,store)
  }
  browser = {wallet,store,eoa,offer,accept,role}
  return role === 'caller' ? offer : encryptForPeerTemporary(offer.cv,JSON.stringify(accept))
}

async function openWorker() {
  const {offer,accept,role,store,wallet,eoa} = browser
  const vendor = name => load(path.join(pwa,'vendor/conet-chat-sdk/dist',name))
  const {VoiceV4Session} = vendor('worker/voice-v4-session.js')
  const {buildVoiceV4Listen} = service('voiceV4Relay')
  const {verifyAcceptV4} = service('voiceV4Verification')
  assert.equal(await verifyAcceptV4(accept,offer),true)
  const fixture = JSON.parse(fs.readFileSync(path.join(__dirname,
    '../app/src/test/resources/voice-v4/fixtures/test-only-pgp.json'),'utf8'))
  const keys = [fixture.keys[0],fixture.keys[3]]
  const nodes = await Promise.all(keys.map(async (key,index) => ({
    domain:(await readKey({armoredKey:key.publicKey})).getKeyID().toHex().toUpperCase(),
    armoredPublicKey:key.publicKey,ip_addr:'127.0.0.'+(index+1),region:'test',nftNumber:0,
  })))
  const domains = new Set(nodes.map(node => node.domain))
  const port = Number(process.env.V4_SI_PGP_TEST_PORT)
  assert.ok(Number.isInteger(port) && port > 0)
  const counts = {}
  context.fetch = async (url, options) => {
    const domain = new URL(url).hostname.split('.')[0].toUpperCase()
    assert.ok(domains.has(domain), 'Worker destination outside loopback fixture')
    const response = await fetch('http://127.0.0.1:'+port+'/post', options)
    const kind = response.headers.get('content-type')?.startsWith('text/event-stream')
      ? 'sse' : (await response.clone().json()).error || 'accepted'
    counts[kind]=(counts[kind] || 0)+1
    return response
  }
  const listen = async (channel, pay) => {
    const listens = {}
    for (const node of nodes) listens[node.domain] = await buildVoiceV4Listen(channel,pay,accept.from,node.domain,store)
    return {...channel,listens}
  }
  const caller = role === 'caller'
  const uiKey = webcrypto.getRandomValues(new Uint8Array(32))
  const own = caller
    ? {voice:await listen(offer.cv,accept.cv_pay),video:await listen(offer.cV,accept.cV_pay)}
    : {voice:await listen(accept.ev,accept.ev_pay),video:await listen(accept.eV,accept.eV_pay)}
  const remote = caller ? {voice:accept.ev,video:accept.eV} : {voice:offer.cv,video:offer.cV}
  const cfg = {v:4,role,callId:offer.callId,sessionId:offer.sessionId,setupDeadline:offer.createdAt+60_000,
    self:eoa,peer:caller?offer.to:offer.from,uiKey:Buffer.from(uiKey).toString('base64'),own,remote,avoidRoutes:[]}
  const received = []
  const worker = new VoiceV4Session(cfg,nodes,eoa,text => wallet.signMessage(text),frame => received.push(frame))
  const started = worker.start()
  Object.assign(browser,{worker,started,received,uiKey,own,counts,...vendor('voice-channel-v2.js')})
  return true
}

async function workerReceived(count) {
  const deadline = Date.now()+6_000
  while(browser.received.length<count && Date.now()<deadline) await new Promise(resolve=>setTimeout(resolve,25))
  assert.ok(browser.received.length>=count)
  return Promise.all(browser.received.slice(0,count).map(frame=>browser.aesDecryptV1(browser.uiKey,frame.payload)))
}

async function execute(command) {
  const {op,data} = command
  switch (op) {
  case 'ready':
    pageAccount = data.eoa
    window.dispatchEvent(new CustomEvent('cashtreesandroid',{detail:data}))
    return bridge.readyFor(data.eoa)
  case 'create':
    held = await createNativeVoiceV4Offer(data.to,data.eoa)
    assert.ok(held)
    return held
  case 'dial':
    return (await requestBeamioShell('startSystemCall',nativeV4DialPayload(held,{
      prepareId:'local-prepare',dialId:'local-dial',
    }))).ok
  case 'postOffer':
    return postOffer(data)
  case 'incoming': {
    const outer = await openEnvelope(data.armor,data.recipientKey)
    held = JSON.parse(outer.text)
    assert.equal(outer.from,held.from)
    assert.equal(await verifyOfferV4(held,data.eoa),true)
    return data.report ? (await requestBeamioShell('reportIncomingSystemCall',
      nativeV4IncomingPayload(held,{displayName:''}))).ok : true
  }
  case 'unlock': {
    window.dispatchEvent(new CustomEvent('cashtreesandroid',{detail:data.request}))
    assert.equal(bridge.bindPendingUnlock(held,data.eoa),true)
    const shown = bridge.takeShown(data.eoa,true)
    if (shown) assert.equal((await requestNativeVoiceBridge('incomingCallUnlockShown',shown,shown.generation)).ok,true)
    if (data.locked) {
      const result = await afterUiUnlock({shell:true,eoa:data.eoa,passcode:data.passcode},{
        voice:bridge,send:sendUnlock,probe:async () => ({answered:true,capabilities:['wallet.passcode.v1']}),
      })
      assert.equal(result,'continue')
    }
    bridge.noteUiReady(data.eoa)
    assert.equal(await confirmV4AnswerUnlock(data.eoa,bridge,sendUnlock),true)
    return bridge.resumeAnswer(data.eoa,sendResume)
  }
  case 'acceptReady': {
    let protectedCallback
    assert.equal(await bridge.acceptReady(data,async (accept,original) => {
      protectedCallback = await encryptForPeerTemporary(original.cv,JSON.stringify(accept))
      return true
    }),true)
    return protectedCallback
  }
  case 'callback': {
    const outer = await openEnvelope(data.armor,data.recipientKey)
    const accept = await decodeProtectedV4(outer.text,outer.from,held.from)
    assert.equal(accept?.type,'voice_call_accept_v1')
    return bridge.acceptReceived(accept,args => requestNativeV4Command('voiceV4AcceptReceived',args))
  }
  case 'active': {
    const active = bridge.notePhase(data)
    if (active) setConnectedCall({callId:data.callId,sessionId:data.sessionId,
      end:() => hangupTrace?.push({action:'closePageCall'})})
    return active
  }
  case 'hangup': {
    const active = bridge.activeIdentity()
    assert.ok(active)
    hangupTrace = []
    finishVoiceCallLocally(() => {
      hangupTrace.push({action:'closePageCall'})
      assert.ok(sendNativeV4HangupIntent(active.callId,active.sessionId,active.eoa))
    }, async () => {})
    const observed = hangupTrace
    hangupTrace = undefined
    return observed
  }
  case 'systemHangup': {
    hangupTrace = []
    for (const detail of data.events) window.dispatchEvent(new CustomEvent('cashtreesandroid',{detail}))
    const observed = hangupTrace
    hangupTrace = undefined
    return observed
  }
  case 'terminal':
    return bridge.noteTerminal(data)
  case 'browserOffer':
    return prepareBrowser(data,'caller')
  case 'browserAccept':
    return prepareBrowser(data,'callee')
  case 'browserAcceptState':
    return browser.accept
  case 'browserCallback': {
    const outer = await openEnvelope(data.armor,data.recipientKey)
    assert.equal(outer.from,browser.offer.to)
    const plaintext = await decryptForOwnTemporary(browser.store,[browser.offer.cv,browser.offer.cV],outer.text)
    assert.ok(plaintext)
    browser.accept = JSON.parse(plaintext)
    return true
  }
  case 'workerOpen':
    return openWorker()
  case 'workerActive':
    return browser.started
  case 'workerState':
    return {counts:browser.counts,own:[browser.worker.own.voice.ready,browser.worker.own.video.ready],
      ready:browser.worker.readySeen.size}
  case 'workerSend':
    return browser.worker.send({callId:browser.offer.callId,
      payload:await browser.aesEncryptV1(browser.uiKey,Uint8Array.from(data.payload)),
      ...(data.video ? {mediaKind:'video'} : {})})
  case 'workerMedia':
    return (await workerReceived(2)).map(bytes=>Array.from(bytes)).sort((a,b)=>a[0]-b[0])
  case 'workerPeerEnd':
    return JSON.parse(new TextDecoder().decode((await workerReceived(3))[2])).type
  case 'workerStop':
    await browser.worker.stop(data.notify === true)
    for (const channel of Object.values(browser.own)) await browser.store.forget({sid:channel.sid})
    return true
  default:
    throw Error('Unknown PWA loopback operation')
  }
}

readline.createInterface({input:process.stdin,crlfDelay:Infinity}).on('line', line => {
  const message = JSON.parse(line)
  if (message.channel === 'shellAck') {
    window.BeamioShell.onmessage({data:JSON.stringify(message.body)})
  } else if (message.channel === 'chatAck') {
    window.BeamioChat.onmessage({data:JSON.stringify({action:'chatModuleEvent',event:message.body})})
  } else {
    execute(message).then(result => emit({id:message.id,result}),
      error => emit({id:message.id,error:String(error.message)}))
  }
})
