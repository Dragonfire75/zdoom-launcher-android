// libcrashlog.so - tiny native crash logger, loaded by BOTH processes of the APK:
//   * the launcher (NativeActivity, raylib UI)
//   * the engine host (:engine process, SDL + liblzdoom.so)
// The engine process is where lzdoom.so really crashes, so the logger must live there too.
// The log path is chosen by Java (CrashLog.java) from getExternalFilesDir()/getFilesDir(); it is never
// hardcoded, because /storage/emulated/0/Android/data/<pkg> cannot be created by native code on
// Android 11+ (that was why crash.log never appeared before).
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#define TAG "CrashLog"

static char g_path[600];
static char g_tag[32];
static struct sigaction g_old[NSIG];
static volatile sig_atomic_t g_in_handler = 0;

typedef int (*unwind_cb_t)(void *ctx, void *arg);
typedef int (*unwind_bt_t)(unwind_cb_t, void *);
typedef uintptr_t (*unwind_ip_t)(void *);
static unwind_bt_t g_unwind_bt = nullptr;   // resolved with dlsym at install time (no link dependency)
static unwind_ip_t g_unwind_ip = nullptr;

static void w(int fd, const char *s) {
    if (!s) return;
    size_t n = strlen(s);
    while (n > 0) { ssize_t r = write(fd, s, n); if (r <= 0) break; s += r; n -= (size_t)r; }
}
static void wnum(int fd, unsigned long v) {
    char b[24]; int i = 23; b[i] = 0;
    if (!v) b[--i] = '0';
    while (v && i > 0) { b[--i] = (char)('0' + v % 10); v /= 10; }
    w(fd, &b[i]);
}
static void whex(int fd, uintptr_t v) {
    char b[24]; int i = 23; b[i] = 0;
    if (!v) b[--i] = '0';
    while (v && i > 1) { b[--i] = "0123456789abcdef"[v & 15]; v >>= 4; }
    b[--i] = 'x'; b[--i] = '0';
    w(fd, &b[i]);
}

static const char *sig_name(int s) {
    switch (s) {
        case SIGSEGV: return "SIGSEGV";  case SIGABRT: return "SIGABRT";
        case SIGFPE:  return "SIGFPE";   case SIGILL:  return "SIGILL";
        case SIGBUS:  return "SIGBUS";   case SIGTRAP: return "SIGTRAP";
        case SIGSYS:  return "SIGSYS";   default:      return "SIGNAL";
    }
}

// "lib+0xoffset (symbol)" for an address, using dladdr
static void wsym(int fd, uintptr_t pc) {
    Dl_info di;
    memset(&di, 0, sizeof(di));
    whex(fd, pc);
    if (dladdr((void *)pc, &di) && di.dli_fname) {
        w(fd, "  "); w(fd, di.dli_fname);
        w(fd, "+"); whex(fd, pc - (uintptr_t)di.dli_fbase);
        if (di.dli_sname) { w(fd, " ("); w(fd, di.dli_sname); w(fd, ")"); }
    }
    w(fd, "\n");
}

struct BtState { int fd; int n; };
static int unwind_cb(void *ctx, void *arg) {
    BtState *st = (BtState *)arg;
    uintptr_t pc = g_unwind_ip ? g_unwind_ip(ctx) : 0;
    if (!pc || st->n >= 40) return 5;   // _URC_END_OF_STACK
    w(st->fd, "  #"); wnum(st->fd, (unsigned long)st->n++); w(st->fd, " pc ");
    wsym(st->fd, pc);
    return 0;                            // _URC_NO_REASON
}

// If the crash handler itself deadlocks (dladdr taking the linker lock while the crashing
// thread held it), the process would hang instead of dying. Force a hard exit after 2 s.
// CRASHLOG_WATCHDOG
static void watchdog(int) {
    const char *m = "\n=== crash handler timed out, forcing exit ===\n";
    ssize_t r = write(STDERR_FILENO, m, strlen(m));
    (void)r;
    _exit(134);   /* 128 + SIGABRT */
}

