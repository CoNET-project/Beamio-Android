/*
 * JNI glue for com.beamio.app.opus.BeamioOpusNative.
 * Thin Java_* trampolines only — encode policy lives in libbeamio_opus / Kotlin.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "beamio_opus_jni.h"

static BeamioOpusEnc *enc_from(jlong handle) {
  return (BeamioOpusEnc *)(intptr_t)handle;
}

static BeamioOpusDec *dec_from(jlong handle) {
  return (BeamioOpusDec *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderCreate(JNIEnv *env, jclass clazz,
                                                              jint sample_rate_hz, jint channels,
                                                              jintArray error_out) {
  (void)clazz;
  int32_t err = 0;
  BeamioOpusEnc *enc = beamio_opus_encoder_create((int32_t)sample_rate_hz, (int32_t)channels, &err);
  if (error_out != NULL) {
    jint e = (jint)err;
    (*env)->SetIntArrayRegion(env, error_out, 0, 1, &e);
  }
  return (jlong)(intptr_t)enc;
}

JNIEXPORT void JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderDestroy(JNIEnv *env, jclass clazz,
                                                               jlong handle) {
  (void)env;
  (void)clazz;
  beamio_opus_encoder_destroy(enc_from(handle));
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderSetBitrate(JNIEnv *env, jclass clazz,
                                                                  jlong handle, jint bitrate_bps) {
  (void)env;
  (void)clazz;
  return (jint)beamio_opus_encoder_ctl_bitrate(enc_from(handle), (int32_t)bitrate_bps);
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderSetInbandFec(JNIEnv *env, jclass clazz,
                                                                    jlong handle, jint enable) {
  (void)env;
  (void)clazz;
  return (jint)beamio_opus_encoder_ctl_inband_fec(enc_from(handle), (int32_t)enable);
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderSetPacketLossPerc(JNIEnv *env, jclass clazz,
                                                                         jlong handle,
                                                                         jint percent) {
  (void)env;
  (void)clazz;
  return (jint)beamio_opus_encoder_ctl_packet_loss_perc(enc_from(handle), (int32_t)percent);
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncoderGetLookahead(JNIEnv *env, jclass clazz,
                                                                    jlong handle,
                                                                    jintArray lookahead_out) {
  (void)clazz;
  int32_t la = 0;
  int32_t rc = beamio_opus_encoder_get_lookahead(enc_from(handle), &la);
  if (lookahead_out != NULL && rc >= 0) {
    jint v = (jint)la;
    (*env)->SetIntArrayRegion(env, lookahead_out, 0, 1, &v);
  }
  return (jint)rc;
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeEncode(JNIEnv *env, jclass clazz, jlong handle,
                                                       jshortArray pcm, jint frame_samples,
                                                       jbyteArray out, jint max_out_bytes) {
  (void)clazz;
  if (pcm == NULL || out == NULL) {
    return -1;
  }
  jsize pcm_len = (*env)->GetArrayLength(env, pcm);
  if (frame_samples <= 0 || pcm_len < frame_samples) {
    return -1;
  }
  jsize out_len = (*env)->GetArrayLength(env, out);
  if (max_out_bytes > out_len) {
    max_out_bytes = out_len;
  }
  jshort *pcm_ptr = (*env)->GetShortArrayElements(env, pcm, NULL);
  jbyte *out_ptr = (*env)->GetByteArrayElements(env, out, NULL);
  if (pcm_ptr == NULL || out_ptr == NULL) {
    if (pcm_ptr != NULL) {
      (*env)->ReleaseShortArrayElements(env, pcm, pcm_ptr, JNI_ABORT);
    }
    if (out_ptr != NULL) {
      (*env)->ReleaseByteArrayElements(env, out, out_ptr, JNI_ABORT);
    }
    return -1;
  }
  int32_t n = beamio_opus_encode(enc_from(handle), (const int16_t *)pcm_ptr, (int32_t)frame_samples,
                                 (uint8_t *)out_ptr, (int32_t)max_out_bytes);
  (*env)->ReleaseShortArrayElements(env, pcm, pcm_ptr, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, out, out_ptr, 0);
  return (jint)n;
}

JNIEXPORT jlong JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeDecoderCreate(JNIEnv *env, jclass clazz,
                                                              jint sample_rate_hz, jint channels,
                                                              jintArray error_out) {
  (void)clazz;
  int32_t err = 0;
  BeamioOpusDec *dec = beamio_opus_decoder_create((int32_t)sample_rate_hz, (int32_t)channels, &err);
  if (error_out != NULL) {
    jint e = (jint)err;
    (*env)->SetIntArrayRegion(env, error_out, 0, 1, &e);
  }
  return (jlong)(intptr_t)dec;
}

JNIEXPORT void JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeDecoderDestroy(JNIEnv *env, jclass clazz,
                                                               jlong handle) {
  (void)env;
  (void)clazz;
  beamio_opus_decoder_destroy(dec_from(handle));
}

JNIEXPORT jint JNICALL
Java_com_beamio_app_opus_BeamioOpusNative_nativeDecode(JNIEnv *env, jclass clazz, jlong handle,
                                                       jbyteArray data, jint data_len,
                                                       jshortArray pcm, jint frame_samples,
                                                       jint decode_fec) {
  (void)clazz;
  if (pcm == NULL || frame_samples <= 0) {
    return -1;
  }
  jsize pcm_len = (*env)->GetArrayLength(env, pcm);
  if (pcm_len < frame_samples) {
    return -1;
  }
  const uint8_t *packet = NULL;
  jbyte *data_ptr = NULL;
  if (data != NULL && data_len > 0) {
    jsize arr_len = (*env)->GetArrayLength(env, data);
    if (data_len > arr_len) {
      return -1;
    }
    data_ptr = (*env)->GetByteArrayElements(env, data, NULL);
    if (data_ptr == NULL) {
      return -1;
    }
    packet = (const uint8_t *)data_ptr;
  } else {
    data_len = 0;
    packet = NULL;
  }
  jshort *pcm_ptr = (*env)->GetShortArrayElements(env, pcm, NULL);
  if (pcm_ptr == NULL) {
    if (data_ptr != NULL) {
      (*env)->ReleaseByteArrayElements(env, data, data_ptr, JNI_ABORT);
    }
    return -1;
  }
  int32_t n = beamio_opus_decode(dec_from(handle), packet, (int32_t)data_len, (int16_t *)pcm_ptr,
                                 (int32_t)frame_samples, (int32_t)decode_fec);
  (*env)->ReleaseShortArrayElements(env, pcm, pcm_ptr, 0);
  if (data_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, data, data_ptr, JNI_ABORT);
  }
  return (jint)n;
}
