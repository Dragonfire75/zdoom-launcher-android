#include "cpu-features.h"
#include <sys/auxv.h>
#include <unistd.h>

#ifndef HWCAP_VFPv3
#define HWCAP_VFPv3 (1 << 13)
#endif
#ifndef HWCAP_NEON
#define HWCAP_NEON  (1 << 12)
#endif
#ifndef HWCAP_VFPv4
#define HWCAP_VFPv4 (1 << 16)
#endif
#ifndef HWCAP_IDIVA
#define HWCAP_IDIVA (1 << 17)
#endif
#ifndef HWCAP_IDIVT
#define HWCAP_IDIVT (1 << 18)
#endif

uint64_t android_getCpuFeatures(void) {
    uint64_t result = ANDROID_CPU_ARM_FEATURE_ARMv7;
    unsigned long hwcaps = getauxval(AT_HWCAP);

    if (hwcaps & HWCAP_VFPv3) {
        result |= ANDROID_CPU_ARM_FEATURE_VFPv3;
    }
    if (hwcaps & HWCAP_NEON) {
        result |= ANDROID_CPU_ARM_FEATURE_NEON;
    }
    if (hwcaps & HWCAP_VFPv4) {
        result |= ANDROID_CPU_ARM_FEATURE_VFP_FMA | ANDROID_CPU_ARM_FEATURE_NEON_FMA;
    }
    if (hwcaps & HWCAP_IDIVA) {
        result |= ANDROID_CPU_ARM_FEATURE_IDIV_ARM;
    }
    if (hwcaps & HWCAP_IDIVT) {
        result |= ANDROID_CPU_ARM_FEATURE_IDIV_THUMB2;
    }

    return result;
}

int android_getCpuCount(void) {
    int count = (int)sysconf(_SC_NPROCESSORS_ONLN);
    return count > 0 ? count : 1;
}