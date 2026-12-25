// Termux's toolchain can wrap fopen, leaving an unresolved __real_fopen
// reference in libmain.so. bionic has no such symbol, so provide it here.
#include <cstdio>
extern "C" FILE *__real_fopen(const char *path, const char *mode) {
    return std::fopen(path, mode);
}