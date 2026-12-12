/* Fixed smoke coverage: vector signal, CBR/FEC/PLC, and packet dump. */
#include "beamio_opus_jni.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "opus.h"
#include "opus_defines.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

enum {
  SAMPLE_RATE = 48000,
  CHANNELS = 1,
  FRAME_SAMPLES = 2880,
  TOTAL_SAMPLES = 2880000, /* 60 s */
  MAX_PACKET = 400,
  SEED = 20261210u
};

static uint32_t g_rng;

static uint32_t next_u32(void) {
  uint32_t x = g_rng;
  x ^= (x << 13);
  x ^= (x >> 17); /* logical: uint32 */
  x ^= (x << 5);
  g_rng = x;
  return x;
}

static void rng_init(uint32_t seed) {
  if (seed == 0u) {
    seed = 0x6D2B79F5u;
  }
  g_rng = seed;
}

static double u32_to_unit(uint32_t u) {
  return (double)u / 2147483648.0 - 1.0;
}

static int16_t quantize_pcm(double sample_f64) {
  double y = sample_f64;
  if (y > 1.0) {
    y = 1.0;
  }
  if (y < -1.0) {
    y = -1.0;
  }
  double s = y * 32767.0;
  double q = (s >= 0.0) ? floor(s + 0.5) : -floor(-s + 0.5);
  int32_t i = (int32_t)q;
  if (i > 32767) {
    i = 32767;
  }
  if (i < -32768) {
    i = -32768;
  }
  return (int16_t)i;
}

static void synthesize(int16_t *pcm, int n) {
  rng_init(SEED);
  const int s20 = SAMPLE_RATE * 20;
  const int s30 = SAMPLE_RATE * 30;
  const int s40 = SAMPLE_RATE * 40;
  const double fs = 48000.0;
  const double f0 = 100.0;
  const double f1 = 8000.0;
  const double T = 10.0;
  const double two_pi = 2.0 * M_PI;
  const double noise_scale = pow(10.0, -1.0 / 20.0); /* -1 dBFS */

  for (int i = 0; i < n; i++) {
    double t = (double)i / fs;
    double v = 0.0;
    if (i < s20) {
      /* 20s AM noise — RNG advances */
      double env = 0.5 + 0.5 * sin(two_pi * 4.0 * t);
      double r = u32_to_unit(next_u32());
      v = r * env;
    } else if (i < s30) {
      /* 10s silence — no RNG */
      v = 0.0;
    } else if (i < s40) {
      /* 10s linear sweep 100→8k, amp 1.0 — no RNG */
      double u = (t - 30.0) / T;
      if (u < 0.0) {
        u = 0.0;
      }
      if (u > 1.0) {
        u = 1.0;
      }
      double phase = two_pi * T * (f0 * u + 0.5 * (f1 - f0) * u * u);
      double phase_mod = phase - two_pi * floor(phase / two_pi);
      v = sin(phase_mod);
    } else {
      /* 20s white @ -1 dBFS — RNG advances */
      double r = u32_to_unit(next_u32());
      v = r * noise_scale;
    }
    pcm[i] = quantize_pcm(v);
  }
}

static double energy(const int16_t *pcm, int n) {
  double e = 0.0;
  for (int i = 0; i < n; i++) {
    double x = (double)pcm[i];
    e += x * x;
  }
  return n ? e / (double)n : 0.0;
}

static double snr_db(const int16_t *ref, const int16_t *out, int n) {
  double signal = 0.0;
  double noise = 0.0;
  for (int i = 0; i < n; i++) {
    double s = (double)ref[i];
    double d = s - (double)out[i];
    signal += s * s;
    noise += d * d;
  }
  if (noise < 1.0) {
    noise = 1.0;
  }
  return 10.0 * log10(signal / noise);
}

/* SHA-256 */
typedef struct {
  uint32_t state[8];
  uint64_t bitlen;
  uint8_t data[64];
  uint32_t datalen;
} Sha256Ctx;

static uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

