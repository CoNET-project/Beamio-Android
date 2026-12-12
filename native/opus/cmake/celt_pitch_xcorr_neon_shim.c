/*
 * Opus 1.6.1 CMake enables ARM NEON for FIXED_POINT but does not compile
 * celt/arm/celt_pitch_xcorr_arm*.S (autotools/meson only). Shim → C fallback.
 * Read-only pattern from d574 Android seat; adapted for iOS XCFramework wrap.
 */
#ifdef HAVE_CONFIG_H
#include "config.h"
#endif

#include "pitch.h"

#if defined(FIXED_POINT) && (defined(OPUS_ARM_MAY_HAVE_NEON) || defined(OPUS_ARM_PRESUME_NEON))
opus_val32 celt_pitch_xcorr_neon(const opus_val16 *_x, const opus_val16 *_y,
                                 opus_val32 *xcorr, int len, int max_pitch,
                                 int arch)
{
  return celt_pitch_xcorr_c(_x, _y, xcorr, len, max_pitch, arch);
}
#endif
