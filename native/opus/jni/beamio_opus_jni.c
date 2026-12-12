#include "beamio_opus_jni.h"

#include <stdlib.h>
#include <string.h>

#include "opus.h"

/* Product hard limits — not caller-configurable. */
enum {
  BEAMIO_OPUS_MAX_PACKET_BYTES = 200,
  BEAMIO_OPUS_COMPLEXITY = 5
};

struct BeamioOpusEnc {
  OpusEncoder *enc;
};

struct BeamioOpusDec {
  OpusDecoder *dec;
};

BeamioOpusEnc *beamio_opus_encoder_create(int32_t sample_rate_hz, int32_t channels,
                                          int32_t *error_out) {
  int err = OPUS_OK;
  BeamioOpusEnc *wrap = (BeamioOpusEnc *)calloc(1, sizeof(BeamioOpusEnc));
  if (!wrap) {
    if (error_out) {
      *error_out = OPUS_ALLOC_FAIL;
    }
    return NULL;
  }
  wrap->enc = opus_encoder_create(sample_rate_hz, channels, OPUS_APPLICATION_VOIP, &err);
  if (error_out) {
    *error_out = err;
  }
  if (err != OPUS_OK || !wrap->enc) {
    free(wrap);
    return NULL;
  }
  /* Hard-lock CBR + complexity at create (c9 / D574b). */
  if (opus_encoder_ctl(wrap->enc, OPUS_SET_VBR(0)) != OPUS_OK ||
      opus_encoder_ctl(wrap->enc, OPUS_SET_COMPLEXITY(BEAMIO_OPUS_COMPLEXITY)) != OPUS_OK) {
    opus_encoder_destroy(wrap->enc);
    free(wrap);
    if (error_out) {
      *error_out = OPUS_INTERNAL_ERROR;
    }
    return NULL;
  }
  return wrap;
}

void beamio_opus_encoder_destroy(BeamioOpusEnc *enc) {
  if (!enc) {
    return;
  }
  if (enc->enc) {
    opus_encoder_destroy(enc->enc);
  }
  free(enc);
}

int32_t beamio_opus_encoder_ctl_bitrate(BeamioOpusEnc *enc, int32_t bitrate_bps) {
  if (!enc || !enc->enc) {
    return OPUS_BAD_ARG;
  }
  return opus_encoder_ctl(enc->enc, OPUS_SET_BITRATE(bitrate_bps));
}

int32_t beamio_opus_encoder_ctl_inband_fec(BeamioOpusEnc *enc, int32_t enable) {
  if (!enc || !enc->enc) {
    return OPUS_BAD_ARG;
  }
  return opus_encoder_ctl(enc->enc, OPUS_SET_INBAND_FEC(enable ? 1 : 0));
}

int32_t beamio_opus_encoder_ctl_packet_loss_perc(BeamioOpusEnc *enc, int32_t percent) {
  if (!enc || !enc->enc) {
    return OPUS_BAD_ARG;
  }
  return opus_encoder_ctl(enc->enc, OPUS_SET_PACKET_LOSS_PERC(percent));
}

int32_t beamio_opus_encoder_ctl(BeamioOpusEnc *enc, int32_t request, int32_t value) {
  if (!enc || !enc->enc) {
    return OPUS_BAD_ARG;
  }
  return opus_encoder_ctl(enc->enc, request, value);
}

int32_t beamio_opus_encoder_get_lookahead(BeamioOpusEnc *enc, int32_t *lookahead_out) {
  if (!enc || !enc->enc || !lookahead_out) {
    return OPUS_BAD_ARG;
  }
  return opus_encoder_ctl(enc->enc, OPUS_GET_LOOKAHEAD(lookahead_out));
}

int32_t beamio_opus_encode(BeamioOpusEnc *enc, const int16_t *pcm,
                           int32_t frame_samples_per_channel, uint8_t *out,
                           int32_t max_out_bytes) {
  if (!enc || !enc->enc || !pcm || !out) {
    return OPUS_BAD_ARG;
  }
  /* Always encode with max_data_bytes=200; caller buffer must be large enough. */
  if (max_out_bytes < BEAMIO_OPUS_MAX_PACKET_BYTES) {
    return OPUS_BAD_ARG;
  }
  return opus_encode(enc->enc, pcm, frame_samples_per_channel, out,
                     BEAMIO_OPUS_MAX_PACKET_BYTES);
}

BeamioOpusDec *beamio_opus_decoder_create(int32_t sample_rate_hz, int32_t channels,
                                          int32_t *error_out) {
  int err = OPUS_OK;
  BeamioOpusDec *wrap = (BeamioOpusDec *)calloc(1, sizeof(BeamioOpusDec));
  if (!wrap) {
    if (error_out) {
      *error_out = OPUS_ALLOC_FAIL;
    }
    return NULL;
  }
  wrap->dec = opus_decoder_create(sample_rate_hz, channels, &err);
  if (error_out) {
    *error_out = err;
  }
  if (err != OPUS_OK || !wrap->dec) {
    free(wrap);
    return NULL;
  }
  return wrap;
}

void beamio_opus_decoder_destroy(BeamioOpusDec *dec) {
  if (!dec) {
    return;
  }
  if (dec->dec) {
    opus_decoder_destroy(dec->dec);
  }
  free(dec);
}

int32_t beamio_opus_decoder_ctl(BeamioOpusDec *dec, int32_t request, int32_t value) {
  if (!dec || !dec->dec) {
    return OPUS_BAD_ARG;
  }
  return opus_decoder_ctl(dec->dec, request, value);
}

int32_t beamio_opus_decode(BeamioOpusDec *dec, const uint8_t *data, int32_t len,
                           int16_t *pcm, int32_t frame_samples_per_channel,
                           int32_t decode_fec) {
  if (!dec || !dec->dec || !pcm || frame_samples_per_channel <= 0) {
    return OPUS_BAD_ARG;
  }
  return opus_decode(dec->dec, data, len, pcm, frame_samples_per_channel,
                     decode_fec ? 1 : 0);
}
