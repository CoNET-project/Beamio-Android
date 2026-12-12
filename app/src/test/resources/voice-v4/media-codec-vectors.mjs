// Deterministic inner media-codec fixtures (0.53.84). Consumed by generate.mjs.
// CVC2 outer / SI opaque forwarding are out of scope; see media-vectors.mjs for lifecycle CVC2.
import crypto from 'node:crypto';

const u16le = (n) => { const b = Buffer.alloc(2); b.writeUInt16LE(n, 0); return b; };
const u32le = (n) => { const b = Buffer.alloc(4); b.writeUInt32LE(n >>> 0, 0); return b; };
const u64le = (n) => { const b = Buffer.alloc(8); b.writeBigUInt64LE(BigInt(n), 0); return b; };

/**
 * xorshift32 (Marsaglia 2003, triple 13/17/5).
 * All ops uint32-truncated; right shift is logical (`>>>`).
 * Update state, then return new state (u ∈ [1, 4294967295]).
 */
export function xorshift32(state) {
  let x = state >>> 0;
  x = (x ^ ((x << 13) >>> 0)) >>> 0;
  x = (x ^ (x >>> 17)) >>> 0;
  x = (x ^ ((x << 5) >>> 0)) >>> 0;
  return x >>> 0;
}

/** Map uint32 → float64 in (-1, +1): r = float64(u)/2147483648.0 − 1.0 */
function noiseUnit(u) {
  return u / 2147483648.0 - 1.0;
}

/**
 * Quantize float64 sample → int16 LE sample value.
 * Order: clamp [-1,1] → ×32767 → round half away from zero → clamp int16.
 */
export function quantizePcmS16(x) {
  const y = Math.min(1.0, Math.max(-1.0, x));
  const s = y * 32767.0;
  const q = s >= 0.0 ? Math.floor(s + 0.5) : -Math.floor(-s + 0.5);
  return Math.max(-32768, Math.min(32767, q));
}

/**
 * Deterministic 48 kHz mono PCM for opus-boundary (c9).
 * Segments (seconds): [0,20) AM noise (4 Hz sine envelope × xorshift noise);
 * [20,30) silence (RNG not advanced); [30,40) linear chirp 100 Hz→8 kHz;
 * [40,60) white noise at −1 dBFS (xorshift × 10^(−1/20)).
 * Seed 20261210 (0 if passed → 0x6D2B79F5). Only noise segments advance RNG.
 */
export function synthesizeOpusBoundaryPcmS16le({
  seed = 20261210,
  sampleRateHz = 48000,
  durationSeconds = 60,
  firstN = null,
} = {}) {
  const total = sampleRateHz * durationSeconds;
  const n = firstN == null ? total : Math.min(firstN, total);
  const out = Buffer.alloc(n * 2);
  let state = (seed >>> 0) === 0 ? 0x6d2b79f5 : seed >>> 0;
  const ampM1 = Math.pow(10, -1 / 20);
  const twoPi = 2.0 * Math.PI;
  for (let i = 0; i < n; i++) {
    const t = i / sampleRateHz;
    let sample = 0;
    if (i < 20 * sampleRateHz) {
      state = xorshift32(state);
      const noise = noiseUnit(state);
      const env = 0.5 + 0.5 * Math.sin(twoPi * 4 * t);
      sample = noise * env;
    } else if (i < 30 * sampleRateHz) {
      sample = 0;
    } else if (i < 40 * sampleRateHz) {
      const u = (t - 30.0) / 10.0;
      const f0 = 100.0;
      const f1 = 8000.0;
      const T = 10.0;
      const phase = twoPi * T * (f0 * u + 0.5 * (f1 - f0) * u * u);
      const phaseMod = phase - twoPi * Math.floor(phase / twoPi);
      sample = Math.sin(phaseMod);
    } else {
      state = xorshift32(state);
      sample = noiseUnit(state) * ampM1;
    }
    out.writeInt16LE(quantizePcmS16(sample), i * 2);
  }
  return out;
}

export function makeOpusBoundaryVector() {
  const seed = 20261210;
  const sampleRateHz = 48000;
  const first960 = synthesizeOpusBoundaryPcmS16le({ seed, sampleRateHz, firstN: 960 });
  const first960SamplesSha256 = crypto.createHash('sha256').update(first960).digest('hex');
  if (first960SamplesSha256 !== '96e4bfe323da7f8280ce986288e62fa4fe455421162b5842ee3a77c8aa4b56c0') {
    throw new Error(
      `opus-boundary first960SamplesSha256 mismatch: got ${first960SamplesSha256}, expected 96e4bfe3…`,
    );
  }
  return {
    source: 'CONTRACT-V4 §3A.1; Peter 题 A「四项一起批准」、题 B「三端都用 libopus」; c9',
    input: {
      sampleRateHz,
      channels: 1,
      sampleFormat: 'pcm_s16le',
      durationSeconds: 60,
      totalSamples: sampleRateHz * 60,
      seed,
      seedHex: '0x01352BBA',
      seedZeroFallback: '0x6D2B79F5',
      rng: 'xorshift32',
      rngTriple: [13, 17, 5],
      rngAdvance: 'only_noise_segments',
      rngNotes:
        'uint32 truncate; logical right shift; advance once per sample only in noise segments; seed==0 → 0x6D2B79F5',
      unitMap: 'float64(u)/2147483648.0 - 1.0',
      quantization: {
        order: [
          'clamp_float64_to_[-1,1]',
          'multiply_32767.0',
          'round_half_away_from_zero',
          'clamp_int16',
        ],
        formula:
          'y=min(1,max(-1,sample_f64)); s=y*32767.0; q=(s>=0)?floor(s+0.5):-floor(-s+0.5); i16=clamp(q,-32768,32767)',
        byteOrder: 'int16_LE',
      },
      amplitudeFullScale: 32767,
      segments: [
        {
          id: 'am_noise',
          startSec: 0,
          endSec: 20,
          kind: 'am_noise',
          envelopeHz: 4,
          envelope: '0.5+0.5*sin(2*pi*4*t)',
          carrier: 'xorshift32_unit_noise',
          rngAdvance: true,
        },
        {
          id: 'silence',
          startSec: 20,
          endSec: 30,
          kind: 'silence',
          rngAdvance: false,
        },
        {
          id: 'chirp',
          startSec: 30,
          endSec: 40,
          kind: 'sine_chirp',
          f0Hz: 100,
          f1Hz: 8000,
          T: 10,
          phaseIntegral:
            'phase = 2.0*PI*T*(f0*u + 0.5*(f1-f0)*u*u) with u=(t-30)/10; phaseMod = phase - 2*PI*floor(phase/(2*PI)); sin(phaseMod)',
          rngAdvance: false,
        },
        {
          id: 'white_m1dbfs',
          startSec: 40,
          endSec: 60,
          kind: 'white_noise',
          levelDbfs: -1,
          scale: '10**(-1/20)',
          carrier: 'xorshift32_unit_noise',
          rngAdvance: true,
        },
      ],
      first960SamplesSha256,
    },
    encode: {
      codec: 'opus',
      library: 'libopus',
      libraryVersion: '1.6.1',
      application: 'Voip',
      sampleRateHz,
      channels: 1,
      bitrateBps: 24000,
      frameMs: 60,
      samplesPerPacket: 2880,
      cbr: true,
      vbr: false,
      maxDataBytes: 200,
      inBandFec: true,
      packetLossPerc: 10,
      dtx: false,
      complexity: 5,
      snrDelayCompensation: 'OPUS_GET_LOOKAHEAD',
    },
    expect: {
      packetCount: 1000,
      maxPacketBytes: 200,
      cbrPacketBytes: 180,
      cbrPacketBytesByBitrate: { '16000': 120, '20000': 150, '24000': 180 },
      samplesPerPacket: 2880,
      allPacketsEqualBytes: 180,
      dtx: false,
      packetLossPattern: 'drop when packetIndex % 10 == 9',
      crossDecode: {
        arithmetic: 'fixed_point',
        paths: ['normal', 'fec_decode_fec1_on_next', 'plc_null_data'],
        layer64: {
          platforms: ['ios_arm64', 'android_arm64_v8a', 'x86_64'],
          maxAbsDiffLsb: 0,
          stopCondition: true,
        },
        layer32VsRef32: {
          platforms: ['wasm32', 'android_armeabi_v7a'],
          refDecoder: 'opus-ref32',
          refPatchPath: 'qa-tools/opus-ref32/fast-int64-0.patch',
          refPatchSha256:
            'f7322c2cd05e6c7b0dda31c87ee28226a0cbfc03e7e381986ab986b7f138416a',
          maxAbsDiffLsb: 0,
        },
        crossLayer: {
          maxAbsDiffLsb: 102,
          nonSilenceErrorEnergyRatioMax: 2e-7,
          coveredModes: ['SILK_WB', 'SILK_MB', 'Hybrid'],
          encodeProfile: {
            application: 'Voip',
            frameMs: 60,
            cbrBitrateBps: [16000, 20000, 24000],
          },
          retestWhen: ['encode_profile_change', 'SILK_NB', 'CELT_only'],
          stopCondition: false,
        },
        wordSizeCause: {
          macro: 'OPUS_FAST_INT64',
          header: 'celt/arch.h',
          lp64: 1,
          ilp32: 0,
          shipping: 'do_not_patch_upstream_keep_simd',
          refDecoderName: 'opus-ref32',
          refPatchPath: 'qa-tools/opus-ref32/fast-int64-0.patch',
          refPatchSha256:
            'f7322c2cd05e6c7b0dda31c87ee28226a0cbfc03e7e381986ab986b7f138416a',
        },
        encodedBytesCrossPlatformIdentical: false,
      },
      snr: 'record_only_not_a_pass_gate',
      note: 'DTX off: silence packets also 180 bytes at 24 kbps / 60 ms CBR; smoke criteria: CONTRACT §3A.7 word-size layered crossDecode',
    },
    platforms: {
      web: 'libopus_wasm',
      ios: 'libopus_native_or_binding',
      android: 'libopus_native_or_binding',
    },
  };
}