static void handler(int sig, siginfo_t *info, void *uctx) {
    if (g_in_handler) { signal(sig, SIG_DFL); raise(sig); return; }   // crashed inside the handler
    g_in_handler = 1;
    signal(SIGALRM, watchdog);          /* CRASHLOG_WATCHDOG */
    alarm(2);                           /* CRASHLOG_WATCHDOG */
    int fd = open(g_path, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd >= 0) {
        w(fd, "\n=== NATIVE CRASH (");  w(fd, g_tag); w(fd, ") ===\n");
        w(fd, "time: "); wnum(fd, (unsigned long)time(nullptr)); w(fd, " (unix)\n");
        w(fd, "signal: "); w(fd, sig_name(sig)); w(fd, " ("); wnum(fd, (unsigned long)sig); w(fd, ")");
        if (info) { w(fd, " code "); wnum(fd, (unsigned long)(info->si_code < 0 ? 0 : info->si_code)); w(fd, " fault addr "); whex(fd, (uintptr_t)info->si_addr); }
        w(fd, "\npid "); wnum(fd, (unsigned long)getpid()); w(fd, " tid "); wnum(fd, (unsigned long)gettid()); w(fd, "\n");
        char name[16] = {0};
        int cm = open("/proc/self/comm", O_RDONLY);
        if (cm >= 0) { ssize_t r = read(cm, name, sizeof(name) - 1); if (r > 0) name[r - 1 < 0 ? 0 : r - 1] = 0; close(cm); }
        w(fd, "thread: "); w(fd, name); w(fd, "\n");

        uintptr_t pc = 0, sp = 0, lr = 0;
#if defined(__aarch64__)
        if (uctx) { ucontext_t *uc = (ucontext_t *)uctx; pc = uc->uc_mcontext.pc; sp = uc->uc_mcontext.sp; lr = uc->uc_mcontext.regs[30]; }
#elif defined(__arm__)
        if (uctx) { ucontext_t *uc = (ucontext_t *)uctx; pc = uc->uc_mcontext.arm_pc; sp = uc->uc_mcontext.arm_sp; lr = uc->uc_mcontext.arm_lr; }
#endif
        if (pc) { w(fd, "crash pc: "); wsym(fd, pc); }
        if (lr) { w(fd, "caller lr: "); wsym(fd, lr); }
        if (g_unwind_bt && g_unwind_ip) {
            w(fd, "backtrace:\n");
            BtState st = { fd, 0 };
            g_unwind_bt(unwind_cb, &st);
        } else if (sp) {
            // No unwinder available: scan the rest of the current stack page for return addresses.
            w(fd, "stack scan (candidates, innermost first):\n");
            uintptr_t end = (sp | 0xFFF) + 1;
            int shown = 0;
            for (uintptr_t p = sp & ~(uintptr_t)(sizeof(void *) - 1); p + sizeof(void *) <= end && shown < 24; p += sizeof(void *)) {
                uintptr_t v = *(uintptr_t *)p;
                Dl_info di;
                if (v > 0x10000 && dladdr((void *)v, &di) && di.dli_fname && di.dli_sname) {
                    w(fd, "  "); wsym(fd, v); shown++;
                }
            }
        }
        w(fd, "=== END ===\n");
        fsync(fd);
        close(fd);
        // Record the crash moment in a side file. CrashLog.collectEngineDeath() reads it
        // instead of crash.log's mtime, which any later append() would move forward and
        // so would defeat the "crash within 15 s of start = early crash" test.
        {
            char side[700];
            snprintf(side, sizeof side, "%s.last_crash", g_path);
            int sf = open(side, O_WRONLY | O_CREAT, 0644);
            if (sf >= 0) { time_t now = time(nullptr); (void)!write(sf, &now, sizeof now); close(sf); }
        }
        alarm(0);                       /* CRASHLOG_WATCHDOG */
    }
    __android_log_print(ANDROID_LOG_FATAL, TAG, "%s: fatal %s, details in %s", g_tag, sig_name(sig), g_path);

    // Chain to whatever was installed before us (debuggerd's tombstone handler), else die normally.
    struct sigaction *old = &g_old[sig];
    if (old->sa_flags & SA_SIGINFO) {
        if (old->sa_sigaction) { old->sa_sigaction(sig, info, uctx); return; }
    } else if (old->sa_handler && old->sa_handler != SIG_DFL && old->sa_handler != SIG_IGN) {
        old->sa_handler(sig); return;
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

extern "C" JNIEXPORT void JNICALL
Java_com_raylib_zdoom_launcher_CrashLog_nativeInstall(JNIEnv *env, jclass, jstring jpath, jstring jtag) {
    if (g_path[0]) return;   // once per process
    const char *p = env->GetStringUTFChars(jpath, nullptr);
    const char *t = env->GetStringUTFChars(jtag, nullptr);
    strncpy(g_path, p ? p : "", sizeof(g_path) - 1);
    strncpy(g_tag, t ? t : "app", sizeof(g_tag) - 1);
    if (p) env->ReleaseStringUTFChars(jpath, p);
    if (t) env->ReleaseStringUTFChars(jtag, t);

    g_unwind_bt = (unwind_bt_t)dlsym(RTLD_DEFAULT, "_Unwind_Backtrace");
    g_unwind_ip = (unwind_ip_t)dlsym(RTLD_DEFAULT, "_Unwind_GetIP");

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;   // bionic gives every thread an alternate stack
    sigemptyset(&sa.sa_mask);
    // SIGSYS is also owned by debuggerd on some Android versions; chaining with a stale ucontext can abort.
    // Re-add if you specifically need seccomp-bpf crash reports.
    const int sigs[] = { SIGSEGV, SIGABRT, SIGFPE, SIGILL, SIGBUS, SIGTRAP };
    for (int s : sigs) sigaction(s, &sa, &g_old[s]);
    __android_log_print(ANDROID_LOG_INFO, TAG, "%s: crash handler installed, log %s", g_tag, g_path);
}

// Loads the engine library the same way SDL will (dlopen) and checks the entry symbol, returning the exact
// linker message on failure. SDL itself only prints these to logcat and then silently closes the activity.
// The library stays loaded on success, so SDL's own dlopen() of the same path just reuses it.
extern "C" JNIEXPORT jstring JNICALL
Java_com_raylib_zdoom_launcher_CrashLog_nativeProbe(JNIEnv *env, jclass, jstring jpath, jstring jsym) {
    const char *p = env->GetStringUTFChars(jpath, nullptr);
    const char *sy = env->GetStringUTFChars(jsym, nullptr);
    char msg[1200]; msg[0] = 0;
    void *h = dlopen(p, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        const char *e = dlerror();
        snprintf(msg, sizeof msg, "dlopen failed: %s", e ? e : "unknown error");
    } else if (!dlsym(h, sy)) {
        snprintf(msg, sizeof msg, "%s loaded, but it does not export %s (the engine must be built as a shared library whose main() is SDL_main)", p, sy);
    }
    env->ReleaseStringUTFChars(jpath, p);
    env->ReleaseStringUTFChars(jsym, sy);
    return msg[0] ? env->NewStringUTF(msg) : nullptr;
}

// The engine prints its whole console (IWAD search, "Resolution: ...", I_FatalError text, ...) with fputs(stdout),
// and Android throws stdout/stderr away. That is why a failed start looked like a silent black screen: the real
// error message existed but nobody could read it. Point fd 1 and 2 at a file and switch them to unbuffered so the
// text is on disk even if the process is killed a moment later.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_raylib_zdoom_launcher_CrashLog_nativeRedirectStdio(JNIEnv *env, jclass, jstring jpath) {
    const char *p = env->GetStringUTFChars(jpath, nullptr);
    // O_TRUNC + O_APPEND is deliberate: the engine's console file is truncated when the
    // engine process starts, and every subsequent write appends. Do not split this into
    // two opens -- the engine writes with fputs(stdout) and the fd must stay O_APPEND.
    int fd = p ? open(p, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0644) : -1;
    if (p) env->ReleaseStringUTFChars(jpath, p);
    if (fd < 0) return JNI_FALSE;
    fflush(stdout); fflush(stderr);
    dup2(fd, STDOUT_FILENO);
    dup2(fd, STDERR_FILENO);
    if (fd > STDERR_FILENO) close(fd);
    setvbuf(stdout, nullptr, _IONBF, 0);
    setvbuf(stderr, nullptr, _IONBF, 0);
    return JNI_TRUE;
}