static void sha256_transform(Sha256Ctx *ctx, const uint8_t data[]) {
  static const uint32_t k[64] = {
      0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u,
      0x923f82a4u, 0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
      0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u,
      0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
      0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u,
      0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
      0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
      0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
      0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au,
      0x5b9cca4fu, 0x682e6ff3u, 0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
      0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u};
  uint32_t m[64];
  for (int i = 0, j = 0; i < 16; ++i, j += 4) {
    m[i] = ((uint32_t)data[j] << 24) | ((uint32_t)data[j + 1] << 16) |
           ((uint32_t)data[j + 2] << 8) | ((uint32_t)data[j + 3]);
  }
  for (int i = 16; i < 64; ++i) {
    uint32_t s0 = rotr(m[i - 15], 7) ^ rotr(m[i - 15], 18) ^ (m[i - 15] >> 3);
    uint32_t s1 = rotr(m[i - 2], 17) ^ rotr(m[i - 2], 19) ^ (m[i - 2] >> 10);
    m[i] = m[i - 16] + s0 + m[i - 7] + s1;
  }
  uint32_t a = ctx->state[0], b = ctx->state[1], c = ctx->state[2], d = ctx->state[3];
  uint32_t e = ctx->state[4], f = ctx->state[5], g = ctx->state[6], h = ctx->state[7];
  for (int i = 0; i < 64; ++i) {
    uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
    uint32_t ch = (e & f) ^ ((~e) & g);
    uint32_t temp1 = h + S1 + ch + k[i] + m[i];
    uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
    uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
    uint32_t temp2 = S0 + maj;
    h = g;
    g = f;
    f = e;
    e = d + temp1;
    d = c;
    c = b;
    b = a;
    a = temp1 + temp2;
  }
  ctx->state[0] += a;
  ctx->state[1] += b;
  ctx->state[2] += c;
  ctx->state[3] += d;
  ctx->state[4] += e;
  ctx->state[5] += f;
  ctx->state[6] += g;
  ctx->state[7] += h;
}

static void sha256_init(Sha256Ctx *ctx) {
  ctx->datalen = 0;
  ctx->bitlen = 0;
  ctx->state[0] = 0x6a09e667u;
  ctx->state[1] = 0xbb67ae85u;
  ctx->state[2] = 0x3c6ef372u;
  ctx->state[3] = 0xa54ff53au;
  ctx->state[4] = 0x510e527fu;
  ctx->state[5] = 0x9b05688cu;
  ctx->state[6] = 0x1f83d9abu;
  ctx->state[7] = 0x5be0cd19u;
}

static void sha256_update(Sha256Ctx *ctx, const uint8_t *data, size_t len) {
  for (size_t i = 0; i < len; ++i) {
    ctx->data[ctx->datalen++] = data[i];
    if (ctx->datalen == 64) {
      sha256_transform(ctx, ctx->data);
      ctx->bitlen += 512;
      ctx->datalen = 0;
    }
  }
}

static void sha256_final(Sha256Ctx *ctx, uint8_t hash[32]) {
  uint32_t i = ctx->datalen;
  if (ctx->datalen < 56) {
    ctx->data[i++] = 0x80;
    while (i < 56) {
      ctx->data[i++] = 0x00;
    }
  } else {
    ctx->data[i++] = 0x80;
    while (i < 64) {
      ctx->data[i++] = 0x00;
    }
    sha256_transform(ctx, ctx->data);
    memset(ctx->data, 0, 56);
  }
  ctx->bitlen += (uint64_t)ctx->datalen * 8;
  ctx->data[63] = (uint8_t)ctx->bitlen;
  ctx->data[62] = (uint8_t)(ctx->bitlen >> 8);
  ctx->data[61] = (uint8_t)(ctx->bitlen >> 16);
  ctx->data[60] = (uint8_t)(ctx->bitlen >> 24);
  ctx->data[59] = (uint8_t)(ctx->bitlen >> 32);
  ctx->data[58] = (uint8_t)(ctx->bitlen >> 40);
  ctx->data[57] = (uint8_t)(ctx->bitlen >> 48);
  ctx->data[56] = (uint8_t)(ctx->bitlen >> 56);
  sha256_transform(ctx, ctx->data);
  for (i = 0; i < 4; ++i) {
    hash[i] = (ctx->state[0] >> (24 - i * 8)) & 0xff;
    hash[i + 4] = (ctx->state[1] >> (24 - i * 8)) & 0xff;
    hash[i + 8] = (ctx->state[2] >> (24 - i * 8)) & 0xff;
    hash[i + 12] = (ctx->state[3] >> (24 - i * 8)) & 0xff;
    hash[i + 16] = (ctx->state[4] >> (24 - i * 8)) & 0xff;
    hash[i + 20] = (ctx->state[5] >> (24 - i * 8)) & 0xff;
    hash[i + 24] = (ctx->state[6] >> (24 - i * 8)) & 0xff;
    hash[i + 28] = (ctx->state[7] >> (24 - i * 8)) & 0xff;
  }
}

static void print_sha(const char *label, const uint8_t hash[32]) {
  printf("%s=", label);
  for (int i = 0; i < 32; i++) {
    printf("%02x", hash[i]);
  }
  printf("\n");
}

static void segment_snr(const char *name, const int16_t *ref, const int16_t *dec, int delay,
                        int start, int end) {
  int a = start;
  int b = end - delay;
  if (b <= a) {
    printf("segment_snr %s skipped\n", name);
    return;
  }
  printf("segment_snr %s snr_db=%.2f energy_in=%.2f energy_out=%.2f samples=%d\n", name,
         snr_db(ref + a, dec + a + delay, b - a), energy(ref + a, b - a),
         energy(dec + a + delay, b - a), b - a);
}