/** Build a valid BOPU packet (little-endian). frames: Buffer[] */
export function buildBopu({
  version = 1,
  flags = 0,
  frameMs = 60,
  sampleRate = 48000,
  frames = [Buffer.from([0x01, 0x02, 0x03])],
} = {}) {
  const head = Buffer.alloc(12);
  Buffer.from('BOPU').copy(head, 0);
  head[4] = version;
  head[5] = flags;
  head[6] = frameMs;
  head[7] = frames.length;
  head.writeUInt32LE(sampleRate >>> 0, 8);
  const parts = [head];
  for (const f of frames) {
    parts.push(u16le(f.length), f);
  }
  return Buffer.concat(parts);
}

/**
 * Validate BOPU container layer (§3A.1): pktLen 1–1275, whole packet ≤1500.
 * Opus production admission (≤200) is a separate layer — see checkBopuOpusProduction.
 */
export function validateBopu(buf) {
  if (!Buffer.isBuffer(buf)) return { ok: false, reason: 'not_buffer' };
  if (buf.length < 12) return { ok: false, reason: 'too_short' };
  if (buf.length > 1500) return { ok: false, reason: 'oversize' };
  if (!buf.subarray(0, 4).equals(Buffer.from('BOPU'))) return { ok: false, reason: 'bad_magic' };
  if (buf[4] !== 1) return { ok: false, reason: 'bad_version' };
  if ((buf[5] & 0xfe) !== 0) return { ok: false, reason: 'reserved_flags' };
  const frameMs = buf[6];
  const frameCount = buf[7];
  if (![20, 40, 60].includes(frameMs)) return { ok: false, reason: 'bad_frame_ms' };
  if (frameCount < 1 || frameCount > 3) return { ok: false, reason: 'bad_frame_count' };
  if (frameMs * frameCount > 60) return { ok: false, reason: 'duration_over_60' };
  if (buf.readUInt32LE(8) !== 48000) return { ok: false, reason: 'bad_sample_rate' };
  let off = 12;
  for (let i = 0; i < frameCount; i++) {
    if (off + 2 > buf.length) return { ok: false, reason: 'truncated_pkt_len' };
    const pktLen = buf.readUInt16LE(off);
    off += 2;
    if (pktLen < 1 || pktLen > 1275) return { ok: false, reason: 'bad_pkt_len' };
    if (off + pktLen > buf.length) return { ok: false, reason: 'truncated_payload' };
    off += pktLen;
  }
  if (off !== buf.length) return { ok: false, reason: 'trailing_bytes' };
  return { ok: true };
}

/**
 * 0.53.84 Opus production admission layer: any Opus packet >200 bytes → discard whole
 * BOPU once and increment implementation counter by 1 (per discarded packet, not per frame).
 * Does not advance kind=0 seq. Call only after validateBopu returns ok.
 */
export function checkBopuOpusProduction(buf, { maxOpusBytes = 200 } = {}) {
  const frameCount = buf[7];
  let off = 12;
  let oversizeFrames = 0;
  for (let i = 0; i < frameCount; i++) {
    const pktLen = buf.readUInt16LE(off);
    off += 2 + pktLen;
    if (pktLen > maxOpusBytes) oversizeFrames += 1;
  }
  if (oversizeFrames > 0) {
    return {
      ok: false,
      reason: 'opus_pkt_over_200',
      oversizeFrames,
      // Whole packet discarded once → counter += 1 (not += oversizeFrames).
      countIncrement: 1,
    };
  }
  return { ok: true, oversizeFrames: 0, countIncrement: 0 };
}

/** Build BV01 fragment (little-endian). */
export function buildBv01({
  codec = 1,
  flags = 0,
  fragIdx = 0,
  fragCnt = 1,
  width = 320,
  height = 240,
  frameId = 1,
  captureMs = 1796256000000,
  fragData = Buffer.from([0xaa, 0xbb]),
} = {}) {
  const head = Buffer.alloc(24);
  Buffer.from('BV01').copy(head, 0);
  head[4] = codec;
  head[5] = flags;
  head[6] = fragIdx;
  head[7] = fragCnt;
  head.writeUInt16LE(width, 8);
  head.writeUInt16LE(height, 10);
  head.writeUInt32LE(frameId >>> 0, 12);
  head.writeBigUInt64LE(BigInt(captureMs), 16);
  return Buffer.concat([head, fragData]);
}

/** BV01: frag payload ≤8880; whole packet (24B header + frag) ≤8904 (题 A ① / D575 阻断-1). */
export function validateBv01(buf) {
  if (!Buffer.isBuffer(buf)) return { ok: false, reason: 'not_buffer' };
  if (buf.length < 24) return { ok: false, reason: 'too_short' };
  if (buf.length > 8904) return { ok: false, reason: 'oversize' };
  if (!buf.subarray(0, 4).equals(Buffer.from('BV01'))) return { ok: false, reason: 'bad_magic' };
  const codec = buf[4];
  if (codec !== 1 && codec !== 2) return { ok: false, reason: 'bad_codec' };
  if ((buf[5] & 0xfc) !== 0) return { ok: false, reason: 'reserved_flags' };
  const fragIdx = buf[6];
  const fragCnt = buf[7];
  if (fragCnt < 1 || fragCnt > 4) return { ok: false, reason: 'bad_frag_cnt' };
  if (fragIdx >= fragCnt) return { ok: false, reason: 'frag_idx_oob' };
  const width = buf.readUInt16LE(8);
  const height = buf.readUInt16LE(10);
  if (width < 1 || width > 1920) return { ok: false, reason: 'bad_width' };
  if (height < 1 || height > 1920) return { ok: false, reason: 'bad_height' };
  const fragLen = buf.length - 24;
  if (fragLen < 1 || fragLen > 8880) return { ok: false, reason: 'bad_frag_len' };
  return { ok: true };
}

/** D4 / D575 阻断-2: BOPU/BV01/BPCM/BJP2 magic always media (not JSON control). */
export function isLikelyVoiceMediaPlain(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 4) return false;
  const magic = buf.subarray(0, 4).toString('ascii');
  return magic === 'BOPU' || magic === 'BV01' || magic === 'BPCM' || magic === 'BJP2';
}

/**
 * D5: PLI rate limit — at most one accepted PLI per 1000ms per call;
 * sender forces keyframe at most once per 1000ms after a valid PLI.
 * events: [{ at, role: 'recv'|'send' }]
 */
export function simulatePliRateLimit(events, { windowMs = 1000 } = {}) {
  let lastRecv = -Infinity;
  let lastSend = -Infinity;
  const out = [];
  for (const e of events) {
    if (e.role === 'recv') {
      if (e.at - lastRecv < windowMs) {
        out.push({ at: e.at, role: 'recv', action: 'ignore' });
      } else {
        lastRecv = e.at;
        out.push({ at: e.at, role: 'recv', action: 'accept' });
      }
    } else if (e.role === 'send') {
      if (e.at - lastSend < windowMs) {
        out.push({ at: e.at, role: 'send', action: 'ignore' });
      } else {
        lastSend = e.at;
        out.push({ at: e.at, role: 'send', action: 'force_keyframe' });
      }
    }
  }
  return out;
}

/**
 * Reassemble BV01 fragments. flags = OR of all frags' key/config bits.
 * Same frameId frags must share codec/width/height/fragCnt/captureMs or conflict_drop.
 * Completed frames are removed from the keepLast order so they do not evict incompletes.
 */
export function reassembleBv01(frags, { timeoutMs = 350, keepLast = 3, now = 0 } = {}) {
  const byFrame = new Map();
  const gaps = [];
  const completed = [];
  const order = [];
  const removeOrder = (key) => {
    const i = order.indexOf(key);
    if (i >= 0) order.splice(i, 1);
  };
  // codec|fragCnt|width|height|captureMs — matches CONTRACT §3A.2 header consistency
  const headerKey = (b) => `${b[4]}|${b[7]}|${b.readUInt16LE(8)}|${b.readUInt16LE(10)}|${b.readBigUInt64LE(16).toString()}`;
  for (const f of frags) {
    const v = validateBv01(f.bytes);
    if (!v.ok) {
      gaps.push({ frameId: f.frameId, reason: 'invalid_frag', detail: v.reason });
      continue;
    }
    const key = `${f.callId}|${f.direction}|${f.frameId}`;
    if (!byFrame.has(key)) {
      byFrame.set(key, {
        firstAt: f.at ?? now,
        slots: new Map(),
        fragCnt: f.bytes[7],
        header: headerKey(f.bytes),
        meta: f,
      });
      order.push(key);
      while (order.length > keepLast) {
        const drop = order.shift();
        if (drop && byFrame.has(drop) && byFrame.get(drop).slots.size < byFrame.get(drop).fragCnt) {
          byFrame.delete(drop);
          gaps.push({ frameId: Number(drop.split('|')[2]), reason: 'evicted_incomplete' });
        }
      }
    }
    const entry = byFrame.get(key);
    if (!entry) continue;
    if (headerKey(f.bytes) !== entry.header || f.bytes[7] !== entry.fragCnt) {
      byFrame.delete(key);
      removeOrder(key);
      gaps.push({ frameId: f.frameId, reason: 'conflict_drop', detail: 'header_mismatch' });
      continue;
    }
    const idx = f.bytes[6];
    const existing = entry.slots.get(idx);
    if (existing) {
      if (existing.equals(f.bytes)) continue; // idempotent duplicate
      byFrame.delete(key);
      removeOrder(key);
      gaps.push({ frameId: f.frameId, reason: 'conflict_drop' });
      continue;
    }
    entry.slots.set(idx, f.bytes);
    if (entry.slots.size === entry.fragCnt) {
      const parts = [];
      let flagsOr = 0;
      let codec = 0;
      for (let i = 0; i < entry.fragCnt; i++) {
        const slot = entry.slots.get(i);
        flagsOr |= slot[5] & 0x03;
        codec = slot[4];
        parts.push(slot.subarray(24));
      }
      completed.push({
        frameId: f.frameId,
        codec,
        flags: flagsOr,
        payloadHex: Buffer.concat(parts).toString('hex'),
      });
      byFrame.delete(key);
      removeOrder(key);
    }
  }
  for (const [key, entry] of byFrame) {
    const age = now - entry.firstAt;
    if (age > timeoutMs) {
      gaps.push({ frameId: Number(key.split('|')[2]), reason: 'timeout_350ms' });
      byFrame.delete(key);
      removeOrder(key);
    }
  }
  return { completed, gaps, incomplete: [...byFrame.keys()].map((k) => Number(k.split('|')[2])) };
}

const CONTROL_TYPES = new Set([
  'voice_media_caps_v1',
  'voice_video_enable_v1',
  'voice_video_disable_v1',
  'voice_video_pli_v1',
]);

