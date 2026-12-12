#!/usr/bin/env node
// Isolated HTTP/SSE wrapper around unmodified CoNET-SI voiceForward.ts functions.
// With V4_SI_ROUTE_PGP=1 the wrapper decrypts the production HTTP route literal.
// The older component test can still send its listen JSON or CVC2 hex directly.
const fs = require('node:fs')
const path = require('node:path')
const net = require('node:net')
const os = require('node:os')
const vm = require('node:vm')
const crypto = require('node:crypto')
const {createRequire} = require('node:module')

const root = process.env.CONET_SI_ROOT
if (!root) throw Error('CONET_SI_ROOT is required')
const sourcePath = path.join(root, 'src/util/voiceForward.ts')
const source = fs.readFileSync(sourcePath, 'utf8')
const siRequire = createRequire(path.join(root, 'package.json'))
const ts = siRequire('typescript')
const {Wallet} = siRequire('ethers')
const js = ts.transpileModule(source, {compilerOptions: {
  module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, esModuleInterop: true,
}}).outputText
const methods = {}
const fixedNow = process.env.V4_SI_FIXED_NOW ? Number(process.env.V4_SI_FIXED_NOW) : null
let relayKeyId = 'ABCDEF1234567890'
const routePgp = process.env.V4_SI_ROUTE_PGP === '1' ? siRequire('openpgp') : null
const routes = new Map()
const receivers = new Map()
const wakes = new Map()
const activity = new Map()
const pausedChunks = new Map()
const chunkPosts = new Map()
const sockets = new Set()
let indexHome
const transpile = text => ts.transpileModule(text,{compilerOptions:{
  module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2022,esModuleInterop:true,
}}).outputText
const response = (socket, body) => {
  const data = Buffer.from(body, 'utf8')
  socket.end(`HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${data.length}\r\nConnection: close\r\n\r\n${body}`)
}
const sourceRequire = name => {
  if (name === './logger') return {logger: () => {}}
  if (name === './htmlResponse') return {distorySocket: socket => socket.destroy(), response200Html: response}
  if (name === './util') return {isLivenessListenSocketStale: socket => socket.destroyed}
  return siRequire(name)
}
function loadRelay(exports) {
  vm.runInNewContext(js, {
    exports, require: sourceRequire, Buffer, Uint8Array,
    Date: fixedNow === null ? Date : class extends Date {static now() {return fixedNow}},
    setTimeout, clearTimeout, console,
  }, {filename: sourcePath})
  return exports
}
loadRelay(methods)
const nodeWallet = new Wallet('0x' + '77'.repeat(32))

function loadOfferMailbox(route) {
  const indexFile = path.join(root,'src/util/voiceOfferIndex.ts')
  const commandFile = path.join(root,'src/util/localNodeCommand.ts')
  const commandSource = fs.readFileSync(commandFile,'utf8')
  const index = {}
  vm.runInNewContext(transpile(fs.readFileSync(indexFile,'utf8')),{
    exports:index, require: name => name === 'node:os' ? {homedir:() => path.join(indexHome,route.domain)} : sourceRequire(name),
  },{filename:indexFile})
  const handlers = commandSource.slice(commandSource.indexOf('const VOICE_OFFER_ARMOR_MAX'),commandSource.indexOf('const socketForward ='))
  const commands = {}
  const context = {
    commands,...index, Date, readMessage:routePgp.readMessage,logger:()=>{},Colors:{cyan:String,yellow:String},
    getSingleEncryptionKeyId: ids => ids.length === 1 ? ids[0].toHex() : '',
    getRoute: async key => [receivers.has(key.toUpperCase()) ? relayKeyId : ''], nodeIpAddr:route.domain,
    saveLocal: (armor,key,options) => {
      if (options?.skipPush !== true) throw Error('unexpected chat push')
      const inbox = receivers.get(key.toUpperCase()).inbox
      inbox.push(armor)
    },
    // The recipient has no active mailbox listener until FCM wakes it.
    findMailboxClientsByPgpKeyId: () => [],
    getClientWalletAddress: async key => receivers.get(key.toUpperCase())?.eoa,
    notifyVoiceCallPush: ({callId,sessionId,calleeEoa,expiresAt,timestamp}) => {
      const key = `${callId}|${sessionId}`
      const row = wakes.get(key) ?? {count:0}
      const mailbox = [...receivers.values()].find(receiver => receiver.eoa === calleeEoa)
      row.count++
      row.data = {type:'voiceCall',callId,sessionId,calleeEoa,expiresAt:String(expiresAt)}
      row.sentTime = timestamp * 1000
      row.offlineArmors = mailbox.inbox.splice(0)
      wakes.set(key,row)
    },
    response200Html:response,
  }
  vm.runInNewContext(transpile(handlers) + '\nObject.assign(commands,{handleVoiceOfferStore,handleVoiceOfferFetch})',
    context,{filename:commandFile})
  return commands
}

async function peel(armor) {
  const message = await routePgp.readMessage({armoredMessage:armor})
  const recipients = message.getEncryptionKeyIDs()
  if (recipients.length !== 1) throw Error('recipient')
  const route = routes.get(recipients[0].toHex().toUpperCase())
  if (!route) throw Error('route')
  const decrypted = await routePgp.decrypt({message,decryptionKeys:route.key,format:'binary'})
  return {route,literal:Buffer.from(decrypted.data)}
}

