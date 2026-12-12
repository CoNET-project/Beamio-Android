#!/usr/bin/env node
// Deterministic V4 conformance fixtures. All keys are disposable test keys.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { Wallet, verifyMessage, isAddress } from 'ethers';
import * as openpgp from 'openpgp';
import { makeMediaVectors } from './media-vectors.mjs';
import { makeMediaCodecVectors } from './media-codec-vectors.mjs';

const root = path.dirname(fileURLToPath(import.meta.url));
const check = process.argv.includes('--check');
const fixture = JSON.parse(fs.readFileSync(path.join(root, 'fixtures/test-only-pgp.json'), 'utf8'));
const sha = s => crypto.createHash('sha256').update(s).digest('hex');
const lines = (...s) => s.join('\n');
const caller = new Wallet('0x' + '11'.repeat(32));
const callee = new Wallet('0x' + '22'.repeat(32));
const low = w => w.address.toLowerCase();
const callId = 'a1'.repeat(16), sessionId = 'b2'.repeat(16);
const createdAt = 1796256000000, expiresAt = createdAt + 900000;
const bytes32 = n => Buffer.alloc(32, n).toString('base64');
const roles = ['cv', 'cV', 'ev', 'eV'];
const keys = new Map();
for (const f of fixture.keys) {
  const publicKey = await openpgp.readKey({ armoredKey: f.publicKey });
  const privateKey = await openpgp.readPrivateKey({ armoredKey: f.privateKey });
  const plaintext = await openpgp.decrypt({ message: await openpgp.readMessage({ armoredMessage: f.armor }), decryptionKeys: privateKey, format: 'utf8' });
  if (plaintext.data !== f.plaintext) throw new Error(`PGP fixture failed: ${f.role}`);
  keys.set(f.role, { ...f, fingerprint: publicKey.getFingerprint().toLowerCase() });
}
if (keys.size !== 4 || new Set([...keys.values()].map(x => x.fingerprint)).size !== 4) throw new Error('Four unique test PGP keys required');
const roleWallet = {cv: caller, cV: caller, ev: callee, eV: callee};
const channels = {};
const tempWallet = {};
const authVectors = {};
for (const [i, role] of roles.entries()) {
  const owner = roleWallet[role], f = keys.get(role);
  const sid = (i + 1).toString(16).repeat(32);
  tempWallet[role] = new Wallet('0x' + (i + 3).toString(16).repeat(64));
  const temp = tempWallet[role].address.toLowerCase();
  const validUntil = expiresAt;
  const canonical = lines('CoNET voice_pgp_auth_v1', `callId:${callId}`, `sessionId:${sessionId}`, `channel:${role}`, `temp:${temp}`, `tempPgpFpr:${f.fingerprint}`, `from:${low(owner)}`, `validUntil:${validUntil}`);
  const sig = await owner.signMessage(canonical);
  if (verifyMessage(canonical, sig).toLowerCase() !== low(owner)) throw new Error(`Auth signature failed: ${role}`);
  channels[role] = {sid, key:bytes32(i + 1), wk:bytes32(i + 5), temp, tempPgpFpr:f.fingerprint, tempPgpArmor:f.publicKey, auth:{from:low(owner),validUntil,sig}};
  authVectors[role] = {canonical,canonicalUtf8Hex:Buffer.from(canonical).toString('hex'),canonicalSha256:sha(canonical),sig,recovered:verifyMessage(canonical,sig).toLowerCase()};
}
// Relay public-key fixtures (r7, B6 R3-P1): four test-only relay keys and two test-only mailbox route keys.
// The fixture holds PUBLIC halves only; no relay or mailbox private key exists in the repository.
const relayFixture = JSON.parse(fs.readFileSync(path.join(root, 'fixtures/test-only-relay-pgp.json'), 'utf8'));
const relayInfo = new Map();
for (const f of [...relayFixture.keys, ...relayFixture.mailbox]) {
  if (/PRIVATE KEY/.test(f.publicKey)) throw new Error(`Relay fixture must be public only: ${f.role}`);
  const key = await openpgp.readKey({ armoredKey: f.publicKey });
  if (key.isPrivate()) throw new Error(`Relay fixture is not a public key: ${f.role}`);
  const keyID = (await key.getEncryptionKey()).getKeyID().toHex().toUpperCase();
  if (keyID !== f.keyID) throw new Error(`Relay fixture keyID mismatch: ${f.role}`);
  relayInfo.set(f.role, { armor: f.publicKey, keyID, fingerprint: key.getFingerprint().toLowerCase() });
}
if (relayInfo.size !== 6 || new Set([...relayInfo.values()].map(x => x.keyID)).size !== 6 || !roles.every(r => relayInfo.has(r)) || !relayInfo.has('mailbox-caller') || !relayInfo.has('mailbox-callee')) throw new Error('Six unique relay/mailbox test keys required');
const relayArmor = Object.fromEntries(roles.map(r => [r, relayInfo.get(r).armor]));
const relayKeyId = Object.fromEntries(roles.map(r => [r, relayInfo.get(r).keyID]));
const mailboxInfo = { caller: relayInfo.get('mailbox-caller'), callee: relayInfo.get('mailbox-callee') };
// Reference relayArmor format check (B6 §3 / r3 section 2): one public key, no private block, encryption subkey, <= 8 KiB, not a call party's mailbox key.
const RELAY_ARMOR_MAX_BYTES = 8192;
const relayArmorCheck = async (armor, mailboxKeyIDs = [mailboxInfo.caller.keyID, mailboxInfo.callee.keyID]) => {
  if (typeof armor !== 'string' || !armor) return { ok: false, reason: 'not_string' };
  if (Buffer.byteLength(armor, 'utf8') > RELAY_ARMOR_MAX_BYTES) return { ok: false, reason: 'oversize' };
  if (/PRIVATE KEY BLOCK/.test(armor)) return { ok: false, reason: 'private_key_block' };
  let ks;
  try { ks = await openpgp.readKeys({ armoredKeys: armor }); } catch { return { ok: false, reason: 'not_pgp' }; }
  if (ks.length !== 1) return { ok: false, reason: ks.length ? 'multiple_keys' : 'not_pgp' };
  if (ks[0].isPrivate()) return { ok: false, reason: 'not_public_key' };
  let enc;
  try { enc = await ks[0].getEncryptionKey(); } catch { return { ok: false, reason: 'no_encryption_subkey' }; }
  const keyID = enc.getKeyID().toHex().toUpperCase();
  if (mailboxKeyIDs.includes(keyID)) return { ok: false, reason: 'equals_mailbox' };
  return { ok: true, keyID, fingerprint: ks[0].getFingerprint().toLowerCase() };
};
for (const r of roles) if (!(await relayArmorCheck(relayArmor[r])).ok) throw new Error(`Relay fixture must pass the format check: ${r}`);
// Channel digest line (r7): the same shape for cv, cV, ev and eV.
const chanLine = (role, c) => `role:${role} sid:${c.sid} key:${c.key} wk:${c.wk} temp:${c.temp} tempPgpFpr:${c.tempPgpFpr} armorSha256:${sha(c.tempPgpArmor)} relayArmorSha256:${sha(c.relayArmor)}`;
const withRelay = (role, armor = relayArmor[role]) => ({ ...channels[role], relayArmor: armor });
const buildOffer = async (chs = { cv: withRelay('cv'), cV: withRelay('cV') }) => {
  const chansText = lines(chanLine('cv', chs.cv), chanLine('cV', chs.cV));
  const text = lines('CoNET voice_call_offer_v4',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(caller)}`,`to:${low(callee)}`,`createdAt:${createdAt}`,`expiresAt:${expiresAt}`,`timestamp:${createdAt}`,'codec:opus',`chansDigest:${sha(chansText)}`);
  const sig = await caller.signMessage(text);
  return { chansText, chansDigest: sha(chansText), text, sig, obj: {type:'voice_call_offer_v1',proto:4,callId,sessionId,from:low(caller),to:low(callee),codec:'opus',createdAt,expiresAt,timestamp:createdAt,cv:chs.cv,cV:chs.cV,sig} };
};
// accept carries no pay and no payDigest line (P1'); `extraLines` is only used to build the old-canonical negative.
const buildAccept = async (offerSig, chs = { ev: withRelay('ev'), eV: withRelay('eV') }, extraLines = []) => {
  const chansText = lines(chanLine('ev', chs.ev), chanLine('eV', chs.eV));
  const text = lines('CoNET voice_call_accept_v4',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(callee)}`,`to:${low(caller)}`,`offerSigSha256:${sha(offerSig)}`,`chansDigest:${sha(chansText)}`,...extraLines,`createdAt:${createdAt+1000}`,`expiresAt:${expiresAt}`);
  const sig = await callee.signMessage(text);
  return { chansText, chansDigest: sha(chansText), text, sig, obj: {type:'voice_call_accept_v1',proto:4,callId,sessionId,from:low(callee),to:low(caller),createdAt:createdAt+1000,expiresAt,ev:chs.ev,eV:chs.eV,sig} };
};
const offerBuilt = await buildOffer();
const offerChansText = offerBuilt.chansText, offerText = offerBuilt.text, offer = offerBuilt.obj;
const acceptBuilt = await buildAccept(offer.sig);
const acceptChansText = acceptBuilt.chansText, acceptText = acceptBuilt.text, accept = acceptBuilt.obj;
const nativeFixturePath = path.join(root, 'fixtures/native-accept-inner.json');
let nativeAcceptInner = JSON.parse(fs.readFileSync(nativeFixturePath, 'utf8'));
const cvPrivateKey = await openpgp.readPrivateKey({armoredKey:keys.get('cv').privateKey});
let nativeMessage = await openpgp.readMessage({armoredMessage:nativeAcceptInner.armor});
let nativePlaintext = (await openpgp.decrypt({message:nativeMessage,decryptionKeys:cvPrivateKey,format:'utf8'})).data;
if (nativePlaintext !== JSON.stringify(accept)) {
  if (check) throw new Error('Native inner fixture is stale; run node generate.mjs');
  // Re-encrypt only when the plaintext changed; later runs keep the file, so output stays byte-identical.
  const armor = await openpgp.encrypt({message:await openpgp.createMessage({text:JSON.stringify(accept)}),encryptionKeys:await openpgp.readKey({armoredKey:keys.get('cv').publicKey}),format:'armored'});
  nativeAcceptInner = {...nativeAcceptInner, armor};
  fs.writeFileSync(nativeFixturePath, JSON.stringify(nativeAcceptInner, null, 2) + '\n');
  nativeMessage = await openpgp.readMessage({armoredMessage:nativeAcceptInner.armor});
  nativePlaintext = (await openpgp.decrypt({message:nativeMessage,decryptionKeys:cvPrivateKey,format:'utf8'})).data;
}
if (nativePlaintext !== JSON.stringify(accept)) throw new Error('Native inner fixture must decrypt to the complete signed accept');
const recipientIds = nativeMessage.getEncryptionKeyIDs().map(id=>id.toHex());
const matchingRoles=[];
for (const role of ['cv','cV']) {
  const key=await openpgp.readKey({armoredKey:keys.get(role).publicKey});
  const encryptionKey=await key.getEncryptionKey();
  if(recipientIds.includes(encryptionKey.getKeyID().toHex())) matchingRoles.push(role);
}
if(matchingRoles.length!==1 || matchingRoles[0]!=='cv') throw new Error('Native inner recipient must select exactly caller cv');
const frameText=lines('CoNET voice_frame_v2','type:voice_end_v1',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(caller)}`,`at:${createdAt+2000}`,'seq:1');
const frameSig=await caller.signMessage(frameText);
if (verifyMessage(offerText,offer.sig).toLowerCase() !== low(caller) || verifyMessage(acceptText,accept.sig).toLowerCase() !== low(callee) || verifyMessage(frameText,frameSig).toLowerCase() !== low(caller)) throw new Error('Outer signature recovery failed');
const mediaHeader = seq => {
  const b=Buffer.alloc(24);
  b.writeUInt8(2,0); b.writeUInt8(0,1); b.writeUInt8(0,2); b.writeUInt8(0,3);
  b.writeUInt32BE(seq,4); b.writeBigUInt64BE(BigInt(createdAt),8);
  b.writeUInt32BE(7,16); b.writeUInt16BE(0,20); b.writeUInt16BE(1,22);
  return b.toString('hex');
};
const signedAtCases=[];
for (const [id,offset,expect] of [
  ['past-inside-1ms',59999,'accept'],['past-boundary',60000,'accept'],['past-outside-1ms',60001,'discard'],
  ['future-inside-1ms',-4999,'accept'],['future-boundary',-5000,'accept'],['future-outside-1ms',-5001,'discard'],
  ['reconnect-old-frame',60001,'discard']]) {
  const at=createdAt+2000, now=at+offset;
  if ((now-60000<=at && at<=now+5000)!==(expect==='accept'))throw Error('at boundary fixture');
  signedAtCases.push({id,at,now,canonical:frameText,sig:frameSig,recovered:verifyMessage(frameText,frameSig).toLowerCase(),expect});
}
const highText=lines('CoNET voice_frame_v2','type:voice_end_v1',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(caller)}`,`at:${createdAt+2000}`,'seq:999999');
const nextText=lines('CoNET voice_frame_v2','type:voice_end_v1',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(caller)}`,`at:${createdAt+2000}`,'seq:2');
const badHighSig=await callee.signMessage(highText),nextSig=await caller.signMessage(nextText);
if (verifyMessage(highText,badHighSig).toLowerCase()===low(caller)||verifyMessage(nextText,nextSig).toLowerCase()!==low(caller))throw Error('at seq signatures');
const helloRegistry=['identity.provision','signing.local','lifecycle.daemon','inbound.deferAck','inbound.generation.v1','history.v2','call.control','voice.delegated','presence.query','mailbox.command','send.mailboxWrap','history.local.v1','history.page.v1','layout.cache.v1','identity.kpresent.v1','identity.native-keys.v1','receipt.delivery.v1','identity.first.status.v1','voiceCallV4','identity.route-register.native.v1','wallet.credential.v1'];
const iosRelease=['identity.provision','signing.local','lifecycle.daemon','inbound.deferAck','inbound.generation.v1','history.v2','call.control','voice.delegated','presence.query','mailbox.command','send.mailboxWrap','history.local.v1','history.page.v1','layout.cache.v1','identity.kpresent.v1','identity.native-keys.v1','receipt.delivery.v1','identity.first.status.v1','voiceCallV4','wallet.credential.v1'], androidRelease=helloRegistry.filter(x=>!['inbound.generation.v1','wallet.passcode.v1','identity.route-register.native.v1'].includes(x));
const makeHelloVectors=()=>({source:'iOS/Android call-v4-sdk BeamioConetChatProtocol source on 2026-12-02',sourceBaseline:{ios:{commit:'76e03b486aab5e7e66c4c28fa331170a24285c27',sha256:'fb8497d7b79cd7296f72b8f95eb6e404ea359ec1218a88762a7d44ea9cb470e2'},android:{commit:'0d93a726c5fc4eb3d16a6e3a97af16fac55a58d1',sha256:'ced7d01481f946e60010b5d432357ed752c314219c3282c568ab0a9d08c58ea1'}},registry:helloRegistry,platforms:{
 ios:{release:iosRelease,qa:[...iosRelease.filter(x=>x!=='wallet.credential.v1'),'identity.route-register.native.v1','wallet.credential.v1'],releaseCount:20,qaCount:21,nativeApp:{platform:'ios',version:'1.5.8',build:'105'}},
 android:{release:androidRelease,qa:[...androidRelease],releaseCount:19,qaCount:19,nativeApp:{platform:'android',version:'1.0.165',build:'184'}}
},samples:{
 iosRelease:{protocolVersion:1,minProtocolVersion:1,sdkVersion:'0.2.3',implementation:'ios',capabilities:iosRelease,nativeApp:{platform:'ios',version:'1.5.8',build:'105'}},
 iosQa:{protocolVersion:1,minProtocolVersion:1,sdkVersion:'0.2.3-qa.1',implementation:'ios',capabilities:[...iosRelease.filter(x=>x!=='wallet.credential.v1'),'identity.route-register.native.v1','wallet.credential.v1'],nativeApp:{platform:'ios',version:'1.5.8',build:'105'}},
 androidRelease:{protocolVersion:1,minProtocolVersion:1,sdkVersion:'0.2.34',implementation:'android',capabilities:androidRelease,nativeApp:{platform:'android',version:'1.0.165',build:'184'}},
 androidQa:{protocolVersion:1,minProtocolVersion:1,sdkVersion:'0.2.34',implementation:'android',capabilities:[...androidRelease],nativeApp:{platform:'android',version:'1.0.165',build:'184'}}
},cases:[
 {id:'ios-release',platform:'ios',capabilities:iosRelease,nativeApp:{platform:'ios',version:'1.5.8',build:'105'},expect:'allow only with proven V4 runtime'},
 {id:'ios-qa',platform:'ios',capabilities:[...iosRelease.filter(x=>x!=='wallet.credential.v1'),'identity.route-register.native.v1','wallet.credential.v1'],nativeApp:{platform:'ios',version:'1.5.8',build:'105'},expect:'allow only with proven V4 runtime'},
 {id:'android-release',platform:'android',capabilities:androidRelease,nativeApp:{platform:'android',version:'1.0.165',build:'184'},expect:'allow only with proven V4 runtime'},
 {id:'android-qa',platform:'android',capabilities:[...androidRelease],nativeApp:{platform:'android',version:'1.0.165',build:'184'},expect:'allow only with proven V4 runtime'},
 {id:'missing-name',capabilities:iosRelease.filter(x=>x!=='voiceCallV4'),nativeApp:{platform:'ios',version:'1.5.8',build:'105'},expect:'old_shell'},
 {id:'wrong-platform',capabilities:androidRelease,nativeApp:{platform:'ios',version:'1.5.8',build:'105'},hostPlatform:'android',expect:'old_shell'},
 {id:'missing-native-app',capabilities:iosRelease,expect:'old_shell'},
 {id:'bad-version',capabilities:iosRelease,nativeApp:{platform:'ios',version:'v1.5.8',build:'105'},expect:'old_shell'},
 {id:'bad-build',capabilities:androidRelease,nativeApp:{platform:'android',version:'1.0.165',build:'10a'},expect:'old_shell'},
 {id:'duplicate-name',capabilities:[...iosRelease,'voiceCallV4'],nativeApp:{platform:'ios',version:'1.5.8',build:'105'},expect:'reject'},
 {id:'browser',environment:'pure browser',expect:'shell gate does not apply'}]});
if (new Set(helloRegistry).size!==helloRegistry.length || iosRelease.length!==20 || androidRelease.length!==19) throw Error('hello registry');
// Relay announcement (CONTRACT-V4 r7, B6 §1 R3-P1, §2 P1' structure, §3 R3-P2/A1-1): relayArmor public keys, no pay in signalling.
const relayRe = /^[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?$/;
const relayCases = [[relayKeyId.cv,true],['A',true],['A'.repeat(63),true],[relayKeyId.cv.toLowerCase(),false],['-TESTNODE',false],['TESTNODE-',false],['203.0.113.7',false],['TEST_NODE',false],['A'.repeat(64),false],['',false]];
for (const [value, ok] of relayCases) if (relayRe.test(value) !== ok) throw new Error(`keyID regex fixture mismatch: ${value}`);
// Infrastructure node table (r3-add1): synthetic rows shaped like GuardianNodesInfoV6 getAllNodes(uint256,uint256) output.
const b64 = s => Buffer.from(s, 'utf8').toString('base64');
const hostLabelRe = /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/;
const ipv4Re = /^(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\.){3}(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])$/;
// D564: encodedKey (PGP column) Base64 decode — three clients share this exact rule (B6 §3 rule 15).
// ① strip all whitespace (space, tab, CR, LF); ② if length%4===1 drop the last character; ③ RFC 4648 standard alphabet strict decode (trailing = padding allowed); ④ any other illegal case (illegal mid chars, URL-safe -/_ , length errors other than mod4=1) rejects this row; ⑤ reject drops only this row, never the whole table; ⑥ decoded armor still must pass the five format checks and encryption-subkey keyID === domain.
const decodeEncodedKey = raw => {
  if (typeof raw !== 'string') return { ok: false, reason: 'not_string', droppedLast: false };
  const stripped = raw.replace(/\s+/g, '');
  if (!stripped) return { ok: false, reason: 'empty', droppedLast: false, strippedLen: 0 };
  let s = stripped;
  let droppedLast = false;
  if (s.length % 4 === 1) {
    s = s.slice(0, -1);
    droppedLast = true;
  }
  if (!s) return { ok: false, reason: 'empty_after_drop', droppedLast, strippedLen: stripped.length };
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(s)) return { ok: false, reason: 'invalid_alphabet', droppedLast, strippedLen: stripped.length, afterDropLen: s.length };
  if (s.length % 4 !== 0) return { ok: false, reason: 'bad_length', droppedLast, strippedLen: stripped.length, afterDropLen: s.length };
  let bytes;
  try { bytes = Buffer.from(s, 'base64'); } catch { return { ok: false, reason: 'decode_throw', droppedLast, strippedLen: stripped.length, afterDropLen: s.length }; }
  if (!bytes.length) return { ok: false, reason: 'decode_empty', droppedLast, strippedLen: stripped.length, afterDropLen: s.length };
  const re = bytes.toString('base64').replace(/=+$/, '');
  if (re !== s.replace(/=+$/, '')) return { ok: false, reason: 'non_canonical', droppedLast, strippedLen: stripped.length, afterDropLen: s.length };
  return { ok: true, droppedLast, strippedLen: stripped.length, afterDropLen: s.length, decodedByteLength: bytes.length, utf8: bytes.toString('utf8') };
};
const infraRow = async row => {
  if (!hostLabelRe.test(String(row.PGPKey))) return { ok: false, reason: 'domain_not_host_label' };
  const decoded = decodeEncodedKey(String(row.PGP));
  if (!decoded.ok) return { ok: false, reason: `encoded_key_${decoded.reason}` };
  let ks;
  try { ks = await openpgp.readKeys({ armoredKeys: decoded.utf8 }); } catch { return { ok: false, reason: 'pgp_not_public_key' }; }
  if (ks.length !== 1 || ks[0].isPrivate()) return { ok: false, reason: 'pgp_not_public_key' };
  let enc;
  try { enc = await ks[0].getEncryptionKey(); } catch { return { ok: false, reason: 'no_encryption_subkey' }; }
  const keyID = enc.getKeyID().toHex().toUpperCase();
  if (keyID !== String(row.PGPKey).toUpperCase()) return { ok: false, reason: 'keyid_not_domain' };
  if (!ipv4Re.test(String(row.ip_addr))) return { ok: false, reason: 'ip_invalid' };
  return { ok: true, keyID, fingerprint: ks[0].getFingerprint().toLowerCase() };
};
const tableGate = (previousRowCount, newRowCount) => newRowCount === 0 ? 'reject_empty' : (previousRowCount >= 20 && newRowCount * 2 < previousRowCount ? 'hold_until_confirmed' : 'accept');
const relayKeyCheck = async (armor, acceptedRows) => {
  const f = await relayArmorCheck(armor, []);
  if (!f.ok) return { pass: false, reason: f.reason };
  return acceptedRows.some(r => r.keyID === f.keyID && r.fingerprint === f.fingerprint) ? { pass: true, keyID: f.keyID } : { pass: false, reason: 'not_infrastructure', keyID: f.keyID };
};
const nodeNames = ['relay-cv','relay-cV','relay-ev','relay-eV','mailbox-caller','mailbox-callee'];
const keyOfNode = name => name.replace(/^relay-/, '');
const nodeRows = nodeNames.map((name, i) => ({ id: i + 1, PGP: b64(relayInfo.get(keyOfNode(name)).armor), PGPKey: relayInfo.get(keyOfNode(name)).keyID, ip_addr: `203.0.113.${11 + i}`, region: 'TEST' }));
const acceptedNodes = [];
for (const row of nodeRows) { const r = await infraRow(row); if (!r.ok) throw new Error(`Synthetic node row must pass: ${row.id} ${r.reason}`); acceptedNodes.push(r); }
const privateCv = await openpgp.readPrivateKey({ armoredKey: keys.get('cv').privateKey });
const privateCvKeyID = (await privateCv.getEncryptionKey()).getKeyID().toHex().toUpperCase();
const negativeNodeRows = [
  { id: 'row-keyid-domain-mismatch', mutation: 'row 1 PGPKey (domain) replaced with the keyID of relay cV; PGP unchanged', row: { ...nodeRows[0], PGPKey: relayKeyId.cV }, expectReason: 'keyid_not_domain' },
  { id: 'row-pgp-not-public-key', mutation: 'row 1 PGP replaced with base64 of a PRIVATE KEY block (test-only key from fixtures/test-only-pgp.json); PGPKey set to that key\'s own keyID so only the key type is wrong', row: { ...nodeRows[0], PGP: b64(keys.get('cv').privateKey), PGPKey: privateCvKeyID }, expectReason: 'pgp_not_public_key' },
  { id: 'row-pgp-unparseable', mutation: 'row 1 PGP replaced with base64("not-a-pgp-key")', row: { ...nodeRows[0], PGP: b64('not-a-pgp-key') }, expectReason: 'pgp_not_public_key' }
];
for (const n of negativeNodeRows) { const r = await infraRow(n.row); if (r.ok || r.reason !== n.expectReason) throw new Error(`Negative node row must fail with ${n.expectReason}: ${n.id} got ${JSON.stringify(r)}`); n.expect = `drop this row (${n.expectReason}); the other rows of the same table are kept`; }
// D564 encodedKeyDecode vectors (live BB64E2DB230F4EA3 + synthetic mutations).
const liveBb64Path = path.join(root, 'fixtures/live-bb64e2db230f4ea3-encoded-key.json');
const liveBb64 = JSON.parse(fs.readFileSync(liveBb64Path, 'utf8'));
const liveEncodedKey = liveBb64.encodedKey;
if (typeof liveEncodedKey !== 'string' || liveEncodedKey.length !== 865 || liveEncodedKey.length % 4 !== 1) throw new Error('live BB64 fixture must be length 865 and mod4=1');
const liveDecode = decodeEncodedKey(liveEncodedKey);
if (!liveDecode.ok || !liveDecode.droppedLast || liveDecode.afterDropLen !== 864) throw new Error(`live BB64 decode failed: ${JSON.stringify(liveDecode)}`);
const liveRow = { id: Number(liveBb64.id), PGP: liveEncodedKey, PGPKey: liveBb64.domain, ip_addr: '203.0.113.118', region: liveBb64.region };
const liveInfra = await infraRow(liveRow);
if (!liveInfra.ok || liveInfra.keyID !== liveBb64.domain) throw new Error(`live BB64 infraRow must accept with keyID=domain: ${JSON.stringify(liveInfra)}`);
const mid = Math.floor(liveEncodedKey.length / 2);
const illegalMid = liveEncodedKey.slice(0, mid) + '*' + liveEncodedKey.slice(mid);
const illegalDecode = decodeEncodedKey(illegalMid);
if (illegalDecode.ok) throw new Error('illegal mid-char must fail decodeEncodedKey');
const illegalRow = { ...liveRow, PGP: illegalMid };
const illegalInfra = await infraRow(illegalRow);
if (illegalInfra.ok) throw new Error('illegal mid-char row must be dropped by infraRow');
const whitespacePgp = liveDecode.utf8.split('\n').map(line => Buffer.from(line, 'utf8').toString('base64')).join('\n');
// Better: take a valid padded b64 of armor and insert newlines between chunks of 64.
const cleanB64 = Buffer.from(liveDecode.utf8, 'utf8').toString('base64');
const withNewlines = cleanB64.replace(/(.{64})/g, '$1\n').trimEnd() + '\n';
const wsDecode = decodeEncodedKey(withNewlines);
if (!wsDecode.ok || wsDecode.utf8 !== liveDecode.utf8) throw new Error(`whitespace-stripped base64 must accept: ${JSON.stringify(wsDecode)}`);
// Force URL-safe alphabet even when the clean encoding happens to lack + or /.
const urlSafe = cleanB64.slice(0, 8) + '-_' + cleanB64.slice(10);
const urlDecode = decodeEncodedKey(urlSafe);
if (urlDecode.ok) throw new Error('URL-safe base64 must be rejected');
const tableTwoRows = [liveRow, illegalRow];
const tableAccepted = [];
for (const row of tableTwoRows) { const r = await infraRow(row); if (r.ok) tableAccepted.push({ id: row.id, keyID: r.keyID }); }
if (tableAccepted.length !== 1 || tableAccepted[0].keyID !== liveBb64.domain) throw new Error(`two-row table must keep exactly the live row: ${JSON.stringify(tableAccepted)}`);
const encodedKeyDecode = {
  source: 'D564; B6 §3 rule 15 (node-table encodedKey decode, three clients identical); live row from GuardianNodesInfoV6 getAllNodes eth_call',
  rule: [
    '① strip all whitespace (space, tab, CR, LF)',
    '② if length mod 4 equals 1, drop the last character',
    '③ decode with RFC 4648 standard alphabet (trailing = padding allowed); reject non-canonical encodings',
    '④ any other illegal case (illegal mid chars, URL-safe - or _, length errors other than mod4=1) rejects this row',
    '⑤ rejecting a row drops only that row; never discard the whole table',
    '⑥ decoded armor must still pass the five format checks (OpenPGP public key, single primary, encryption subkey, no private block, armor ≤ 8192 bytes) and encryption-subkey keyID equals domain'
  ],
  live:{
    chainId: liveBb64.chainId,
    blockNumber: liveBb64.blockNumber,
    contract: liveBb64.contract,
    domain: liveBb64.domain,
    id: liveBb64.id,
    region: liveBb64.region,
    encodedLength: liveBb64.features.encodedLength,
    encodedMod4: liveBb64.features.encodedMod4,
    lastChar: liveBb64.features.lastChar,
    encodedKeySha256: sha(liveEncodedKey),
    fixture: 'fixtures/live-bb64e2db230f4ea3-encoded-key.json'
  },
  cases: [
    {
      id: 'encoded-key-live-bb64-drop-last',
      ruleRefs: ['①', '②', '③', '⑥'],
      mutation: 'none: chain-fetched encodedKey for domain BB64E2DB230F4EA3 as-is (length 865, mod 4 = 1)',
      input: { encodedKeySha256: sha(liveEncodedKey), length: liveEncodedKey.length, mod4: liveEncodedKey.length % 4 },
      decode: { ok: true, droppedLast: true, strippedLen: liveDecode.strippedLen, afterDropLen: liveDecode.afterDropLen, decodedByteLength: liveDecode.decodedByteLength },
      infraRow: { ok: true, keyID: liveInfra.keyID, fingerprint: liveInfra.fingerprint },
      expect: 'accept this row: rule ② drops the trailing character, rule ③ decodes, rule ⑥ keyID equals domain BB64E2DB230F4EA3'
    },
    {
      id: 'encoded-key-illegal-mid-char',
      ruleRefs: ['①', '④', '⑤'],
      mutation: `insert one illegal ASCII '*' at index ${mid} of the live encodedKey`,
      input: { encodedKeySha256: sha(illegalMid), length: illegalMid.length, illegalChar: '*', insertIndex: mid },
      decode: { ok: false, reason: illegalDecode.reason },
      infraRow: { ok: false, reason: illegalInfra.reason },
      expect: 'reject this row only (invalid alphabet / decode); other rows of the same table are kept'
    },
    {
      id: 'encoded-key-table-keeps-valid-row',
      ruleRefs: ['⑤'],
      mutation: 'two-row table: live BB64 positive row + illegal-mid-char negative row',
      input: { rowCount: 2, positiveDomain: liveBb64.domain, negativeMutation: 'encoded-key-illegal-mid-char' },
      result: { acceptedRowCount: tableAccepted.length, accepted: tableAccepted },
      expect: 'accept exactly 1 row (the live BB64 row); drop the illegal row; do not discard the whole table'
    },
    {
      id: 'encoded-key-whitespace-stripped',
      ruleRefs: ['①', '③'],
      mutation: 'valid RFC 4648 base64 of the same armor with LF every 64 characters',
      input: { encodedKeySha256: sha(withNewlines), hasWhitespace: true },
      decode: { ok: true, droppedLast: false, strippedLen: wsDecode.strippedLen, afterDropLen: wsDecode.afterDropLen, decodedByteLength: wsDecode.decodedByteLength },
      expect: 'accept: rule ① strips whitespace, then rule ③ decodes to the same armor bytes'
    },
    {
      id: 'encoded-key-url-safe-rejected',
      ruleRefs: ['④'],
      mutation: 'same clean base64 with characters at index 8–9 replaced by URL-safe - and _',
      input: { encodedKeySha256: sha(urlSafe), hasUrlSafe: true, injectedAt: 8 },
      decode: { ok: false, reason: urlDecode.reason },
      expect: 'reject this row: URL-safe -/_ are illegal under rule ④'
    }
  ]
};
// Relay announcement negatives: one point of mutation against the positive offer/accept, re-signed so that the signature is not the reason for rejection.
const unregisteredArmor = channels.eV.tempPgpArmor;
const userKeyArmor = channels.cv.tempPgpArmor;
const offerMut = async (role, armor) => { const chs = { cv: withRelay('cv'), cV: withRelay('cV') }; chs[role] = withRelay(role, armor); const b = await buildOffer(chs); if (verifyMessage(b.text, b.sig).toLowerCase() !== low(caller)) throw new Error('offerMut signer'); return { target: `offer.${role}.relayArmor`, resignedChansDigest: b.chansDigest, resignedSig: b.sig }; };
const acceptMut = async (role, armor) => { const chs = { ev: withRelay('ev'), eV: withRelay('eV') }; chs[role] = withRelay(role, armor); const b = await buildAccept(offer.sig, chs); if (verifyMessage(b.text, b.sig).toLowerCase() !== low(callee)) throw new Error('acceptMut signer'); return { target: `accept.${role}.relayArmor`, resignedChansDigest: b.chansDigest, resignedSig: b.sig }; };
const concatArmor = async (a, b) => openpgp.armor(openpgp.enums.armor.publicKey, Buffer.concat([(await openpgp.readKey({ armoredKey: a })).write(), (await openpgp.readKey({ armoredKey: b })).write()]));
const stripSubkeysArmor = async armor => { const k = await openpgp.readKey({ armoredKey: armor }); k.subkeys = []; return k.armor(); };
const makeOversizeArmor = armor => {
  const head = '-----BEGIN PGP PUBLIC KEY BLOCK-----\n', pre = 'Comment: ', need = RELAY_ARMOR_MAX_BYTES + 1 - Buffer.byteLength(armor);
  const res = armor.replace(head, head + pre + 'x'.repeat(need - pre.length - 1) + '\n');
  if (Buffer.byteLength(res) !== RELAY_ARMOR_MAX_BYTES + 1) throw new Error('oversize fixture must be exactly limit+1 bytes');
  return res;
};
const twoKeys = await concatArmor(relayArmor.cv, relayArmor.cV);
const twoKeysAccept = await concatArmor(relayArmor.ev, relayArmor.eV);
const noEncArmor = await stripSubkeysArmor(relayArmor.cv);
const noEncAcceptArmor = await stripSubkeysArmor(relayArmor.ev);
const oversizeArmor = makeOversizeArmor(relayArmor.cv);
const oversizeAcceptArmor = makeOversizeArmor(relayArmor.ev);
await openpgp.readKey({ armoredKey: oversizeArmor });
await openpgp.readKey({ armoredKey: oversizeAcceptArmor });
const formatCases = [
  ['relayArmor-not-pgp', 'offer.cv.relayArmor = "not-a-pgp-key"', 'not-a-pgp-key', 'not_pgp'],
  ['relayArmor-private-key-block', 'offer.cv.relayArmor = PRIVATE KEY block of a test-only key (fixtures/test-only-pgp.json); a private block is never accepted even if it parses', keys.get('cv').privateKey, 'private_key_block'],
  ['relayArmor-two-keys', 'offer.cv.relayArmor = one armor block holding two primary public keys (relay cv + relay cV)', twoKeys, 'multiple_keys'],
  ['relayArmor-no-encryption-subkey', 'offer.cv.relayArmor = relay cv public key with its subkeys removed (primary key only)', noEncArmor, 'no_encryption_subkey'],
  ['relayArmor-oversize', `offer.cv.relayArmor = relay cv armor plus an armor "Comment:" header, exactly ${RELAY_ARMOR_MAX_BYTES + 1} UTF-8 bytes (limit is ${RELAY_ARMOR_MAX_BYTES}); still parses as the same key`, oversizeArmor, 'oversize'],
  ['relayArmor-equals-own-mailbox', 'offer.cv.relayArmor = the announcing sender\'s own (caller) mailbox route public key', mailboxInfo.caller.armor, 'equals_mailbox'],
  ['relayArmor-equals-peer-mailbox', 'offer.cv.relayArmor = the peer (callee) mailbox route public key', mailboxInfo.callee.armor, 'equals_mailbox'],
  ['offer-cV-relayArmor-not-pgp', 'offer.cV.relayArmor = "not-a-pgp-key" (video channel symmetry with accept.eV)', 'not-a-pgp-key', 'not_pgp', 'cV']
];
const formatNegatives = [];
for (const [id, mutation, armor, reason, role = 'cv'] of formatCases) {
  const r = await relayArmorCheck(armor);
  if (r.ok || r.reason !== reason) throw new Error(`${id} must fail with ${reason}, got ${JSON.stringify(r)}`);
  formatNegatives.push({ id, side: 'callee', mutation, mutatedRelayArmor: armor, ...(await offerMut(role, armor)), checkReason: reason, sdkResult: '<relay_key_check_failed>', expectCallee: 'relay public key check failed: do not ring; auto-reply voice_call_reject_v1 reason "declined" once per callId, no push (A1-1); SDK verify returns <relay_key_check_failed>', expectCaller: 'same defect in accept.ev/eV: F7 = local connection_lost plus one plaintext 9-key voice_end_v1 (proto 4) to the peer main mailbox; no ready; SDK verify returns <relay_key_check_failed>', expect: 'relay public key check failed on verified offer (malformed, private-block, multi-key, subkey-missing, or oversize relayArmor cannot be a registered infrastructure node key; a party mailbox key is forbidden as a call relay): callee no ring + declined (A1-1), SDK <relay_key_check_failed> (single-point change; re-signed so the signature is valid)' });
}
const acceptFormatCases = [
  ['accept-relayArmor-not-pgp', 'ev', 'accept.ev.relayArmor = "not-a-pgp-key"', 'not-a-pgp-key', 'not_pgp'],
  ['accept-relayArmor-private-key-block', 'ev', 'accept.ev.relayArmor = PRIVATE KEY block of a test-only key (fixtures/test-only-pgp.json); a private block is never accepted even if it parses', keys.get('ev').privateKey, 'private_key_block'],
  ['accept-relayArmor-two-keys', 'ev', 'accept.ev.relayArmor = one armor block holding two primary public keys (relay ev + relay eV)', twoKeysAccept, 'multiple_keys'],
  ['accept-relayArmor-no-encryption-subkey', 'ev', 'accept.ev.relayArmor = relay ev public key with its subkeys removed (primary key only)', noEncAcceptArmor, 'no_encryption_subkey'],
  ['accept-relayArmor-oversize', 'ev', `accept.ev.relayArmor = relay ev armor plus an armor "Comment:" header, exactly ${RELAY_ARMOR_MAX_BYTES + 1} UTF-8 bytes (limit is ${RELAY_ARMOR_MAX_BYTES}); still parses as the same key`, oversizeAcceptArmor, 'oversize'],
  ['accept-relayArmor-equals-own-mailbox', 'ev', 'accept.ev.relayArmor = the announcing sender\'s own (callee) mailbox route public key', mailboxInfo.callee.armor, 'equals_mailbox'],
  ['accept-relayArmor-equals-peer-mailbox', 'ev', 'accept.ev.relayArmor = the peer (caller) mailbox route public key', mailboxInfo.caller.armor, 'equals_mailbox'],
  ['accept-eV-relayArmor-not-pgp', 'eV', 'accept.eV.relayArmor = "not-a-pgp-key" (video channel symmetry)', 'not-a-pgp-key', 'not_pgp']
];
const acceptFormatNegatives = [];
for (const [id, role, mutation, armor, reason] of acceptFormatCases) {
  const r = await relayArmorCheck(armor);
  if (r.ok || r.reason !== reason) throw new Error(`${id} must fail with ${reason}, got ${JSON.stringify(r)}`);
  acceptFormatNegatives.push({ id, side: 'caller', mutation, mutatedRelayArmor: armor, ...(await acceptMut(role, armor)), checkReason: reason, sdkResult: '<relay_key_check_failed>', expectCaller: 'relay public key check failed: F7 = local connection_lost, 如已建立则 unlisten cv/cV, plus one plaintext 9-key voice_end_v1 (proto 4, NoPush) to the callee main mailbox; no ready is sent; SDK verify returns <relay_key_check_failed>', expect: 'relay public key check failed on verified accept (malformed, private-block, multi-key, subkey-missing, or oversize relayArmor cannot be a registered infrastructure node key; a party mailbox key is forbidden as a call relay): caller F7 (connection_lost + plaintext 9-key voice_end_v1), no ready, SDK <relay_key_check_failed> (single-point change; re-signed so the signature is valid)' });
}
const notInTable = await relayKeyCheck(unregisteredArmor, acceptedNodes);
if (notInTable.pass || notInTable.reason !== 'not_infrastructure') throw new Error('unregistered key must fail the infrastructure check');
const userKeyCheck = await relayKeyCheck(userKeyArmor, acceptedNodes);
if (userKeyCheck.pass || userKeyCheck.reason !== 'not_infrastructure') throw new Error('user key must fail the infrastructure check');
for (const r of roles) if (!(await relayKeyCheck(relayArmor[r], acceptedNodes)).pass) throw new Error(`relay ${r} must pass the infrastructure check`);
const tamperChansDigest = (await buildOffer({ cv: withRelay('cv', relayArmor.ev), cV: withRelay('cV') })).chansDigest;
const tamperedOfferText = offerText.replace(`chansDigest:${offerBuilt.chansDigest}`, `chansDigest:${tamperChansDigest}`);
const tamperedOfferRecovered = verifyMessage(tamperedOfferText, offer.sig).toLowerCase();
if (tamperedOfferRecovered === low(caller)) throw new Error('relayArmor tamper must break the offer signature');
const tamperAcceptChansDigest = (await buildAccept(offer.sig, { ev: withRelay('ev', relayArmor.eV), eV: withRelay('eV') })).chansDigest;
const tamperedAcceptText = acceptText.replace(`chansDigest:${acceptBuilt.chansDigest}`, `chansDigest:${tamperAcceptChansDigest}`);
const tamperedAcceptRecovered = verifyMessage(tamperedAcceptText, accept.sig).toLowerCase();
if (tamperedAcceptRecovered === low(callee)) throw new Error('accept relayArmor tamper must break the accept signature');
const readyAt = createdAt + 2000;
const readyText = (w, voiceRelay, videoRelay) => lines('CoNET voice_frame_v2','type:voice_channel_ready_v3',`callId:${callId}`,`sessionId:${sessionId}`,`from:${low(w)}`,`at:${readyAt}`,'seq:1',`voiceRelay:${voiceRelay}`,`videoRelay:${videoRelay}`);
const readyFrame = async (w, voiceRelay, videoRelay) => {
  const text = readyText(w, voiceRelay, videoRelay), sig = await w.signMessage(text);
  if (verifyMessage(text, sig).toLowerCase() !== low(w)) throw new Error('Ready signature failed');
  return {canonical:text, canonicalUtf8Hex:Buffer.from(text).toString('hex'), canonicalSha256:sha(text), sig, recovered:verifyMessage(text, sig).toLowerCase(),
    body:{type:'voice_channel_ready_v3', callId, sessionId, from:low(w), at:readyAt, seq:1, voiceRelay, videoRelay, sig}};
};
const readyCaller = await readyFrame(caller, relayKeyId.cv, relayKeyId.cV);
const readyCallee = await readyFrame(callee, relayKeyId.ev, relayKeyId.eV);
const readyMismatch = await readyFrame(caller, relayKeyId.ev, relayKeyId.cV);
const tamperedReadyRecovered = verifyMessage(readyText(caller, relayKeyId.ev, relayKeyId.cV), readyCaller.sig).toLowerCase();
if (tamperedReadyRecovered === low(caller)) throw new Error('Ready relay tamper must break the signature');
const armorInfo = r => ({ keyID: relayInfo.get(r).keyID, fingerprint: relayInfo.get(r).fingerprint, armorBytes: Buffer.byteLength(relayInfo.get(r).armor), relayArmorSha256: sha(relayInfo.get(r).armor) });
// Callee order (B6 §3 A1-1, r7 M1): verify, then busy judgment, then key judgment, then relay public key check; declined only after the relay check fails.
// busy and key verdict are local states, not wire fields. Each case is one re-signed relayArmor defect plus the named local state.
const calleeOrderCases = [
  { id: 'callee-busy-relay-bad-busy-not-declined', state: { busyJudgment: 'busy', keyVerdict: 'match' }, mutation: 'offer.cv.relayArmor = "not-a-pgp-key" (single relay defect, re-signed); callee already in another call (busy judgment true); key verdict match', ...(await offerMut('cv', 'not-a-pgp-key')), checkReason: 'not_pgp', expectCallee: 'verify signature, busy judgment true: reply voice_call_reject_v1 reason "busy" as before; not declined; no ring; no <relay_key_check_failed>', expect: 'busy, not declined: the busy judgment answers before the relay public key check can produce declined (B6 §3 A1-1 order)' },
  { id: 'callee-key-mismatch-relay-bad-silent', state: { busyJudgment: 'idle', keyVerdict: 'mismatch' }, mutation: 'offer.cv.relayArmor = "not-a-pgp-key" (single relay defect, re-signed); callee idle; key verdict mismatch (钥匙判定不符)', ...(await offerMut('cv', 'not-a-pgp-key')), checkReason: 'not_pgp', expectCallee: 'verify signature, busy judgment false, key verdict mismatch: silent as before; not declined; no busy; no ring; no push; no <relay_key_check_failed>', expect: 'silent: a key verdict mismatch keeps its silent handling and never produces declined (B6 §3 A1-1 order)' }
];
const relayAnnounce = {
  source:'CONTRACT-V4 r7 §1, §2.2, §2.6, §3; B6 page §1 R3-P1, §2 P1\' structure, §3 R3-P2, A1-1, A1-2; D536 r3 sections 2 and 7; relay and mailbox keys are test-only public fixtures (fixtures/test-only-relay-pgp.json)',
  rules:{
    calleeOrder:'callee order (B6 §3 A1-1): verify closed set and signature; busy judgment (busy: reply busy, not declined); key judgment (mismatch: silent as before, not declined); relay public key check (failure: declined once per callId, no ring, no push)',
    channelClosedSet:'offer.cv/cV and accept.ev/eV all use {sid,key,wk,temp,tempPgpFpr,tempPgpArmor?,auth,relayArmor}; no relay label key; no pay key anywhere in offer or accept',
    channelLineSuffix:' relayArmorSha256:<sha256 of the relayArmor UTF-8 text, lowercase hex>',
    relayArmorFormat:`one OpenPGP public key, a single primary key, no PRIVATE KEY block, has an encryption subkey, at most ${RELAY_ARMOR_MAX_BYTES} UTF-8 bytes, not the mailbox route key of either call party`,
    readyRelayValue:'ready.voiceRelay / videoRelay = uppercase hex keyID of the encryption subkey of the announced relayArmor (equals the infrastructure node table domain); the receiver derives the keyID from the announced armor and requires equality',
    infrastructureCheck:'after the format check the announced public key must be a chain-registered infrastructure node PGP key (wire/infra-node-table.json); a miss triggers one on-demand refresh of at most 8000 ms, then re-judged',
    onFailure:'callee (offer, before ringing): no ring, send voice_call_reject_v1 reason "declined" (A1-1), once per callId, no push; caller (after accept): F7 = local connection_lost plus one plaintext 9-key voice_end_v1 (proto 4) to the peer main mailbox, no ready is sent; the SDK verify result returns the new failure value written here as the placeholder <relay_key_check_failed> (A1-2; the name is proposed by the SDK implementation order and registered after the PM review)',
    failureClasses:'relay public key check failure (A1-1 declined on callee / F7 on caller / SDK returns <relay_key_check_failed>) applies only after closed-set and signature pass, and covers a relayArmor that fails the format/mailbox check or is not a chain-registered infrastructure node key; silent drop (B6 §3; no ring, no declined, no F7, no <relay_key_check_failed>) covers missing fields, closed-set violations (extra or unknown keys, legacy relay label, *_pay), and signature failures'
  },
  sdkFailureValue:{placeholder:'<relay_key_check_failed>',note:'name is proposed by the SDK implementation order and registered by the PM after review (A1-2, B6 §3); not named by this vector set'},
  mailboxKeys:{caller:{keyID:mailboxInfo.caller.keyID,fingerprint:mailboxInfo.caller.fingerprint},callee:{keyID:mailboxInfo.callee.keyID,fingerprint:mailboxInfo.callee.fingerprint}},
  relayFixtures:{cv:armorInfo('cv'),cV:armorInfo('cV'),ev:armorInfo('ev'),eV:armorInfo('eV')},
  positive:{offerChannels:{cv:{relayArmorSha256:sha(relayArmor.cv),keyID:relayKeyId.cv},cV:{relayArmorSha256:sha(relayArmor.cV),keyID:relayKeyId.cV}},acceptChannels:{ev:{relayArmorSha256:sha(relayArmor.ev),keyID:relayKeyId.ev},eV:{relayArmorSha256:sha(relayArmor.eV),keyID:relayKeyId.eV}},formatCheckAllRoles:'pass',infrastructureCheckAllRoles:'pass (wire/infra-node-table.json)'},
  ready:{caller:readyCaller, callee:readyCallee, expectCaller:'accept when from=caller; voiceRelay/videoRelay equal the keyIDs derived from offer.cv/cV relayArmor and match the regex', expectCallee:'accept when from=callee; values equal the keyIDs derived from accept.ev/eV relayArmor'},
  relayRegex:relayCases.map(([value, ok]) => ({value, expect:ok ? 'accept' : 'reject'})),
  negative:[
    {id:'offer-cv-missing-relayArmor',mutation:'delete offer.cv.relayArmor',expect:'silent drop (B6 §3): closed set, checked before the signature; not a relay public key check failure: no declined, no F7, no <relay_key_check_failed>'},
    {id:'offer-cV-missing-relayArmor',mutation:'delete offer.cV.relayArmor',expect:'silent drop (B6 §3): closed set, checked before the signature; not a relay public key check failure: no declined, no F7, no <relay_key_check_failed>'},
    {id:'accept-ev-missing-relayArmor',mutation:'delete accept.ev.relayArmor',expect:'silent drop (B6 §3): closed set, rejected before the callback is verified; no declined, no F7, no <relay_key_check_failed>'},
    {id:'accept-eV-missing-relayArmor',mutation:'delete accept.eV.relayArmor',expect:'silent drop (B6 §3): closed set, rejected before the callback is verified; no declined, no F7, no <relay_key_check_failed>'},
    {id:'offer-legacy-relay-label-field',mutation:'offer.cv.relay="TESTNODE1" added next to relayArmor (extra/legacy key)',expect:'silent drop (B6 §3): closed set, extra key rejected before signature; no declined, no F7, no <relay_key_check_failed>'},
    {id:'legacy-relay-label-field',mutation:'accept.ev.relay="TESTNODE1" added next to relayArmor (pre-r7 label key)',expect:'silent drop (B6 §3): closed set; the old relay label key is no longer allowed on any channel; no declined, no F7, no <relay_key_check_failed>'},
    ...formatNegatives,
    ...acceptFormatNegatives,
    ...calleeOrderCases,
    {id:'relayArmor-tamper-signature',mutation:'offer.cv.relayArmor replaced with relay ev armor, chansDigest recomputed, offer.sig kept',mutatedChansDigest:tamperChansDigest,recoveredAfterMutation:tamperedOfferRecovered,expect:'signature fails: recovered != caller; silent drop (B6 §3), no declined, no F7, no <relay_key_check_failed>'},
    {id:'accept-relayArmor-tamper-signature',mutation:'accept.ev.relayArmor replaced with relay eV armor, chansDigest recomputed, accept.sig kept',mutatedChansDigest:tamperAcceptChansDigest,recoveredAfterMutation:tamperedAcceptRecovered,expect:'signature fails: recovered != callee; silent drop (B6 §3), no declined, no F7, no <relay_key_check_failed>'},
    {id:'relayArmor-not-in-node-table',mutation:'one valid public key that is not in the synthetic node table (the eV temp PGP key) replaces the relayArmor; re-signed. Applies on offer.cv (callee side) and accept.ev (caller side)',mutatedRelayArmor:unregisteredArmor,offer:await offerMut('cv', unregisteredArmor),accept:await acceptMut('ev', unregisteredArmor),checkReason:'not_infrastructure',nodeTable:'wire/infra-node-table.json',onMissRefresh:{maxWaitMs:8000,stillMissing:true},expectCallee:'do not ring; send voice_call_reject_v1 reason "declined" once, no push (A1-1)',expectCaller:'F7: connection_lost locally and one plaintext 9-key voice_end_v1 (proto 4) to the callee main mailbox; no ready; SDK verify returns <relay_key_check_failed>'},
    {id:'ready-relay-mismatch-announced',mutation:'ready.voiceRelay = keyID of relay ev instead of the keyID derived from offer.cv.relayArmor; re-signed by the caller',frame:readyMismatch,expect:'announcement invalid for the call: ready not adopted, setup fails'},
    {id:'ready-relay-tamper-signature',mutation:'ready.voiceRelay relay cv keyID -> relay ev keyID with sig kept',recoveredAfterMutation:tamperedReadyRecovered,expect:'signature fails: recovered != caller'},
    {id:'ready-missing-voiceRelay',mutation:'delete ready.body.voiceRelay',expect:'silent drop (B6 §14.3: missing field / closed set): no state change, do not advance seq, do not end call, no declined, no F7'},
    {id:'ready-missing-videoRelay',mutation:'delete ready.body.videoRelay',expect:'silent drop (B6 §14.3: missing field / closed set): no state change, do not advance seq, do not end call, no declined, no F7'},
    {id:'ready-relay-ip-address',mutation:'ready.voiceRelay="203.0.113.7"',expect:'silent drop (B6 §14.3: fails the keyID regex, a format error): no state change, no declined, no F7; not a relay public key check failure; no IP or public key allowed in voiceRelay/videoRelay'},
    {id:'end-with-relay',mutation:'voice_end_v1 body with voiceRelay field',expect:'silent drop (B6 §14.3: end closed set has no relay fields): no state change, do not advance seq, do not end call, no declined, no F7'}
  ]
};
// Listen pay (P1', P13): pay appears only inside the listener's own voice_listen command, signed by the listener.
const LISTEN_MAX_VALID_SEC = 48 * 3600;
const P13_RESIGN_VALID_SEC = 172500; // B6 §6 P13: 48 h node limit minus 300 s clock-skew margin
const listenNow = createdAt + 2000, listenSec = listenNow / 1000;
const payCanon = (temp, notAfter, maxBytes = 0, maxSeconds = 0) => lines('conet.voice.sse.pay.v3',`temp=${temp}`,`notAfter=${notAfter}`,`maxBytes=${maxBytes}`,`maxSeconds=${maxSeconds}`);
const listenCanon = (sid, wk, relayKey, ts) => ['conet.voice.sse.listen.v3', sid, wk, relayKey.toUpperCase(), String(ts)].join('|');
const recover = (text, sig) => { try { return verifyMessage(text, sig).toLowerCase(); } catch { return ''; } };
// Reference node check, same order and error codes as SI voiceForward.ts verifyVoiceListenV3 (temp-reuse table excluded).
const nodeVerifyListen = (cmd, relayKey, nowMs) => {
  if (Number(cmd.v) !== 3) return 'voice_listen_v3_required';
  if (!/^[0-9a-f]{32}$/.test(cmd.sessionId || '') || Buffer.from(cmd.wk || '', 'base64').length !== 32) return 'invalid_voice_session';
  if (!Number.isSafeInteger(cmd.timestamp) || Math.abs(Math.floor(nowMs / 1000) - cmd.timestamp) > 600) return 'invalid_voice_timestamp';
  const temp = isAddress(cmd.temp || '') ? cmd.temp.toLowerCase() : '';
  if (!temp || recover(listenCanon(cmd.sessionId, cmd.wk, relayKey, cmd.timestamp), cmd.tempSig) !== temp) return 'voice_temp_auth';
  const p = cmd.pay && typeof cmd.pay === 'object' ? cmd.pay : {};
  const nn = v => Number.isSafeInteger(Number(v)) && Number(v) >= 0 ? Number(v) : null;
  const payer = isAddress(p.payer || '') ? p.payer.toLowerCase() : '';
  const notAfter = nn(p.notAfter), maxBytes = nn(p.maxBytes), maxSeconds = nn(p.maxSeconds);
  if (!payer || notAfter === null || maxBytes === null || maxSeconds === null) return 'voice_pay_auth';
  if (notAfter * 1000 <= nowMs || notAfter * 1000 > nowMs + LISTEN_MAX_VALID_SEC * 1000) return 'voice_pay_expired';
  if (recover(payCanon(temp, notAfter, maxBytes, maxSeconds), p.sig) !== payer) return 'voice_pay_auth';
  return null;
};
const listener = role => roleWallet[role] === caller ? 'caller' : 'callee';
const makeListen = async (role, { notAfter, ts, nowMs, payWallet = roleWallet[role], sigText, id, mutation, expectError, expect }) => {
  const c = channels[role];
  const canonical = sigText ?? payCanon(c.temp, notAfter);
  const pay = { role, temp: c.temp, notAfter, maxBytes: 0, maxSeconds: 0, sig: await payWallet.signMessage(canonical), payer: low(roleWallet[role]) };
  const command = { v: 3, sessionId: c.sid, wk: c.wk, temp: c.temp, timestamp: ts, tempSig: await tempWallet[role].signMessage(listenCanon(c.sid, c.wk, relayKeyId[role], ts)), pay };
  const got = nodeVerifyListen(command, relayKeyId[role], nowMs);
  if ((got || null) !== (expectError || null)) throw new Error(`listen vector ${id || role}: expected ${expectError || 'ok'} got ${got}`);
  return { ...(id ? { id, role, mutation } : { role }), listener: listener(role), nowMs, command, ...(expectError ? { expectError } : {}), expect };
};
const origNotAfter = Math.floor(expiresAt / 1000);
const listenPositive = {}, relistenPositive = {};
const reconnectMs = createdAt + 20 * 60 * 1000, reconnectSec = Math.floor(reconnectMs / 1000), resignedNotAfter = reconnectSec + P13_RESIGN_VALID_SEC;
for (const role of roles) {
  const canonical = payCanon(channels[role].temp, origNotAfter);
  const l = await makeListen(role, { notAfter: origNotAfter, ts: listenSec, nowMs: listenNow, expect: 'accept: payer recovered from the pay signature equals the listener EOA; notAfter in (now, now+48h]' });
  listenPositive[role] = { ...l, payer: l.command.pay.payer, relayKeyId: relayKeyId[role], payCanonical: canonical, payCanonicalUtf8Hex: Buffer.from(canonical).toString('hex'), payCanonicalSha256: sha(canonical), payRecovered: recover(canonical, l.command.pay.sig), listenCanonical: listenCanon(channels[role].sid, channels[role].wk, relayKeyId[role], listenSec), tempRecovered: recover(listenCanon(channels[role].sid, channels[role].wk, relayKeyId[role], listenSec), l.command.tempSig) };
  if (listenPositive[role].payRecovered !== listenPositive[role].payer || listenPositive[role].tempRecovered !== channels[role].temp) throw new Error(`listen recovery ${role}`);
  const r = await makeListen(role, { notAfter: resignedNotAfter, ts: reconnectSec, nowMs: reconnectMs, expect: 'accept: P13 re-sign; same temp and same sessionId listen again, notAfter later than offer.expiresAt and within 48 hours of now' });
  relistenPositive[role] = { ...r, payer: r.command.pay.payer, notAfterLaterThanOfferExpiry: r.command.pay.notAfter > origNotAfter };
}
const nowOf = x => ({ nowMs: x });
const listenNegative = [
  await makeListen('cv', { id: 'listen-pay-seconds-ms', mutation: 'pay.notAfter = offer.expiresAt in milliseconds, re-signed by the payer', notAfter: expiresAt, ts: listenSec, ...nowOf(listenNow), expectError: 'voice_pay_expired', expect: 'reject: notAfter is Unix seconds, a millisecond value is beyond now+48h' }),
  await makeListen('cv', { id: 'listen-pay-notAfter-over-48h', mutation: 'pay.notAfter = now + 48h + 1 s, re-signed by the payer', notAfter: listenSec + LISTEN_MAX_VALID_SEC + 1, ts: listenSec, ...nowOf(listenNow), expectError: 'voice_pay_expired', expect: 'reject: notAfter beyond now+48h' }),
  await makeListen('cv', { id: 'listen-pay-sig-wrong', mutation: 'pay.sig signed by the callee instead of the caller while payer stays the caller', notAfter: origNotAfter, ts: listenSec, ...nowOf(listenNow), payWallet: callee, expectError: 'voice_pay_auth', expect: 'reject: recovered signer != payer' }),
  await makeListen('cv', { id: 'listen-pay-temp-mismatch', mutation: 'pay.sig taken from the cV channel pay (same payer, other temp), so the signed text names another temp', notAfter: origNotAfter, ts: listenSec, ...nowOf(listenNow), sigText: payCanon(channels.cV.temp, origNotAfter), expectError: 'voice_pay_auth', expect: 'reject: signature does not cover this command temp' }),
  await makeListen('cv', { id: 'relisten-without-resign-after-15min', mutation: 'reconnect at offer.createdAt+20 min reusing the original pay (notAfter = floor(offer.expiresAt/1000)); this is the pre-P13 failure', notAfter: origNotAfter, ts: reconnectSec, nowMs: reconnectMs, expectError: 'voice_pay_expired', expect: 'reject: notAfter <= now; the listener must re-sign' }),
  await makeListen('cv', { id: 'relisten-notAfter-over-48h', mutation: `P13 boundary at reconnectNowMs: notAfter = floor(reconnectNowMs/1000) + ${LISTEN_MAX_VALID_SEC + 1} (48h + 1 s)`, notAfter: reconnectSec + LISTEN_MAX_VALID_SEC + 1, ts: reconnectSec, nowMs: reconnectMs, expectError: 'voice_pay_expired', expect: `reject voice_pay_expired: notAfter = floor(reconnectNowMs/1000) + ${LISTEN_MAX_VALID_SEC + 1} (exceeds 48h)` })
];
const boundary48 = await makeListen('cv', { notAfter: reconnectSec + LISTEN_MAX_VALID_SEC, ts: reconnectSec, nowMs: reconnectMs, expect: `accept: P13 boundary at reconnectNowMs: notAfter = floor(reconnectNowMs/1000) + ${LISTEN_MAX_VALID_SEC} (exact 48h limit, notAfter*1000 <= reconnectNowMs+48h)` });
const listenPay = {
  source:'CONTRACT-V4 r7 §1, §2.4, §3; B6 page §2 P1\' structure and §6 P13; SI voiceForward.ts verifyVoiceListenV3 and Rust si-core voice.rs verify_listen_v3',
  principle:[
    'pay is never part of offer or accept; the only place it appears is the listener\'s own voice_listen command',
    'cv and cV are listened by the caller and signed by the caller; ev and eV are listened by the callee and signed by the callee; payer is the listener EOA',
    'the node only verifies the payer signature over conet.voice.sse.pay.v3 for the command temp and notAfter in (now, now+48h]; it does not compare payer with either call party and does not meter',
    `P13: when the listener listens again on the same sessionId and temp (F1: voice_unlisten first), it signs a new pay locally; notAfter = floor(reconnectNowMs/1000) + ${P13_RESIGN_VALID_SEC} (48 h minus 300 s clock-skew margin), later than offer.expiresAt and within 48 hours; an established listen is not cut off when its pay expires; session_conflict on a not-yet-cleaned old session is handled by the normal F1 retry and is not a pay problem`
  ],
  testOnlyAccounts:{caller:low(caller),callee:low(callee)},
  formats:{payCanonical:'conet.voice.sse.pay.v3\\ntemp=<addr>\\nnotAfter=<unix seconds>\\nmaxBytes=<n>\\nmaxSeconds=<n>',listenCanonical:'conet.voice.sse.listen.v3|<sid>|<wk>|<RELAY_KEY_ID_UPPER>|<unix seconds>',payClosedSet:'{role,temp,notAfter,maxBytes,maxSeconds,sig,payer} (the node reads only payer, notAfter, maxBytes, maxSeconds, sig)',values:`notAfter = floor(offer.expiresAt/1000) at first listen; P13 relisten notAfter = floor(reconnectNowMs/1000) + ${P13_RESIGN_VALID_SEC}; maxBytes = maxSeconds = 0`},
  listen:listenPositive,
  longCallRelisten:{reconnectNowMs:reconnectMs,originalNotAfter:origNotAfter,resignValidSec:P13_RESIGN_VALID_SEC,resignedNotAfter,positive:relistenPositive,boundary48h:{id:'relisten-notAfter-at-48h-boundary',...boundary48}},
  negative:listenNegative
};
const infraTable = {
  source:'D536 r3-add1 section 2 (B6 page §3 implementation notes); D564 encodedKeyDecode (B6 §3 rule 15); rows are synthetic and shaped like GuardianNodesInfoV6 getAllNodes(uint256,uint256) output unless noted as live; every synthetic key is a test-only public fixture',
  contract:{chainId:224422,address:'0xBC6b53065b5647261396d002bDBA0d3396E0722f',method:'getAllNodes(uint256 start, uint256 length)',selector:'0x4272c81e',rowFields:['id','PGP','PGPKey','ip_addr','region'],pgpEncoding:'PGP (encodedKey) is RFC 4648 standard Base64 of the armored OpenPGP public key text, decoded by the shared three-client rule in encodedKeyDecode; PGPKey is the domain'},
  rowGate:['domain is a valid host label','decode encodedKey with the shared rule (strip whitespace; if length mod 4 equals 1 drop the last character; RFC 4648 standard alphabet strict decode; reject other illegal cases for this row only)','PGP parses as a single OpenPGP public key with an encryption subkey','uppercase hex keyID of the encryption subkey equals the domain (case-insensitive compare)','ip_addr is well formed (synthetic rows use 203.0.113.0/24)','a failing row is dropped, the other rows are kept'],
  encodedKeyDecode,
  tableGate:{rule:'empty table is rejected; when the previous table has at least 20 rows and the new one has fewer than half, hold the local table and accept only if a read at least 20 minutes later returns the same row count',trustedOnly:'only an official RPC over TLS with HTTP 2xx and a JSON-RPC result is trusted; failures, 404 and error replies never overwrite the local table',cases:[
    {id:'table-empty',previousRowCount:6,newRowCount:0,result:tableGate(6,0),expect:'reject the refresh; keep the local table'},
    {id:'table-shrink-first-read',previousRowCount:20,newRowCount:9,result:tableGate(20,9),expect:'hold: keep the local table, do not adopt yet'},
    {id:'table-shrink-confirmed-after-20min',previousRowCount:20,newRowCount:9,elapsedMsSinceFirstRead:20*60*1000,sameRowCountAsFirstRead:true,result:'accept',expect:'adopt the shrunken table'},
    {id:'table-exactly-half-accepted',previousRowCount:20,newRowCount:10,result:tableGate(20,10),expect:'accept: not fewer than half'}
  ]},
  rows:nodeRows.map((row, i) => ({ name: nodeNames[i], row, expect: 'accept', derivedKeyID: acceptedNodes[i].keyID, fingerprint: acceptedNodes[i].fingerprint })),
  negativeRows:negativeNodeRows,
  checks:[
    ...roles.map(r => ({ id: `relay-key-is-infrastructure-${r}`, relayArmorFrom: `fixtures/test-only-relay-pgp.json keys[${r}]`, keyID: relayKeyId[r], expect: 'pass: the announced key is a registered infrastructure node key' })),
    { id: 'relay-key-not-infrastructure', relayArmor: unregisteredArmor, relayArmorNote: 'channel eV temp PGP key: valid public key with an encryption subkey, registered nowhere', keyID: notInTable.keyID, result: notInTable, expect: 'fail: not in the infrastructure node table; on-demand refresh (<= 8000 ms) first, still missing', onFailure: { callee: 'no ring, voice_call_reject_v1 declined', caller: 'F7 connection_lost plus plaintext voice_end_v1 to the peer main mailbox', sdk: '<relay_key_check_failed>' } },
    { id: 'relay-key-is-user-key', relayArmor: userKeyArmor, relayArmorNote: 'channel cv temp PGP key standing for a registered user PGP key (AddressPGP); only the infrastructure node table counts, an entry that misses the node table would route it to the user\'s mailbox', keyID: userKeyCheck.keyID, userRoute: { registry: 'AddressPGP', userPgpKeyID: userKeyCheck.keyID }, result: userKeyCheck, expect: 'fail: a user key is not an infrastructure node key; reflecting media into a third party mailbox and push is the reason this check exists', onFailure: { callee: 'no ring, voice_call_reject_v1 declined', caller: 'F7 connection_lost plus plaintext voice_end_v1 to the peer main mailbox', sdk: '<relay_key_check_failed>' } }
  ]
};
const payOf = r => listenPositive[r].command.pay;
const oldPayText = lines(...roles.map(r => { const p = payOf(r); return `role:${r} temp:${p.temp} notAfter:${p.notAfter} maxBytes:${p.maxBytes} maxSeconds:${p.maxSeconds} sig:${p.sig}`; }));
const oldCanonAccept = await buildAccept(offer.sig, undefined, [`payDigest:${sha(oldPayText)}`]);
const oldCanonRecovered = verifyMessage(acceptText, oldCanonAccept.sig).toLowerCase();
if (oldCanonRecovered === low(callee)) throw new Error('pre-r7 canonical signature must not verify against the nine-line canonical');
const output={
 'wire/relay-announce.json':relayAnnounce,
 'wire/listen-pay.json':listenPay,
 'wire/infra-node-table.json':infraTable,
 'lifecycle/cvc2-bytes.json':makeMediaVectors(channels,createdAt),
 ...makeMediaCodecVectors(),
 'lifecycle/native-bridge-r4.json':{
  source:'CONTRACT-V4 §7.1–7.3; PWA r4 handoff 66f535b5ee10452946da099f5f0bf0ef50eac156',
  generation:'d4'.repeat(16),
  nativeReady:{event:'voiceV4NativeReady',payload:{eoa:low(callee),ready:true},expect:'fresh current host instance with actual V4 runtime; SDK hello alone insufficient'},
  outgoing:{command:'startSystemCall',payload:{prepareId:'prepare-test',dialId:'dial-test',displayName:'test only',offerCreatedAt:createdAt,dialerProto:4,callId,sessionId,peerAddress:low(callee),offer},expect:'host independently verifies complete signed offer before system call'},
  incoming:{command:'reportIncomingSystemCall',payload:{proto:4,callId,sessionId,peerAddress:low(caller),to:low(callee),offer},expect:'host verifies complete offer before ringing; never V3 fallback'},
  acceptReady:{event:'voiceV4AcceptReady',payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),offerSigSha256:sha(offer.sig),accept},expect:'callee host signs and verifies the pay-free accept (offer and accept carry no pay); PWA revalidates original offer and accept, including both relayArmor fields, before one protected callback'},
  acceptReceived:{command:'voiceV4AcceptReceived',reqId:10,payload:{callId,sessionId,eoa:low(caller),generation:'d4'.repeat(16),offer,accept},ack:{type:'ack',reqId:10,generation:'d4'.repeat(16),ok:true,result:{phase:'verified_accept'}},expect:'caller host rechecks retained original offer and accept (signature, auths, relayArmor format and infrastructure check) before any channel'},
  unlock:{event:'incomingCallUnlockRequest',payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),remainingMs:10000,phase:'load'},shown:{type:'incomingCallUnlockShown',callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16)},reqId:11,ack:{type:'ack',reqId:11,generation:'d4'.repeat(16),ok:true,result:{unlocked:true,eoa:low(callee)}},resume:{command:'voiceV4ResumeAnswer',reqId:12,payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16)},ack:{type:'ack',reqId:12,generation:'d4'.repeat(16),ok:true,result:{phase:'answer_authorized'}},expect:'Shown once; ACK alone never authorizes; resume exact same tuple'}},
  terminal:{event:'voiceV4Terminal',peer:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),cause:'authenticated_peer_end'},local:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),cause:'local_hangup'},loss:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),cause:'connection_lost'},expect:'host sends one terminal after verified peer frame; PWA clears once and never echoes hangup'},
  negative:[
   {id:'outgoing-missing-offer',mutation:'delete outgoing.payload.offer',expect:'reject before chat offer or microphone'},
   {id:'incoming-proto-downgrade',mutation:'incoming.payload.proto=3 while signed offer.proto=4',expect:'reject before ringing'},
   {id:'crossed-offer-account',mutation:'outgoing.payload.peerAddress=offer.from',expect:'reject'},
   {id:'accept-has-extra-pay',mutation:'add acceptReady.payload.accept.eV_pay (any pay object)',expect:'no callback, no listen: accept closed set has no pay'},
   {id:'accept-missing-relayArmor',mutation:'delete acceptReady.payload.accept.ev.relayArmor',expect:'no callback, no listen'},
   {id:'accept-other-offer',mutation:'replace acceptReceived.payload.offer.sig with another signed offer',expect:'negative ACK; no verified_accept'},
   {id:'unlock-reload-old-generation',mutation:'after WebView reload send old unlock reqId=11 and generation',expect:'ignore old ACK/Shown; no authorize'},
   {id:'unlock-cross-account',mutation:'unlock ACK result.eoa=caller instead of callee',expect:'ignore; no authorize'},
   {id:'unlock-old-ack-same-reqid',mutation:'after reload reuse reqId=11 but old ACK has previous generation',expect:'ignore old ACK; no authorize'},
   {id:'unlock-expired',mutation:'remainingMs=0 before Shown or ACK',expect:'no Shown or authorize'},
   {id:'resume-without-ack',mutation:'send resume before matching successful unlock ACK',expect:'negative ACK; no authorize'},
   {id:'forged-peer-end',mutation:'CVC2 end with invalid peer EIP-191 signature',expect:'no terminal event; remain active'},
   {id:'duplicate-peer-end',mutation:'valid end twice on audio and video receive sid',expect:'one terminal; no echo'},
   {id:'old-generation-terminal',mutation:'terminal event after generation rotated',expect:'ignore old event; current call remains'},
   {id:'single-direction-silence',mutation:'no peer frame for 25s but local uplink accepted',expect:'no connection_lost'},
   {id:'hello-without-native-ready',mutation:'voiceCallV4 in hello but no voiceV4NativeReady',expect:'fail closed before chat offer or answered state'}
  ]
 },
 'lifecycle/native-bridge-r5.json':{
  source:'CONTRACT-V4 §7.1–7.3 r5; PWA native-bridge handoff (r6); test-only signed wire and encrypted inner fixture',
  generation:'e5'.repeat(16),
  transports:{android:{global:'BeamioShell',request:'postMessage(JSON.stringify({action,reqId,args}))',ack:'BeamioShell.onmessage',event:'cashtreesandroid',nestedEvent:'chatModuleEvent'},ios:{global:'CashTreesIOS',request:'CashTreesIOS.<action>({...args,reqId})',ack:'cashtreesios type=ack',event:'cashtreesios'},missingMethod:'not_supported; keep V4 closed; do not install partial BeamioShell on iOS'},
  caller:{command:'voiceV4CreateOffer',reqId:21,payload:{to:low(callee),eoa:low(caller)},ack:{type:'ack',reqId:21,generation:'e5'.repeat(16),ok:true,result:{offer}},expect:'host owns cv/cV and complete signed offer; PWA independently verifies and binds before chat send'},
  decrypt:{outerSigner:low(callee),command:'voiceV4DecryptInner',reqId:22,payload:{callId,sessionId,eoa:low(caller),generation:'e5'.repeat(16),armor:nativeAcceptInner.armor},selectedSid:channels.cv.sid,recipientKeyId:recipientIds[0],ack:{type:'ack',reqId:22,generation:'e5'.repeat(16),ok:true,result:{plaintext:nativePlaintext}},next:{command:'voiceV4AcceptReceived',reqId:23,payload:{callId,sessionId,eoa:low(caller),generation:'e5'.repeat(16),offer,accept},ack:{type:'ack',reqId:23,generation:'e5'.repeat(16),ok:true,result:{phase:'verified_accept'}}},expect:'outer signature first; exact recipient key ID selects cv; PWA then host independently verify accept'},
  coldAnswer:{source:'host retained verified offer and OS answer intent; replay after current WebView bridge ready',direct:{event:'incomingCallUnlockRequest',payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),remainingMs:10000,phase:'load'}},androidNested:{action:'chatModuleEvent',event:{action:'incomingCallUnlockRequest',callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16),remainingMs:10000,phase:'load'}},shown:{command:'incomingCallUnlockShown',reqId:24,payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16)}},unlockAck:{type:'ack',reqId:25,generation:'d4'.repeat(16),ok:true,result:{unlocked:true,eoa:low(callee)}},resume:{command:'voiceV4ResumeAnswer',reqId:26,payload:{callId,sessionId,eoa:low(callee),generation:'d4'.repeat(16)},ack:{type:'ack',reqId:26,generation:'d4'.repeat(16),ok:true,result:{phase:'answer_authorized'}}},expect:'Shown only for operable load; resume after unlock; AcceptReady only after authorize and signed accept'},
  negative:[
   {id:'create-no-native-signer',mutation:'host SDK cannot sign complete offer',expect:'error; forget this call sid; no offer sent'},
   {id:'create-ack-no-generation',mutation:'delete caller.ack.generation',expect:'no offer sent'},
   {id:'create-ack-wrong-account',mutation:'caller.ack.result.offer.from=callee',expect:'no offer sent'},
   {id:'decrypt-outer-signer',mutation:'decrypt.outerSigner=caller',expect:'do not call host decrypt'},
   {id:'decrypt-wrong-recipient',mutation:'encrypt armor to unrelated key ID',expect:'negative ACK; no plaintext'},
   {id:'decrypt-ambiguous-recipient',mutation:'armor names both cv and cV recipient key IDs',expect:'negative ACK; no plaintext'},
   {id:'decrypt-stale-generation',mutation:'decrypt.payload.generation=old WebView generation',expect:'negative ACK; no accept handoff'},
   {id:'decrypt-bad-armor',mutation:'decrypt.payload.armor=malformed PGP',expect:'negative ACK; no plaintext'},
   {id:'decrypt-ack-mismatched-generation',mutation:'decrypt.ack.generation=old generation',expect:'ignore ACK; no accept handoff'},
   {id:'resume-before-unlock',mutation:'send coldAnswer.resume before matching unlock ACK',expect:'negative ACK; no AcceptReady'},
   {id:'resume-stale-intent',mutation:'cancel OS answer intent before resume',expect:'negative ACK; no AcceptReady'},
   {id:'cold-event-no-source',mutation:'push or URL alone supplies incomingCallUnlockRequest',expect:'reject; no Shown or authorize'},
   {id:'bridge-ios-partial-shell',mutation:'install BeamioShell with only V4 methods on iOS',expect:'reject bridge setup; do not reroute existing commands'}
  ]
 },
 'crypto/at-window.json':{source:'r2 now-60000 <= at <= now+5000 inclusive',cases:[...signedAtCases,{id:'duplicate',at:createdAt+2000,now:createdAt+2001,canonical:frameText,sig:frameSig,deliveries:2,expect:'first accept, second discard'},{id:'invalid-high-seq',at:createdAt+2000,now:createdAt+2001,high:{seq:999999,canonical:highText,sig:badHighSig,recovered:verifyMessage(highText,badHighSig).toLowerCase()},next:{seq:2,canonical:nextText,sig:nextSig,recovered:verifyMessage(nextText,nextSig).toLowerCase()},expect:'discard high, accept valid seq 2'}]},
 'lifecycle/route-unlock.json':{source:'CONTRACT-V4 r7 §3 and §5; B6 §5, §6 (F7), §13 (no blind probing, keep relay handle in memory)',unlockPhase:['load','input'],cases:[
  {id:'first-ready-caller',listen:['cv','cV'],sendTo:['ev','eV'],waitForPeerReadyBeforeSend:false,target:'the relay announced in accept (ev/eV relayArmor), reached through a random entry that is neither the relay itself nor either mailbox',expect:'callee SSE receives ready on ev/eV; no relay probing'},
  {id:'first-ready-callee',listen:['ev','eV'],sendTo:['cv','cV'],waitForPeerReadyBeforeSend:true,target:'the relay announced in offer (cv/cV relayArmor), reached through a random entry that is neither the relay itself nor either mailbox',expect:'callee sends its ready only after a verified caller ready (B6 §5.4); caller SSE receives ready on cv/cV; no relay probing'},
  {id:'reconnect-same-handle',sameSid:true,steps:['no voice_ready or stream on this entry','voice_unlisten the same sid on the same relay','voice_listen the same sid again through a new random entry'],expect:'the relay handle held in memory is kept for the whole call (B6 §6, F7): no node-table lookup, no blind per-node probing, no relay change, no mailbox fallback; three consecutive entries without voice_ready lose the handle (see state.json relay-handle-lost)'},
  {id:'cold-unlock',steps:['verify offer','system answer intent','host wait item and incomingCallBind','incomingCallUnlockRequest','same bound account/call/session/generation input becomes operable','send incomingCallUnlockShown once','PWA unlock','matching ack success','PWA resumes same intent','authorize','Prepare and signed accept','four ready','active'],event:{callId,eoa:low(callee),remainingMs:10000,phase:'load'},shown:{type:'incomingCallUnlockShown',callId},ack:{type:'ack',reqId:7,ok:true,result:{unlocked:true,eoa:low(callee)}},expect:'single shown and single accept; shown alone does not authorize'},
  {id:'input-already-shown',event:{callId,eoa:low(callee),remainingMs:10000,phase:'input'},expect:'no second incomingCallUnlockShown; wait for matching unlock ACK and resumed intent'},
  {id:'load-not-operable',event:{callId,eoa:low(callee),remainingMs:10000,phase:'load'},fault:'input control not operable or bound request changed',expect:'no incomingCallUnlockShown; no authorize'},
  {id:'invalid-awaiting-unlock',event:{callId,eoa:low(callee),remainingMs:10000,phase:'awaiting_unlock'},expect:'reject unknown external phase; no shown or authorize'},
  {id:'expired-unlock',event:{callId,eoa:low(callee),remainingMs:0,phase:'load'},expect:'expired; no shown, wait extension or authorize'},
  {id:'prepare-ack',ack:{type:'ack',reqId:8,ok:true,result:{channel:channels.ev}},expect:'reqId maps to bound call; no callId in ACK'},
  {id:'forget-ack',ack:{type:'ack',reqId:9,ok:true,result:{}},expect:'idempotent'},
  {id:'unlock-failure',ack:{type:'ack',reqId:7,ok:false,error:'needs_unlock'},expect:'no signing or uplink'},
  {id:'late-ack',steps:['cancel or account switch','old unlock success ACK'],expect:'no resume; forget own sid'},
  {id:'setup-timeout',deadlineMs:60000,expect:'local end; no active 25s timer'}]},
 'wire/offer-accept.json':{source:'§108, §128–130, §140–145, §157, §173; r7 P1\' (no pay in offer or accept)',offer,accept,negative:[
  {id:'offer-missing-proto',mutation:'delete offer.proto',expect:'silent_reject'},
  {id:'offer-proto-3',mutation:'offer.proto=3',expect:'silent_reject'},
  {id:'offer-old-caller-field',mutation:'offer.callerPgp="legacy"',expect:'silent_reject'},
  {id:'offer-tk',mutation:'offer.cv.tk="legacy"',expect:'silent_reject'},
  {id:'offer-wrong-type',mutation:'offer.type="voice_call_offer_v4"',expect:'silent_reject'},
  {id:'offer-bad-key-encoding',mutation:'offer.cv.key=hex(32 bytes)',expect:'silent_reject'},
  {id:'offer-bad-key-type',mutation:'offer.cv.key=42',expect:'silent_reject'},
  {id:'offer-bad-fpr',mutation:'offer.cv.tempPgpFpr=40 zeroes',expect:'silent_reject'},
  {id:'offer-auth-extra',mutation:'offer.cv.auth.tempPgpFpr=offer.cv.tempPgpFpr',expect:'silent_reject'},
  {id:'offer-stale',mutation:'now=offer.expiresAt+1',expect:'silent_reject'},
  {id:'offer-future',mutation:'now=offer.createdAt-300001',expect:'silent_reject'},
  {id:'offer-replay',mutation:'deliver same signed offer twice',expect:'single_ring'},
  {id:'accept-wrong-offer',mutation:'replace retained offer.sig with another signature',expect:'silent_reject'},
  ...['cv','cV','ev','eV'].map(r=>({id:`accept-has-${r}-pay`,mutation:`accept.${r}_pay = the ${r} listen pay object of wire/listen-pay.json (any well-formed pay)`,pay:payOf(r),expect:'silent_reject: accept closed set has no pay key'})),
  {id:'accept-canonical-with-paydigest-line',mutation:'accept.sig = callee signature over the pre-r7 canonical that has a payDigest line between chansDigest and createdAt',signedCanonical:oldCanonAccept.text,sig:oldCanonAccept.sig,recoveredUnderNewCanonical:oldCanonRecovered,expect:'silent_reject: under the nine-line canonical the recovered signer != callee'},
  {id:'envelope-signer-mismatch',mutation:'outer signed envelope from callee but offer.from is caller',expect:'silent_reject'},
  {id:'control-proto-absent',mutation:'delete ringing.proto',expect:'silent_reject'},
  {id:'control-proto-3',mutation:'reject.proto=3',expect:'silent_reject'},
  {id:'reject-reason-invalid',mutation:'reject.reason="other"',expect:'silent_reject'},
  {id:'oversize',mutation:'serialized UTF-8 bytes=16385',expect:'silent_reject'}]},
 'crypto/canonical.json':{source:'§79.3, §96.1, §108.3–108.7; r7: accept canonical has nine lines (no payDigest); pay sign text lives in wire/listen-pay.json',testOnlyAccounts:{caller:low(caller),callee:low(callee)},auth:authVectors,relayArmorSha256:Object.fromEntries(roles.map(r=>[r,sha(relayArmor[r])])),relayKeyIds:relayKeyId,offer:{canonical:offerText,canonicalUtf8Hex:Buffer.from(offerText).toString('hex'),canonicalSha256:sha(offerText),sig:offer.sig,recovered:verifyMessage(offerText,offer.sig).toLowerCase(),chansText:offerChansText,chansDigest:sha(offerChansText)},accept:{canonical:acceptText,canonicalUtf8Hex:Buffer.from(acceptText).toString('hex'),canonicalSha256:sha(acceptText),sig:accept.sig,recovered:verifyMessage(acceptText,accept.sig).toLowerCase(),offerSigSha256:sha(offer.sig),chansText:acceptChansText,chansDigest:sha(acceptChansText)},endFrame:{canonical:frameText,canonicalUtf8Hex:Buffer.from(frameText).toString('hex'),canonicalSha256:sha(frameText),sig:frameSig,recovered:verifyMessage(frameText,frameSig).toLowerCase()}},
 'crypto/negative.json':{source:'§79.3–79.5, §96.1, §108.7',cases:[
  {id:'auth-channel-swap',mutation:'use cv.auth at cV',expect:'reject'},
  {id:'auth-wrong-from',mutation:'set cv.auth.from to callee without resigning',expect:'reject'},
  {id:'auth-expired',mutation:'now=cv.auth.validUntil+1',expect:'reject'},
  {id:'auth-after-offer',mutation:'cv.auth.validUntil=offer.expiresAt+1',expect:'reject'},
  {id:'armor-tamper',mutation:'replace cv.tempPgpArmor with cV.tempPgpArmor',expect:'reject'},
  {id:'offer-key-tamper',mutation:'replace offer.cv.key with offer.cV.key',expect:'reject'},
  {id:'offer-to-tamper',mutation:'replace offer.to with caller address',expect:'reject'},
  {id:'offer-relayArmor-tamper',mutation:'replace offer.cv.relayArmor with offer.cV.relayArmor without re-signing',expect:'reject'},
  {id:'frame-replay',mutation:'deliver same authenticated seq=1 twice',expect:'second_discard'},
  {id:'frame-old-seq',mutation:'after accepted seq=2 deliver seq=1',expect:'discard'},
  {id:'frame-wrong-peer',mutation:'sign frame with callee while from remains caller',expect:'discard'},
  {id:'frame-wrong-session',mutation:'replace signed frame.sessionId with another call session',expect:'discard'},
  {id:'frame-wrong-direction',mutation:'replay signed control on opposite channel direction',expect:'discard'},
  {id:'frame-invalid-high-seq',mutation:'submit seq=999999 with invalid sig before valid seq=2',expect:'discard high seq; valid seq=2 remains acceptable'},
  {id:'at-past-inside-1ms',now:createdAt+2000+59999,at:createdAt+2000,expect:'accept'},
  {id:'at-past-boundary',now:createdAt+2000+60000,at:createdAt+2000,expect:'accept'},
  {id:'at-past-minus-1ms',now:createdAt+2000+60001,at:createdAt+2000,expect:'discard'},
  {id:'at-future-inside-1ms',now:createdAt+2000-4999,at:createdAt+2000,expect:'accept'},
  {id:'at-future-boundary',now:createdAt+2000-5000,at:createdAt+2000,expect:'accept'},
  {id:'at-future-plus-1ms',now:createdAt+2000-5001,at:createdAt+2000,expect:'discard'},
  {id:'reconnect-old-frame',now:createdAt+2000+60001,at:createdAt+2000,expect:'discard'},
  {id:'invalid-high-seq-does-not-advance',seq:999999,signature:'invalid',nextValidSeq:2,expect:'discard high; accept valid 2'}]},
 'ephemeral/pgp-cross-language.json':{source:'§94, §107.4, §119, §132',warning:fixture.warning,cases:fixture.keys.map(f=>({role:f.role,fingerprint:keys.get(f.role).fingerprint,publicKey:f.publicKey,privateKey:f.privateKey,armor:f.armor,plaintext:f.plaintext,expect:'decrypt_ok'})),negative:[{id:'wrong-sid-key',mutation:'decrypt cv armor using cV key',expect:'decrypt_failed'},{id:'bad-armor',mutation:'truncate encrypted armor',expect:'decrypt_failed'},{id:'forgotten',mutation:'forget cv then TempSig/DecryptInner',expect:'unknown_sid'}]},
 'ephemeral/api.json':{source:'§83, §119, §123, §132',cases:[
  {id:'prepare-caller',op:'Prepare',input:{role:'caller',sid:channels.cv.sid,needPgp:true},expect:'ok, channel, unique temp and PGP'},
  {id:'prepare-callee',op:'Prepare',input:{role:'callee',sid:channels.ev.sid,needPgp:true},expect:'ok, channel, unique temp and PGP'},
  {id:'duplicate-prepare',op:'Prepare',input:{role:'caller',sid:channels.cv.sid,needPgp:true},expect:'bad_request; original key retained'},
  {id:'concurrent-prepare-same-sid',op:'Prepare',input:{role:'caller',sid:channels.cv.sid,needPgp:true},expect:'exactly one ok, one bad_request; no key replacement'},
  {id:'forget-twice',op:'Forget',input:{sid:channels.cv.sid},expect:'ok both calls'},
  {id:'temp-sig-after-forget',op:'TempSig',input:{sid:channels.cv.sid,text:'test'},expect:'unknown_sid'},
  {id:'decrypt-after-forget',op:'DecryptInner',input:{sid:channels.cv.sid,armor:'test'},expect:'unknown_sid'},
  {id:'need-pgp-failed',op:'Prepare',input:{role:'caller',sid:channels.cV.sid,needPgp:true},fault:'PGP unavailable',expect:'keygen_failed; no partial entry'},
  {id:'late-result',op:'Prepare',input:{role:'caller',sid:channels.cV.sid,needPgp:true},fault:'response after 10s timeout and one retry',expect:'late key forgotten; no call resurrected'},
  {id:'restart',op:'TempSig',input:{sid:channels.ev.sid,text:'test'},fault:'process restarted',expect:'unknown_sid'},
  {id:'account-switch',op:'DecryptInner',input:{sid:channels.ev.sid,armor:'test'},fault:'account switched',expect:'unknown_sid'}]},
 'hello/capability.json':makeHelloVectors(),
 'lifecycle/cvc2-header.json':{source:'voice rule §2.3; §126 and §129.2 behavioral rules; r3 64-position receive window',scope:'Existing 24-byte decrypted CVC2 media header only. §126 proposed extra leading 4 bytes is unresolved; this vector does not assert a second field.',layout:'ver u8, kind u8, role u8, flags u8, seq u32 BE, captureMs u64 BE, frameId u32 BE, fragIdx u16 BE, fragCnt u16 BE',replayWindow:{positions:64,per:'receive channel and sending direction',inclusive:'H-63 <= seq <= H',cases:[
  {id:'inside-minus-one',accepted:[0,163],candidate:101,distance:62,expect:'accept unseen; H remains 163'},
  {id:'inside-edge',accepted:[0,163],candidate:100,distance:63,expect:'accept unseen; H remains 163'},
  {id:'outside-plus-one',accepted:[0,163],candidate:99,distance:64,expect:'discard; H remains 163'},
  {id:'outside-next',accepted:[0,163],candidate:98,distance:65,expect:'discard; H remains 163'},
  {id:'duplicate-edge',accepted:[0,163,100],candidate:100,distance:63,expect:'discard duplicate'},
  {id:'advance-evicts-edge',accepted:[0,163,100,164],candidate:100,distance:64,expect:'discard evicted old seq'},
  {id:'near-wrap-last-valid',accepted:[0,4294967293],candidate:4294967294,expect:'accept; H becomes 4294967294; sender ends before next'},
  {id:'near-wrap-forbidden',accepted:[0,4294967294],candidate:4294967295,expect:'discard reserved seq; H remains 4294967294'},
  {id:'near-wrap-old-zero',accepted:[0,4294967294],candidate:0,expect:'discard old seq; no modular wrap'},
  {id:'invalid-high-no-advance',accepted:[0,163],candidate:300,fault:'authentication or control body invalid',thenCandidate:100,expect:'discard invalid high without advancing H; accept unseen 100'}]},cases:[
  {seq:0,headerHex:mediaHeader(0),expect:'first media frame accepted'},
  {seq:2,headerHex:mediaHeader(2),expect:'out-of-order nonduplicate accepted'},
  {seq:2,headerHex:mediaHeader(2),expect:'duplicate discarded'},
  {seq:1,headerHex:mediaHeader(1),expect:'late nonduplicate accepted within fixed buffer window'},
  {seq:4294967295,headerHex:mediaHeader(4294967295),expect:'reject: sender must end before this seq'}]},
 'lifecycle/state.json':{source:'§40–43, §79, §103–107, §110, §116, §126, voice rule §7, owner 2026-12-02; r7 B6 §3, §6 (F7), §13, protocol §5A (F7, preconnect cancel)',cases:[
  {id:'offer-to-ringing',steps:['verify signed offer','check expiry and replay key','record durable replay key','ring once'],expect:'ringing'},
  {id:'no-offer-lockscreen',steps:['answer tapped','wait at most 10s for verified offer','none arrives'],expect:'local end; no false connected'},
  {id:'answer-locked',steps:['verify offer','answer tapped while uiUnlocked=false','host wait item + incomingCallBind','PWA unlock','success ACK','resume answer intent','authorize','Prepare and sign accept','four ready'],expect:'no premature uplink'},
  {id:'callback-before-channels',steps:['verified offer (format and relay public-key check pass)','callee opens ev/eV listens with its own pay and waits for both voice_ready','callee signs accept (no pay) and sends callback via chat route','caller verifies accept (format and relay public-key check pass on both relayArmor)','caller opens cv/cV listens, waits for both voice_ready, sends first ready to the relay announced in accept','callee sends its own ready only after a verified caller ready','four ready verified'],expect:'connected after channel readiness; the relay handle is the announced one, no blind probing'},
  {id:'authenticated-hangup',steps:['active','receive CVC2 control voice_end_v1','verify EIP-191 peer, call/session, seq, at','end local and remote system call','forget owned keys'],expect:'immediate peer end'},
  {id:'f7-peer-end-after-active',steps:['active','receive on the main mailbox a plaintext nine-key voice_end_v1 (type, proto 4, callId, sessionId, from, to, createdAt, expiresAt, timestamp) whose outer signer is the peer of this call, callId and sessionId equal this call, to is the local account and the time window holds'],expect:'accept: end the call and forget own keys (F7, B6 §6; the end reason follows each platform existing mapping, no new reason code); this is not authenticated_peer_end'},
   {id:'chat-end-after-active-fails-a-condition',steps:['active','receive a chat-route voice_end_v1 that breaks one of the four F7 conditions (signer is not the call peer, or callId/sessionId differ, or to is not local, or outside the time window) or closed-set/proto check'],expect:'silent discard; remain active'},
   {id:'chat-ringing-reject-timeout-after-active',steps:['active','receive a chat-route ringing, reject or timeout control for the same call'],expect:'reject (not_preconnect); remain active; only voice_end_v1 under the four F7 conditions is accepted after active'},
  {id:'multi-channel-duplicate-end',steps:['active','caller sends to ev and optionally eV','callee receives valid end on ev','receive same intent on eV'],expect:'end and cleanup exactly once'},
  {id:'unauthenticated-hangup',steps:['active','receive bad sig or wrong peer/seq/at control'],expect:'silent discard; remain active'},
  {id:'connection-loss',steps:['active','8s without peer frames: relisten the same sid on the same relay handle via a new random entry (voice_unlisten first, F1; no node-table lookup, no relay change)','1/2/4/8s backoff','25s no peer frame and no accepted local uplink'],expect:'end connection_lost and forget'},
   {id:'relay-handle-lost',steps:['active','the same relay handle fails on three consecutive entries without voice_ready, or the handle is missing from memory','end locally as connection_lost and forget own keys','send one plaintext nine-key voice_end_v1 (proto 4) to the peer main mailbox, best effort, once, not blocking the local end'],expect:'F7 sender behaviour (B6 §6); no new type, field, reason code, text or screen; while voice_ready still arrives after active this is not counted as a failure'},
  {id:'late-hangup',steps:['local ended and keys forgotten','old authenticated hangup arrives'],expect:'no resurrection; no duplicate echo'},
  {id:'reject',steps:['ringing','decline','send authenticated preconnect reject if verified temp key','end CallKit/Telecom','forget own keys'],expect:'no live RINGING'},
  {id:'cancel-before-accept',steps:['offer sent','callee temp PGP unavailable','caller cancels locally','forget own sid'],expect:'no temp-PGP-protected end sent; send one plaintext nine-key voice_end_v1 (proto 4, outer user-PGP envelope, NoPush) to callee per protocol §5A'},
  {id:'setup-timeout',steps:['offer sent','60s elapsed before accept or ready','end locally','late accept arrives'],expect:'no resurrection; active 25s rule not used'},
  {id:'process-restart',steps:['active','process restart'],expect:'no private key recovery; stale call cannot reconnect'}],mediaSeq:[
  {seq:0,expect:'accept first media frame'},
  {seq:2,expect:'accept out of order after 0; no retransmission request for 1'},
  {seq:2,expect:'discard duplicate'},
  {seq:1,expect:'accept late nonduplicate within fixed buffer window'},
  {seq:4294967295,expect:'sender ends before this seq; no wraparound'}],controlSeq:[
  {seq:1,expect:'accept first authenticated control'},
  {seq:1,expect:'discard duplicate'},
  {seq:2,expect:'accept'},
  {seq:1,expect:'discard rollback'}]}
};
for (const [name,value] of Object.entries(output)) {
  const target=path.join(root,'vectors',name), body=JSON.stringify(value,null,2)+'\n';
  if(check){if(!fs.existsSync(target)||fs.readFileSync(target,'utf8')!==body)throw new Error(`Mismatch ${name}`);}
  else {fs.mkdirSync(path.dirname(target),{recursive:true});fs.writeFileSync(target,body);}
}
const entries=Object.keys(output).sort().map(name=>`${sha(fs.readFileSync(path.join(root,'vectors',name)))}  vectors/${name}`);
entries.push(`${sha(fs.readFileSync(path.join(root,'fixtures/test-only-pgp.json')))}  fixtures/test-only-pgp.json`);
entries.push(`${sha(fs.readFileSync(path.join(root,'fixtures/native-accept-inner.json')))}  fixtures/native-accept-inner.json`);
entries.push(`${sha(fs.readFileSync(path.join(root,'fixtures/test-only-relay-pgp.json')))}  fixtures/test-only-relay-pgp.json`);
entries.push(`${sha(fs.readFileSync(path.join(root,'generate.mjs')))}  generate.mjs`);
entries.push(`${sha(fs.readFileSync(path.join(root,'media-vectors.mjs')))}  media-vectors.mjs`);
entries.push(`${sha(fs.readFileSync(path.join(root,'media-codec-vectors.mjs')))}  media-codec-vectors.mjs`);
if (fs.existsSync(path.join(root,'vectors/relay/si-interop-result.json'))) entries.push(`${sha(fs.readFileSync(path.join(root,'vectors/relay/si-interop-result.json')))}  vectors/relay/si-interop-result.json`);
if (fs.existsSync(path.join(root,'si-interop.cjs'))) entries.push(`${sha(fs.readFileSync(path.join(root,'si-interop.cjs')))}  si-interop.cjs`);
entries.push(`${sha(fs.readFileSync(path.join(root,'CONTRACT-V4.md')))}  CONTRACT-V4.md`);
const sums=entries.join('\n')+'\n', sumsPath=path.join(root,'SHA256SUMS');
if(check){if(fs.readFileSync(sumsPath,'utf8')!==sums)throw new Error('SHA256SUMS mismatch');}
else fs.writeFileSync(sumsPath,sums);
console.log(`${check?'verified':'generated'} ${Object.keys(output).length} vectors; SHA256SUMS ${sha(sums)}`);