const CAPS_CODEC_SET = new Set(['opus', 'h264', 'vp8', 'bpcm', 'bjp2']);

/**
 * Caps intersection with transitional BPCM/BJP2.
 * Locked wire only: top-level int `video: 2|3` + `audioCodecs[]` / `videoCodecs[]`.
 * Legacy `audio` / array `video` keys are ignored (not read).
 * remote===null → transitional BPCM/BJP2; remote.video===2 → force BJP2 (no BV01).
 */
export function negotiateCodecsExtended(local, remote) {
  const normAudio = (side) => {
    if (side == null) return ['bpcm'];
    if (Array.isArray(side) && side.length === 0) return [];
    return (side || [])
      .filter((x) => x && typeof x === 'object' && !Array.isArray(x) && typeof x.codec === 'string')
      .map((x) => x.codec)
      .filter((c) => CAPS_CODEC_SET.has(c));
  };
  const normVideo = (side) => {
    if (side == null) return ['bjp2'];
    if (Array.isArray(side) && side.length === 0) return [];
    return (side || [])
      .filter((x) => x && typeof x === 'object' && !Array.isArray(x) && typeof x.codec === 'string')
      .map((x) => x.codec)
      .filter((c) => CAPS_CODEC_SET.has(c));
  };
  if (remote == null) {
    return {
      audioSend: 'bpcm',
      videoSend: 'bjp2',
      videoMaxFrag: local.videoMaxFrag ?? 4,
      videoMaxEdge: local.videoMaxEdge ?? 480,
      transitional: true,
      reason: 'remote_caps_null',
    };
  }
  // Locked wire: top-level int `video` must be 2|3 (array `video` is not a codec list).
  if (typeof remote.video !== 'number' || (remote.video !== 2 && remote.video !== 3)) {
    return null;
  }
  if (typeof local.video !== 'number' || (local.video !== 2 && local.video !== 3)) {
    return null;
  }
  // Locked wire names only — no fallback to legacy `audio` / array `video`.
  const audioLocal = local.audioCodecs;
  const audioRemote = remote.audioCodecs;
  const videoLocal = local.videoCodecs;
  const videoRemote = remote.videoCodecs;
  const remoteVideoVersion = remote.video;
  const aL = normAudio(audioLocal);
  const aR = normAudio(audioRemote);
  const vL = normVideo(videoLocal);
  const vR = normVideo(videoRemote);
  const aHit = aL.filter((c) => aR.includes(c));
  const vHit = vL.filter((c) => vR.includes(c));
  let audioSend = null;
  for (const p of ['opus', 'bpcm']) if (aHit.includes(p)) { audioSend = p; break; }
  if (!audioSend && aHit[0]) audioSend = aHit[0];
  let videoSend = null;
  const forceBjp2 = remoteVideoVersion === 2;
  if (forceBjp2) {
    if (vL.includes('bjp2')) videoSend = 'bjp2';
  } else {
    for (const p of ['h264', 'vp8', 'bjp2']) if (vHit.includes(p)) { videoSend = p; break; }
    if (!videoSend && vHit[0]) videoSend = vHit[0];
  }
  const fragL = local.videoMaxFrag ?? 4;
  const fragR = remote.videoMaxFrag ?? 4;
  const edgeL = local.videoMaxEdge ?? 480;
  const edgeR = remote.videoMaxEdge ?? 480;
  return {
    audioSend,
    videoSend,
    videoMaxFrag: Math.min(fragL, fragR),
    videoMaxEdge: Math.min(edgeL, edgeR),
    transitional: audioSend === 'bpcm' || videoSend === 'bjp2',
    remoteVideoVersion: remoteVideoVersion ?? null,
  };
}

/** True when negotiated videoSend moves onto a BV01 codec (h264/vp8). */
export function firstKeyframeRequiredAfterNegotiate(prevResult, nextResult) {
  if (!nextResult || nextResult.videoSend == null) return false;
  if (nextResult.videoSend !== 'h264' && nextResult.videoSend !== 'vp8') return false;
  if (!prevResult) return true;
  return prevResult.videoSend !== nextResult.videoSend;
}

/**
 * Media control: callId/sessionId 32hex format first; from/at (§8 window);
 * voice_video_enable_v1.v ∈ {2,3}; voice_media_caps_v1 locked wire fields.
 */
export function validateMediaControl(jsonText, {
  callId,
  sessionId,
  active = true,
  maxBytes = 1024,
  peerFrom = null,
  now = null,
} = {}) {
  if (!active) return { ok: false, reason: 'before_active' };
  if (typeof jsonText !== 'string') return { ok: false, reason: 'not_string' };
  if (Buffer.byteLength(jsonText, 'utf8') > maxBytes) return { ok: false, reason: 'oversize' };
  let obj;
  try { obj = JSON.parse(jsonText); } catch { return { ok: false, reason: 'not_json' }; }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return { ok: false, reason: 'not_object' };
  if (!CONTROL_TYPES.has(obj.type)) return { ok: false, reason: 'unknown_type' };
  if (typeof obj.callId !== 'string' || !/^[0-9a-f]{32}$/.test(obj.callId)) {
    return { ok: false, reason: 'call_id_not_32_hex' };
  }
  if (typeof obj.sessionId !== 'string' || !/^[0-9a-f]{32}$/.test(obj.sessionId)) {
    return { ok: false, reason: 'session_id_not_32_hex' };
  }
  if (obj.callId !== callId) return { ok: false, reason: 'call_id_mismatch' };
  if (obj.sessionId !== sessionId) return { ok: false, reason: 'session_id_mismatch' };
  if (typeof obj.from !== 'string' || !/^0x[0-9a-f]{40}$/.test(obj.from)) {
    return { ok: false, reason: 'bad_from' };
  }
  if (peerFrom != null && obj.from !== peerFrom) {
    return { ok: false, reason: 'from_not_peer' };
  }
  if (typeof obj.at !== 'number' || !Number.isSafeInteger(obj.at)) {
    return { ok: false, reason: 'bad_at' };
  }
  const clock = now == null ? obj.at : now;
  if (obj.at < clock - 60000 || obj.at > clock + 5000) {
    return { ok: false, reason: 'at_stale' };
  }
  if (obj.type === 'voice_video_enable_v1' && obj.v !== 2 && obj.v !== 3) {
    return { ok: false, reason: 'bad_v' };
  }
  if (obj.type === 'voice_media_caps_v1') {
    // Single-point legacy rejects (before int video check so array `video` is distinct).
    if (Array.isArray(obj.video)) {
      return { ok: false, reason: 'forbidden_video_array' };
    }
    if (Object.prototype.hasOwnProperty.call(obj, 'videoVersion')) {
      return { ok: false, reason: 'forbidden_video_version_key' };
    }
    if (Object.prototype.hasOwnProperty.call(obj, 'audio')) {
      return { ok: false, reason: 'forbidden_audio_key' };
    }
    if (obj.video !== 2 && obj.video !== 3) {
      return { ok: false, reason: 'bad_video_version' };
    }
    const checkCodecItem = (item, itemReason) => {
      if (Array.isArray(item) || typeof item === 'string' || item == null || typeof item !== 'object') {
        return itemReason;
      }
      if (typeof item.codec !== 'string') return itemReason;
      if (Object.prototype.hasOwnProperty.call(item, 'frameMs')) {
        return 'forbidden_codec_frame_ms';
      }
      if (Object.prototype.hasOwnProperty.call(item, 'bitrateMaxBps')) {
        return 'forbidden_codec_bitrate_max';
      }
      if (item.fmtp != null) {
        if (typeof item.fmtp !== 'object' || Array.isArray(item.fmtp)) {
          return 'bad_fmtp';
        }
      }
      return null;
    };
    // Prefer locked audioCodecs; missing → treat as bpcm-only (D2 compat) — field may be absent.
    if (obj.audioCodecs != null) {
      if (!Array.isArray(obj.audioCodecs)) return { ok: false, reason: 'bad_audio_codecs' };
      for (const item of obj.audioCodecs) {
        const bad = checkCodecItem(item, 'bad_audio_codecs_item');
        if (bad) return { ok: false, reason: bad };
      }
    }
    if (obj.videoCodecs != null) {
      if (!Array.isArray(obj.videoCodecs)) return { ok: false, reason: 'bad_video_codecs' };
      for (const item of obj.videoCodecs) {
        const bad = checkCodecItem(item, 'bad_video_codecs_item');
        if (bad) return { ok: false, reason: bad };
      }
    }
    if (obj.opusFrameMsMax != null) {
      if (![20, 40, 60].includes(obj.opusFrameMsMax)) {
        return { ok: false, reason: 'bad_opus_frame_ms_max' };
      }
    }
    if (obj.opusBitrateMaxBps != null) {
      if (typeof obj.opusBitrateMaxBps !== 'number' || !Number.isSafeInteger(obj.opusBitrateMaxBps)
        || obj.opusBitrateMaxBps < 16000 || obj.opusBitrateMaxBps > 24000) {
        return { ok: false, reason: 'bad_opus_bitrate_max' };
      }
    }
    if (obj.videoMaxFrag != null) {
      if (!Number.isSafeInteger(obj.videoMaxFrag) || obj.videoMaxFrag < 1 || obj.videoMaxFrag > 4) {
        return { ok: false, reason: 'bad_video_max_frag' };
      }
    }
    if (obj.videoMaxEdge != null) {
      if (!Number.isSafeInteger(obj.videoMaxEdge) || obj.videoMaxEdge < 1 || obj.videoMaxEdge > 1920) {
        return { ok: false, reason: 'bad_video_max_edge' };
      }
    }
  }
  return {
    ok: true,
    type: obj.type,
    unsignedMediaControl: true,
    invariants: {
      noAdvanceSignedControlSeq: true,
      noTriggerActive: true,
      noRelaySwitch: true,
      noHangup: true,
    },
  };
}