const server = net.createServer({allowHalfOpen: true}, socket => {
  sockets.add(socket)
  socket.once('close', () => sockets.delete(socket))
  let buffer = Buffer.alloc(0)
  const onData = async chunk => {
    buffer = Buffer.concat([buffer, chunk])
    if (buffer.length > 100_000) {socket.destroy(); return}
    const boundary = buffer.indexOf('\r\n\r\n')
    if (boundary < 0) return
    const header = buffer.subarray(0, boundary).toString('latin1')
    const wakeProbe = routePgp && header.startsWith('POST /test/wake HTTP/1.')
    const relayProbe = routePgp && header.startsWith('POST /test/relay HTTP/1.')
    if ((!header.startsWith('POST /post HTTP/1.') && !wakeProbe && !relayProbe) || /\r\nupgrade\s*:/i.test(header)) {
      socket.end('HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n')
      return
    }
    const length = Number((header.match(/\r\ncontent-length:\s*(\d+)/i) || [])[1])
    if (!Number.isSafeInteger(length) || length < 0 || length > 90_000) {socket.destroy(); return}
    if (buffer.length < boundary + 4 + length) return
    socket.off('data', onData)
    try {
      const body = JSON.parse(buffer.subarray(boundary + 4, boundary + 4 + length).toString('utf8'))
      if (wakeProbe) {
        const key = `${body.callId}|${body.sessionId}`
        response(socket, JSON.stringify({wake:wakes.get(key),activity:activity.get(key)}))
        return
      }
      if (relayProbe) {
        if (!/^[a-f0-9]{32}$/.test(body.sid)) throw Error('sid')
        if (body.action === 'hold') pausedChunks.set(body.sid, [])
        const pending = pausedChunks.get(body.sid) || []
        if (body.action === 'release') {
          pausedChunks.delete(body.sid)
          for (const deliver of pending) deliver()
        }
        response(socket, JSON.stringify({held:pending.length, posts:chunkPosts.get(body.sid) || 0}))
        return
      }
      let data = body.data
      if (typeof data !== 'string') throw Error('data')
      let target = methods
      let domain = relayKeyId
      let calls
      if (routePgp) {
        const entry = await peel(data)
        const {route,literal} = await peel(entry.literal.toString('utf8'))
        if (entry.route.domain === route.domain) throw Error('same route')
        target = route.handlers
        calls = route.offers
        domain = route.domain
        data = literal.subarray(0,4).equals(Buffer.from('CVC2')) ? literal.toString('hex')
          : Buffer.from(literal.toString('utf8'),'base64').toString('utf8')
      }
      if (data.startsWith('{')) {
        const command = JSON.parse(data)
        if (calls && ['voice_offer_store','voice_offer_fetch'].includes(command.command)) {
          const key = `${command.callId}|${command.sessionId}`
          const stats = activity.get(key) ?? {stores:0,fetches:0}
          activity.set(key,stats)
          if (command.command === 'voice_offer_store') {
            stats.stores++
            await calls.handleVoiceOfferStore(socket,command)
          } else {
            stats.fetches++
            await calls.handleVoiceOfferFetch(socket,command)
          }
          return
        }
        if (command.command !== 'voice_listen') throw Error('command')
        void target.handleVoiceListen(socket, command, nodeWallet, domain)
      } else {
        if (!/^[0-9a-f]+$/i.test(data) || data.length % 2) throw Error('literal')
        const chunk = Buffer.from(data, 'hex')
        const sid = chunk.subarray(4,20).toString('hex')
        if (routePgp) chunkPosts.set(sid,(chunkPosts.get(sid) || 0)+1)
        const pending = pausedChunks.get(sid)
        if (pending) pending.push(() => target.handleVoiceChunk(socket, chunk))
        else target.handleVoiceChunk(socket, chunk)
      }
    } catch { response(socket, JSON.stringify({ok:false,error:'bad_request'})) }
  }
  socket.on('data', onData)
})
async function start() {
  if (routePgp) {
    indexHome = fs.mkdtempSync(path.join(process.env.V4_SI_TMP_DIR || os.tmpdir(),'si-offer-index-'))
    const fixture = path.join(__dirname,'../app/src/test/resources/voice-v4/fixtures/test-only-pgp.json')
    const rows = JSON.parse(fs.readFileSync(fixture,'utf8')).keys
    for (let i=0;i<rows.length;i++) {
      const key = await routePgp.readPrivateKey({armoredKey:rows[i].privateKey})
      const domain = key.getKeyID().toHex().toUpperCase()
      if (i===0) relayKeyId=domain
      const route = {key,domain,handlers:loadRelay({})}
      for (const id of key.getKeyIDs()) routes.set(id.toHex().toUpperCase(),route)
      if (i===1 || i===2) {
        const receiver = {eoa:new Wallet('0x' + String(i).repeat(64)).address.toLowerCase(),inbox:[]}
        for (const id of key.getKeyIDs()) receivers.set(id.toHex().toUpperCase(),receiver)
      } else {
        route.offers = loadOfferMailbox(route)
      }
    }
  }
  server.listen(0, '127.0.0.1', () => {
    process.stdout.write(JSON.stringify({port: server.address().port, relayKeyId,
      routePgp:!!routePgp, sourceSha256:crypto.createHash('sha256').update(source).digest('hex')}) + '\n')
  })
}
start().catch(error => { console.error(error.message); process.exitCode = 1 })
process.once('exit', () => { if (indexHome) fs.rmSync(indexHome,{force:true,recursive:true}) })
for (const signal of ['SIGINT','SIGTERM']) process.once(signal, () => {
  for (const socket of sockets) socket.destroy()
  server.close(() => process.exit(0))
})
