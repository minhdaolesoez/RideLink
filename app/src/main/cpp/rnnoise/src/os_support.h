/*
 * Minimal os_support.h shim for the vendored RNNoise v0.2 runtime.
 *
 * The upstream v0.2 source tarball references this header from vec.h and
 * vec_neon.h but does not ship it (it normally comes from libopus). The
 * runtime sources only need OPUS_CLEAR here; opus_alloc/opus_free are defined
 * by kiss_fft.h.
 */
#ifndef OS_SUPPORT_H
#define OS_SUPPORT_H

#include <string.h>

#ifndef OPUS_CLEAR
#define OPUS_CLEAR(dst, n) memset((dst), 0, (n) * sizeof(*(dst)))
#endif

#ifndef OPUS_COPY
#define OPUS_COPY(dst, src, n) memcpy((dst), (src), (n) * sizeof(*(dst)))
#endif

#endif /* OS_SUPPORT_H */
