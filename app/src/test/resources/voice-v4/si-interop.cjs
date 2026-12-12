#!/usr/bin/env node
// Isolated execution of the original SI TypeScript functions. No network sockets.
const fs=require('node:fs');
const path=require('node:path');
const vm=require('node:vm');
const crypto=require('node:crypto');
const {execFileSync}=require('node:child_process');
const {EventEmitter}=require('node:events');
const {createRequire}=require('node:module');
const siRoot=path.resolve(__dirname,'../../../CoNET-SI');
const sourcePath=path.join(siRoot,'src/util/voiceForward.ts');
const readGitHead=repoDir=>{
  const real=fs.realpathSync(repoDir);
  const dotGit=path.join(real,'.git');
  let gitDir=dotGit;
  if(fs.existsSync(dotGit)&&fs.statSync(dotGit).isFile()){
    const m=fs.readFileSync(dotGit,'utf8').match(/^gitdir:\s*(.+)\s*$/m);
    if(m)gitDir=path.resolve(real,m[1].trim());
  }
  if(fs.existsSync(path.join(gitDir,'HEAD'))){
    const head=fs.readFileSync(path.join(gitDir,'HEAD'),'utf8').trim();
    if(/^[0-9a-f]{40}$/i.test(head))return head.toLowerCase();
    const refMatch=head.match(/^ref:\s*(.+)$/);
    if(refMatch){
      const ref=refMatch[1].trim(),loose=path.join(gitDir,ref);
      if(fs.existsSync(loose)){
        const sha=fs.readFileSync(loose,'utf8').trim().toLowerCase();
        if(/^[0-9a-f]{40}$/.test(sha))return sha;
      }
      const packed=path.join(gitDir,'packed-refs');
      if(fs.existsSync(packed)){
        for(const line of fs.readFileSync(packed,'utf8').split(/\r?\n/)){
          if(!line||line.startsWith('#')||line.startsWith('^'))continue;
          const parts=line.trim().split(/\s+/);
          if(parts[1]===ref&&/^[0-9a-f]{40}$/i.test(parts[0]))return parts[0].toLowerCase();
        }
      }
    }
  }
  const out=execFileSync('git',['-C',real,'rev-parse','HEAD'],{encoding:'utf8'}).trim().toLowerCase();
  if(!/^[0-9a-f]{40}$/.test(out))throw Error(`invalid CoNET-SI HEAD: ${out}`);
  return out;
};
const siCommit=readGitHead(siRoot);
const siRequire=createRequire(path.join(siRoot,'package.json'));
const ts=siRequire('typescript');
const {Wallet}=siRequire('ethers');
const sourceBuf=fs.readFileSync(sourcePath);
const source=sourceBuf.toString('utf8');
const sourceSha256=crypto.createHash('sha256').update(sourceBuf).digest('hex');
const fixedNow=1796256002000;
// Clock used by SI's Date.now(). Starts at fixedNow; the P13 section moves it to the vector reconnect time.
let clockMs=fixedNow;
const js=ts.transpileModule(source,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2022,esModuleInterop:true}}).outputText;
const siExports={};
const requireForSource=(name)=>{
  if(name==='./logger')return {logger:()=>{}};
  if(name==='./htmlResponse')return {distorySocket:()=>{},response200Html:(sock,data)=>{sock.responses.push(JSON.parse(data));}};
  if(name==='./util')return {isLivenessListenSocketStale:()=>false};
  return siRequire(name);
};
vm.runInNewContext(js,{exports:siExports,require:requireForSource,Buffer,Uint8Array,Date:class extends Date {static now(){return clockMs}},setTimeout:()=>1,clearTimeout:()=>{},console},{filename:sourcePath});
class MemorySocket extends EventEmitter {
  constructor(){super();this.writes=[];this.responses=[];this.destroyed=false;}
  write(s){this.writes.push(s);return true;}
  setTimeout(){}
  destroy(){this.destroyed=true;this.emit('close');return this;}
}
const fixture=JSON.parse(fs.readFileSync(path.join(__dirname,'vectors/wire/offer-accept.json')));
const listenVec=JSON.parse(fs.readFileSync(path.join(__dirname,'vectors/wire/listen-pay.json')));
const media=JSON.parse(fs.readFileSync(path.join(__dirname,'vectors/lifecycle/cvc2-bytes.json')));
const roles=['cv','cV','ev','eV'];
const cases=[];
const listeners={};
(async()=>{
  const nodeWallet=new Wallet('0x'+'77'.repeat(32));
  for(let i=0;i<roles.length;i++){
    const role=roles[i],ch=fixture.offer[role]||fixture.accept[role];
    // r7 (P1'): every listener signs its own pay; the command, relay key ID and clock come from vectors/wire/listen-pay.json, nothing is taken from accept.
    const lv=listenVec.listen[role],relayKeyId=lv.relayKeyId,command=lv.command;
    if(lv.nowMs!==fixedNow||command.pay.payer!==(role==='cv'||role==='cV'?fixture.offer.from:fixture.accept.from))throw Error(`${role} listen vector clock or payer`);
    const verified=siExports.verifyVoiceListenV3(command,relayKeyId);
    if(!verified.ok)throw Error(`${role} listen: ${verified.error}`);
    const listen=new MemorySocket();await siExports.handleVoiceListen(listen,command,nodeWallet,relayKeyId);listeners[role]=listen;
    const readyLine=listen.writes.join('').match(/data: (\{[^\r]+\})\r\n\r\n/);
    if(!readyLine)throw Error(`${role} ready missing`);
    const ready=JSON.parse(readyLine[1]);
    if(ready.type!=='voice_ready'||ready.ok!==true||ready.listen!==3||ready.v!==2||ready.sessionId!==ch.sid)throw Error(`${role} ready mismatch`);
    const vector=media.cases.find(x=>x.channel===role);
    const literal=Buffer.from(vector.literalHex,'hex');
    if(!siExports.isVoiceChunk(literal))throw Error('chunk detector');
    const post=new MemorySocket();siExports.handleVoiceChunk(post,literal);
    if(post.responses.at(-1)?.ok!==true)throw Error(`${role} POST ${JSON.stringify(post.responses)}`);
    const frames=listen.writes.join('').match(/data: (\{[^\r]+\})\r\n\r\n/g)||[];
    const last=JSON.parse(frames.at(-1).slice(6));
    if(last.t!=='c'||!Buffer.from(last.d,'base64').equals(Buffer.from(vector.blobHex,'hex')))throw Error(`${role} SSE differs`);
    cases.push({role,listen:'ok',post:'ok',sseBlobExact:true,blobBytes:vector.blobBytes});
  }
  for(const id of ['bucket-256','bucket-512','maximum-8960']){
    const vector=media.cases.find(x=>x.id===id), listen=listeners.ev, post=new MemorySocket();
    siExports.handleVoiceChunk(post,Buffer.from(vector.literalHex,'hex'));
    const frames=listen.writes.join('').match(/data: (\{[^\r]+\})\r\n\r\n/g)||[];
    const last=JSON.parse(frames.at(-1).slice(6));
    if(post.responses.at(-1)?.ok!==true||last.t!=='c'||!Buffer.from(last.d,'base64').equals(Buffer.from(vector.blobHex,'hex')))throw Error(id+' forward mismatch');
    cases.push({role:'ev',vector:id,post:'ok',sseBlobExact:true,blobBytes:vector.blobBytes});
  }
  const base=media.cases[0],ch=fixture.accept.ev;
  const old=Buffer.from(base.literalHex,'hex');
  const oldMac=crypto.createHmac('sha256',Buffer.from(ch.wk,'base64')).update(old.subarray(36)).digest().subarray(0,16);oldMac.copy(old,20);
  const badMac=new MemorySocket();siExports.handleVoiceChunk(badMac,old);
  if(badMac.responses.at(-1)?.error!=='voice_chunk_auth')throw Error('old MAC accepted');
  const wrong=Buffer.from(base.literalHex,'hex');wrong[4]=0xff;
  const badSid=new MemorySocket();siExports.handleVoiceChunk(badSid,wrong);
  if(badSid.responses.at(-1)?.error!=='target_voice_session_not_found')throw Error('wrong sid accepted');
  // P13 (B6 section 6; vectors/wire/listen-pay.json longCallRelisten and negative): the SI clock moves to the vector reconnect time.
  clockMs=listenVec.longCallRelisten.reconnectNowMs;
  const p13={clockMs,clockNote:'SI Date.now() is the vector reconnectNowMs for this section only; the vector timestamp is outside the 600 s skew of fixedNow',originalNotAfter:listenVec.longCallRelisten.originalNotAfter,resignedNotAfter:listenVec.longCallRelisten.resignedNotAfter,cases:[]};
  const readyOf=s=>{const m=s.writes.join('').match(/data: (\{[^\r]+\})\r\n\r\n/);return m?JSON.parse(m[1]):null;};
  const tryListen=async(command,relayKeyId)=>{
    const s=new MemorySocket();
    await siExports.handleVoiceListen(s,command,nodeWallet,relayKeyId);
    if(s.responses.length)return {outcome:String(s.responses.at(-1).error||'refused_without_error')};
    const ready=readyOf(s);
    if(ready&&ready.type==='voice_ready'&&ready.ok===true&&ready.listen===3&&ready.v===2&&ready.sessionId===command.sessionId)return {outcome:'accepted'};
    return {outcome:'no_ready'};
  };
  const pushCase=c=>p13.cases.push({...c,match:c.actual===c.expect});
  const negativeCmd=id=>{const n=listenVec.negative.find(x=>x.id===id);if(!n)throw Error(`missing vector ${id}`);return n.command;};
  const relayOf=role=>listenVec.listen[role].relayKeyId;
  // control: the pre-P13 pay (notAfter = original offer expiry) must still be refused at reconnect time.
  pushCase({id:'control-pre-P13-original-pay',role:'cv',expect:'voice_pay_expired',actual:(await tryListen(negativeCmd('relisten-without-resign-after-15min'),relayOf('cv'))).outcome});
  // (a) same temp and sessionId: voice_unlisten first, then listen with the re-signed pay.
  for(const role of roles){
    const cmd=listenVec.longCallRelisten.positive[role].command;
    const u=new MemorySocket();
    siExports.handleVoiceUnlisten(u,{sessionId:cmd.sessionId});
    const unlisten=u.responses.at(-1)?.ok===true?'ok':'not_ok';
    const r=await tryListen(cmd,relayOf(role));
    pushCase({id:'a-relisten-after-unlisten',role,sessionId:cmd.sessionId,temp:cmd.temp,unlisten,expect:'accepted',actual:r.outcome,notAfter:cmd.pay.notAfter,notAfterAfterOfferExpiry:cmd.pay.notAfter*1000>fixture.offer.expiresAt,notAfterWithin48h:cmd.pay.notAfter*1000<=clockMs+48*3600*1000});
  }
  // (c) same temp, pay still inside its window, another sessionId: must be refused as voice_temp_reused.
  // Order dependency: must run after (a) updates tempWallets[temp].notAfter beyond clockMs; before (a), expired pre-P13 entries are swept/ignored.
  {
    const pos=listenVec.longCallRelisten.positive.cv.command;
    const tempCv=new Wallet('0x'+'3'.repeat(64)); // generate.mjs test seed for role index 0 (cv); checked against the vector temp below
    const derived=tempCv.address.toLowerCase()===pos.temp;
    const sidY='ee'.repeat(16);
    let actual='temp_key_not_derived';
    if(derived){
      const tempSig=await tempCv.signMessage(siExports.voiceListenText(sidY,pos.wk,relayOf('cv'),pos.timestamp));
      actual=(await tryListen({...pos,sessionId:sidY,tempSig},relayOf('cv'))).outcome;
    }
    pushCase({id:'c-same-temp-other-session',role:'cv',sessionId:sidY,registeredSessionId:pos.sessionId,temp:pos.temp,expect:'voice_temp_reused',actual,tempKeyDerivedMatchesVector:derived,payReused:'vector pay (the pay text does not bind sessionId)'});
  }
  // (b) notAfter beyond now + 48 h: must be refused as voice_pay_expired.
  {
    const cmd=negativeCmd('relisten-notAfter-over-48h');
    pushCase({id:'b-notAfter-over-48h',role:'cv',sessionId:cmd.sessionId,expect:'voice_pay_expired',actual:(await tryListen(cmd,relayOf('cv'))).outcome,notAfter:cmd.pay.notAfter,limitSec:Math.floor(clockMs/1000)+172800});
  }
  // extra boundary: notAfter exactly now + 48 h is inside the limit (vector boundary48h).
  {
    const cmd=listenVec.longCallRelisten.boundary48h.command;
    const u=new MemorySocket();
    siExports.handleVoiceUnlisten(u,{sessionId:cmd.sessionId});
    pushCase({id:'boundary-notAfter-exactly-48h',role:'cv',sessionId:cmd.sessionId,expect:'accepted',actual:(await tryListen(cmd,relayOf('cv'))).outcome,notAfter:cmd.pay.notAfter});
  }
  // negative: same temp, same sessionId, re-listen without calling voice_unlisten first -> expected session_conflict.
  // Order note: runs while cv sessionId is active from the prior accepted listen; verifyVoiceListenV3 passes first, then handleVoiceListen rejects active sessionId.
  {
    const cmd=listenVec.longCallRelisten.positive.cv.command;
    const r=await tryListen(cmd,relayOf('cv'));
    pushCase({id:'relisten-without-unlisten-session-conflict',role:'cv',sessionId:cmd.sessionId,temp:cmd.temp,unlistenSkipped:true,expect:'session_conflict',actual:r.outcome,notAfter:cmd.pay.notAfter});
  }
  const result={source:'original CoNET-SI/src/util/voiceForward.ts transpiled in memory',siCommit,sourceSha256,payBy:'each listener signs its own pay (r7 P1\u2032, vectors/wire/listen-pay.json); accept carries no pay',isolation:'vm with memory Socket, no network and no SI file mutation',cases,p13,oldMac:'voice_chunk_auth',wrongSid:'target_voice_session_not_found',scope:'original verifyVoiceListenV3, handleVoiceListen, handleVoiceUnlisten, isVoiceChunk, handleVoiceChunk; P13 section runs the same SI functions at the vector reconnect clock; transport HTTP/PGP and live deployed binary not tested'};
  const dest=path.join(__dirname,'vectors/relay/si-interop-result.json');fs.mkdirSync(path.dirname(dest),{recursive:true});fs.writeFileSync(dest,JSON.stringify(result,null,2)+'\n');
  console.log(`SI original functions: 4 listen, ${cases.length} POST/SSE exact; old MAC and wrong sid rejected`);
  const p13Match=p13.cases.filter(c=>c.match).length;
  console.log(`P13 section (clock ${clockMs}): ${p13Match}/${p13.cases.length} cases match expectation`);
  if(p13Match!==p13.cases.length)process.exitCode=1;
})().catch(e=>{console.error(e);process.exitCode=1});
