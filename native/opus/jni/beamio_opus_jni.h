/* Minimal Beamio Opus JNI-facing C API (also usable from a host smoke harness). */
#ifndef BEAMIO_OPUS_JNI_H
#define BEAMIO_OPUS_JNI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct BeamioOpusEnc BeamioOpusEnc;
typedef struct BeamioOpusDec BeamioOpusDec;

/* Create encoder: VoIP application, PCM sample rate Hz, channels (1 or 2). */
BeamioOpusEnc *beamio_opus_encoder_create(int32_t sample_rate_hz, int32_t channels,
                                          int32_t *error_out);

void beamio_opus_encoder_destroy(BeamioOpusEnc *enc);

/* bitrate_bps: e.g. 16000..24000. Returns opus error code (<0) or OPUS_OK. */
int32_t beamio_opus_encoder_ctl_bitrate(BeamioOpusEnc *enc, int32_t bitrate_bps);
int32_t beamio_opus_encoder_ctl_inband_fec(BeamioOpusEnc *enc, int32_t enable);
int32_t beamio_opus_encoder_ctl_packet_loss_perc(BeamioOpusEnc *enc, int32_t percent);
/* Generic int SET ctl (request id + value). For GET helpers see get_lookahead. */
int32_t beamio_opus_encoder_ctl(BeamioOpusEnc *enc, int32_t request, int32_t value);
int32_t beamio_opus_encoder_get_lookahead(BeamioOpusEnc *enc, int32_t *lookahead_out);

/* Encode frame_samples_per_channel PCM (int16 interleaved). Returns bytes written or <0. */
int32_t beamio_opus_encode(BeamioOpusEnc *enc, const int16_t *pcm,
                           int32_t frame_samples_per_channel, uint8_t *out,
                           int32_t max_out_bytes);

BeamioOpusDec *beamio_opus_decoder_create(int32_t sample_rate_hz, int32_t channels,
                                          int32_t *error_out);

void beamio_opus_decoder_destroy(BeamioOpusDec *dec);

int32_t beamio_opus_decoder_ctl(BeamioOpusDec *dec, int32_t request, int32_t value);

/*
 * Decode one packet into pcm (int16 interleaved).
 * If data is NULL / len==0, runs PLC for frame_samples_per_channel.
 * If decode_fec!=0, attempts FEC recovery using the provided packet.
 * Returns samples-per-channel written, or <0 on error.
 */
int32_t beamio_opus_decode(BeamioOpusDec *dec, const uint8_t *data, int32_t len,
                           int16_t *pcm, int32_t frame_samples_per_channel,
                           int32_t decode_fec);

#ifdef __cplusplus
}
#endif

#endif /* BEAMIO_OPUS_JNI_H */