static int encode_all(BeamioOpusEnc *enc, const int16_t *pcm, int total,
                      uint8_t *pktbuf, int pkt_stride, int *lens, int expect_bytes) {
  int frames = 0;
  for (int off = 0; off + FRAME_SAMPLES <= total; off += FRAME_SAMPLES) {
    uint8_t *out = pktbuf + (size_t)frames * (size_t)pkt_stride;
    int n = beamio_opus_encode(enc, pcm + off, FRAME_SAMPLES, out, MAX_PACKET);
    if (n < 0 || n > 200) {
      fprintf(stderr, "encode fail frame=%d n=%d\n", frames, n);
      return -1;
    }
    int nb = opus_packet_get_nb_samples(out, n, SAMPLE_RATE);
    if (nb != FRAME_SAMPLES) {
      fprintf(stderr, "opus_packet_get_nb_samples=%d want %d\n", nb, FRAME_SAMPLES);
      return -1;
    }
    if (expect_bytes >= 0 && n != expect_bytes) {
      fprintf(stderr, "packet bytes %d != expected %d at frame %d\n", n, expect_bytes, frames);
      return -1;
    }
    lens[frames] = n;
    frames++;
  }
  return frames;
}

static int run_bitrate(const int16_t *pcm, int bitrate, int expect_bytes, const char *tag,
                       int dump_packets) {
  int err = 0;
  BeamioOpusEnc *enc = beamio_opus_encoder_create(SAMPLE_RATE, CHANNELS, &err);
  if (!enc) {
    return 1;
  }
  if (beamio_opus_encoder_ctl_bitrate(enc, bitrate) != OPUS_OK ||
      beamio_opus_encoder_ctl_inband_fec(enc, 1) != OPUS_OK ||
      beamio_opus_encoder_ctl_packet_loss_perc(enc, 10) != OPUS_OK) {
    fprintf(stderr, "ctl fail\n");
    return 1;
  }
  const int max_frames = TOTAL_SAMPLES / FRAME_SAMPLES;
  int *lens = calloc((size_t)max_frames, sizeof(int));
  uint8_t *pktbuf = calloc((size_t)max_frames, MAX_PACKET);
  int16_t *decoded = calloc((size_t)TOTAL_SAMPLES, sizeof(int16_t));
  if (!lens || !pktbuf || !decoded) {
    return 1;
  }
  int frames = encode_all(enc, pcm, TOTAL_SAMPLES, pktbuf, MAX_PACKET, lens, expect_bytes);
  if (frames < 0) {
    return 1;
  }
  int min_b = 9999, max_b = 0;
  for (int i = 0; i < frames; i++) {
    if (lens[i] < min_b) {
      min_b = lens[i];
    }
    if (lens[i] > max_b) {
      max_b = lens[i];
    }
  }
  printf("%s bitrate=%d frames=%d packet_bytes_min=%d max=%d\n", tag, bitrate, frames, min_b,
         max_b);

  BeamioOpusDec *dec = beamio_opus_decoder_create(SAMPLE_RATE, CHANNELS, &err);
  for (int i = 0; i < frames; i++) {
    int n = beamio_opus_decode(dec, pktbuf + (size_t)i * MAX_PACKET, lens[i],
                               decoded + i * FRAME_SAMPLES, FRAME_SAMPLES, 0);
    if (n != FRAME_SAMPLES) {
      fprintf(stderr, "decode fail\n");
      return 1;
    }
  }
  int32_t lookahead = 0;
  beamio_opus_encoder_get_lookahead(enc, &lookahead);
  int delay = (int)lookahead;
  printf("%s lookahead=%d snr_full_db=%.2f\n", tag, delay,
         snr_db(pcm, decoded + delay, frames * FRAME_SAMPLES - delay));
  segment_snr("am_noise_0_20", pcm, decoded, delay, 0, SAMPLE_RATE * 20);
  segment_snr("silence_20_30", pcm, decoded, delay, SAMPLE_RATE * 20, SAMPLE_RATE * 30);
  segment_snr("sweep_30_40", pcm, decoded, delay, SAMPLE_RATE * 30, SAMPLE_RATE * 40);
  segment_snr("white_40_60", pcm, decoded, delay, SAMPLE_RATE * 40, TOTAL_SAMPLES);

  /* FEC on voiced AM segment (frames around 5s) */
  int f0 = (SAMPLE_RATE * 5) / FRAME_SAMPLES;
  BeamioOpusDec *dec_fec = beamio_opus_decoder_create(SAMPLE_RATE, CHANNELS, &err);
  int16_t tmp[FRAME_SAMPLES];
  if (beamio_opus_decode(dec_fec, pktbuf + (size_t)f0 * MAX_PACKET, lens[f0], tmp, FRAME_SAMPLES,
                         0) != FRAME_SAMPLES) {
    return 1;
  }
  int fec_n = beamio_opus_decode(dec_fec, pktbuf + (size_t)(f0 + 2) * MAX_PACKET, lens[f0 + 2],
                                 tmp, FRAME_SAMPLES, 1);
  if (fec_n != FRAME_SAMPLES) {
    fprintf(stderr, "fec fail %d\n", fec_n);
    return 1;
  }
  int nonzero = 0;
  for (int i = 0; i < FRAME_SAMPLES; i++) {
    if (tmp[i] != 0) {
      nonzero++;
    }
  }
  if (nonzero == 0) {
    fprintf(stderr, "FAIL FEC output all zero on voiced segment\n");
    return 1;
  }
  printf("%s decode_fec_ok samples=%d nonzero=%d\n", tag, fec_n, nonzero);

  BeamioOpusDec *dec_plc = beamio_opus_decoder_create(SAMPLE_RATE, CHANNELS, &err);
  if (beamio_opus_decode(dec_plc, pktbuf + (size_t)f0 * MAX_PACKET, lens[f0], tmp, FRAME_SAMPLES,
                         0) != FRAME_SAMPLES) {
    return 1;
  }
  int plc_n = beamio_opus_decode(dec_plc, NULL, 0, tmp, FRAME_SAMPLES, 0);
  if (plc_n != FRAME_SAMPLES) {
    fprintf(stderr, "plc fail\n");
    return 1;
  }
  printf("%s plc_ok samples=%d\n", tag, plc_n);

  if (dump_packets) {
    char pkt_path[512];
    char pcm_path[512];
    const char *dump_dir = getenv("BEAMIO_OPUS_SMOKE_DUMP_DIR");
    if (dump_dir != NULL && dump_dir[0] != '\0') {
      snprintf(pkt_path, sizeof(pkt_path), "%s/packets-24k.bin", dump_dir);
      snprintf(pcm_path, sizeof(pcm_path), "%s/decoded-24k-self.pcm", dump_dir);
    } else {
      snprintf(pkt_path, sizeof(pkt_path), "%s", "packets-24k.bin");
      snprintf(pcm_path, sizeof(pcm_path), "%s", "decoded-24k-self.pcm");
    }
    FILE *fp = fopen(pkt_path, "wb");
    if (!fp) {
      perror(pkt_path);
      return 1;
    }
    for (int i = 0; i < frames; i++) {
      uint16_t le = (uint16_t)lens[i];
      uint8_t hdr[2] = {(uint8_t)(le & 0xff), (uint8_t)((le >> 8) & 0xff)};
      fwrite(hdr, 1, 2, fp);
      fwrite(pktbuf + (size_t)i * MAX_PACKET, 1, (size_t)lens[i], fp);
    }
    fclose(fp);
    FILE *fp2 = fopen(pcm_path, "wb");
    if (!fp2) {
      perror(pcm_path);
      return 1;
    }
    fwrite(decoded, sizeof(int16_t), (size_t)(frames * FRAME_SAMPLES), fp2);
    fclose(fp2);
    printf("wrote %s and %s\n", pkt_path, pcm_path);
  }

  beamio_opus_encoder_destroy(enc);
  beamio_opus_decoder_destroy(dec);
  beamio_opus_decoder_destroy(dec_fec);
  beamio_opus_decoder_destroy(dec_plc);
  free(lens);
  free(pktbuf);
  free(decoded);
  return 0;
}

int main(void) {
  printf("beamio_opus_smoke D574-fixed D575b vector CBR seed=%u\n", SEED);
  int16_t *pcm = calloc((size_t)TOTAL_SAMPLES, sizeof(int16_t));
  if (!pcm) {
    return 1;
  }
  synthesize(pcm, TOTAL_SAMPLES);

  Sha256Ctx ctx;
  sha256_init(&ctx);
  sha256_update(&ctx, (const uint8_t *)pcm, 960 * sizeof(int16_t));
  uint8_t hash[32];
  sha256_final(&ctx, hash);
  print_sha("pcm_first_960_sha256", hash);

  if (run_bitrate(pcm, 16000, 120, "run16", 0) != 0) {
    return 1;
  }
  if (run_bitrate(pcm, 20000, 150, "run20", 0) != 0) {
    return 1;
  }
  if (run_bitrate(pcm, 24000, 180, "run24", 1) != 0) {
    return 1;
  }
  free(pcm);
  printf("SMOKE_PASS\n");
  return 0;
}