export function makeMediaCodecVectors() {
  const callId = 'a1'.repeat(16);
  const sessionId = 'b2'.repeat(16);
  const from = '0x' + '11'.repeat(20);
  const at = 1796256000000;

  // --- BOPU (container vs Opus production layers) ---
  const bopuValid = [];
  const bopuInvalid = [];
  const opusProductionValid = [];
  const opusProductionInvalid = [];
  const addBopu = (id, opts, expect = 'accept') => {
    const bytes = buildBopu(opts);
    const v = validateBopu(bytes);
    bopuValid.push({
      id,
      layer: 'container',
      hex: bytes.toString('hex'),
      bytes: bytes.length,
      flags: opts.flags ?? 0,
      frameMs: opts.frameMs ?? 60,
      frameCount: (opts.frames || [Buffer.from([1])]).length,
      expect,
      validate: v,
    });
    if (expect === 'accept' && !v.ok) throw new Error(`BOPU valid case failed: ${id} ${v.reason}`);
    if (expect !== 'accept' && v.ok) throw new Error(`BOPU invalid case unexpectedly ok: ${id}`);
  };
  addBopu('bopu-60ms-1frame', { frameMs: 60, frames: [Buffer.alloc(40, 0x11)] });
  addBopu('bopu-40ms-1frame', { frameMs: 40, frames: [Buffer.alloc(30, 0x12)] });
  addBopu('bopu-20ms-3frames', {
    frameMs: 20,
    frames: [Buffer.alloc(20, 0x13), Buffer.alloc(20, 0x14), Buffer.alloc(20, 0x15)],
  });
  addBopu('bopu-fec-flag', {
    flags: 0x01,
    frameMs: 60,
    frames: [Buffer.alloc(16, 0x16)],
  });

  const addBopuBad = (id, mutate, reason) => {
    const base = buildBopu({ frameMs: 60, frames: [Buffer.alloc(8, 0x21)] });
    const bytes = Buffer.from(base);
    mutate(bytes);
    const v = validateBopu(bytes);
    bopuInvalid.push({
      id,
      layer: 'container',
      hex: bytes.toString('hex'),
      expect: 'reject',
      reason,
      validate: v,
    });
    if (v.ok) throw new Error(`BOPU negative unexpectedly ok: ${id}`);
    if (v.reason !== reason) throw new Error(`BOPU negative reason ${id}: got ${v.reason} want ${reason}`);
  };
  addBopuBad('bad-magic', (b) => { b[0] = 0x00; }, 'bad_magic');
  addBopuBad('bad-version', (b) => { b[4] = 2; }, 'bad_version');
  addBopuBad('reserved-flags', (b) => { b[5] = 0x02; }, 'reserved_flags');
  addBopuBad('bad-frame-ms', (b) => { b[6] = 30; }, 'bad_frame_ms');
  addBopuBad('frame-count-0', (b) => { b[7] = 0; }, 'bad_frame_count');
  {
    // 40ms × 2 = 80 > 60
    const bytes = buildBopu({
      frameMs: 40,
      frames: [Buffer.alloc(4, 1), Buffer.alloc(4, 2)],
    });
    const v = validateBopu(bytes);
    bopuInvalid.push({
      id: 'duration-over-60',
      layer: 'container',
      hex: bytes.toString('hex'),
      expect: 'reject',
      reason: 'duration_over_60',
      validate: v,
    });
    if (v.reason !== 'duration_over_60') throw new Error(`duration case: ${v.reason}`);
  }
  addBopuBad('pkt-len-0', (b) => { b.writeUInt16LE(0, 12); }, 'bad_pkt_len');
  {
    // Clean single-point: pktLen=1276 with matching payload (≥1276 bytes present)
    const bytes = buildBopu({ frameMs: 60, frames: [Buffer.alloc(1276, 0x21)] });
    if (bytes.length !== 12 + 2 + 1276) throw new Error(`pkt-over-1275 craft len ${bytes.length}`);
    const v = validateBopu(bytes);
    bopuInvalid.push({
      id: 'pkt-len-over-1275',
      layer: 'container',
      cite: '§3A.1 container pktLen 1–1275; single-point mutation with full payload',
      bytes: bytes.length,
      hex: bytes.toString('hex'),
      expect: 'reject',
      reason: 'bad_pkt_len',
      validate: v,
    });
    if (v.reason !== 'bad_pkt_len') throw new Error(`pkt-over-1275: ${v.reason}`);
  }
  addBopuBad('bad-sample-rate', (b) => { b.writeUInt32LE(44100, 8); }, 'bad_sample_rate');
  addBopuBad('frame-count-4', (b) => { b[7] = 4; }, 'bad_frame_count');
  {
    const short = Buffer.alloc(11, 0);
    Buffer.from('BOPU').copy(short, 0);
    const v = validateBopu(short);
    bopuInvalid.push({
      id: 'too-short',
      layer: 'container',
      hex: short.toString('hex'),
      expect: 'reject',
      reason: 'too_short',
      validate: v,
    });
    if (v.reason !== 'too_short') throw new Error(`bopu short: ${v.reason}`);
  }
  {
    const bytes = buildBopu({ frameMs: 60, frames: [Buffer.alloc(8, 0x22)] });
    const truncated = bytes.subarray(0, bytes.length - 1);
    const v = validateBopu(truncated);
    bopuInvalid.push({
      id: 'truncated-payload',
      layer: 'container',
      hex: truncated.toString('hex'),
      expect: 'reject',
      reason: 'truncated_payload',
      validate: v,
    });
    if (v.reason !== 'truncated_payload') throw new Error(`trunc: ${v.reason}`);
  }
  {
    const over = Buffer.concat([buildBopu({ frameMs: 60, frames: [Buffer.alloc(8, 0x23)] }), Buffer.from([0xff])]);
    const v = validateBopu(over);
    bopuInvalid.push({
      id: 'trailing-bytes',
      layer: 'container',
      hex: over.toString('hex'),
      expect: 'reject',
      reason: 'trailing_bytes',
      validate: v,
    });
    if (v.reason !== 'trailing_bytes') throw new Error(`trail: ${v.reason}`);
  }
  {
    // Single-point oversize: 3 legal 20ms frames, pktLens sum → total bytes 1501
    const huge = buildBopu({
      frameMs: 20,
      frames: [Buffer.alloc(494, 0x31), Buffer.alloc(494, 0x32), Buffer.alloc(495, 0x33)],
    });
    if (huge.length !== 1501) throw new Error(`over-1500 craft len ${huge.length}`);
    const v = validateBopu(huge);
    bopuInvalid.push({
      id: 'over-1500',
      cite: '§3A.1 container whole packet ≤1500; layered — not Opus production ≤200',
      layer: 'container',
      bytes: huge.length,
      hex: huge.toString('hex'),
      expect: 'reject',
      reason: 'oversize',
      validate: v,
    });
    if (v.reason !== 'oversize') throw new Error(`oversize: ${v.reason}`);
  }

  // Opus production admission (merged single pktLen=200 boundary; not duplicated in container.valid)
  {
    const bytes = buildBopu({ frameMs: 60, frames: [Buffer.alloc(200, 0x26)] });
    const container = validateBopu(bytes);
    const prod = checkBopuOpusProduction(bytes);
    if (!container.ok) throw new Error(`opus-200 container: ${container.reason}`);
    if (!prod.ok) throw new Error('opus-200 production should pass');
    opusProductionValid.push({
      id: 'opus-pktlen-200',
      cite: '§3A.1 Opus production admission boundary =200 (merged former container+production duplicates)',
      layer: 'opus_production',
      hex: bytes.toString('hex'),
      bytes: bytes.length,
      expect: 'accept',
      validate: prod,
      containerValidate: container,
    });
  }
  {
    // pktLen=201: container-valid → production reject; countIncrement=1
    const bytes = buildBopu({ frameMs: 60, frames: [Buffer.alloc(201, 0x25)] });
    const container = validateBopu(bytes);
    if (!container.ok) throw new Error(`opus-201 container should pass: ${container.reason}`);
    const prod = checkBopuOpusProduction(bytes);
    opusProductionInvalid.push({
      id: 'opus-pktlen-over-200',
      cite: '§3A.1 Opus production ≤200; whole-packet discard; countIncrement=1',
      layer: 'opus_production',
      bytes: bytes.length,
      hex: bytes.toString('hex'),
      expect: 'reject',
      reason: 'opus_pkt_over_200',
      validate: prod,
      containerValidate: container,
    });
    if (prod.reason !== 'opus_pkt_over_200') throw new Error(`opus-201: ${prod.reason}`);
    if (prod.countIncrement !== 1) throw new Error(`opus-201 countIncrement: ${prod.countIncrement}`);
  }
  {
    // Multi-frame: two oversize frames in one BOPU → still countIncrement=1 (one discarded packet)
    const bytes = buildBopu({
      frameMs: 20,
      frames: [Buffer.alloc(201, 0x41), Buffer.alloc(201, 0x42), Buffer.alloc(40, 0x43)],
    });
    const container = validateBopu(bytes);
    if (!container.ok) throw new Error(`opus-multi container: ${container.reason}`);
    const prod = checkBopuOpusProduction(bytes);
    opusProductionInvalid.push({
      id: 'opus-multiframe-over-200-count-once',
      cite: '§3A.1 whole BOPU discarded once; countIncrement=1 even if multiple frames >200',
      layer: 'opus_production',
      bytes: bytes.length,
      hex: bytes.toString('hex'),
      expect: 'reject',
      reason: 'opus_pkt_over_200',
      validate: prod,
      containerValidate: container,
    });
    if (prod.oversizeFrames !== 2) throw new Error(`opus-multi oversizeFrames: ${prod.oversizeFrames}`);
    if (prod.countIncrement !== 1) throw new Error(`opus-multi countIncrement: ${prod.countIncrement}`);
  }

  // --- BV01 ---
  const bv01Valid = [];
  // Annex B start codes + SPS (nal 7) / PPS (nal 8) / IDR (nal 5); profile avc1.42e01e
  const annexBKey = Buffer.concat([
    Buffer.from([
      0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xe0, 0x1e, 0x8d, 0x68, 0x40, 0x00,
      0x00, 0x00, 0x01, 0x68, 0xce, 0x06, 0xe2,
      0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x00, 0x10,
    ]),
    Buffer.alloc(40, 0x31),
  ]);
  const singleP = buildBv01({
    codec: 1,
    flags: 0,
    fragIdx: 0,
    fragCnt: 1,
    frameId: 10,
    fragData: Buffer.alloc(64, 0x32),
  });
  bv01Valid.push({
    id: 'bv01-single-p',
    hex: singleP.toString('hex'),
    expect: 'accept',
    validate: validateBv01(singleP),
  });
  const keySingle = buildBv01({
    codec: 1,
    flags: 0x03, // key + config
    fragIdx: 0,
    fragCnt: 1,
    frameId: 11,
    fragData: annexBKey,
  });
  bv01Valid.push({
    id: 'bv01-key-sps-pps',
    cite: '§3A.2 H.264 Constrained Baseline avc1.42e01e Annex B + in-band SPS/PPS',
    profile: 'avc1.42e01e',
    annexB: true,
    noBFrames: true,
    hex: keySingle.toString('hex'),
    expect: 'accept',
    validate: validateBv01(keySingle),
  });
  const vp8Key = buildBv01({
    codec: 2,
    flags: 0x03,
    fragIdx: 0,
    fragCnt: 1,
    frameId: 12,
    fragData: Buffer.concat([Buffer.from([0x9d, 0x01, 0x2a]), Buffer.alloc(48, 0x77)]),
  });
  bv01Valid.push({
    id: 'bv01-vp8-key',
    cite: '§3A.2 codec=2 VP8 secondary',
    hex: vp8Key.toString('hex'),
    expect: 'accept',
    validate: validateBv01(vp8Key),
  });
  if (!validateBv01(vp8Key).ok) throw new Error('bv01-vp8-key');

  // 3-fragment keyframe (Annex B on first frag)
  const keyParts = [
    Buffer.concat([annexBKey.subarray(0, 24), Buffer.alloc(80, 0x41)]),
    Buffer.alloc(100, 0x42),
    Buffer.alloc(120, 0x43),
  ];
  const keyFrags = keyParts.map((fragData, i) => buildBv01({
    codec: 1,
    flags: i === 0 ? 0x03 : 0x01,
    fragIdx: i,
    fragCnt: 3,
    frameId: 20,
    fragData,
  }));
  bv01Valid.push({
    id: 'bv01-key-3frag',
    fragments: keyFrags.map((b, i) => ({ fragIdx: i, hex: b.toString('hex') })),
    expect: 'accept_after_reassembly',
  });
  // Legal large frag (>1500 payload, ≤8880) — proves >1500 is OK (D575 阻断-1)
  {
    const large = buildBv01({
      codec: 1,
      flags: 0x01,
      fragIdx: 0,
      fragCnt: 1,
      frameId: 50,
      fragData: Buffer.alloc(2000, 0x66),
    });
    const v = validateBv01(large);
    if (!v.ok) throw new Error(`bv01 large frag: ${v.reason}`);
    bv01Valid.push({
      id: 'bv01-frag-over-1500-ok',
      cite: '§3A.2 frag ≤8880; packet ≤8904 (题 A ①)',
      bytes: large.length,
      fragLen: large.length - 24,
      hex: large.toString('hex'),
      expect: 'accept',
      validate: v,
    });
  }

  const bv01Invalid = [];
  const addBvBad = (id, mutate, reason) => {
    const bytes = Buffer.from(singleP);
    mutate(bytes);
    const v = validateBv01(bytes);
    bv01Invalid.push({ id, hex: bytes.toString('hex'), expect: 'reject', reason, validate: v });
    if (v.ok || v.reason !== reason) throw new Error(`BV01 neg ${id}: ${JSON.stringify(v)}`);
  };
  addBvBad('bv01-bad-magic', (b) => { b[0] = 0; }, 'bad_magic');
  addBvBad('bv01-bad-codec', (b) => { b[4] = 9; }, 'bad_codec');
  addBvBad('bv01-reserved-flags', (b) => { b[5] = 0x04; }, 'reserved_flags');
  addBvBad('bv01-frag-oob', (b) => { b[6] = 5; b[7] = 2; }, 'frag_idx_oob');
  addBvBad('bv01-fragcnt-5', (b) => { b[6] = 0; b[7] = 5; }, 'bad_frag_cnt'); // D6
  addBvBad('bv01-width-0', (b) => { b.writeUInt16LE(0, 8); }, 'bad_width');
  addBvBad('bv01-width-over-1920', (b) => { b.writeUInt16LE(1921, 8); }, 'bad_width');
  addBvBad('bv01-height-0', (b) => { b.writeUInt16LE(0, 10); }, 'bad_height');
  addBvBad('bv01-height-over-1920', (b) => { b.writeUInt16LE(2000, 10); }, 'bad_height');
  {
    const emptyFrag = Buffer.alloc(24, 0);
    Buffer.from('BV01').copy(emptyFrag, 0);
    emptyFrag[4] = 1;
    emptyFrag[7] = 1;
    emptyFrag.writeUInt16LE(320, 8);
    emptyFrag.writeUInt16LE(240, 10);
    const v = validateBv01(emptyFrag);
    bv01Invalid.push({
      id: 'bv01-frag-len-0',
      hex: emptyFrag.toString('hex'),
      expect: 'reject',
      reason: 'bad_frag_len',
      cite: '§3A.2 fragData 1…8880',
      validate: v,
    });
    if (v.reason !== 'bad_frag_len') throw new Error(`frag len0: ${v.reason}`);
  }
  {
    // Clean single-point oversize via buildBv01 (only fragLen/oversize violates)
    const huge = buildBv01({
      codec: 1,
      flags: 0,
      fragIdx: 0,
      fragCnt: 1,
      width: 320,
      height: 240,
      frameId: 51,
      fragData: Buffer.alloc(8881, 0x55),
    });
    const v = validateBv01(huge);
    bv01Invalid.push({
      id: 'bv01-frag-len-over-8880',
      cite: '§3A.2 frag≤8880 / packet≤8904; single-point via buildBv01',
      bytes: huge.length,
      fragLen: 8881,
      hex: huge.toString('hex'),
      expect: 'reject',
      reason: 'oversize',
      validate: v,
    });
    if (v.reason !== 'oversize') throw new Error(`bv frag over: ${v.reason}`);
  }
  {
    const short = Buffer.alloc(20, 0);
    Buffer.from('BV01').copy(short, 0);
    const v = validateBv01(short);
    bv01Invalid.push({
      id: 'bv01-too-short',
      hex: short.toString('hex'),
      expect: 'reject',
      reason: 'too_short',
      validate: v,
    });
    if (v.reason !== 'too_short') throw new Error(`bv short: ${v.reason}`);
  }
  addBvBad('bv01-fragcnt-0', (b) => { b[6] = 0; b[7] = 0; }, 'bad_frag_cnt');
  // 4-frag key at 320×240; first frag carries Annex B SPS/PPS/IDR prefix
  {
    const parts4 = [
      Buffer.concat([annexBKey, Buffer.alloc(160, 0x51)]),
      Buffer.alloc(200, 0x52),
      Buffer.alloc(200, 0x53),
      Buffer.alloc(200, 0x54),
    ];
    const frags4 = parts4.map((fragData, i) => buildBv01({
      codec: 1,
      flags: i === 0 ? 0x03 : 0x01,
      fragIdx: i,
      fragCnt: 4,
      width: 320,
      height: 240,
      frameId: 40,
      fragData,
    }));
    for (const f of frags4) {
      const v = validateBv01(f);
      if (!v.ok) throw new Error(`4frag valid: ${v.reason}`);
    }
    bv01Valid.push({
      id: 'bv01-key-4frag-320x240',
      cite: '§3A.2 fragCnt≤4; first frag Annex B SPS/PPS/IDR; drop edge to 320×240 if needed',
      annexB: true,
      profile: 'avc1.42e01e',
      fragments: frags4.map((b, i) => ({ fragIdx: i, hex: b.toString('hex') })),
      expect: 'accept_after_reassembly',
    });
  }

  // Reassembly scenarios (D575 阻断-7: persist input + flags OR)
  const fragInput = (f) => ({
    callId: f.callId,
    direction: f.direction,
    frameId: f.frameId,
    at: f.at,
    fragIdx: f.bytes[6],
    fragCnt: f.bytes[7],
    flags: f.bytes[5],
    hex: f.bytes.toString('hex'),
  });
  const reassembly = [];
  {
    const frags = keyFrags.map((bytes, i) => ({
      callId,
      direction: 'caller-to-callee',
      frameId: 20,
      at: 1000 + i * 10,
      bytes,
    }));
    // out of order: 2,0,1 — flags must OR to 0x03 (config from frag0)
    const shuffled = [frags[2], frags[0], frags[1]];
    const now = 1100;
    const r = reassembleBv01(shuffled, { now });
    reassembly.push({
      id: 'reassembly-out-of-order',
      cite: '§3A.2 flags = OR of all frags (阻断-7)',
      input: shuffled.map(fragInput),
      now,
      expect: 'complete',
      result: r,
    });
    if (r.completed.length !== 1 || r.completed[0].frameId !== 20 || r.completed[0].flags !== 0x03) {
      throw new Error(`reassembly ooo failed flags=${r.completed[0]?.flags}`);
    }
  }
  {
    const f0 = {
      callId, direction: 'caller-to-callee', frameId: 21, at: 2000,
      bytes: buildBv01({ fragIdx: 0, fragCnt: 2, frameId: 21, fragData: Buffer.alloc(8, 1) }),
    };
    const dup = { ...f0, at: 2010 };
    const f1 = {
      callId, direction: 'caller-to-callee', frameId: 21, at: 2020,
      bytes: buildBv01({ fragIdx: 1, fragCnt: 2, frameId: 21, fragData: Buffer.alloc(8, 2) }),
    };
    const now = 2100;
    const input = [f0, dup, f1];
    const r = reassembleBv01(input, { now });
    reassembly.push({
      id: 'reassembly-duplicate-idempotent',
      input: input.map(fragInput),
      now,
      expect: 'complete',
      result: r,
    });
    if (r.completed.length !== 1) throw new Error('dup reassembly');
  }
  {
    const f0 = {
      callId, direction: 'caller-to-callee', frameId: 22, at: 3000,
      bytes: buildBv01({ fragIdx: 0, fragCnt: 2, frameId: 22, fragData: Buffer.alloc(8, 3) }),
    };
    const now = 3000 + 351;
    const r = reassembleBv01([f0], { now, timeoutMs: 350 });
    reassembly.push({
      id: 'reassembly-timeout-350ms',
      input: [fragInput(f0)],
      now,
      timeoutMs: 350,
      expect: 'gap_timeout',
      result: r,
    });
    if (!r.gaps.some((g) => g.reason === 'timeout_350ms')) throw new Error('timeout missing');
  }
  {
    const a = {
      callId, direction: 'caller-to-callee', frameId: 23, at: 4000,
      bytes: buildBv01({ fragIdx: 0, fragCnt: 2, frameId: 23, fragData: Buffer.alloc(8, 4) }),
    };
    const conflict = {
      callId, direction: 'caller-to-callee', frameId: 23, at: 4010,
      bytes: buildBv01({ fragIdx: 0, fragCnt: 2, frameId: 23, fragData: Buffer.alloc(8, 5) }),
    };
    const now = 4100;
    const r = reassembleBv01([a, conflict], { now });
    reassembly.push({
      id: 'reassembly-conflict-drop',
      input: [fragInput(a), fragInput(conflict)],
      now,
      expect: 'gap_conflict',
      result: r,
    });
    if (!r.gaps.some((g) => g.reason === 'conflict_drop')) throw new Error('conflict missing');
  }
  {
    // Same fragIdx/payload shape; only captureMs differs → headerKey mismatch
    const a = {
      callId, direction: 'caller-to-callee', frameId: 24, at: 4200,
      bytes: buildBv01({
        fragIdx: 0, fragCnt: 2, frameId: 24, captureMs: 1796256000000, fragData: Buffer.alloc(8, 6),
      }),
    };
    const conflict = {
      callId, direction: 'caller-to-callee', frameId: 24, at: 4210,
      bytes: buildBv01({
        fragIdx: 1, fragCnt: 2, frameId: 24, captureMs: 1796256000999, fragData: Buffer.alloc(8, 7),
      }),
    };
    const now = 4300;
    const r = reassembleBv01([a, conflict], { now });
    reassembly.push({
      id: 'reassembly-conflict-captureMs',
      cite: '§3A.2 headerKey includes captureMs',
      input: [fragInput(a), fragInput(conflict)],
      now,
      expect: 'gap_conflict',
      result: r,
    });
    if (!r.gaps.some((g) => g.reason === 'conflict_drop')) {
      throw new Error('captureMs conflict missing');
    }
  }
  {
    const mk = (frameId, at) => ({
      callId, direction: 'caller-to-callee', frameId, at,
      bytes: buildBv01({ fragIdx: 0, fragCnt: 2, frameId, fragData: Buffer.alloc(4, frameId) }),
    });
    const input = [mk(30, 5000), mk(31, 5010), mk(32, 5020), mk(33, 5030)];
    const now = 5100;
    const r = reassembleBv01(input, { now, keepLast: 3 });
    reassembly.push({
      id: 'reassembly-keep-last-3',
      input: input.map(fragInput),
      now,
      keepLast: 3,
      expect: 'evict_oldest_incomplete',
      result: r,
    });
    if (!r.gaps.some((g) => g.reason === 'evicted_incomplete')) throw new Error('evict missing');
  }

  // --- media control ---
  const controlPositive = [];
  const controlNegative = [];
  const peerFrom = from;
  const mkCtrl = (type, extra = {}) => JSON.stringify({
    type,
    callId,
    sessionId,
    from,
    at,
    ...extra,
  });
  const capsWireExtra = {
    audioCodecs: [{ codec: 'opus' }],
    videoCodecs: [{ codec: 'h264' }, { codec: 'vp8' }, { codec: 'bjp2' }],
    video: 3,
    opusFrameMsMax: 60,
    opusBitrateMaxBps: 24000,
    videoMaxFrag: 4,
    videoMaxEdge: 480,
  };
  for (const [id, type, extra] of [
    ['caps', 'voice_media_caps_v1', capsWireExtra],
    ['video-enable-v3-bv01', 'voice_video_enable_v1', { v: 3 }],
    ['video-enable-v2-legacy', 'voice_video_enable_v1', { v: 2 }],
    ['video-disable', 'voice_video_disable_v1', {}],
    ['pli', 'voice_video_pli_v1', {}],
  ]) {
    const text = mkCtrl(type, extra);
    const v = validateMediaControl(text, { callId, sessionId, active: true, peerFrom, now: at });
    controlPositive.push({
      id,
      text,
      expect: 'accept',
      unsignedMediaControl: true,
      invariants: v.invariants,
      validate: v,
    });
    if (!v.ok) throw new Error(`ctrl pos ${id}: ${v.reason}`);
  }
  const pushNeg = (id, text, reason, context, v) => {
    controlNegative.push({
      id,
      text,
      expect: 'reject',
      reason,
      context,
      validate: v,
    });
  };
  {
    const text = mkCtrl('voice_media_unknown_v9', {});
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('unknown-type', text, 'unknown_type', ctx, v);
    if (v.reason !== 'unknown_type') throw new Error('unknown type');
  }
  {
    const obj = JSON.parse(mkCtrl('voice_media_caps_v1', capsWireExtra));
    obj.callId = 'ff'.repeat(16);
    const t2 = JSON.stringify(obj);
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(t2, { callId, sessionId, ...ctx });
    pushNeg('callid-mismatch', t2, 'call_id_mismatch', ctx, v);
  }
  {
    const obj = {
      type: 'voice_media_caps_v1',
      callId,
      sessionId: 'not-32-hex',
      from,
      at,
      ...capsWireExtra,
    };
    const text = JSON.stringify(obj);
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('session-not-32hex', text, 'session_id_not_32_hex', ctx, v);
    if (v.reason !== 'session_id_not_32_hex') throw new Error(`session hex: ${v.reason}`);
  }
  {
    const obj = {
      type: 'voice_media_caps_v1',
      callId,
      sessionId,
      from,
      at,
      audioCodecs: [{ codec: 'opus' }],
      videoCodecs: [],
      video: 3,
      pad: 'y'.repeat(900),
    };
    const text = JSON.stringify(obj);
    if (Buffer.byteLength(text, 'utf8') <= 1024) throw new Error('over-1024 craft too small');
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('over-1024', text, 'oversize', ctx, v);
    controlNegative[controlNegative.length - 1].textLength = Buffer.byteLength(text, 'utf8');
    if (v.reason !== 'oversize') throw new Error(`over1024: ${v.reason}`);
  }
  {
    // Same wire text as other context negatives — distinction is context only
    const text = mkCtrl('voice_media_caps_v1', capsWireExtra);
    const ctx = { active: false, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('before-active', text, 'before_active', ctx, v);
  }
  {
    const other = '0x' + '22'.repeat(20);
    const text = mkCtrl('voice_media_caps_v1', capsWireExtra);
    const ctx = { active: true, peerFrom: other, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('from-not-peer', text, 'from_not_peer', ctx, v);
    if (v.reason !== 'from_not_peer') throw new Error(`from peer: ${v.reason}`);
  }
  {
    const text = mkCtrl('voice_media_caps_v1', capsWireExtra);
    const ctx = { active: true, peerFrom, now: at + 70000 };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('at-stale', text, 'at_stale', ctx, v);
    if (v.reason !== 'at_stale') throw new Error(`at stale: ${v.reason}`);
  }
  {
    const text = mkCtrl('voice_video_enable_v1', { v: 1 });
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('bad-v', text, 'bad_v', ctx, v);
    if (v.reason !== 'bad_v') throw new Error(`bad v: ${v.reason}`);
  }
  {
    // callId not 32hex (format fail before mismatch)
    const obj = {
      type: 'voice_media_caps_v1',
      callId: 'not-32-hex',
      sessionId,
      from,
      at,
      ...capsWireExtra,
    };
    const text = JSON.stringify(obj);
    const ctx = { active: true, peerFrom, now: at };
    const v = validateMediaControl(text, { callId, sessionId, ...ctx });
    pushNeg('callid-not-32hex', text, 'call_id_not_32_hex', ctx, v);
    if (v.reason !== 'call_id_not_32_hex') throw new Error(`callid hex: ${v.reason}`);
  }
  {
    // N3: three clean single-point legacy rejects
    const ctx = { active: true, peerFrom, now: at };
    {
      const text = mkCtrl('voice_media_caps_v1', { ...capsWireExtra, videoVersion: 3 });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('forbidden-legacy-videoVersion', text, 'forbidden_video_version_key', ctx, v);
      if (v.reason !== 'forbidden_video_version_key') throw new Error(`videoVersion: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        audio: [{ codec: 'opus' }],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('forbidden-legacy-audio-key', text, 'forbidden_audio_key', ctx, v);
      if (v.reason !== 'forbidden_audio_key') throw new Error(`audio key: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        audioCodecs: [{ codec: 'opus' }],
        videoCodecs: [{ codec: 'h264' }],
        video: [{ codec: 'h264' }],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('forbidden-legacy-video-array', text, 'forbidden_video_array', ctx, v);
      if (v.reason !== 'forbidden_video_array') throw new Error(`video array: ${v.reason}`);
    }
  }
  {
    // N2: clean single-point codec-item rejects
    const ctx = { active: true, peerFrom, now: at };
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        audioCodecs: ['opus'],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('audio-codecs-item-array', text, 'bad_audio_codecs_item', ctx, v);
      if (v.reason !== 'bad_audio_codecs_item') throw new Error(`audio item array: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        videoCodecs: [['h264']],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('video-codecs-item-array', text, 'bad_video_codecs_item', ctx, v);
      if (v.reason !== 'bad_video_codecs_item') throw new Error(`video item array: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        audioCodecs: [{ codec: 'opus', frameMs: 60 }],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('codec-forbidden-frameMs', text, 'forbidden_codec_frame_ms', ctx, v);
      if (v.reason !== 'forbidden_codec_frame_ms') throw new Error(`frameMs: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        audioCodecs: [{ codec: 'opus', bitrateMaxBps: 24000 }],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('codec-forbidden-bitrateMaxBps', text, 'forbidden_codec_bitrate_max', ctx, v);
      if (v.reason !== 'forbidden_codec_bitrate_max') throw new Error(`bitrateMaxBps: ${v.reason}`);
    }
    {
      const text = mkCtrl('voice_media_caps_v1', {
        ...capsWireExtra,
        audioCodecs: [{ codec: 'opus', fmtp: 'not-an-object' }],
      });
      const v = validateMediaControl(text, { callId, sessionId, ...ctx });
      pushNeg('codec-bad-fmtp', text, 'bad_fmtp', ctx, v);
      if (v.reason !== 'bad_fmtp') throw new Error(`fmtp: ${v.reason}`);
    }
  }

  // --- caps negotiation — locked wire: audioCodecs/videoCodecs + top-level int video ---
  const ac = (...codecs) => codecs.map((codec) => ({ codec }));
  const capsCases = [
    {
      id: 'both-full-capability',
      cite: '§3A.4 both full',
      local: { audioCodecs: ac('opus', 'bpcm'), videoCodecs: ac('h264', 'vp8', 'bjp2'), videoMaxFrag: 4, videoMaxEdge: 480, video: 3 },
      remote: { audioCodecs: ac('opus', 'bpcm'), videoCodecs: ac('h264', 'vp8', 'bjp2'), videoMaxFrag: 4, videoMaxEdge: 480, video: 3 },
      expect: { audioSend: 'opus', videoSend: 'h264', videoMaxFrag: 4, videoMaxEdge: 480 },
    },
    {
      id: 'caps-not-yet-bpcm-bjp2',
      cite: '§3A.4 remote null → BPCM/BJP2',
      local: { audioCodecs: ac('opus', 'bpcm'), videoCodecs: ac('h264', 'bjp2'), videoMaxFrag: 4, videoMaxEdge: 480, video: 3 },
      remote: null,
      expect: { audioSend: 'bpcm', videoSend: 'bjp2', transitional: true },
    },
    {
      id: 'remote-bjp2-only',
      cite: '§3A.4 one side bjp2',
      local: { audioCodecs: ac('opus', 'bpcm'), videoCodecs: ac('h264', 'bjp2'), video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('bjp2'), video: 3 },
      expect: { audioSend: 'opus', videoSend: 'bjp2' },
    },
    {
      id: 'remote-video-v2-fallback-bjp2',
      cite: '§3A.4 video=2 → BJP2 not BV01',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'bjp2'), video: 3 },
      remote: { audioCodecs: ac('opus'), video: 2, videoCodecs: ac('h264', 'bjp2') },
      expect: { audioSend: 'opus', videoSend: 'bjp2', remoteVideoVersion: 2 },
    },
    {
      id: 'local-opus-bpcm-remote-missing-audio-codecs',
      cite: '§3A.3 missing audioCodecs → bpcm',
      local: { audioCodecs: ac('opus', 'bpcm'), videoCodecs: ac('bjp2'), video: 3 },
      remote: { videoCodecs: ac('bjp2'), video: 3 },
      expect: { audioSend: 'bpcm', videoSend: 'bjp2' },
    },
    {
      id: 'ignore-legacy-audio-videoversion-keys',
      cite: '§3A.3 locked audioCodecs[]/videoCodecs[] only — ignore audio[] / videoVersion',
      local: {
        audioCodecs: ac('opus', 'bpcm'),
        videoCodecs: ac('h264', 'bjp2'),
        video: 3,
        audio: ac('bpcm'),
        videoVersion: 2,
      },
      remote: {
        audioCodecs: ac('opus'),
        videoCodecs: ac('h264'),
        video: 3,
        audio: ac('bpcm'),
        videoVersion: 2,
      },
      expect: { audioSend: 'opus', videoSend: 'h264' },
    },
    {
      id: 'videoMaxFrag-min',
      cite: '§3A.4 take min frag',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), videoMaxFrag: 4, video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), videoMaxFrag: 2, video: 3 },
      expect: { audioSend: 'opus', videoSend: 'h264', videoMaxFrag: 2 },
    },
    {
      id: 'videoMaxEdge-min-320-vs-480',
      cite: '§3A.4 take min edge',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), videoMaxEdge: 320, video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), videoMaxEdge: 480, video: 3 },
      expect: { audioSend: 'opus', videoSend: 'h264', videoMaxEdge: 320 },
    },
    {
      id: 'remote-degraded-remove-h264',
      cite: '§3A.4 two-step degrade + keyframe from firstKeyframeRequiredAfterNegotiate',
      steps: [
        {
          local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'vp8'), video: 3 },
          remote: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'vp8'), video: 3 },
          expect: { audioSend: 'opus', videoSend: 'h264' },
        },
        {
          local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'vp8'), video: 3 },
          remote: { audioCodecs: ac('opus'), videoCodecs: ac('vp8'), video: 3 },
          expect: { audioSend: 'opus', videoSend: 'vp8', firstKeyframeRequired: true },
        },
      ],
    },
    {
      id: 'ios-h264-only-vs-vp8-bjp2',
      cite: '§3A.4 iOS no libvpx → BJP2',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'bjp2'), video: 3, platform: 'ios', noLibvpx: true },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('vp8', 'bjp2'), video: 3 },
      expect: { audioSend: 'opus', videoSend: 'bjp2' },
    },
    {
      id: 'both-opus-h264',
      cite: '§3A.4',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'vp8'), video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), video: 3 },
      expect: { audioSend: 'opus', videoSend: 'h264' },
    },
    {
      id: 'fallback-vp8',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264', 'vp8'), video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('vp8'), video: 3 },
      expect: { audioSend: 'opus', videoSend: 'vp8' },
    },
    {
      id: 'audio-only-intersection',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), video: 3 },
      remote: { audioCodecs: ac('opus'), videoCodecs: ac('vp8'), video: 3 },
      expect: { audioSend: 'opus', videoSend: null },
    },
    {
      id: 'empty-audio-fail',
      local: { audioCodecs: ac('opus'), videoCodecs: [], video: 3 },
      remote: { audioCodecs: [], videoCodecs: [], video: 3 },
      expect: { audioSend: null, videoSend: null },
    },
    {
      id: 'ignore-unknown-remote-codec',
      local: { audioCodecs: ac('opus'), videoCodecs: ac('h264'), video: 3 },
      remote: { audioCodecs: ac('opus', 'speex'), videoCodecs: ac('h264', 'av1'), video: 3 },
      expect: { audioSend: 'opus', videoSend: 'h264' },
    },
    {
      id: 'caps-burst-schedule',
      cite: '§3A.4 D2 burst [0,500,1500,4000,8000] + immediate reply',
      burstMs: [0, 500, 1500, 4000, 8000],
      onRemoteCapsMs: 'immediate_reply',
      expect: { schedule: [0, 500, 1500, 4000, 8000], immediateReply: true },
    },
  ];
  for (const c of capsCases) {
    if (c.burstMs) {
      c.result = { schedule: c.burstMs, immediateReply: true };
      continue;
    }
    if (c.steps) {
      c.result = [];
      let prev = null;
      for (const step of c.steps) {
        const got = negotiateCodecsExtended(step.local, step.remote);
        if (got.audioSend !== step.expect.audioSend || got.videoSend !== step.expect.videoSend) {
          throw new Error(`caps ${c.id} step: got ${JSON.stringify(got)}`);
        }
        const firstKeyframeRequired = firstKeyframeRequiredAfterNegotiate(prev, got);
        if (step.expect.firstKeyframeRequired === true && !firstKeyframeRequired) {
          throw new Error(`caps ${c.id}: expected firstKeyframeRequired`);
        }
        c.result.push({ ...got, firstKeyframeRequired });
        prev = got;
      }
      continue;
    }
    const got = negotiateCodecsExtended(c.local, c.remote);
    if (got.audioSend !== c.expect.audioSend || got.videoSend !== c.expect.videoSend) {
      throw new Error(`caps ${c.id}: got ${JSON.stringify(got)}`);
    }
    if (c.expect.videoMaxFrag != null && got.videoMaxFrag !== c.expect.videoMaxFrag) {
      throw new Error(`caps frag ${c.id}`);
    }
    if (c.expect.videoMaxEdge != null && got.videoMaxEdge !== c.expect.videoMaxEdge) {
      throw new Error(`caps edge ${c.id}`);
    }
    if (c.expect.remoteVideoVersion != null && got.remoteVideoVersion !== c.expect.remoteVideoVersion) {
      throw new Error(`caps videoVer ${c.id}`);
    }
    c.result = got;
  }

  // D4 / D575 阻断-2 isLikelyVoiceMediaPlain — BOPU/BV01/BPCM/BJP2
  const mediaPlainCases = [];
  {
    // 10-byte silence heartbeat BPCM (B6 §16)
    const bpcm = Buffer.concat([Buffer.from('BPCM'), Buffer.alloc(6, 0x00)]);
    mediaPlainCases.push({
      id: 'bpcm-silence-heartbeat-10b',
      cite: '§3A D4 / B6 §16 静音心跳 10 字节 BPCM',
      hex: bpcm.toString('hex'),
      byteLength: bpcm.length,
      firstByte: bpcm[0],
      expect: true,
      result: isLikelyVoiceMediaPlain(bpcm),
    });
    if (!isLikelyVoiceMediaPlain(bpcm) || bpcm.length !== 10) throw new Error('D4 bpcm');
  }
  {
    const bjp2 = Buffer.concat([Buffer.from('BJP2'), Buffer.from([0x01, 0x00]), Buffer.alloc(16, 0x55)]);
    mediaPlainCases.push({
      id: 'bjp2-transitional-still-media',
      cite: '§3A D4 transitional BJP2',
      hex: bjp2.toString('hex'),
      firstByte: bjp2[0],
      expect: true,
      result: isLikelyVoiceMediaPlain(bjp2),
    });
    if (!isLikelyVoiceMediaPlain(bjp2)) throw new Error('D4 bjp2');
  }
  {
    // Craft buffer that starts with BOPU but payload contains 0x7b (JSON-like)
    const with7b = buildBopu({ frameMs: 60, frames: [Buffer.from([0x7b, 0x22, 0x61, 0x22])] });
    const payloadOff = 12 + 2; // head + pktLen
    mediaPlainCases.push({
      id: 'bopu-payload-contains-0x7b',
      cite: '§3A D4 payload may look like JSON; magic still media',
      hex: with7b.toString('hex'),
      firstByte: with7b[0], // 'B' of BOPU (=0x42), NOT 0x7b
      payloadFirst: with7b[payloadOff],
      expect: true,
      result: isLikelyVoiceMediaPlain(with7b),
    });
    if (!isLikelyVoiceMediaPlain(with7b) || with7b[0] !== 0x42 || with7b[payloadOff] !== 0x7b) {
      throw new Error('D4 bopu payload');
    }
  }
  {
    const bv = buildBv01({ fragData: Buffer.from([0x7b, 0x22, 0x78, 0x22]) });
    mediaPlainCases.push({
      id: 'bv01-payload-contains-0x7b',
      cite: '§3A D4',
      hex: bv.toString('hex'),
      firstByte: bv[0],
      payloadFirst: bv[24],
      expect: true,
      result: isLikelyVoiceMediaPlain(bv),
    });
    if (!isLikelyVoiceMediaPlain(bv)) throw new Error('D4 bv01');
  }
  {
    const jsonCtrl = Buffer.from('{"type":"voice_media_caps_v1"}', 'utf8');
    mediaPlainCases.push({
      id: 'json-control-not-media',
      cite: '§3A D4 negative',
      hex: jsonCtrl.toString('hex'),
      firstByte: 0x7b,
      expect: false,
      result: isLikelyVoiceMediaPlain(jsonCtrl),
    });
    if (isLikelyVoiceMediaPlain(jsonCtrl)) throw new Error('D4 json false positive');
  }

  // D5 PLI rate limit vectors
  const pliRateCases = [
    {
      id: 'pli-recv-accept-then-ignore-within-1000ms',
      cite: '§3A.3 D5',
      events: [
        { at: 0, role: 'recv' },
        { at: 500, role: 'recv' },
        { at: 1000, role: 'recv' },
      ],
      expect: [
        { at: 0, role: 'recv', action: 'accept' },
        { at: 500, role: 'recv', action: 'ignore' },
        { at: 1000, role: 'recv', action: 'accept' },
      ],
    },
    {
      id: 'pli-send-force-then-ignore-within-1000ms',
      cite: '§3A.3 D5',
      events: [
        { at: 0, role: 'send' },
        { at: 999, role: 'send' },
        { at: 1000, role: 'send' },
      ],
      expect: [
        { at: 0, role: 'send', action: 'force_keyframe' },
        { at: 999, role: 'send', action: 'ignore' },
        { at: 1000, role: 'send', action: 'force_keyframe' },
      ],
    },
  ];
  for (const c of pliRateCases) {
    const got = simulatePliRateLimit(c.events);
    if (JSON.stringify(got) !== JSON.stringify(c.expect)) {
      throw new Error(`pli rate ${c.id}: ${JSON.stringify(got)}`);
    }
    c.result = got;
  }

  const opusParams = {
    source: 'CONTRACT-V4 §3A.1; Peter 题 A「四项一起批准」、题 B「三端都用 libopus」; c9 实施细则',
    encode: {
      codec: 'opus',
      library: 'libopus',
      libraryVersion: '1.6.1',
      libraryTarballSha256: '6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1',
      license: 'BSD-3-Clause',
      application: 'Voip',
      sampleRateHz: 48000,
      channels: 1,
      bitrateBps: 20000,
      bitrateMinBps: 16000,
      bitrateMaxBps: 24000,
      bitrateRangeBps: [16000, 24000],
      cbr: true,
      vbr: false,
      maxDataBytes: 200,
      packetLossPerc: 10,
      snrDelayCompensation: 'OPUS_GET_LOOKAHEAD',
      expectedCbrPacketBytes: {
        '16000': 120,
        '20000': 150,
        '24000': 180,
      },
      dtx: false,
      complexity: 5,
      frameMsDefault: 60,
      frameMsAllowed: [20, 40, 60],
      inBandFec: true,
      plc: true,
      forbiddenProductionPath: [
        'browser_AudioEncoder_opus',
        'android_MediaCodec_opus',
      ],
    },
    decode: {
      fecThenPlc: true,
      seqGapFill: 'fec_then_plc',
      note: '丢包时下一包已到且带 FEC 用 decode_fec=1，否则用 libopus PLC',
    },
    buildArithmetic: {
      mode: 'fixed_point',
      cmakeOptions: {
        OPUS_FIXED_POINT: 'ON',
        OPUS_ENABLE_FLOAT_API: 'ON',
        OPUS_FLOAT_APPROX: 'OFF',
        OPUS_DRED: 'OFF',
        OPUS_OSCE: 'OFF',
        OPUS_DEEP_PLC: 'OFF',
        OPUS_CUSTOM_MODES: 'OFF',
        OPUS_FAST_MATH: 'OFF',
        OPUS_ASSERTIONS: 'OFF',
        OPUS_FIXED_POINT_DEBUG: 'OFF',
        OPUS_DNN_FLOAT_DEBUG: 'OFF',
        OPUS_CHECK_ASM: 'OFF',
        OPUS_FUZZING: 'OFF',
        OPUS_HARDENING: 'ON',
        OPUS_DISABLE_INTRINSICS: 'OFF',
        OPUS_VAR_ARRAYS: 'OFF',
        OPUS_USE_ALLOCA: 'ON',
        OPUS_NONTHREADSAFE_PSEUDOSTACK: 'OFF',
        CMAKE_BUILD_TYPE: 'Release',
      },
      noFastMath: true,
      mixedArithmeticForbidden: true,
      versionStringSuffix: '-fixed',
      knownCmakeGap:
        'libopus 1.6.1 CMake on ARM/AArch64 defines OPUS_ARM_MAY_HAVE_NEON/OPUS_ARM_PRESUME_NEON but does not compile 32-bit celt/arm/celt_pitch_xcorr_arm.s (that assembly is not for AArch64); ARM builds need a shim trampoline to celt_pitch_xcorr_c (do not patch upstream sources)',
      attribution: 'c9 implementation ruling (filed with Peter); independent-review wording',
    },
    crossDecode: {
      arithmetic: 'fixed_point',
      paths: ['normal', 'fec_decode_fec1_on_next', 'plc_null_data'],
      layer64: {
        platforms: ['ios_arm64', 'android_arm64_v8a', 'x86_64'],
        maxAbsDiffLsb: 0,
        stopCondition: true,
      },
      layer32VsRef32: {
        platforms: ['wasm32', 'android_armeabi_v7a'],
        refDecoder: 'opus-ref32',
        refPatchPath: 'qa-tools/opus-ref32/fast-int64-0.patch',
        refPatchSha256:
          'f7322c2cd05e6c7b0dda31c87ee28226a0cbfc03e7e381986ab986b7f138416a',
        maxAbsDiffLsb: 0,
      },
      crossLayer: {
        maxAbsDiffLsb: 102,
        nonSilenceErrorEnergyRatioMax: 2e-7,
        coveredModes: ['SILK_WB', 'SILK_MB', 'Hybrid'],
        encodeProfile: {
          application: 'Voip',
          frameMs: 60,
          cbrBitrateBps: [16000, 20000, 24000],
        },
        retestWhen: ['encode_profile_change', 'SILK_NB', 'CELT_only'],
        stopCondition: false,
      },
      wordSizeCause: {
        macro: 'OPUS_FAST_INT64',
        header: 'celt/arch.h',
        lp64: 1,
        ilp32: 0,
        shipping: 'do_not_patch_upstream_keep_simd',
        refDecoderName: 'opus-ref32',
        refPatchPath: 'qa-tools/opus-ref32/fast-int64-0.patch',
        refPatchSha256:
          'f7322c2cd05e6c7b0dda31c87ee28226a0cbfc03e7e381986ab986b7f138416a',
      },
      encodedBytesCrossPlatformIdentical: false,
    },
    libraryGitCommit: '22244de5a79bd1d6d623c32e72bf1954b56235be',
    libraryTarballBytes: 10472813,
    copyingSha256: '01e1167d54a096d123cf6dfbbeb19587278845c6481d2d66d545669846079551',
    patentNoticeUrl: 'https://www.xiph.org/press/2013/opus-patent/',
    platforms: {
      web: 'libopus_wasm',
      ios: 'libopus_native_or_binding',
      android: 'libopus_native_or_binding',
    },
  };

  const clientConstants = {
    source: 'CONTRACT-V4 §3A.6; B6 b91783d8 §4; 守则 §0A 第 14/16/17 条; D575 阻断-8',
    entrySelectionA1: {
      ENTRY_POOL_TARGET: 6,
      ENTRY_POOL_MAX_TRIED: 12,
      ENTRY_BAND_MIN_SAMPLES: 3,
      ENTRY_BAND_RATIO: 1.0,
      ENTRY_BAND_SLACK_MS: 50,
      ENTRY_BAND_MIN_KEEP: 2,
      ENTRY_BAND_WANT: 3,
      ENTRY_BAND_PROBE_EVERY: 8,
      ewmaOldWeight: 0.7,
      randomAllFramesBefore: 18,
      noReuseSameEntryConsecutive: true,
      note: '前 18 帧全随机；满 3 样本后最快×1.0+50ms 且组≥2；每 8 帧探测 1 帧；不连用同一 entry',
    },
    reorderBufferA2: {
      windowFramesDefault: 8,
      windowFramesMax: 12,
      skippedByWindow: true,
      skippedByTimeout: true,
      note: '乱序缓冲默认 8 帧、上限 12；分 skippedByWindow 与 skippedByTimeout 计数',
    },
  };

  return {
    'media/bopu-frames.json': {
      source: 'CONTRACT-V4 §3A.1',
      magic: 'BOPU',
      maxBytes: 1500,
      // Container layer only (pktLen 1–1275, whole ≤1500).
      valid: bopuValid,
      invalid: bopuInvalid,
      // Opus production admission (≤200); countIncrement=1 per discarded BOPU packet.
      opusProduction: {
        valid: opusProductionValid,
        invalid: opusProductionInvalid,
        countIncrementRule: 'whole_packet_discard_plus_one',
      },
    },
    'media/bv01-frames.json': {
      source: 'CONTRACT-V4 §3A.2',
      magic: 'BV01',
      maxFragPayloadBytes: 8880,
      maxBytes: 8904,
      reassemblyTimeoutMs: 350,
      keepLastIncompleteFrames: 3,
      valid: bv01Valid,
      invalid: bv01Invalid,
      reassembly,
    },
    'media/media-control.json': {
      source: 'CONTRACT-V4 §3A.3',
      kind: 2,
      maxBytes: 1024,
      unsignedMediaControl: true,
      iosSdkPublicGate: {
        afterActive: true,
        types: [
          'voice_media_caps_v1',
          'voice_video_enable_v1',
          'voice_video_disable_v1',
          'voice_video_pli_v1',
        ],
        invariants: {
          noAdvanceSignedControlSeq: true,
          noTriggerActive: true,
          noRelaySwitch: true,
          noHangup: true,
        },
      },
      callId,
      sessionId,
      peerFrom,
      now: at,
      active: true,
      positive: controlPositive,
      negative: controlNegative,
      pliRateLimit: pliRateCases,
      mediaPlainHeuristic: mediaPlainCases,
    },
    'media/media-caps-negotiation.json': {
      source: 'CONTRACT-V4 §3A.4',
      cases: capsCases,
    },
    'media/opus-params.json': opusParams,
    'media/opus-boundary.json': makeOpusBoundaryVector(),
    'media/client-constants.json': clientConstants,
  };
}
