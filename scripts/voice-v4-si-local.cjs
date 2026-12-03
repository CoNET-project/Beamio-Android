#!/usr/bin/env node
// Isolated HTTP/SSE wrapper around unmodified CoNET-SI voiceForward.ts functions.
// The test substitutes route OpenPGP only: /post data is a listen JSON or CVC2 hex.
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
const fixedNow = Number(process.env.V4_SI_FIXED_NOW || Date.now())
const relayKeyId = 'ABCDEF1234567890'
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
vm.runInNewContext(js, {
  exports: methods, require: sourceRequire, Buffer, Uint8Array,
  Date: class extends Date {static now() {return fixedNow}},
  setTimeout, clearTimeout, console,
}, {filename: sourcePath})
const nodeWallet = new Wallet('0x' + '77'.repeat(32))

const server = net.createServer({allowHalfOpen: true}, socket => {
  let buffer = Buffer.alloc(0)
  const onData = chunk => {
    buffer = Buffer.concat([buffer, chunk])
    if (buffer.length > 100_000) {socket.destroy(); return}
    const boundary = buffer.indexOf('\r\n\r\n')
    if (boundary < 0) return
    const header = buffer.subarray(0, boundary).toString('latin1')
    const length = Number((header.match(/\r\ncontent-length:\s*(\d+)/i) || [])[1])
    if (!Number.isSafeInteger(length) || length < 0 || length > 90_000) {socket.destroy(); return}
    if (buffer.length < boundary + 4 + length) return
    socket.off('data', onData)
    try {
      const data = JSON.parse(buffer.subarray(boundary + 4, boundary + 4 + length).toString('utf8')).data
      if (typeof data !== 'string') throw Error('data')
      if (data.startsWith('{')) {
        const command = JSON.parse(data)
        if (command.command !== 'voice_listen') throw Error('command')
        void methods.handleVoiceListen(socket, command, nodeWallet, relayKeyId)
      } else {
        if (!/^[0-9a-f]+$/i.test(data) || data.length % 2) throw Error('literal')
        methods.handleVoiceChunk(socket, Buffer.from(data, 'hex'))
      }
    } catch { response(socket, JSON.stringify({ok:false,error:'bad_request'})) }
  }
  socket.on('data', onData)
})
server.listen(0, '127.0.0.1', () => {
  process.stdout.write(JSON.stringify({port: server.address().port,
    sourceSha256: crypto.createHash('sha256').update(source).digest('hex')}) + '\n')
})
process.on('SIGTERM', () => server.close(() => process.exit(0)))
