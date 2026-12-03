#!/usr/bin/env node
// Isolated HTTP/SSE wrapper around unmodified CoNET-SI voiceForward.ts functions.
// With V4_SI_ROUTE_PGP=1 the wrapper decrypts the production HTTP route literal.
// The older component test can still send its listen JSON or CVC2 hex directly.
const fs = require('node:fs')
const path = require('node:path')
const net = require('node:net')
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
  let buffer = Buffer.alloc(0)
  const onData = async chunk => {
    buffer = Buffer.concat([buffer, chunk])
    if (buffer.length > 100_000) {socket.destroy(); return}
    const boundary = buffer.indexOf('\r\n\r\n')
    if (boundary < 0) return
    const header = buffer.subarray(0, boundary).toString('latin1')
    if (!header.startsWith('POST /post HTTP/1.') || /\r\nupgrade\s*:/i.test(header)) {
      socket.end('HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n')
      return
    }
    const length = Number((header.match(/\r\ncontent-length:\s*(\d+)/i) || [])[1])
    if (!Number.isSafeInteger(length) || length < 0 || length > 90_000) {socket.destroy(); return}
    if (buffer.length < boundary + 4 + length) return
    socket.off('data', onData)
    try {
      let data = JSON.parse(buffer.subarray(boundary + 4, boundary + 4 + length).toString('utf8')).data
      if (typeof data !== 'string') throw Error('data')
      let target = methods
      let domain = relayKeyId
      if (routePgp) {
        const entry = await peel(data)
        const {route,literal} = await peel(entry.literal.toString('utf8'))
        if (entry.route.domain === route.domain) throw Error('same route')
        target = route.handlers
        domain = route.domain
        data = literal.subarray(0,4).equals(Buffer.from('CVC2')) ? literal.toString('hex')
          : Buffer.from(literal.toString('utf8'),'base64').toString('utf8')
      }
      if (data.startsWith('{')) {
        const command = JSON.parse(data)
        if (command.command !== 'voice_listen') throw Error('command')
        void target.handleVoiceListen(socket, command, nodeWallet, domain)
      } else {
        if (!/^[0-9a-f]+$/i.test(data) || data.length % 2) throw Error('literal')
        target.handleVoiceChunk(socket, Buffer.from(data, 'hex'))
      }
    } catch { response(socket, JSON.stringify({ok:false,error:'bad_request'})) }
  }
  socket.on('data', onData)
})
async function start() {
  if (routePgp) {
    const fixture = path.join(__dirname,'../app/src/test/resources/voice-v4/fixtures/test-only-pgp.json')
    const rows = JSON.parse(fs.readFileSync(fixture,'utf8')).keys
    for (let i=0;i<rows.length;i++) {
      const key = await routePgp.readPrivateKey({armoredKey:rows[i].privateKey})
      const domain = key.getKeyID().toHex().toUpperCase()
      if (i===0) relayKeyId=domain
      const route = {key,domain,handlers:loadRelay({})}
      for (const id of key.getKeyIDs()) routes.set(id.toHex().toUpperCase(),route)
    }
  }
  server.listen(0, '127.0.0.1', () => {
    process.stdout.write(JSON.stringify({port: server.address().port, relayKeyId,
      routePgp:!!routePgp, sourceSha256:crypto.createHash('sha256').update(source).digest('hex')}) + '\n')
  })
}
start().catch(error => { console.error(error.message); process.exitCode = 1 })
process.on('SIGTERM', () => server.close(() => process.exit(0)))
