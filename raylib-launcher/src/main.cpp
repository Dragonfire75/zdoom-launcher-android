// ZDoom Raylib launcher - C++/raylib UI that starts liblzdoom.so.
//
// How the engine is started: raylib's NativeActivity cannot host SDL2 itself (SDL needs its Java glue), so
// "PLAY" asks LauncherActivity (Java, over JNI) to open EngineHostActivity in a separate :engine process.
// That process loads libSDL2.so + liblzdoom.so and calls SDL_main with the arguments built here.
//
// Crash logging lives in libcrashlog.so + CrashLog.java (log path chosen by Java, never hardcoded).
#include "raylib.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <set>
#include <string>
#include <sys/stat.h>
#include <utime.h>
#include <sys/statvfs.h>
#include <unistd.h>
#include <ctime>
#include <vector>

#if defined(__ANDROID__)
#include <jni.h>
#include <android/log.h>
#include "android_native_app_glue.h"
extern "C" struct android_app *GetAndroidApp(void);   // defined in raylib's rcore_android.c
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ZDoomRaylib", __VA_ARGS__)
#else
#define LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#endif

// ------------------------------------------------------------------------------------------------ JNI bridge
#if defined(__ANDROID__)
struct Jni {
    JNIEnv *env = nullptr; jobject obj = nullptr; jclass cls = nullptr;
    Jni() {
        android_app *app = GetAndroidApp();
        if (!app || !app->activity) return;
        JavaVM *vm = app->activity->vm;
        if (vm->GetEnv((void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED) vm->AttachCurrentThread(&env, nullptr);
        obj = app->activity->clazz;                       // the LauncherActivity instance
        if (env && obj) cls = env->GetObjectClass(obj);
    }
    bool ok() const { return env && obj && cls; }
    void clear() { if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); } }
    std::string str(jstring s) {
        if (!s) return "";
        const char *c = env->GetStringUTFChars(s, nullptr);
        std::string r = c ? c : "";
        if (c) env->ReleaseStringUTFChars(s, c);
        env->DeleteLocalRef(s);
        return r;
    }
    std::string callStr(const char *name) {
        if (!ok()) return "";
        jmethodID m = env->GetMethodID(cls, name, "()Ljava/lang/String;");
        if (!m) { clear(); return ""; }
        std::string r = str((jstring)env->CallObjectMethod(obj, m)); clear(); return r;
    }
    void callVoid(const char *name) {
        if (!ok()) return;
        jmethodID m = env->GetMethodID(cls, name, "()V");
        if (m) env->CallVoidMethod(obj, m);
        clear();
    }
    bool callBool(const char *name) {
        if (!ok()) return false;
        jmethodID m = env->GetMethodID(cls, name, "()Z");
        bool r = m && env->CallBooleanMethod(obj, m);
        clear(); return r;
    }
    void callVoidStr(const char *name, const std::string &arg) {
        if (!ok()) return;
        jmethodID m = env->GetMethodID(cls, name, "(Ljava/lang/String;)V");
        if (m) {
            jstring s = env->NewStringUTF(arg.c_str());
            env->CallVoidMethod(obj, m, s);
            env->DeleteLocalRef(s);
        }
        clear();
    }
    void pick(int mode) {
        if (!ok()) return;
        jmethodID m = env->GetMethodID(cls, "pickFiles", "(I)V");
        if (m) env->CallVoidMethod(obj, m, (jint)mode);
        clear();
    }
    void startEngine(const std::string &lib, const std::string &sdl, const std::vector<std::string> &args) {
        if (!ok()) return;
        jmethodID m = env->GetMethodID(cls, "startEngine", "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V");
        if (!m) { clear(); return; }
        jclass sc = env->FindClass("java/lang/String");
        jobjectArray arr = env->NewObjectArray((jsize)args.size(), sc, nullptr);
        for (size_t i = 0; i < args.size(); i++) {
            jstring s = env->NewStringUTF(args[i].c_str());
            env->SetObjectArrayElement(arr, (jsize)i, s);
            env->DeleteLocalRef(s);
        }
        jstring jl = env->NewStringUTF(lib.c_str()), js = env->NewStringUTF(sdl.c_str());
        env->CallVoidMethod(obj, m, jl, js, arr);
        clear();
    }
};
#else
struct Jni {
    bool ok() const { return false; }
    std::string callStr(const char *) { return ""; }
    void callVoid(const char *) {}
    bool callBool(const char *) { return false; }
    void pick(int) {}
    void callVoidStr(const char *, const std::string &) {}
    void startEngine(const std::string &, const std::string &, const std::vector<std::string> &) {}
};
#endif

// ------------------------------------------------------------------------------------------------ state
enum Tab { TAB_PLAY, TAB_GAMES, TAB_FILES, TAB_ENGINE, TAB_PROFILES, TAB_CONTROLS, TAB_SETTINGS, TAB_ENGINELOG, TAB_FOLDERS, TAB_LOG, TAB_COUNT };
static const char *TAB_NAMES[TAB_COUNT] = { "PLAY", "GAMES", "FILES", "ENGINE", "PROFILES", "CONTROLS", "SETTINGS", "ENGINE LOG", "FOLDERS", "CRASH LOG" };

struct Entry { std::string name, path; bool iwad; };
struct Engine { bool ok = false; std::string lib, sdl, dir, report; };

static std::string wadDir, selFile, profileDir;
static std::string internalDir;
static std::string cfgDir, saveDirSel, cfgDirDefault, saveDirDefault;
static std::string iwadSel;
static std::vector<std::string> modSel;
static bool modHas(const std::string &p) { return std::find(modSel.begin(), modSel.end(), p) != modSel.end(); }
static int skill = 3;
static Engine engine;
static std::vector<Entry> files;
static std::string logText, logStamp;
static bool hasLog = false;
static std::string toast;
static double toastUntil = 0;

static void say(const std::string &s) { toast = s; toastUntil = GetTime() + 5.0; LOGI("%s", s.c_str()); }

static std::vector<std::string> splitLines(const std::string &s) {
    std::vector<std::string> out; size_t a = 0;
    while (a <= s.size()) { size_t b = s.find('\n', a); if (b == std::string::npos) b = s.size(); out.push_back(s.substr(a, b - a)); a = b + 1; }
    return out;
}
static std::string lower(std::string s) { for (auto &c : s) c = (char)tolower((unsigned char)c); return s; }
static bool isFile(const std::string &p) { struct stat st; return stat(p.c_str(), &st) == 0 && S_ISREG(st.st_mode); }
static void mkdirs(const std::string &p) { std::string cur; for (size_t i = 0; i < p.size(); i++) { cur += p[i]; if ((p[i] == '/' || i + 1 == p.size()) && cur.size() > 1) mkdir(cur.c_str(), 0770); } }

static void saveSel() {
    FILE *f = fopen(selFile.c_str(), "w"); if (!f) return;
    fprintf(f, "skill=%d\niwad=%s\n", skill, iwadSel.c_str());
    for (auto &m : modSel) fprintf(f, "mod=%s\n", m.c_str());
    fclose(f);
}
static void loadSel() {
    FILE *f = fopen(selFile.c_str(), "r"); if (!f) return;
    char line[2048];
    while (fgets(line, sizeof line, f)) {
        std::string l = line; while (!l.empty() && (l.back() == '\n' || l.back() == '\r')) l.pop_back();
        if (l.rfind("skill=", 0) == 0) skill = std::max(1, std::min(5, atoi(l.c_str() + 6)));
        else if (l.rfind("iwad=", 0) == 0) iwadSel = l.substr(5);
        else if (l.rfind("mod=", 0) == 0) modSel.push_back(l.substr(4));
    }
    fclose(f);
}

// The selection (IWAD, skill, mod load order) is stored PER PROFILE. Java owns the path (it knows the
// active profile); whenever it changes we load that profile's list. A profile that has no file yet
// inherits what is on screen and saves it, so nobody loses their list on update.
static void syncSel(Jni &j) {
    std::string p = j.callStr("selectionPath");
    if (p.empty() || p == selFile) return;
    bool had = isFile(p);
    selFile = p;
    if (had) { modSel.clear(); iwadSel.clear(); loadSel(); }
    else saveSel();
}

static void refreshEngine(Jni &j) {
    std::string r = j.callStr("resolveEngine");
    auto ls = splitLines(r);
    engine = Engine();
    if (ls.size() < 4) { engine.report = "Could not query the launcher (JNI unavailable)."; return; }
    engine.ok = ls[0] == "OK"; engine.lib = ls[1]; engine.sdl = ls[2]; engine.dir = ls[3];
    for (size_t i = 4; i < ls.size(); i++) engine.report += ls[i] + (i + 1 < ls.size() ? "\n" : "");
}

static std::string modDirCached;   // last value read from Java, for the GAMES tab header
static bool modDirInPlace = false;

static void refreshModDir(Jni &j) {
    std::string v = j.callStr("modDir");
    modDirCached = v.empty() ? wadDir : v;
    modDirInPlace = j.callBool("modDirInPlace");
}

static void refreshFiles() {
    files.clear();
    const std::string &scan = modDirCached.empty() ? wadDir : modDirCached;
    DIR *d = opendir(scan.c_str());
    if (d) {
        while (dirent *e = readdir(d)) {
            std::string n = e->d_name;
            if (n.empty() || n[0] == '.') continue;
            std::string p = scan + "/" + n, ext = lower(n.substr(n.find_last_of('.') == std::string::npos ? n.size() : n.find_last_of('.') + 1));
            if (!isFile(p)) continue;
            bool iwad = false;
            if (ext == "ipk3" || ext == "ipk7") iwad = true;
            else if (ext == "wad") { FILE *f = fopen(p.c_str(), "rb"); char h[4] = {0}; if (f) { if (fread(h, 1, 4, f) != 4) h[0] = 0; fclose(f); } iwad = !strncmp(h, "IWAD", 4); }
            else if (ext != "pk3" && ext != "pk7" && ext != "zip" && ext != "deh" && ext != "bex") continue;
            files.push_back({ n, p, iwad });
        }
        closedir(d);
    }
    std::sort(files.begin(), files.end(), [](const Entry &a, const Entry &b) { return lower(a.name) < lower(b.name); });
    if (!iwadSel.empty() && !isFile(iwadSel)) iwadSel.clear();
    modSel.erase(std::remove_if(modSel.begin(), modSel.end(), [](const std::string &m) { return !isFile(m); }), modSel.end());
    if (iwadSel.empty()) for (auto &f : files) if (f.iwad) { iwadSel = f.path; break; }
}

static void refreshLog(Jni &j) { hasLog = j.callBool("hasLog"); logText = hasLog ? j.callStr("readLog") : ""; }

static bool iniLooksValid(const std::string &text) {
    if (text.find('\0') != std::string::npos) return false;
    bool seenSection = false;
    for (auto l : splitLines(text)) {
        while (!l.empty() && (l.back() == '\r' || l.back() == ' ' || l.back() == '\t')) l.pop_back();
        size_t a = l.find_first_not_of(" \t"); if (a == std::string::npos) continue;
        l = l.substr(a);
        if (l[0] == ';' || l[0] == '#') continue;
        if (l[0] == '[') { if (l.find(']') == std::string::npos) return false; seenSection = true; continue; }
        if (!seenSection) return false;
    }
    return true;
}

static const int ENGINE_LASTRUN = 225;
static bool normalizeLastRun(std::string &text) {
    std::vector<std::string> lines = splitLines(text);
    bool inLast = false, changed = false;
    for (auto &l : lines) {
        std::string t = l;
        size_t a = t.find_first_not_of(" \t"); if (a == std::string::npos) continue;
        t = t.substr(a);
        if (t[0] == '[') { inLast = t.compare(0, 9, "[LastRun]") == 0; continue; }
        if (!inLast) continue;
        if (t.compare(0, 7, "Version") != 0) continue;
        size_t eq = t.find('=');
        if (eq == std::string::npos || t.substr(7, eq - 7).find_first_not_of(" \t") != std::string::npos) continue;
        if (atof(t.c_str() + eq + 1) < ENGINE_LASTRUN) { l = "Version=" + std::to_string(ENGINE_LASTRUN); changed = true; }
    }
    if (!changed) return false;
    text.clear();
    for (auto &l : lines) { text += l; text += "\n"; }
    return true;
}

static void repairIni(const std::string &ini) {
    std::string text; bool exists = false;
    if (FILE *f = fopen(ini.c_str(), "rb")) { exists = true; char b[4096]; size_t n; while ((n = fread(b, 1, sizeof b, f)) > 0) text.append(b, n); fclose(f); }
    if (exists && !text.empty() && !iniLooksValid(text)) {
        // Keep only the newest .bad file so a crash loop does not fill the folder.
        std::string dir = ini.substr(0, ini.find_last_of('/'));
        if (DIR *d = opendir(dir.c_str())) {
            while (dirent *e = readdir(d)) {
                std::string n = e->d_name;
                if (n.rfind("engine.ini.bad", 0) == 0 || n == "engine.ini.bad")
                    remove((dir + "/" + n).c_str());
            }
            closedir(d);
        }
        std::string bad = ini + ".bad";
        remove(bad.c_str());
        rename(ini.c_str(), bad.c_str());
        say("engine.ini was damaged - recreated (old one kept as engine.ini.bad).");
        return;
    }
    if (exists && normalizeLastRun(text)) {
        if (FILE *f = fopen(ini.c_str(), "wb")) { fwrite(text.data(), 1, text.size(), f); fclose(f); say("engine.ini had an old [LastRun] Version - raised to " + std::to_string(ENGINE_LASTRUN) + " (skips the legacy config migration that crashed the engine)."); }
    }
}

// Older launcher versions bound E, R, F5-F12 ... at every start; the engine archived those into engine.ini, where they keep
// overriding the engine's and the mods' own defaults (E = jump, R = reload, F6 = quicksave ...). Remove exactly those
// lines, once (only [<game>.Bindings] sections, only when the value is the one the old launcher wrote).
static void dropOldLauncherBinds(const std::string &ini, const std::string &flag) {
    if (isFile(flag) || !isFile(ini)) return;
    std::string text;
    if (FILE *f = fopen(ini.c_str(), "rb")) { char b[4096]; size_t n; while ((n = fread(b, 1, sizeof b, f)) > 0) text.append(b, n); fclose(f); } else return;
    static const char *OLD[][2] = {
        {"E","weapnext"},{"R","weapprev"},{"F5","quicksave"},{"F9","quickload"},{"F6","god"},{"F7","noclip"},
        {"F8","give all"},{"F10","give health; give armor; give weapons"},{"F11","fly"},{"F12","freeze"} };
    std::string out; bool inBind = false; int removed = 0;
    size_t pos = 0;
    while (pos < text.size()) {
        size_t e = text.find('\n', pos);
        std::string ln = text.substr(pos, e == std::string::npos ? std::string::npos : e - pos);
        pos = e == std::string::npos ? text.size() : e + 1;
        std::string t = ln; while (!t.empty() && (t.back() == '\r' || t.back() == ' ')) t.pop_back();
        bool drop = false;
        if (!t.empty() && t[0] == '[') {
            std::string h = t; for (auto &c : h) c = (char)tolower((unsigned char)c);
            inBind = h.size() > 10 && h.compare(h.size() - 10, 10, ".bindings]") == 0;
        } else if (inBind) {
            size_t eq = t.find('=');
            if (eq != std::string::npos && eq > 0) {
                std::string k = t.substr(0, eq), v = t.substr(eq + 1);
                for (auto &c : k) c = (char)toupper((unsigned char)c);
                for (auto &o : OLD) if (k == o[0] && v == o[1]) { drop = true; removed++; break; }
            }
        }
        if (!drop) { out += ln; if (e != std::string::npos) out += '\n'; }
    }
    if (removed > 0) if (FILE *f = fopen(ini.c_str(), "wb")) { fwrite(out.data(), 1, out.size(), f); fclose(f); }
    if (FILE *f = fopen(flag.c_str(), "wb")) { fputs("1\n", f); fclose(f); }
}

static void seedConfig(const std::string &ini, const std::vector<std::string> &dirs) {
    if (isFile(ini)) return;
    std::string text = "[FileSearch.Directories]\n";
    for (auto d : dirs) {
        while (d.size() > 1 && d.back() == '/') d.pop_back();
        if (d.empty() || d.find(']') != std::string::npos || d.find('\n') != std::string::npos) continue;
        text += "Path=" + d + "\n";
    }
    if (FILE *f = fopen(ini.c_str(), "wb")) { fwrite(text.data(), 1, text.size(), f); fclose(f); }
}

static void refreshDirs(Jni &j) {
    cfgDirDefault = j.callStr("defaultConfigDir"); saveDirDefault = j.callStr("defaultSaveDir");
    cfgDir = j.callStr("configDir"); saveDirSel = j.callStr("saveDir");
    if (cfgDir.empty()) cfgDir = profileDir;
    if (saveDirSel.empty()) saveDirSel = profileDir + "/saves";
    if (cfgDirDefault.empty()) cfgDirDefault = profileDir;
    if (saveDirDefault.empty()) saveDirDefault = profileDir + "/saves";
}

// ------------------------------------------------------------------------------------------------ settings + touch layout
struct Settings {
    int master = 10, music = 6, sfx = 10;
    bool sound = true, musicOn = true;
    int scale = 0;
    int renderer = 0;
    int fps = 0;
    bool vsync = false, showFps = false, crosshair = true, run = true, freelook = true;
    int lookSens = 10;
    int yawSens = 10;
    int pitchSens = 10;
    int opacity = 7;
    bool invertY = false;
    bool precisionShoot = true;
    bool showSticks = true;
    bool fixedStick = false;
    bool enableWeaponWheel = true;
    bool stick8Way = false;
    bool deltaTouchMove = true; // Delta Touch smooth movement
    bool tapFire = true;     // a quick tap in the look area clicks the mouse (= fire in game, select in menus)
    bool trackpadMove = true;  // Move using swipe trackpad (No joystick or D-pad)
    bool moveLikeMouse = false; // Move zone behaves like mouse / trackpad
    int doubleTapMove = 1;
    int doubleTapLook = 0;

    // Launch mode: true = direct play (auto-start world); false = Doom main menu
    bool autoStartWorld = false;
};
static Settings cfg;

static const struct { const char *name; int mode; } SCALE_MODES[] = { { "Half size (fast)", 6 }, { "Native (sharp, slow)", 0 }, { "640x400", 3 }, { "1280x800", 4 } };
static const int NSCALE = 4;
static const struct { const char *name; int backend, rmode, gles; } RENDERERS[] = {
    { "OpenGL ES (fast)", 3, 0, 1 }, { "Software (SoftPoly)", 2, 0, 0 }, { "Software true colour", 2, 1, 0 }, { "SoftPoly hardware", 2, 4, 0 } };
static const int NREND = 4;
static const int FPS_CAPS[] = { 60, 30, 0 };
static const int NFPS = 3;
static std::string settingsFile, layoutFile;

struct CBtn { const char *label; float dcx, dcy, dr; bool extra; float cx, cy, r; bool hidden; };
static CBtn g_btns[] = {
    { "FIRE",    0.86f, 0.66f, 0.12f, false },
    { "ALT",     0.86f, 0.48f, 0.08f, false },
    { "USE",     0.72f, 0.80f, 0.08f, false },
    { "JUMP",    0.93f, 0.36f, 0.07f, false },
    { "CROUCH",  0.93f, 0.22f, 0.06f, false },
    { "RUN",     0.72f, 0.65f, 0.06f, false },
    { "WHEEL",   0.86f, 0.84f, 0.07f, false },
    { "<",       0.38f, 0.91f, 0.05f, false },
    { ">",       0.62f, 0.91f, 0.05f, false },
    { "RLD",     0.74f, 0.50f, 0.055f, false },
    { "ESC",     0.05f, 0.08f, 0.05f, false },
    { "MENU",    0.12f, 0.08f, 0.05f, false },
    { "SET",     0.05f, 0.22f, 0.05f, false },
    { "HUD",     0.19f, 0.08f, 0.05f, false },
    { "MAP",     0.82f, 0.08f, 0.05f, true },
    { "QC",      0.75f, 0.08f, 0.05f, true },
    { "CON",     0.90f, 0.08f, 0.05f, true },
    { "KB",      0.97f, 0.08f, 0.05f, true },
    { "OK",      0.26f, 0.08f, 0.05f, true },
    { "Y",       0.33f, 0.08f, 0.05f, true },
    { "ZIN",     0.40f, 0.08f, 0.05f, true },
    { "ZOUT",    0.47f, 0.08f, 0.05f, true },
    { "SENS",    0.12f, 0.22f, 0.05f, true },
    { "1",       0.54f, 0.08f, 0.04f, true },
    { "2",       0.60f, 0.08f, 0.04f, true },
    { "3",       0.66f, 0.08f, 0.04f, true },
    { "4",       0.54f, 0.16f, 0.04f, true },
    { "5",       0.60f, 0.16f, 0.04f, true },
    { "6",       0.66f, 0.16f, 0.04f, true },
    { "7",       0.72f, 0.16f, 0.04f, true },
    // Mod / LZDoom actions (console commands, see TouchPad.java DEFAULTS)
    { "USR1",    0.54f, 0.24f, 0.04f, true },
    { "USR2",    0.60f, 0.24f, 0.04f, true },
    { "USR3",    0.66f, 0.24f, 0.04f, true },
    { "USR4",    0.72f, 0.24f, 0.04f, true },
    { "INV<",    0.54f, 0.32f, 0.04f, true },
    { "ITEM",    0.60f, 0.32f, 0.04f, true },
    { "INV>",    0.66f, 0.32f, 0.04f, true },
    { "ZOOM",    0.72f, 0.32f, 0.04f, true },
    { "FLY+",    0.54f, 0.40f, 0.04f, true },
    { "FLY-",    0.60f, 0.40f, 0.04f, true },
    { "CNTR",    0.66f, 0.40f, 0.04f, true },
    { "LAND",    0.72f, 0.40f, 0.04f, true },
    // Start-menu / Doom-menu navigation pad: only shown while MENU controls are active (see isMenuOnlyLabel)
    { "UP",      0.14f, 0.58f, 0.06f, false },
    { "DN",      0.14f, 0.86f, 0.06f, false },
    { "LT",      0.05f, 0.72f, 0.06f, false },
    { "RT",      0.23f, 0.72f, 0.06f, false },
};
static const int NBTN = (int)(sizeof g_btns / sizeof g_btns[0]);

static const int CMD_MAX = 96;   // console command length of a custom button (layout token, spaces stored as ~)
struct CCustom { char label[24]; int key; float cx, cy, r; bool hidden; char cmd[CMD_MAX]; };
static std::vector<CCustom> g_custom;

// What a custom button can do. key = Android KEYCODE_*; cmd = console command (run through the command ring).
struct Act { std::string name, label; int key; std::string cmd; };
static std::vector<Act> g_acts;
static int g_actKeyCount = 0;   // acts [0, g_actKeyCount) are keys, the rest are console commands
static void buildActs() {
    if (!g_acts.empty()) return;
    auto K = [&](const char *n, const char *l, int k) { g_acts.push_back({ n, l, k, "" }); };
    K("Fire (Ctrl)", "FIRE", 113); K("Alt fire", "ALT", 57); K("Use / Space", "USE", 62); K("Jump (Q)", "JUMP", 45);
    K("Crouch (C)", "CRCH", 31); K("Run (Shift)", "RUN", 59); K("Enter / OK", "OK", 66); K("Escape / Back", "ESC", 111);
    K("Tab (automap)", "MAP", 61); K("Backspace", "BKSP", 67);
    K("Arrow up", "UP", 19); K("Arrow down", "DN", 20); K("Arrow left", "LT", 21); K("Arrow right", "RT", 22);
    K("Page up", "PGUP", 92); K("Page down", "PGDN", 93); K("Home", "HOME", 122); K("End", "END", 123);
    K("Insert", "INS", 124); K("Delete", "DEL", 112);
    K("` Console", "CON", 68); K("- Minus", "MINS", 69); K("= Equals", "EQ", 70); K(", Comma", "COMA", 55);
    K(". Period", "DOT", 56); K("/ Slash", "SLSH", 76); K("[", "[", 71); K("]", "]", 72);
    for (int i = 0; i < 10; i++) { char n[4]; snprintf(n, sizeof n, "%d", i); K(n, n, 7 + i); }
    for (int i = 0; i < 26; i++) { char n[4]; snprintf(n, sizeof n, "%c", 'A' + i); K(n, n, 29 + i); }
    for (int i = 1; i <= 12; i++) { char n[5]; snprintf(n, sizeof n, "F%d", i); K(n, n, 130 + i); }
    g_actKeyCount = (int)g_acts.size();
    auto C = [&](const char *n, const char *l, const char *c) { g_acts.push_back({ n, l, 0, c }); };
    // Commands starting with '+' are HELD while the button is pressed (+cmd on press, -cmd on release).
    // -- weapons / inventory / mod actions (work in every game and mod that uses the standard actions)
    C("Reload", "RLD", "+reload"); C("Zoom", "ZOOM", "+zoom");
    C("User action 1", "USR1", "+user1"); C("User action 2", "USR2", "+user2");
    C("User action 3", "USR3", "+user3"); C("User action 4", "USR4", "+user4");
    C("Next weapon", ">", "weapnext"); C("Previous weapon", "<", "weapprev");
    for (int i = 1; i <= 10; i++) {
        static char nm[10][24], lb[10][6], cm[10][12];
        int k = i - 1, n = i % 10;
        snprintf(nm[k], sizeof nm[k], "Weapon slot %d", n); snprintf(lb[k], sizeof lb[k], "W%d", n); snprintf(cm[k], sizeof cm[k], "slot %d", n);
        C(nm[k], lb[k], cm[k]);
    }
    C("Item: use", "ITEM", "invuse"); C("Item: next", "INV>", "invnext"); C("Item: previous", "INV<", "invprev");
    C("Item: use all", "ALLI", "invuseall"); C("Scoreboard", "SCOR", "+showscores");
    // -- movement
    C("Fly / swim up", "FLY+", "+moveup"); C("Fly / swim down", "FLY-", "+movedown"); C("Land", "LAND", "land");
    C("Center view", "CNTR", "centerview"); C("Look up", "LKUP", "+lookup"); C("Look down", "LKDN", "+lookdown");
    C("Turn left", "TNL", "+left"); C("Turn right", "TNR", "+right"); C("Strafe (hold)", "STRF", "+strafe");
    C("Crouch (toggle)", "CRTG", "crouch");
    // -- interface
    C("Automap", "AMAP", "togglemap"); C("Main menu", "MENU", "menu_main"); C("HUD bigger", "HUD+", "sizeup");
    C("HUD smaller", "HUD-", "sizedown"); C("Quick save", "QSAV", "quicksave"); C("Quick load", "QLOD", "quickload");
    C("Screenshot", "SHOT", "screenshot"); C("Pause", "PAUS", "pause");
    // -- cheats
    C("God mode", "GOD", "god"); C("No clip", "CLIP", "noclip"); C("No target", "NOTG", "notarget");
    C("Give all", "ALL", "give all"); C("Give health", "HP", "give health"); C("Give armor", "ARM", "give armor");
    C("Give weapons", "GUNS", "give weapons"); C("Fly mode", "FLY", "fly"); C("Freeze", "FRZ", "freeze");
    C("Kill monsters", "KILL", "kill monsters");
}
// The engine binds the hidden keypad keys KP0..KP5 to "exec touch-ring-N.cfg" (written in buildArgs). TouchPad runs a
// console command by writing it into the next ring file and pressing that key (TouchPad.runCmd), so the number of
// command buttons and the commands themselves (netevent, +user1, summon ...) are unlimited.
static const int RING_SIZE = 6;
// Command buttons are run by TouchPad through the "command ring" (exec files), so they need no key of their own.
static void assignCmdSlots() {
    for (auto &b : g_custom) if (b.cmd[0]) b.key = 0;
}
static bool isMenuOnlyLabel(const char *l) { return !strcmp(l, "UP") || !strcmp(l, "DN") || !strcmp(l, "LT") || !strcmp(l, "RT"); }
static bool menuModeShowsLabel(const char *l) { return isMenuOnlyLabel(l) || !strcmp(l, "ESC") || !strcmp(l, "MENU") || !strcmp(l, "SET") || !strcmp(l, "OK"); }
static int customSeq = 0;
static float g_deadzone = 0.18f, g_runzone = 0.85f, g_diagbias = 1.6f;

static void resetButton(CBtn &b) { b.cx = b.dcx; b.cy = b.dcy; b.r = b.dr; b.hidden = false; }
static void initLayout() { for (auto &b : g_btns) resetButton(b); }
static float clampf(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }
static int clampi(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

static void saveLayout() {
    if (layoutFile.empty()) return;
    FILE *f = fopen(layoutFile.c_str(), "w"); if (!f) return;
    fprintf(f, "version 2\nopacity %.2f\nsens %.2f\nyawsens %.2f\npitchsens %.2f\ninvy %d\n",
            cfg.opacity / 10.0f, cfg.lookSens / 10.0f, cfg.yawSens / 10.0f, cfg.pitchSens / 10.0f, cfg.invertY ? 1 : 0);
    fprintf(f, "precision %d\nshowsticks %d\nfixedstick %d\nweaponwheel %d\ndtmove %d\ndtlook %d\n",
            cfg.precisionShoot ? 1 : 0, cfg.showSticks ? 1 : 0, cfg.fixedStick ? 1 : 0,
            cfg.enableWeaponWheel ? 1 : 0, cfg.doubleTapMove, cfg.doubleTapLook);
    fprintf(f, "deadzone %.3f\nrunzone %.3f\ndiagbias %.3f\nstick8way %d\ntapfire %d\n", g_deadzone, g_runzone, g_diagbias, cfg.stick8Way ? 1 : 0, cfg.tapFire ? 1 : 0);
    for (auto &b : g_btns) fprintf(f, "btn %s %.4f %.4f %.4f %d\n", b.label, b.cx, b.cy, b.r, b.hidden ? 1 : 0);
    assignCmdSlots();
    for (auto &b : g_custom) {
        std::string c = b.cmd[0] ? b.cmd : "-";
        for (auto &ch : c) if (ch == ' ') ch = '~';
        fprintf(f, "custom %s %d %.4f %.4f %.4f %d %s\n", b.label, b.key, b.cx, b.cy, b.r, b.hidden ? 1 : 0, c.c_str());
    }
    fclose(f);
}

static void loadLayout() {
    FILE *f = fopen(layoutFile.c_str(), "r"); if (!f) return;
    char line[256];
    g_custom.clear();
    while (fgets(line, sizeof line, f)) {
        char name[40], cmdTok[CMD_MAX]; float a, b, c; int h, k, nn;
        if (sscanf(line, "btn %39s %f %f %f %d", name, &a, &b, &c, &h) == 5) {
            for (auto &x : g_btns) if (!strcmp(x.label, name)) { x.cx = clampf(a, 0, 1); x.cy = clampf(b, 0, 1); x.r = clampf(c, 0.02f, 0.3f); x.hidden = h != 0; }
        } else if ((cmdTok[0] = 0, nn = sscanf(line, "custom %39s %d %f %f %f %d %95s", name, &k, &a, &b, &c, &h, cmdTok)) >= 6) {
            CCustom cb{}; strncpy(cb.label, name, sizeof cb.label - 1);
            cb.key = k; cb.cx = clampf(a, 0, 1); cb.cy = clampf(b, 0, 1);
            cb.r = clampf(c, 0.02f, 0.3f); cb.hidden = h != 0;
            if (nn >= 7 && strcmp(cmdTok, "-") != 0) {
                for (char *q = cmdTok; *q; q++) if (*q == '~') *q = ' ';
                strncpy(cb.cmd, cmdTok, sizeof cb.cmd - 1);
            }
            g_custom.push_back(cb);
        } else if (sscanf(line, "deadzone %f", &a) == 1)      g_deadzone = clampf(a, 0.05f, 0.45f);
        else if (sscanf(line, "runzone %f", &a) == 1)         g_runzone  = clampf(a, 0.60f, 1.05f);
        else if (sscanf(line, "diagbias %f", &a) == 1)        g_diagbias = clampf(a, 1.0f, 3.0f);
        else if (sscanf(line, "stick8way %d", &h) == 1)       cfg.stick8Way = (h != 0);
        else if (sscanf(line, "tapfire %d", &h) == 1)         cfg.tapFire = (h != 0);
        else if (sscanf(line, "precision %d", &h) == 1)       cfg.precisionShoot = (h != 0);
        else if (sscanf(line, "showsticks %d", &h) == 1)      cfg.showSticks = (h != 0);
        else if (sscanf(line, "fixedstick %d", &h) == 1)      cfg.fixedStick = (h != 0);
        else if (sscanf(line, "weaponwheel %d", &h) == 1)     cfg.enableWeaponWheel = (h != 0);
        else if (sscanf(line, "dtmove %d", &h) == 1)          cfg.doubleTapMove = h;
        else if (sscanf(line, "dtlook %d", &h) == 1)          cfg.doubleTapLook = h;
        else if (sscanf(line, "yawsens %f", &a) == 1)         cfg.yawSens = (int)(a * 10.0f + 0.5f);
        else if (sscanf(line, "pitchsens %f", &a) == 1)       cfg.pitchSens = (int)(a * 10.0f + 0.5f);
    }
    fclose(f);
    customSeq = (int)g_custom.size();
}

static void saveSettings() {
    if (!settingsFile.empty()) if (FILE *f = fopen(settingsFile.c_str(), "w")) {
        fprintf(f, "master=%d\nmusic=%d\nsfx=%d\nsound=%d\nmusicOn=%d\nscale=%d\nrenderer=%d\nfps=%d\nvsync=%d\nshowFps=%d\ncrosshair=%d\nrun=%d\nfreelook=%d\nlookSens=%d\nyawSens=%d\npitchSens=%d\nopacity=%d\ninvertY=%d\nprecision=%d\nshowSticks=%d\nfixedStick=%d\nweaponWheel=%d\ndtMove=%d\ndtLook=%d\nautoWorld=%d\n",
            cfg.master, cfg.music, cfg.sfx, cfg.sound, cfg.musicOn, cfg.scale, cfg.renderer, cfg.fps, cfg.vsync, cfg.showFps, cfg.crosshair, cfg.run, cfg.freelook,
            cfg.lookSens, cfg.yawSens, cfg.pitchSens, cfg.opacity, cfg.invertY, cfg.precisionShoot, cfg.showSticks, cfg.fixedStick, cfg.enableWeaponWheel, cfg.doubleTapMove, cfg.doubleTapLook, cfg.autoStartWorld ? 1 : 0);
        fprintf(f, "stick8way=%d\ntapfire=%d\n", cfg.stick8Way ? 1 : 0, cfg.tapFire ? 1 : 0);
        fprintf(f, "trackpadMove=%d\n", cfg.trackpadMove ? 1 : 0);
        fprintf(f, "deltaTouchMove=%d\n", cfg.deltaTouchMove ? 1 : 0);
        fprintf(f, "moveLikeMouse=%d\n", cfg.moveLikeMouse ? 1 : 0);
        fclose(f);
    }
    saveLayout();
}

static void loadSettings() {
    FILE *f = fopen(settingsFile.c_str(), "r"); if (!f) return;
    char line[128];
    while (fgets(line, sizeof line, f)) {
        char k[40]; int v;
        if (sscanf(line, "%39[^=]=%d", k, &v) != 2) continue;
        std::string key = k;
        if (key == "master") cfg.master = clampi(v, 0, 10);
        else if (key == "autoWorld") cfg.autoStartWorld = (v != 0);
        else if (key == "music") cfg.music = clampi(v, 0, 10);
        else if (key == "sfx") cfg.sfx = clampi(v, 0, 10);
        else if (key == "sound") cfg.sound = v;
        else if (key == "musicOn") cfg.musicOn = v;
        else if (key == "scale") cfg.scale = clampi(v, 0, NSCALE - 1);
        else if (key == "renderer") cfg.renderer = clampi(v, 0, NREND - 1);
        else if (key == "fps") cfg.fps = clampi(v, 0, NFPS - 1);
        else if (key == "vsync") cfg.vsync = v;
        else if (key == "showFps") cfg.showFps = v;
        else if (key == "crosshair") cfg.crosshair = v;
        else if (key == "run") cfg.run = v;
        else if (key == "freelook") cfg.freelook = v;
        else if (key == "lookSens") cfg.lookSens = clampi(v, 3, 30);
        else if (key == "yawSens") cfg.yawSens = clampi(v, 3, 30);
        else if (key == "pitchSens") cfg.pitchSens = clampi(v, 3, 30);
        else if (key == "opacity") cfg.opacity = clampi(v, 2, 10);
        else if (key == "invertY") cfg.invertY = v;
        else if (key == "precision") cfg.precisionShoot = (v != 0);
        else if (key == "showSticks") cfg.showSticks = (v != 0);
        else if (key == "fixedStick") cfg.fixedStick = (v != 0);
        else if (key == "weaponWheel") cfg.enableWeaponWheel = (v != 0);
        else if (key == "dtMove") cfg.doubleTapMove = clampi(v, 0, 3);
        else if (key == "dtLook") cfg.doubleTapLook = clampi(v, 0, 3);
        else if (key == "stick8way") cfg.stick8Way = (v != 0);
        else if (key == "deltaTouchMove") cfg.deltaTouchMove = (v != 0);
        else if (key == "tapfire") cfg.tapFire = (v != 0);
        else if (key == "trackpadMove") cfg.trackpadMove = (v != 0);
        else if (key == "moveLikeMouse") cfg.moveLikeMouse = (v != 0);
    }
    fclose(f);
}
static std::string f2(float v) { char b[32]; snprintf(b, sizeof b, "%.2f", v); return b; }

static std::vector<std::string> buildArgs() {
    std::vector<std::string> a;
    mkdirs(saveDirSel); mkdirs(cfgDir);

    std::string iniDir = internalDir + "/config";
    mkdirs(iniDir);
    std::string ini = iniDir + "/engine.ini";

    std::string badFlag = internalDir + "/engine.badconfig";
    if (isFile(badFlag)) {
        remove(badFlag.c_str());
        if (isFile(ini)) {
            std::string bad = ini + ".bad";
            remove(bad.c_str());
            rename(ini.c_str(), bad.c_str());
            say("Engine crashed right after start last time - engine.ini reset (old one: engine.ini.bad).");
        }
    }
    repairIni(ini);
    dropOldLauncherBinds(ini, internalDir + "/binds-cleanup-v2.done");
    if (!isFile(ini)) {
        std::string old = cfgDir + "/engine.ini";
        if (isFile(old)) {
            FILE *s = fopen(old.c_str(), "rb"), *d = fopen(ini.c_str(), "wb");
            if (s && d) { char b[4096]; size_t n; while ((n = fread(b, 1, sizeof b, s)) > 0) fwrite(b, 1, n, d); }
            if (s) fclose(s); if (d) fclose(d);
        }
        repairIni(ini);
    }
    // Add the mod folder (in-place) or files/wads to the search path, so a mod that
    // -files a RELATIVE name (e.g. "myhud.pk3") still resolves when the folder is outside
    // files/wads. Absolute -file paths work either way.
    seedConfig(ini, { engine.dir, cfgDirDefault, cfgDirDefault + "/engine", wadDir, modDirCached });
    saveLayout();

    // Mirror private ini to visible cfgDir best-effort
    {
        std::string pubIni = cfgDir + "/engine.ini";
        struct stat si, sp;
        bool hasSrc = isFile(ini);
        bool hasDst = isFile(pubIni);
        bool same = false;
        if (hasSrc && hasDst && stat(ini.c_str(), &si) == 0 && stat(pubIni.c_str(), &sp) == 0) {
            same = (si.st_size == sp.st_size) && (si.st_mtime == sp.st_mtime);
        }
        if (hasSrc && !same) {
            FILE *s = fopen(ini.c_str(), "rb"), *d = fopen(pubIni.c_str(), "wb");
            if (s && d) { char b[4096]; size_t n; while ((n = fread(b, 1, sizeof b, s)) > 0) fwrite(b, 1, n, d); }
            if (s) fclose(s);
            if (d) { fflush(d); fclose(d); }
            if (hasSrc && stat(ini.c_str(), &si) == 0) {
                struct utimbuf ut{ si.st_atime, si.st_mtime };
                utime(pubIni.c_str(), &ut);
            }
        }
    }

    // In-place selection: iwadSel/modSel already hold absolute paths (refreshFiles scans modDir
    // when it is set), so -iwad/-file just receive them. Nothing is copied; the engine opens the
    // SD-card file directly. In import mode the paths point into files/wads, as before.
    a.push_back("-iwad"); a.push_back(iwadSel);
    if (!modSel.empty()) { a.push_back("-file"); for (auto &m : modSel) a.push_back(m); }
    a.push_back("-config"); a.push_back(ini);

    // Key binds. Only what the touch controls send directly (movement, fire, use, jump, crouch, run) plus the command
    // ring. Nothing else is rebound: the old list overwrote the engine's and the mods' own binds for E, R, F5-F12 ...
    {
        const char *binds[][2] = {
            {"w","+forward"},{"s","+back"},{"a","+moveleft"},{"d","+moveright"},
            {"ctrl","+attack"},{"alt","+altattack"},{"space","+use"},
            {"q","+jump"},{"c","+crouch"},{"shift","+speed"}
        };
        std::string cfgText;
        for (auto &b : binds) cfgText += std::string("bind ") + b[0] + " \"" + b[1] + "\"\n";
        // Command ring: KP0..KP5 -> exec touch-ring-N.cfg (the files must exist before the first press)
        for (int i = 0; i < RING_SIZE; i++) {
            std::string rf = iniDir + "/touch-ring-" + std::to_string(i) + ".cfg";
            if (!isFile(rf)) if (FILE *f = fopen(rf.c_str(), "wb")) { fputs("// touch command ring\n", f); fclose(f); }
            cfgText += "bind KP" + std::to_string(i) + " \"exec " + rf + "\"\n";
        }
        std::string execPath = iniDir + "/launcher-binds.cfg";
        if (FILE *f = fopen(execPath.c_str(), "wb")) { fwrite(cfgText.data(), 1, cfgText.size(), f); fclose(f); a.push_back("-exec"); a.push_back(execPath); }
    }

    a.push_back("-savedir"); a.push_back(saveDirSel);

    // Launch Target: Auto-start world vs Start at Doom menu.
    // -skill and -warp 1 1 imply "start a game immediately", and they also interfere with
    // the title screen (the engine pre-loads the title map with the chosen skill, so you see
    // the game, not the title). When auto-start is OFF, emit NEITHER: the engine then shows
    // its own title screen, which is where the touch pad's ESC / MENU / MAP buttons are
    // meant to be used. +menu_main is a no-op on the title screen and must not be added.
    if (cfg.autoStartWorld) {
        a.push_back("-skill"); a.push_back(std::to_string(skill));
        std::string iwLower = lower(iwadSel);
        bool isEpisodic = iwLower.find("doom.wad") != std::string::npos ||
                          iwLower.find("doom1.wad") != std::string::npos ||
                          iwLower.find("heretic") != std::string::npos;
        a.push_back("-warp");
        if (isEpisodic) {
            a.push_back("1"); a.push_back("1");
        } else {
            a.push_back("1");
        }
    }

    if (!cfg.sound) a.push_back("-nosound"); else if (!cfg.musicOn) a.push_back("-nomusic");
    auto set = [&](const char *k, const std::string &v) { a.push_back("+set"); a.push_back(k); a.push_back(v); };

    // TODO(perf): "Drawer / Render threads did not finish within 5 seconds" is a symptom,
    // not the cause (usually a resolution/scalemode mismatch or a driver bug). Forcing the
    // renderer to one thread works around it but costs a lot of fps on modern devices.
    // Make this a SETTINGS toggle once the root cause is understood.
    set("r_multithreaded", "0");

    set("vid_preferbackend", std::to_string(RENDERERS[cfg.renderer].backend));
    set("gl_es", RENDERERS[cfg.renderer].gles ? "1" : "0");
    set("vid_rendermode", std::to_string(RENDERERS[cfg.renderer].rmode));
    set("snd_mastervolume", f2(cfg.master / 10.0f));
    set("snd_musicvolume", f2(cfg.music / 10.0f));
    set("snd_sfxvolume", f2(cfg.sfx / 10.0f));
    set("vid_scalemode", std::to_string(SCALE_MODES[cfg.scale].mode));
    set("vid_maxfps", std::to_string(FPS_CAPS[cfg.fps] ? FPS_CAPS[cfg.fps] : 500));
    set("vid_vsync", cfg.vsync ? "1" : "0");
    set("vid_fps", cfg.showFps ? "1" : "0");
    set("crosshair", cfg.crosshair ? "1" : "0");
    set("cl_run", cfg.run ? "1" : "0");
    set("freelook", cfg.freelook ? "1" : "0");
    return a;
}

// ------------------------------------------------------------------------------------------------ tiny UI toolkit
static float S = 1.0f;
static Vector2 pressPos = {0, 0}, tapPos = {-1, -1};
static float dragTotal = 0, dragDy = 0, dragDx = 0;
static bool downNow = false, tapNow = false, scrolling = false;

static void inputBegin() {
    Vector2 m = GetMousePosition();
    tapNow = false; dragDy = 0; dragDx = 0;
    if (IsMouseButtonPressed(MOUSE_BUTTON_LEFT)) { pressPos = m; dragTotal = 0; scrolling = false; }
    downNow = IsMouseButtonDown(MOUSE_BUTTON_LEFT);
    if (downNow) {
        Vector2 d = GetMouseDelta(); dragTotal += fabsf(d.x) + fabsf(d.y); dragDy = d.y; dragDx = d.x;
        if (dragTotal > 18 * S) scrolling = true;
    }
    if (IsMouseButtonReleased(MOUSE_BUTTON_LEFT)) { if (dragTotal < 18 * S) { tapNow = true; tapPos = pressPos; } }
}

static bool button(Rectangle r, const char *label, bool enabled = true, Color base = Color{43, 75, 111, 255}) {
    bool pressing = downNow && CheckCollisionPointRec(pressPos, r) && !scrolling;
    Color c = !enabled ? Color{40, 44, 52, 255} : pressing ? Color{70, 120, 180, 255} : base;
    DrawRectangleRounded(r, 0.2f, 8, c);
    int fs = (int)(26 * S);
    int tw = MeasureText(label, fs);
    DrawText(label, (int)(r.x + (r.width - tw) / 2), (int)(r.y + (r.height - fs) / 2), fs, enabled ? RAYWHITE : Color{110, 116, 126, 255});
    return enabled && tapNow && CheckCollisionPointRec(tapPos, r);
}

static std::vector<std::string> wrap(const std::string &text, int fs, float width) {
    std::vector<std::string> out;
    for (auto &para : splitLines(text)) {
        std::string line;
        size_t a = 0;
        while (a <= para.size()) {
            size_t b = para.find(' ', a); if (b == std::string::npos) b = para.size();
            std::string word = para.substr(a, b - a), t = line.empty() ? word : line + " " + word;
            if (!line.empty() && MeasureText(t.c_str(), fs) > width) { out.push_back(line); line = word; } else line = t;
            while (MeasureText(line.c_str(), fs) > width && line.size() > 8) {
                size_t k = line.size(); while (k > 4 && MeasureText(line.substr(0, k).c_str(), fs) > width) k--;
                out.push_back(line.substr(0, k)); line = line.substr(k);
            }
            a = b + 1;
        }
        out.push_back(line);
    }
    return out;
}

static float scroll[TAB_COUNT] = {0};
static void applyScroll(int tab, Rectangle area, float contentH) {
    if (scrolling && CheckCollisionPointRec(pressPos, area)) scroll[tab] -= dragDy;
    float maxS = std::max(0.0f, contentH - area.height);
    scroll[tab] = std::max(0.0f, std::min(maxS, scroll[tab]));
}

// ------------------------------------------------------------------------------------------------ new tabs
static Rectangle g_clip{ 0, 0, 0, 0 };

static std::string fmtSize(long long b) {
    char t[32];
    if (b < 1024) snprintf(t, sizeof t, "%lld B", b);
    else if (b < 1024 * 1024) snprintf(t, sizeof t, "%.1f KB", b / 1024.0);
    else if (b < 1024LL * 1024 * 1024) snprintf(t, sizeof t, "%.1f MB", b / 1048576.0);
    else snprintf(t, sizeof t, "%.2f GB", b / 1073741824.0);
    return t;
}

static int stepperRow(Rectangle row, const char *label, const std::string &val) {
    int fs = (int)(24 * S);
    DrawRectangleRounded(row, 0.15f, 6, Color{25, 30, 42, 255});
    DrawText(label, (int)(row.x + 14 * S), (int)(row.y + (row.height - fs) / 2), fs, RAYWHITE);
    float bw = 70 * S, vw = 230 * S, bh = row.height - 12 * S, y = row.y + 6 * S, right = row.x + row.width - 10 * S;
    Rectangle plus{ right - bw, y, bw, bh }, box{ plus.x - 8 * S - vw, y, vw, bh }, minus{ box.x - 8 * S - bw, y, bw, bh };
    DrawRectangleRounded(box, 0.2f, 6, Color{14, 17, 25, 255});
    int tw = MeasureText(val.c_str(), fs);
    DrawText(val.c_str(), (int)(box.x + (box.width - tw) / 2), (int)(box.y + (box.height - fs) / 2), fs, SKYBLUE);
    int r = 0;
    if (button(minus, "-") && CheckCollisionPointRec(tapPos, g_clip)) r = -1;
    if (button(plus, "+") && CheckCollisionPointRec(tapPos, g_clip)) r = 1;
    return r;
}

static bool toggleRow(Rectangle row, const char *label, bool &v) {
    int fs = (int)(24 * S);
    DrawRectangleRounded(row, 0.15f, 6, Color{25, 30, 42, 255});
    DrawText(label, (int)(row.x + 14 * S), (int)(row.y + (row.height - fs) / 2), fs, RAYWHITE);
    Rectangle b{ row.x + row.width - 180 * S, row.y + 6 * S, 170 * S, row.height - 12 * S };
    if (button(b, v ? "ON" : "OFF", true, v ? Color{43, 120, 70, 255} : Color{70, 50, 50, 255}) && CheckCollisionPointRec(tapPos, g_clip)) { v = !v; return true; }
    return false;
}

// ---- SETTINGS --------------------------------------------------------------------------------
static void drawSettingsTab(Rectangle area) {
    float rowH = 62 * S, hdrH = 44 * S;
    g_clip = area;
    float contentH = 4 * hdrH + 25 * rowH + 80 * S;
    applyScroll(TAB_SETTINGS, area, contentH);
    BeginScissorMode((int)area.x, (int)area.y, (int)area.width, (int)area.height);
    float y = area.y - scroll[TAB_SETTINGS];
    bool changed = false;
    auto header = [&](const char *t) { DrawText(t, (int)area.x, (int)(y + 10 * S), (int)(22 * S), Color{150, 180, 210, 255}); y += hdrH; };
    auto row = [&]() { Rectangle r{ area.x, y, area.width, rowH - 6 * S }; y += rowH; return r; };
    auto pct = [](int v) { return std::to_string(v * 10) + "%"; };
    int d;

    header("SOUND");
    if ((d = stepperRow(row(), "Master volume", pct(cfg.master)))) { cfg.master = clampi(cfg.master + d, 0, 10); changed = true; }
    if ((d = stepperRow(row(), "Music volume", pct(cfg.music)))) { cfg.music = clampi(cfg.music + d, 0, 10); changed = true; }
    if ((d = stepperRow(row(), "Effects volume", pct(cfg.sfx)))) { cfg.sfx = clampi(cfg.sfx + d, 0, 10); changed = true; }
    changed |= toggleRow(row(), "Sound effects", cfg.sound);
    changed |= toggleRow(row(), "Music", cfg.musicOn);

    header("TOUCH CONTROLS (BELOKO / HOMELESSGOONER)");
    static const char *DT_MOVE_NAMES[] = { "None", "Jump", "Use", "Run Toggle" };
    static const char *DT_LOOK_NAMES[] = { "None", "Attack", "Center View", "Jump" };

    if ((d = stepperRow(row(), "Button opacity", std::to_string(cfg.opacity * 10) + "%"))) { cfg.opacity = clampi(cfg.opacity + d, 2, 10); changed = true; }
    if ((d = stepperRow(row(), "Yaw (Turn) speed", "x" + f2(cfg.yawSens / 10.0f)))) { cfg.yawSens = clampi(cfg.yawSens + d, 3, 30); changed = true; }
    if ((d = stepperRow(row(), "Pitch (Look) speed", "x" + f2(cfg.pitchSens / 10.0f)))) { cfg.pitchSens = clampi(cfg.pitchSens + d, 3, 30); changed = true; }
    changed |= toggleRow(row(), "Invert look Y", cfg.invertY);
    changed |= toggleRow(row(), "Precision shoot (aim dampening)", cfg.precisionShoot);
    changed |= toggleRow(row(), "Show analog sticks", cfg.showSticks);
    changed |= toggleRow(row(), "Fixed stick position", cfg.fixedStick);
    changed |= toggleRow(row(), "Radial weapon wheel", cfg.enableWeaponWheel);
    changed |= toggleRow(row(), "Delta Touch joystick move", cfg.deltaTouchMove);
    changed |= toggleRow(row(), "Trackpad Move (No Stick/D-pad)", cfg.trackpadMove);
    changed |= toggleRow(row(), "8-way stick (D-pad style)", cfg.stick8Way);
    changed |= toggleRow(row(), "Tap look area = click / fire", cfg.tapFire);
    changed |= toggleRow(row(), "Move like mouse (Trackpad move)", cfg.moveLikeMouse);
    if ((d = stepperRow(row(), "Double-tap move zone", DT_MOVE_NAMES[cfg.doubleTapMove]))) { cfg.doubleTapMove = (cfg.doubleTapMove + d + 4) % 4; changed = true; }
    if ((d = stepperRow(row(), "Double-tap look zone", DT_LOOK_NAMES[cfg.doubleTapLook]))) { cfg.doubleTapLook = (cfg.doubleTapLook + d + 4) % 4; changed = true; }

    header("VIDEO [Needs restart]");
    if ((d = stepperRow(row(), "Renderer (restart game)", RENDERERS[cfg.renderer].name))) { cfg.renderer = (cfg.renderer + d + NREND) % NREND; changed = true; }
    if ((d = stepperRow(row(), "Render size", SCALE_MODES[cfg.scale].name))) { cfg.scale = (cfg.scale + d + NSCALE) % NSCALE; changed = true; }
    if ((d = stepperRow(row(), "FPS limit", FPS_CAPS[cfg.fps] ? std::to_string(FPS_CAPS[cfg.fps]) : std::string("none")))) { cfg.fps = (cfg.fps + d + NFPS) % NFPS; changed = true; }
    changed |= toggleRow(row(), "VSync", cfg.vsync);
    changed |= toggleRow(row(), "Show FPS", cfg.showFps);

    header("GAMEPLAY");
    changed |= toggleRow(row(), "Crosshair", cfg.crosshair);
    changed |= toggleRow(row(), "Always run", cfg.run);
    changed |= toggleRow(row(), "Free look", cfg.freelook);
    changed |= toggleRow(row(), "Auto-start world", cfg.autoStartWorld);

    DrawText("Applied on the next PLAY. Live options can also be adjusted in-game via SET.", (int)area.x, (int)(y + 8 * S), (int)(18 * S), GRAY);
    EndScissorMode();
    if (changed) saveSettings();
}

// ---- CONTROLS (touch layout editor) -----------------------------------------------------------
static int selBtn = -1, dragBtn = -1;
static Vector2 grabOff{ 0, 0 };
static bool layoutDirty = false;
static bool previewMenu = false;    // preview: false = play controls, true = start-menu (Doom menu) controls
static bool pickerOpen = false;
static float pickScroll = 0, panelScroll = 0, panelContentH = 0;

// Is button i (std buttons first, then custom ones) part of the currently previewed control set?
static bool previewShows(int i) {
    if (i < NBTN) { const char *l = g_btns[i].label; return previewMenu ? menuModeShowsLabel(l) : !isMenuOnlyLabel(l); }
    return !previewMenu;
}

static void drawActionPicker(Rectangle area) {
    buildActs();
    DrawRectangleRec(area, Color{14, 18, 28, 255});
    DrawText("What should this button do?", (int)area.x, (int)(area.y + 12 * S), (int)(26 * S), RAYWHITE);
    if (button(Rectangle{ area.x + area.width - 180 * S, area.y, 180 * S, 56 * S }, "Cancel", true, Color{110, 40, 40, 255})) { pickerOpen = false; return; }
    Rectangle list{ area.x, area.y + 66 * S, area.width, area.height - 66 * S };
    g_clip = list;
    const int cols = 4;
    float gap = 8 * S, cw = (list.width - (cols - 1) * gap) / cols, ch = 54 * S;
    if (scrolling && CheckCollisionPointRec(pressPos, list)) pickScroll -= dragDy;
    BeginScissorMode((int)list.x, (int)list.y, (int)list.width, (int)list.height);
    float y = list.y - pickScroll;
    int chosen = -1;
    auto section = [&](const char *title, int from, int to) {
        DrawText(title, (int)list.x, (int)(y + 4 * S), (int)(20 * S), Color{150, 180, 210, 255}); y += 32 * S;
        for (int i = from; i < to; i++) {
            int c = (i - from) % cols;
            Rectangle r{ list.x + c * (cw + gap), y, cw, ch };
            if (button(r, g_acts[i].name.c_str(), true, Color{29, 37, 51, 255}) && CheckCollisionPointRec(tapPos, list)) chosen = i;
            if (c == cols - 1 || i == to - 1) y += ch + gap;
        }
        y += 10 * S;
    };
    section("KEYS", 0, g_actKeyCount);
    section("GAME / MOD ACTIONS  (+name = held while pressed)", g_actKeyCount, (int)g_acts.size());
    EndScissorMode();
    float contentH = y + pickScroll - list.y;
    pickScroll = std::max(0.0f, std::min(std::max(0.0f, contentH - list.height), pickScroll));

    if (chosen >= 0 && selBtn >= NBTN && selBtn - NBTN < (int)g_custom.size()) {
        CCustom &b = g_custom[selBtn - NBTN];
        const Act &a = g_acts[chosen];
        memset(b.label, 0, sizeof b.label); strncpy(b.label, a.label.c_str(), sizeof b.label - 1);
        memset(b.cmd, 0, sizeof b.cmd); strncpy(b.cmd, a.cmd.c_str(), sizeof b.cmd - 1);
        b.key = a.key;
        saveLayout();   // also assigns the keypad slot of command buttons
        pickerOpen = false;
    }
}

static void drawControlsTab(Rectangle area) {
    buildActs();
    if (pickerOpen) { drawActionPicker(area); return; }

    float A = (float)GetScreenWidth() / (float)std::max(1, GetScreenHeight());
    float pw = std::min(area.width * 0.62f, area.height * A), ph = pw / A, side = std::min(pw, ph);
    Rectangle pr{ area.x, area.y, pw, ph };
    DrawRectangleRec(pr, Color{8, 10, 16, 255});
    DrawRectangleLinesEx(pr, 2, Color{60, 70, 90, 255});
    if (!previewMenu) {
        DrawLine((int)(pr.x + pw * 0.45f), (int)pr.y, (int)(pr.x + pw * 0.45f), (int)(pr.y + ph), Color{45, 55, 75, 255});
        DrawText("move stick", (int)(pr.x + 10 * S), (int)(pr.y + ph - 28 * S), (int)(16 * S), Color{70, 85, 110, 255});
        DrawText("look / tap", (int)(pr.x + pw * 0.45f + 10 * S), (int)(pr.y + ph - 28 * S), (int)(16 * S), Color{70, 85, 110, 255});
    } else {
        DrawText("Doom menu: tap items directly, use the pad to move", (int)(pr.x + 10 * S), (int)(pr.y + ph - 28 * S), (int)(16 * S), Color{70, 85, 110, 255});
    }

    int total = NBTN + (int)g_custom.size();
    if (selBtn >= total) selBtn = -1;
    if (selBtn >= 0 && !previewShows(selBtn)) selBtn = -1;

    Vector2 m = GetMousePosition();
    if (IsMouseButtonPressed(MOUSE_BUTTON_LEFT) && CheckCollisionPointRec(m, pr)) {
        dragBtn = -1; selBtn = -1; float best = 1e18f;
        for (int i = 0; i < total; i++) {
            if (!previewShows(i)) continue;
            const float bcx = i < NBTN ? g_btns[i].cx : g_custom[i - NBTN].cx, bcy = i < NBTN ? g_btns[i].cy : g_custom[i - NBTN].cy;
            const float br = i < NBTN ? g_btns[i].r : g_custom[i - NBTN].r;
            float rr = std::max(br * side, 20 * S) * 1.1f;
            float dx = m.x - (pr.x + bcx * pw), dy = m.y - (pr.y + bcy * ph), dd = dx * dx + dy * dy;
            if (dd <= rr * rr && dd < best) { best = dd; dragBtn = i; selBtn = i; }
        }
        if (dragBtn >= 0) {
            float cx = dragBtn < NBTN ? g_btns[dragBtn].cx : g_custom[dragBtn - NBTN].cx;
            float cy = dragBtn < NBTN ? g_btns[dragBtn].cy : g_custom[dragBtn - NBTN].cy;
            grabOff = { m.x - (pr.x + cx * pw), m.y - (pr.y + cy * ph) };
        }
    }
    if (dragBtn >= 0 && downNow) {
        float nx = clampf((m.x - grabOff.x - pr.x) / pw, 0.02f, 0.98f);
        float ny = clampf((m.y - grabOff.y - pr.y) / ph, 0.03f, 0.97f);
        float &bx = dragBtn < NBTN ? g_btns[dragBtn].cx : g_custom[dragBtn - NBTN].cx;
        float &by = dragBtn < NBTN ? g_btns[dragBtn].cy : g_custom[dragBtn - NBTN].cy;
        if (nx != bx || ny != by) { bx = nx; by = ny; layoutDirty = true; }
    }
    if (IsMouseButtonReleased(MOUSE_BUTTON_LEFT)) { dragBtn = -1; if (layoutDirty) { saveLayout(); layoutDirty = false; } }

    // ---- preview: every button of the shown control set (the old code only drew custom ones) ----
    for (int i = 0; i < total; i++) {
        if (!previewShows(i)) continue;
        bool isC = i >= NBTN;
        const char *label = isC ? g_custom[i - NBTN].label : g_btns[i].label;
        float bcx = isC ? g_custom[i - NBTN].cx : g_btns[i].cx, bcy = isC ? g_custom[i - NBTN].cy : g_btns[i].cy;
        float br = isC ? g_custom[i - NBTN].r : g_btns[i].r;
        bool hid = isC ? g_custom[i - NBTN].hidden : g_btns[i].hidden;
        bool unset = isC && g_custom[i - NBTN].key <= 0 && !g_custom[i - NBTN].cmd[0];
        bool menuPad = !isC && isMenuOnlyLabel(label);
        float cx = pr.x + bcx * pw, cy = pr.y + bcy * ph, r = br * side;
        Color fill = hid ? Color{40, 40, 46, 120} : isC ? Color{255, 220, 120, 60} : menuPad ? Color{90, 200, 140, 60} : Color{90, 150, 230, 60};
        Color edge = hid ? Color{90, 90, 100, 255} : unset ? Color{255, 90, 90, 255} : isC ? Color{255, 220, 120, 255} : menuPad ? Color{110, 220, 160, 255} : Color{120, 170, 230, 255};
        DrawCircle((int)cx, (int)cy, r, fill);
        DrawCircleLines((int)cx, (int)cy, r, edge);
        if (i == selBtn) DrawCircleLines((int)cx, (int)cy, r + 3 * S, YELLOW);
        int tfs = (int)(r * (strlen(label) > 3 ? 0.42f : 0.55f)); if (tfs < 10) tfs = 10;
        const char *shown = unset ? "?" : label;
        int tw = MeasureText(shown, tfs);
        DrawText(shown, (int)(cx - tw / 2), (int)(cy - tfs / 2), tfs, hid ? Color{110, 110, 120, 255} : RAYWHITE);
    }

    // ---- right panel (scrolls) ----
    float px = pr.x + pw + 16 * S, pwid = area.x + area.width - px;
    Rectangle panel{ px, area.y, pwid, area.height };
    if (scrolling && CheckCollisionPointRec(pressPos, panel) && dragBtn < 0) panelScroll -= dragDy;
    panelScroll = std::max(0.0f, std::min(std::max(0.0f, panelContentH - panel.height), panelScroll));
    g_clip = panel;
    BeginScissorMode((int)panel.x, (int)panel.y, (int)panel.width, (int)panel.height);
    float y = area.y - panelScroll;
    const float bh = 52 * S, step = 60 * S;
    int fs = (int)(22 * S);
    auto pbtn = [&](const char *label, bool en, Color c) { return button(Rectangle{ px, y, pwid, bh }, label, en, c) && CheckCollisionPointRec(tapPos, panel); };

    if (pbtn(previewMenu ? "Showing: START MENU controls" : "Showing: PLAY controls", true, previewMenu ? Color{43, 100, 70, 255} : Color{43, 75, 111, 255})) { previewMenu = !previewMenu; selBtn = -1; }
    y += step;

    bool isC = selBtn >= NBTN;
    if (selBtn >= 0 && !isC) {
        CBtn &b = g_btns[selBtn];
        DrawText(TextFormat("Selected: %s", b.label), (int)px, (int)y, (int)(26 * S), YELLOW); y += 40 * S;
        DrawText(TextFormat("Size %d%%", (int)(b.r * 1000 + 0.5f)), (int)px, (int)(y + 12 * S), fs, RAYWHITE);
        if (button(Rectangle{ px + pwid - 150 * S, y, 70 * S, bh }, "-") && CheckCollisionPointRec(tapPos, panel)) { b.r = clampf(b.r - 0.005f, 0.02f, 0.2f); saveLayout(); }
        if (button(Rectangle{ px + pwid - 70 * S, y, 70 * S, bh }, "+") && CheckCollisionPointRec(tapPos, panel)) { b.r = clampf(b.r + 0.005f, 0.02f, 0.2f); saveLayout(); }
        y += step;
        if (pbtn(b.hidden ? "Hidden - tap to show" : "Shown - tap to hide", true, b.hidden ? Color{90, 50, 50, 255} : Color{43, 120, 70, 255})) { b.hidden = !b.hidden; saveLayout(); }
        y += step;
        if (pbtn("Reset this button", true, Color{43, 75, 111, 255})) { resetButton(b); saveLayout(); }
        y += step;
    } else if (isC) {
        size_t ci = (size_t)(selBtn - NBTN);
        CCustom &b = g_custom[ci];
        DrawText(TextFormat("Custom: %s", b.label), (int)px, (int)y, (int)(26 * S), YELLOW); y += 40 * S;
        const char *what = b.cmd[0] ? TextFormat("Runs: %s", b.cmd) : b.key > 0 ? TextFormat("Sends Android key code %d", b.key) : "No action yet - choose one";
        DrawText(what, (int)px, (int)y, (int)(19 * S), b.key > 0 || b.cmd[0] ? RAYWHITE : Color{255, 120, 100, 255}); y += 30 * S;
        if (pbtn("Choose action...", true, Color{43, 100, 160, 255})) { pickerOpen = true; pickScroll = 0; }
        y += step;
        DrawText(TextFormat("Size %d%%", (int)(b.r * 1000 + 0.5f)), (int)px, (int)(y + 12 * S), fs, RAYWHITE);
        if (button(Rectangle{ px + pwid - 150 * S, y, 70 * S, bh }, "-") && CheckCollisionPointRec(tapPos, panel)) { b.r = clampf(b.r - 0.005f, 0.02f, 0.2f); saveLayout(); }
        if (button(Rectangle{ px + pwid - 70 * S, y, 70 * S, bh }, "+") && CheckCollisionPointRec(tapPos, panel)) { b.r = clampf(b.r + 0.005f, 0.02f, 0.2f); saveLayout(); }
        y += step;
        if (pbtn(b.hidden ? "Hidden - tap to show" : "Shown - tap to hide", true, b.hidden ? Color{90, 50, 50, 255} : Color{43, 120, 70, 255})) { b.hidden = !b.hidden; saveLayout(); }
        y += step;
        if (pbtn("Delete this button", true, Color{150, 45, 45, 255})) { g_custom.erase(g_custom.begin() + ci); selBtn = -1; saveLayout(); }
        y += step;
    } else {
        for (auto &l : wrap("Drag a button to move it. Tap one to select it, then change its size, hide it or (custom buttons) choose its action.", fs, pwid)) { DrawText(l.c_str(), (int)px, (int)y, fs, GRAY); y += 28 * S; }
        y += 12 * S;
    }
    if (pbtn("Add custom button", !previewMenu && (int)g_custom.size() < 24, Color{43, 100, 160, 255})) {
        CCustom nb{};
        strncpy(nb.label, "NEW", sizeof nb.label - 1);
        nb.key = 0; nb.cx = 0.60f; nb.cy = 0.40f; nb.r = 0.06f; nb.hidden = false;
        g_custom.push_back(nb);
        selBtn = NBTN + (int)g_custom.size() - 1;
        pickerOpen = true; pickScroll = 0;
        saveLayout();
    }
    y += step;
    if (pbtn("Reset ALL buttons", true, Color{110, 40, 40, 255})) { initLayout(); g_custom.clear(); selBtn = -1; saveLayout(); }
    y += step + 6 * S;

    DrawText("Stick feel", (int)px, (int)y, (int)(20 * S), Color{150, 180, 210, 255}); y += 30 * S;
    int d;
    if ((d = stepperRow(Rectangle{ px, y, pwid, bh }, "Dead zone", f2(g_deadzone)))) { g_deadzone = clampf(g_deadzone + d * 0.02f, 0.05f, 0.45f); saveLayout(); } y += step;
    if ((d = stepperRow(Rectangle{ px, y, pwid, bh }, "Run zone", f2(g_runzone)))) { g_runzone = clampf(g_runzone + d * 0.05f, 0.60f, 1.05f); saveLayout(); } y += step;
    if ((d = stepperRow(Rectangle{ px, y, pwid, bh }, "Diag bias", f2(g_diagbias)))) { g_diagbias = clampf(g_diagbias + d * 0.1f, 1.0f, 3.0f); saveLayout(); } y += step;

    for (auto &l : wrap("Saved automatically. The engine reads the layout when it starts, so press PLAY again after changes.", (int)(18 * S), pwid)) { DrawText(l.c_str(), (int)px, (int)y, (int)(18 * S), GRAY); y += 24 * S; }
    y += 20 * S;
    EndScissorMode();
    panelContentH = y + panelScroll - area.y;
}

// ---- ENGINE LOG -------------------------------------------------------------------------------
static std::vector<std::string> elogLines;
static std::string elogRaw;
static long long elogSig = -1;
static bool elogFollow = true, elogPaused = false, elogRunning = false;
static float elogW = 0;
static double elogNext = 0;
static long long elogSize = 0;
static std::string engineLogPath() { return cfgDirDefault + "/engine-log.txt"; }

static void pollEngineLog() {
    if (GetTime() < elogNext) return;
    elogNext = GetTime() + 0.4;
    struct stat st;
    elogRunning = !internalDir.empty() && stat((internalDir + "/engine.running").c_str(), &st) == 0;
    if (elogPaused) return;
    std::string path = engineLogPath();
    if (stat(path.c_str(), &st) != 0) { if (elogSig != 0) { elogSig = 0; elogRaw.clear(); elogSize = 0; elogW = -1; } return; }
    long long sig = (long long)st.st_size * 1000003LL + (long long)st.st_mtime;
    if (sig == elogSig) return;
    elogSig = sig; elogSize = st.st_size;
    FILE *f = fopen(path.c_str(), "rb"); if (!f) return;
    long long start = st.st_size > 40000 ? st.st_size - 40000 : 0;
    fseek(f, (long)start, SEEK_SET);
    std::string t; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0) t.append(b, n);
    fclose(f);
    if (start > 0) { size_t nl = t.find('\n'); if (nl != std::string::npos) t.erase(0, nl + 1); }
    for (auto &c : t) if (c == '\r' || c == '\0') c = ' ';
    elogRaw = t; elogW = -1;
}

static void drawEngineLogTab(Rectangle area, Jni &j) {
    pollEngineLog();
    float bh = 56 * S, gap = 10 * S, bw = (area.width - 3 * gap) / 4;
    if (button(Rectangle{ area.x, area.y, bw, bh }, elogFollow ? "Follow: ON" : "Follow: OFF", true, elogFollow ? Color{43, 120, 70, 255} : Color{43, 75, 111, 255})) { elogFollow = !elogFollow; if (elogFollow) scroll[TAB_ENGINELOG] = 1e9f; }
    if (button(Rectangle{ area.x + (bw + gap), area.y, bw, bh }, elogPaused ? "Paused" : "Pause", true, elogPaused ? Color{150, 110, 30, 255} : Color{43, 75, 111, 255})) { elogPaused = !elogPaused; elogSig = -1; }
    if (button(Rectangle{ area.x + 2 * (bw + gap), area.y, bw, bh }, "Clear", true, Color{110, 40, 40, 255})) { if (FILE *f = fopen(engineLogPath().c_str(), "w")) fclose(f); elogRaw.clear(); elogSig = -1; elogW = -1; say("Engine log cleared."); }
    if (button(Rectangle{ area.x + 3 * (bw + gap), area.y, bw, bh }, "Export")) say(j.callStr("exportEngineLog"));
    float y = area.y + bh + 8 * S;
    DrawText(elogRunning ? "engine process: RUNNING" : "engine process: not running", (int)area.x, (int)y, (int)(18 * S), elogRunning ? GREEN : GRAY);
    DrawText(TextFormat("%s  (%s)", engineLogPath().c_str(), fmtSize(elogSize).c_str()), (int)(area.x + 300 * S), (int)y, (int)(14 * S), Color{130, 150, 170, 255});
    Rectangle box{ area.x, y + 28 * S, area.width, area.y + area.height - (y + 28 * S) };
    DrawRectangleRec(box, Color{10, 12, 18, 255});
    int lfs = (int)(16 * S);
    if (elogW != box.width) {
        elogW = box.width;
        elogLines = wrap(elogRaw.empty() ? "Nothing yet. Press PLAY - everything the engine prints appears here." : elogRaw, lfs, box.width - 16 * S);
        if (elogFollow) scroll[TAB_ENGINELOG] = 1e9f;
    }
    float lh = 20 * S;
    float before = scroll[TAB_ENGINELOG];
    applyScroll(TAB_ENGINELOG, box, elogLines.size() * lh + 8 * S);
    // Only an UPWARD drag (dragDy < 0) counts as "the user scrolled away"; a finger touching
    // the box while a new log line arrives must not turn Follow off.
    if (scrolling && CheckCollisionPointRec(pressPos, box) && dragDy < 0) elogFollow = false;
    BeginScissorMode((int)box.x, (int)box.y, (int)box.width, (int)box.height);
    float ly = box.y + 4 * S - scroll[TAB_ENGINELOG];
    for (auto &l : elogLines) {
        if (ly > box.y - lh && ly < box.y + box.height) {
            std::string lo = lower(l);
            Color c = (lo.find("error") != std::string::npos || lo.find("fatal") != std::string::npos || lo.find("failed") != std::string::npos || lo.find("cannot") != std::string::npos) ? Color{255, 120, 100, 255}
                    : (lo.find("warning") != std::string::npos || lo.find("could not") != std::string::npos) ? Color{240, 200, 100, 255} : Color{200, 210, 220, 255};
            DrawText(l.c_str(), (int)(box.x + 8 * S), (int)ly, lfs, c);
        }
        ly += lh;
    }
    EndScissorMode();
}

// ---- FILES ------------------------------------------------------------------------------------
struct FEntry { std::string name; bool dir; long long size; };
static std::vector<FEntry> fmEntries;
static int fmRoot = 0;
static std::string fmCwd, fmSel, fmConfirm;
static bool fmDirty = true;
static double fmConfirmUntil = 0, fmNext = 0;
static const char *FM_ROOTS[] = { "WADS", "ENGINE", "SAVES", "CONFIG", "ALL" };

static std::string fmRootPath(int i) {
    switch (i) {
        case 0: return wadDir;
        case 1: return cfgDirDefault + "/engine";
        case 2: return saveDirSel;
        case 3: return cfgDir;
        default: return cfgDirDefault;
    }
}
static bool fmRelist() {
    fmEntries.clear();
    DIR *d = opendir(fmCwd.c_str());
    if (!d) return false;
    while (dirent *e = readdir(d)) {
        std::string n = e->d_name;
        if (n == "." || n == "..") continue;
        struct stat st;
        if (stat((fmCwd + "/" + n).c_str(), &st) != 0) continue;
        fmEntries.push_back({ n, S_ISDIR(st.st_mode) != 0, (long long)st.st_size });
    }
    closedir(d);
    std::sort(fmEntries.begin(), fmEntries.end(), [](const FEntry &a, const FEntry &b) { if (a.dir != b.dir) return a.dir; return lower(a.name) < lower(b.name); });
    fmDirty = false;
    return true;
}
static void fmGoRoot(int i) { fmRoot = i; fmCwd = fmRootPath(i); mkdirs(fmCwd); fmSel.clear(); fmDirty = true; scroll[TAB_FILES] = 0; }

static void drawFilesTab(Rectangle area, Jni &j) {
    if (fmCwd.empty()) fmGoRoot(0);
    if (GetTime() > fmNext) { fmNext = GetTime() + 5.0; fmDirty = true; }
    bool listed = true;
    if (fmDirty) listed = fmRelist();
    std::string root = fmRootPath(fmRoot);
    float gap = 8 * S, bh = 54 * S;
    float cw = (area.width - 4 * gap) / 5;
    for (int i = 0; i < 5; i++)
        if (button(Rectangle{ area.x + i * (cw + gap), area.y, cw, bh }, FM_ROOTS[i], true, i == fmRoot ? Color{43, 100, 160, 255} : Color{29, 37, 51, 255})) fmGoRoot(i);
    float y = area.y + bh + 8 * S;
    for (auto &l : wrap(fmCwd, (int)(16 * S), area.width)) { DrawText(l.c_str(), (int)area.x, (int)y, (int)(16 * S), Color{130, 150, 170, 255}); y += 20 * S; }
    struct statvfs sv;
    if (statvfs(fmCwd.c_str(), &sv) == 0) { DrawText(TextFormat("free: %s", fmtSize((long long)sv.f_bavail * (long long)sv.f_frsize).c_str()), (int)area.x, (int)y, (int)(16 * S), Color{130, 150, 170, 255}); y += 22 * S; }
    y += 4 * S;

    float aw = (area.width - 4 * gap) / 5;
    bool atRoot = fmCwd == root;
    if (button(Rectangle{ area.x, y, aw, bh }, "Up", !atRoot)) { size_t k = fmCwd.find_last_of('/'); if (k != std::string::npos && k >= root.size()) { fmCwd = fmCwd.substr(0, k); fmSel.clear(); fmDirty = true; scroll[TAB_FILES] = 0; } }
    if (button(Rectangle{ area.x + (aw + gap), y, aw, bh }, "Import")) {
        if (fmRoot == 1 && atRoot) j.pick(1);
        else { j.callVoidStr("setImportDir", fmCwd); j.pick(5); }
    }
    bool hasSel = !fmSel.empty();
    // In-place mod folder outside the app sandbox: no write permission, so hide the
    // mutating buttons rather than offering a Rename/Delete that will fail.
    bool externalReadOnly = modDirInPlace && (fmRoot == 0 || fmRoot == 4)
            && fmCwd.rfind(modDirCached, 0) == 0 && fmCwd != wadDir;
    bool canRename = hasSel && !(fmRoot == 1 && atRoot) && !externalReadOnly;
    if (button(Rectangle{ area.x + 2 * (aw + gap), y, aw, bh }, "Rename", canRename)) j.callVoidStr("renameFile", fmCwd + "/" + fmSel);
    bool confirming = hasSel && fmConfirm == fmSel && GetTime() < fmConfirmUntil;
    if (button(Rectangle{ area.x + 3 * (aw + gap), y, aw, bh }, confirming ? "CONFIRM?" : "Delete", hasSel && !externalReadOnly, Color{110, 40, 40, 255})) {
        if (!confirming) { fmConfirm = fmSel; fmConfirmUntil = GetTime() + 3.0; say("Tap Delete again to delete " + fmSel); }
        else {
            std::string full = fmCwd + "/" + fmSel;
            bool isDir = false; for (auto &e : fmEntries) if (e.name == fmSel) isDir = e.dir;
            if (fmRoot == 1 && atRoot && !isDir) j.callVoidStr("deleteFromEngineFolder", fmSel);
            else if (isDir) { if (rmdir(full.c_str()) == 0) say("Deleted folder " + fmSel); else say("Folder is not empty - open it and delete its files first."); }
            else if (remove(full.c_str()) == 0) say("Deleted " + fmSel); else say("Could not delete " + fmSel);
            fmSel.clear(); fmConfirm.clear(); fmDirty = true; refreshFiles(); refreshEngine(j);
        }
    }
    if (button(Rectangle{ area.x + 4 * (aw + gap), y, aw, bh }, "Refresh")) { fmDirty = true; refreshFiles(); refreshEngine(j); say("Refreshed."); }
    y += bh + 8 * S;

    Rectangle list{ area.x, y, area.width, area.y + area.height - y };
    g_clip = list;
    float rowH = 56 * S;
    int extra = atRoot ? 0 : 1;
    applyScroll(TAB_FILES, list, (fmEntries.size() + extra + 1) * rowH);
    BeginScissorMode((int)list.x, (int)list.y, (int)list.width, (int)list.height);
    float ry = list.y - scroll[TAB_FILES];
    int fs = (int)(22 * S);
    if (!listed) { DrawText("Cannot open this folder.", (int)list.x, (int)ry, fs, Color{255, 120, 100, 255}); }
    else if (fmEntries.empty() && atRoot) {
        const char *hint = fmRoot == 1 ? "Empty. Drop liblzdoom.so, libSDL2.so and *.pk3 here." : "Empty. Tap Import to add files.";
        DrawText(hint, (int)list.x, (int)ry, fs, Color{200, 200, 120, 255});
    }
    if (!atRoot) {
        Rectangle r{ list.x, ry, list.width, rowH - 6 * S };
        if (button(r, "", true, Color{29, 37, 51, 255}) && CheckCollisionPointRec(tapPos, list)) { size_t k = fmCwd.find_last_of('/'); if (k != std::string::npos && k >= root.size()) { fmCwd = fmCwd.substr(0, k); fmSel.clear(); fmDirty = true; scroll[TAB_FILES] = 0; } }
        DrawText("[..]  up", (int)(r.x + 14 * S), (int)(r.y + (r.height - fs) / 2), fs, SKYBLUE);
        ry += rowH;
    }
    std::vector<FEntry> snap = fmEntries;
    for (auto &e : snap) {
        Rectangle r{ list.x, ry, list.width, rowH - 6 * S };
        bool sel = e.name == fmSel;
        if (ry + rowH >= list.y && ry <= list.y + list.height) {
            if (button(r, "", true, sel ? Color{43, 100, 70, 255} : Color{25, 30, 42, 255}) && CheckCollisionPointRec(tapPos, list)) {
                if (e.dir) { fmCwd += "/" + e.name; fmSel.clear(); fmDirty = true; scroll[TAB_FILES] = 0; }
                else fmSel = sel ? std::string() : e.name;
            }
            std::string label = (e.dir ? "[DIR] " : "") + e.name;
            DrawText(label.c_str(), (int)(r.x + 14 * S), (int)(r.y + (r.height - fs) / 2), fs, e.dir ? SKYBLUE : RAYWHITE);
            if (!e.dir) { std::string sz = fmtSize(e.size); DrawText(sz.c_str(), (int)(r.x + r.width - MeasureText(sz.c_str(), fs) - 14 * S), (int)(r.y + (r.height - fs) / 2), fs, Color{150, 170, 190, 255}); }
        }
        ry += rowH;
    }
    EndScissorMode();
}


// ---- PROFILES ----------------------------------------------------------------------------------
static std::vector<std::string> g_profiles;
static std::string g_activeProfile;
static std::string g_profileFingerprint;   // active id + "\n" + sorted profile ids
static double g_profileNext = 0;

static void refreshProfiles(Jni &j) {
    // Cheap fingerprint first: activeProfile + listProfilesJoined are two JNI calls that reach
    // the launcher's SharedPreferences + File.listFiles. Only do it every 2 s, and only rebuild
    // the vector when the fingerprint changed, so the render thread is not doing a cross-process
    // preference read every 0.4 s while idle on the PROFILES tab.
    std::string act = j.callStr("activeProfile");
    std::string raw = j.callStr("listProfilesJoined");
    std::string fp = act + "\n" + raw;
    if (fp == g_profileFingerprint) return;
    g_profileFingerprint = fp;
    g_activeProfile = act;
    g_profiles.clear();
    for (auto &l : splitLines(raw)) if (!l.empty()) g_profiles.push_back(l);
}

static void drawProfilesTab(Rectangle area, Jni &j) {
    if (GetTime() > g_profileNext) { g_profileNext = GetTime() + 2.0; refreshProfiles(j); }
    // The four-button row (New/Duplicate/Rename/Delete) plus the override row is wider than a
    // 5" 720p screen. Scroll the whole tab instead of clipping it.
    g_clip = area;
    float contentH = 1400 * S + g_profiles.size() * 64 * S;
    applyScroll(TAB_PROFILES, area, contentH);
    BeginScissorMode((int)area.x, (int)area.y, (int)area.width, (int)area.height);
    float bh = 60 * S, y = area.y - scroll[TAB_PROFILES];
    DrawText("Active profile", (int)area.x, (int)y, (int)(24 * S), SKYBLUE); y += 36 * S;
    DrawText(g_activeProfile.empty() ? "(shared engine folder)" : g_activeProfile.c_str(),
             (int)area.x, (int)y, (int)(30 * S), RAYWHITE); y += 50 * S;
    if (button(Rectangle{ area.x, y, 260 * S, bh }, "New / switch profile...")) {
        // The Java side shows an EditText dialog and switches when it returns.
        j.callVoid("promptNewProfile");
    }
    if (button(Rectangle{ area.x + 275 * S, y, 180 * S, bh }, "Duplicate...")) j.callVoid("promptDuplicateProfile");
    if (button(Rectangle{ area.x + 470 * S, y, 200 * S, bh }, "Rename active...")) j.callVoid("promptRenameProfile");
    if (button(Rectangle{ area.x + 685 * S, y, 220 * S, bh }, "Delete active", !g_activeProfile.empty(), Color{110, 40, 40, 255}))
        j.callVoid("promptDeleteProfile");
    y += bh + 20 * S;

    DrawText("Profiles (tap to switch)", (int)area.x, (int)y, (int)(22 * S), SKYBLUE); y += 36 * S;
    Rectangle list{ area.x, y, area.width, area.y + area.height - y };
    // The wrapper above already scrolled the whole tab. The list is a *sub*-scroll: it
    // must use TAB_PROFILES, not TAB_ENGINE, or the two accumulators fight for the same
    // drag delta and the ENGINE tab opens mid-scroll after visiting PROFILES.
    // Outer content height covers the button row + override row + list, so the list
    // itself gets a negative bound (clamped to 0) and the wrapper does all the work.
    float listH = (g_profiles.size() + 2) * 64 * S;
    applyScroll(TAB_PROFILES, list, listH);
    BeginScissorMode((int)list.x, (int)list.y, (int)list.width, (int)list.height);
    float ry = list.y - scroll[TAB_PROFILES];
    int fs = (int)(22 * S);
    {
        Rectangle r{ list.x, ry, list.width, 58 * S };
        bool sel = g_activeProfile.empty();
        if (button(r, "", true, sel ? Color{43, 100, 70, 255} : Color{29, 37, 51, 255}) && CheckCollisionPointRec(tapPos, list)) {
            j.callVoidStr("setActiveProfile", "");
            refreshProfiles(j); syncSel(j); refreshEngine(j);
        }
        DrawText("(shared engine folder)", (int)(r.x + 14 * S), (int)(r.y + (r.height - fs) / 2), fs, RAYWHITE);
        ry += 64 * S;
    }
    for (auto &p : g_profiles) {
        Rectangle r{ list.x, ry, list.width, 58 * S };
        bool sel = p == g_activeProfile;
        if (button(r, "", true, sel ? Color{43, 100, 70, 255} : Color{29, 37, 51, 255}) && CheckCollisionPointRec(tapPos, list)) {
            j.callVoidStr("setActiveProfile", p);
            refreshProfiles(j); syncSel(j); refreshEngine(j);
        }
        DrawText(p.c_str(), (int)(r.x + 14 * S), (int)(r.y + (r.height - fs) / 2), fs, RAYWHITE);
        ry += 64 * S;
    }
    EndScissorMode();
    // Engine folder override: lets a profile point at the visible Android/data/<pkg>/files/engine
    // folder (or any other) instead of filesDir/profiles/<id>/engine. Useful when the engine
    // is shipped with a modpack and must not be copied.
    float oy = list.y + list.height + 12 * S;
    std::string ov = j.callStr("engineOverride");
    DrawText(ov.empty() ? "Engine folder: (profile / shared default)"
                        : ("Engine folder override: " + ov).c_str(),
             (int)area.x, (int)oy, (int)(20 * S), ov.empty() ? GRAY : Color{240, 200, 100, 255});
    oy += 30 * S;
    if (button(Rectangle{ area.x, oy, 260 * S, 52 * S }, "Set override...")) {
        // The Java side shows an EditText dialog; main.cpp cannot pass a callback, so the
        // dialog result is applied server-side and picked up by the 0.4 s status poll.
        j.callVoid("promptEngineOverride");
    }
    if (button(Rectangle{ area.x + 275 * S, oy, 200 * S, 52 * S }, "Clear override", !ov.empty())) {
        j.callVoidStr("setEngineOverride", "");
        refreshEngine(j);
    }
    if (button(Rectangle{ area.x + 490 * S, oy, 300 * S, 52 * S }, "Reset profile engine.ini", true, Color{110, 40, 40, 255})) {
        j.callVoid("resetProfileIni");
        say("Profile engine.ini will be recreated on the next PLAY.");
    }
    EndScissorMode();
}

// ------------------------------------------------------------------------------------------------ main
int main() {
    SetTraceLogLevel(LOG_WARNING);
    InitWindow(0, 0, "ZDoom Raylib");
    SetExitKey(KEY_NULL);
    SetTargetFPS(30);
    Jni j;

#if defined(__ANDROID__)
    android_app *app = GetAndroidApp();
    std::string internalPath = (app && app->activity && app->activity->internalDataPath) ? app->activity->internalDataPath : ".";
#else
    std::string internalPath = ".";
#endif
    profileDir = internalPath + "/profile"; mkdirs(profileDir);
    selFile = profileDir + "/selection.txt";
    wadDir = j.callStr("wadDir"); if (wadDir.empty()) wadDir = internalPath + "/wads";
    mkdirs(wadDir);
    refreshDirs(j);
    refreshModDir(j);
    internalDir = internalPath;
    settingsFile = profileDir + "/settings.txt";
    layoutFile = cfgDirDefault + "/touch-layout.txt";
    initLayout(); loadSettings(); loadLayout();
    loadSel(); syncSel(j); refreshEngine(j); refreshFiles(); refreshLog(j); logStamp = j.callStr("logStamp");
    if (hasLog) say("A crash log exists - open CRASH LOG to export it.");

    Tab tab = TAB_PLAY;
    Tab prevTab = TAB_PLAY;
    bool quit = false;
    double nextPoll = 0;
    std::vector<std::string> logLines; std::string logShown; float logW = 0;

    while (!quit && !WindowShouldClose()) {
        S = GetScreenHeight() / 720.0f; if (S < 0.6f) S = 0.6f;
        float W = (float)GetScreenWidth(), H = (float)GetScreenHeight();
        inputBegin();

        if (GetTime() > nextPoll) {
            nextPoll = GetTime() + 0.4;
            std::string st = j.callStr("takeStatus");
            if (!st.empty()) { say(st); refreshDirs(j); refreshModDir(j); refreshEngine(j); refreshFiles(); refreshLog(j); fmDirty = true; g_profileNext = 0; syncSel(j); }
            std::string ls = j.callStr("logStamp");
            if (ls != logStamp) {
                logStamp = ls; refreshLog(j);
                size_t tail = logText.size() > 6000 ? logText.size() - 6000 : 0;
                std::string recent = logText.substr(tail);
                if (recent.find("ENGINE EXITED") != std::string::npos || recent.find("NATIVE CRASH") != std::string::npos ||
                    recent.find("JAVA CRASH") != std::string::npos || recent.find("ERROR:") != std::string::npos)
                    say("The engine stopped - open CRASH LOG for the reason.");
            }
        }
        if (IsKeyPressed(KEY_BACK)) { if (tab != TAB_PLAY) tab = TAB_PLAY; else quit = true; }
        // Entering a tab that has its own scroll accumulator resets it. Without this, the
        // ENGINE tab (which shares no state now) and the PROFILES tab (which shares
        // scroll[TAB_PROFILES] with its own inner list) would still remember the last
        // position from the previous visit and start mid-scroll.
        if (tab != prevTab) {
            if (tab == TAB_PROFILES) scroll[TAB_PROFILES] = 0;
            prevTab = tab;
        }

        BeginDrawing();
        ClearBackground(Color{17, 21, 30, 255});

        // Tab bar
        float barH = 70 * S, viewW = W - 90 * S;
        static float tabScroll = 0;
        float tabX[TAB_COUNT + 1], total = 6 * S;
        std::string tabLabel[TAB_COUNT];
        for (int i = 0; i < TAB_COUNT; i++) {
            tabLabel[i] = TAB_NAMES[i]; if (i == TAB_LOG && hasLog) tabLabel[i] += " !";
            tabX[i] = total; total += MeasureText(tabLabel[i].c_str(), (int)(26 * S)) + 44 * S;
        }
        tabX[TAB_COUNT] = total;
        if (scrolling && pressPos.y < barH && pressPos.x < viewW) tabScroll -= dragDx;
        tabScroll = clampf(tabScroll, 0, std::max(0.0f, total - viewW));
        BeginScissorMode(0, 0, (int)viewW, (int)barH);
        for (int i = 0; i < TAB_COUNT; i++) {
            Rectangle r{ tabX[i] - tabScroll, 8 * S, tabX[i + 1] - tabX[i] - 8 * S, barH - 12 * S };
            if (button(r, tabLabel[i].c_str(), true, i == (int)tab ? Color{43, 100, 160, 255} : Color{29, 37, 51, 255}) && tapPos.x < viewW) tab = (Tab)i;
        }
        EndScissorMode();
        if (button(Rectangle{ W - 80 * S, 8 * S, 74 * S, barH - 12 * S }, "X", true, Color{110, 40, 40, 255})) quit = true;

        Rectangle area{ 16 * S, barH + 10 * S, W - 32 * S, H - barH - 70 * S };
        int fs = (int)(24 * S);

        if (tab == TAB_PLAY) {
            // PLAY tab body is scrollable. The old fixed layout overflowed on small screens and
            // when many mods were selected: the load-order list pushed the PLAY button and the
            // crash-log banner below the visible area. Wrapping the body in BeginScissorMode +
            // applyScroll (same pattern as SETTINGS and CONTROLS) fixes that.
            g_clip = area;
            // Reserve a fixed extra height for the autostart + skill rows so the total does not
            // depend on whether an IWAD / crash log exists yet. 700 * S covers every path.
            float contentH = 760 * S + modSel.size() * 50 * S;
            applyScroll(TAB_PLAY, area, contentH);
            BeginScissorMode((int)area.x, (int)area.y, (int)area.width, (int)area.height);
            float y = area.y - scroll[TAB_PLAY];

            DrawText("LZDoom", (int)area.x, (int)y, (int)(44 * S), RAYWHITE); y += 56 * S;
            DrawText(engine.ok ? "Engine: ready" : "Engine: NOT ready - open the ENGINE tab", (int)area.x, (int)y, fs, engine.ok ? GREEN : Color{255, 120, 100, 255}); y += 36 * S;
            DrawText(g_activeProfile.empty() ? "Profile: (shared)" : ("Profile: " + g_activeProfile).c_str(), (int)area.x, (int)y, (int)(20 * S), Color{150, 180, 210, 255}); y += 30 * S;
            std::string iw = iwadSel.empty() ? "none - import one in GAMES" : iwadSel.substr(iwadSel.find_last_of('/') + 1);
            DrawText(("IWAD: " + iw).c_str(), (int)area.x, (int)y, fs, RAYWHITE); y += 36 * S;
            DrawText(TextFormat("Mods: %d selected", (int)modSel.size()), (int)area.x, (int)y, fs, RAYWHITE); y += 44 * S;

            // Renderer selector: OpenGL ES vs Software (SoftPoly / True colour)
            Rectangle rRend{ area.x, y, std::min(area.width, 560 * S), 50 * S };
            const char *rendLabel = TextFormat("Renderer: [%s]", RENDERERS[cfg.renderer].name);
            if (button(rRend, rendLabel, true, cfg.renderer == 0 ? Color{43, 100, 70, 255} : Color{110, 75, 40, 255})
                    && CheckCollisionPointRec(tapPos, area)) {
                cfg.renderer = (cfg.renderer + 1) % NREND;
                saveSettings();
                say(TextFormat("Renderer set to: %s", RENDERERS[cfg.renderer].name));
            }
            y += 60 * S;

            // Launch target: Auto-start world (with the chosen skill) OR stop at the Doom main
            // menu. When the menu is chosen, -skill is still passed (so the engine remembers it
            // for the New Game default) but the skill buttons are disabled: picking one would do
            // nothing until Auto-start is turned back on.
            {
                Rectangle rAuto{ area.x, y, std::min(area.width, 560 * S), 56 * S };
                int fsAuto = (int)(24 * S);
                DrawRectangleRounded(rAuto, 0.15f, 6, Color{25, 30, 42, 255});
                DrawText("Auto-start world", (int)(rAuto.x + 14 * S), (int)(rAuto.y + (rAuto.height - fsAuto) / 2), fsAuto, RAYWHITE);
                Rectangle rOn{ rAuto.x + rAuto.width - 180 * S, rAuto.y + 6 * S, 170 * S, rAuto.height - 12 * S };
                if (button(rOn, cfg.autoStartWorld ? "ON" : "OFF", true,
                           cfg.autoStartWorld ? Color{43, 120, 70, 255} : Color{70, 50, 50, 255})
                        && CheckCollisionPointRec(tapPos, area)) {
                    cfg.autoStartWorld = !cfg.autoStartWorld;
                    saveSettings();
                    say(cfg.autoStartWorld ? "Auto-start: ON (skill applies immediately)" : "Auto-start: OFF (starts at the Doom menu)");
                }
            }
            y += 68 * S;

            // Skill row: only meaningful when Auto-start is ON. Disabled (greyed) otherwise.
            {
                bool skillEnabled = cfg.autoStartWorld;
                Color skillLabelColor = skillEnabled ? RAYWHITE : Color{110, 116, 126, 255};
                DrawText("Skill", (int)area.x, (int)(y + 12 * S), fs, skillLabelColor);
                for (int sk = 1; sk <= 5; sk++) {
                    Rectangle r{ area.x + 110 * S + (sk - 1) * 84 * S, y, 76 * S, 56 * S };
                    Color base = !skillEnabled ? Color{40, 44, 52, 255}
                              : (sk == skill ? Color{43, 120, 70, 255} : Color{29, 37, 51, 255});
                    if (button(r, TextFormat("%d", sk), skillEnabled, base) && CheckCollisionPointRec(tapPos, area)) { skill = sk; saveSel(); }
                }
                if (!skillEnabled)
                    DrawText("(enable Auto-start world to choose)", (int)(area.x + 110 * S + 5 * 84 * S + 10 * S), (int)(y + 16 * S), (int)(16 * S), Color{150, 150, 160, 255});
            }
            y += 80 * S;

            bool can = engine.ok && !iwadSel.empty();
            if (button(Rectangle{ area.x, y, std::min(area.width, 560 * S), 96 * S }, "PLAY", can, Color{43, 120, 70, 255})
                    && CheckCollisionPointRec(tapPos, area)) {
                if (!isFile(engine.lib) || !isFile(engine.sdl)) { refreshEngine(j); say("Engine files changed - check the ENGINE tab."); }
                else { saveSel(); say("Starting engine..."); j.startEngine(engine.lib, engine.sdl, buildArgs()); }
            }
            y += 108 * S;
            float btnW = std::min(area.width, 560 * S);
            float halfW = (btnW - 10 * S) / 2;
            if (button(Rectangle{ area.x, y, halfW, 56 * S }, "Touch Controls", true, Color{43, 75, 111, 255})) { tab = TAB_CONTROLS; }
            if (button(Rectangle{ area.x + halfW + 10 * S, y, halfW, 56 * S }, "Edit Settings", true, Color{43, 75, 111, 255})) { tab = TAB_SETTINGS; }
            y += 70 * S;
            if (!can) { DrawText(engine.ok ? "Pick an IWAD in GAMES first." : "Import liblzdoom.so, libSDL2.so and zdoom.pk3 in ENGINE first.", (int)area.x, (int)y, (int)(20 * S), Color{200, 200, 120, 255}); y += 30 * S; }
            if (!modSel.empty()) {
                DrawText(g_activeProfile.empty() ? "Load order (top loads first):" : TextFormat("Load order - saved in profile %s (top loads first):", g_activeProfile.c_str()),
                         (int)area.x, (int)y, (int)(20 * S), Color{150, 180, 210, 255}); y += 30 * S;
                float listW = std::min(area.width, 560 * S);
                float bx = area.x + listW - 3 * 76 * S + 6 * S;        // three 70-wide buttons: ^  v  x
                int fsRow = (int)(20 * S), mvFrom = -1, mvTo = -1, rmIdx = -1;
                for (int i = 0; i < (int)modSel.size(); i++) {
                    const std::string &full = modSel[i];
                    std::string nm = full.substr(full.find_last_of('/') + 1);
                    bool missing = !isFile(full);
                    std::string shown = std::to_string(i + 1) + ". " + nm + (missing ? " (missing)" : "");
                    float maxW = bx - area.x - 10 * S;
                    bool cut = false;
                    while (shown.size() > 6 && MeasureText((shown + (cut ? ".." : "")).c_str(), fsRow) > maxW) { shown.pop_back(); cut = true; }
                    if (cut) shown += "..";
                    DrawText(shown.c_str(), (int)area.x, (int)(y + 10 * S), fsRow, missing ? Color{255, 120, 100, 255} : RAYWHITE);
                    bool tapOk = CheckCollisionPointRec(tapPos, area);
                    if (button(Rectangle{ bx, y, 70 * S, 44 * S }, "^", i > 0, Color{29, 37, 51, 255}) && tapOk) { mvFrom = i; mvTo = i - 1; }
                    if (button(Rectangle{ bx + 76 * S, y, 70 * S, 44 * S }, "v", i + 1 < (int)modSel.size(), Color{29, 37, 51, 255}) && tapOk) { mvFrom = i; mvTo = i + 1; }
                    if (button(Rectangle{ bx + 152 * S, y, 70 * S, 44 * S }, "x", true, Color{110, 40, 40, 255}) && tapOk) rmIdx = i;
                    y += 50 * S;
                }
                // Apply after the loop: editing modSel while iterating it re-ordered/skipped rows.
                if (rmIdx >= 0) { std::string nm = modSel[rmIdx]; modSel.erase(modSel.begin() + rmIdx); saveSel(); say("Removed " + nm.substr(nm.find_last_of('/') + 1)); }
                else if (mvFrom >= 0) { std::swap(modSel[mvFrom], modSel[mvTo]); saveSel(); }
            }
            if (hasLog) {
                Rectangle r{ area.x, y + 8 * S, area.width, 64 * S };
                if (button(r, "Crash log found - tap to open CRASH LOG", true, Color{120, 40, 40, 255})) tab = TAB_LOG;
            }
            EndScissorMode();
        } else if (tab == TAB_GAMES) {
            float bh = 64 * S;
            if (button(Rectangle{ area.x, area.y, 330 * S, bh }, "Import WAD / PK3...")) j.pick(0);
            if (button(Rectangle{ area.x + 345 * S, area.y, 180 * S, bh }, "Rescan")) { refreshFiles(); say("Rescanned."); }
            if (button(Rectangle{ area.x + 540 * S, area.y, 240 * S, bh }, "Read from folder...")) j.callVoid("pickModFolder");
            if (!modDirCached.empty() && modDirCached != wadDir && button(Rectangle{ area.x + 795 * S, area.y, 220 * S, bh }, "Back to import mode", true, Color{110, 40, 40, 255})) {
                j.callVoid("clearModDir"); refreshModDir(j); refreshFiles();
            }
            DrawText((std::string("Mods: ") + (modDirCached.empty() ? wadDir : modDirCached) + (modDirInPlace ? "  [in place]" : "  [import mode]")).c_str(),
                     (int)area.x, (int)(area.y + bh + 6 * S), (int)(16 * S), modDirInPlace ? Color{240, 200, 100, 255} : Color{130, 150, 170, 255});
            Rectangle list{ area.x, area.y + bh + 30 * S, area.width, area.height - bh - 30 * S };
            float rowH = 60 * S, ch = (files.size() + 2) * rowH;
            applyScroll(TAB_GAMES, list, ch);
            BeginScissorMode((int)list.x, (int)list.y, (int)list.width, (int)list.height);
            float y = list.y - scroll[TAB_GAMES];
            if (files.empty()) {
                DrawText("No files yet. Tap Import and choose your IWAD (doom2.wad, freedoom2.wad ...).", (int)list.x, (int)y, fs, Color{200, 200, 120, 255});
                y += rowH; // push the IWAD header down so it doesn't overlap
            }
            for (int pass = 0; pass < 2; pass++) {
                DrawText(pass == 0 ? "IWADs (pick one)" : "Mods / PWADs (toggle)", (int)list.x, (int)y, (int)(20 * S), Color{150, 180, 210, 255}); y += rowH * 0.6f;
                for (auto &f : files) {
                    if (f.iwad != (pass == 0)) continue;
                    Rectangle r{ list.x, y, list.width, rowH - 6 * S };
                    bool sel = pass == 0 ? f.path == iwadSel : modHas(f.path);
                    if (button(r, "", true, sel ? Color{43, 100, 70, 255} : Color{29, 37, 51, 255})) {
                        if (CheckCollisionPointRec(tapPos, list)) {
                            if (pass == 0) iwadSel = f.path; else { if (sel) modSel.erase(std::find(modSel.begin(), modSel.end(), f.path)); else modSel.push_back(f.path); }
                            saveSel();
                        }
                    }
                    std::string mark = !sel ? "[ ] " : pass == 0 ? "[x] " : "[" + std::to_string((int)(std::find(modSel.begin(), modSel.end(), f.path) - modSel.begin()) + 1) + "] ";
                    DrawText((mark + f.name).c_str(), (int)(r.x + 16 * S), (int)(r.y + (r.height - fs) / 2), fs, RAYWHITE);
                    y += rowH;
                }
                y += rowH * 0.3f;
            }
            EndScissorMode();
        } else if (tab == TAB_FOLDERS) {
            float y = area.y;
            DrawText("Folders (tap Change to type a path)", (int)area.x, (int)y, fs, SKYBLUE); y += 44 * S;
            struct Row { const char *title, *key; std::string *cur, *def; } rows[2] = {
                { "Config folder (engine.ini)", "config_dir", &cfgDir, &cfgDirDefault },
                { "Save folder (saves)", "save_dir", &saveDirSel, &saveDirDefault } };
            for (auto &r : rows) {
                DrawText(r.title, (int)area.x, (int)y, fs, RAYWHITE); y += 34 * S;
                for (auto &l : wrap(*r.cur, (int)(20 * S), area.width)) { DrawText(l.c_str(), (int)area.x, (int)y, (int)(20 * S), *r.cur == *r.def ? GREEN : Color{240, 200, 100, 255}); y += 26 * S; }
                DrawText(*r.cur == *r.def ? "(default)" : "(custom)", (int)area.x, (int)y, (int)(18 * S), GRAY); y += 30 * S;
                if (button(Rectangle{ area.x, y, 200 * S, 60 * S }, "Change")) j.callVoidStr("editDir", r.key);
                if (button(Rectangle{ area.x + 215 * S, y, 260 * S, 60 * S }, "Reset to default")) { j.callVoidStr("resetDir", r.key); refreshDirs(j); }
                y += 90 * S;
            }
            if (button(Rectangle{ area.x, y, 420 * S, 60 * S }, "Reset engine.ini (fix corrupt config)")) { std::string ini = cfgDir + "/engine.ini"; remove(ini.c_str()); say("engine.ini deleted - it is recreated on next PLAY."); }
            y += 80 * S;
            if (j.callBool("dirFallback")) { DrawText("A custom folder is not writable - using the default.", (int)area.x, (int)y, (int)(20 * S), Color{255, 120, 100, 255}); y += 30 * S; }
            for (auto &l : wrap("Paths under Android/data/com.raylib.zdoom.launcher/ always work. Anywhere else needs 'All files access' for this app.", (int)(18 * S), area.width)) { DrawText(l.c_str(), (int)area.x, (int)y, (int)(18 * S), GRAY); y += 24 * S; }
        } else if (tab == TAB_ENGINE) {
            float bh = 64 * S;
            if (button(Rectangle{ area.x, area.y, 300 * S, bh }, "Import any file...")) j.pick(1);
            if (button(Rectangle{ area.x + 315 * S, area.y, 150 * S, bh }, "Re-check")) { refreshEngine(j); say("Engine re-checked."); }

            Rectangle box{ area.x, area.y + bh + 12 * S, area.width, area.height - bh - 12 * S };
            std::vector<std::string> fileNames;
            std::string engineDirStr = engine.dir;
            DIR *d = opendir(engineDirStr.c_str());
            if (d) {
                while (dirent *e = readdir(d)) {
                    std::string n = e->d_name;
                    if (n == "." || n == "..") continue;
                    struct stat st;
                    if (stat((engineDirStr + "/" + n).c_str(), &st) == 0 && S_ISREG(st.st_mode)) {
                        fileNames.push_back(n);
                    }
                }
                closedir(d);
            }
            std::sort(fileNames.begin(), fileNames.end());

            float rowH = 46 * S;
            float totalContentH = 150 * S + fileNames.size() * rowH;
            applyScroll(TAB_ENGINE, box, totalContentH);

            BeginScissorMode((int)box.x, (int)box.y, (int)box.width, (int)box.height);
            float y = box.y - scroll[TAB_ENGINE];

            auto lines = wrap(engine.report, (int)(20 * S), box.width);
            float lh = 26 * S;
            for (auto &l : lines) {
                Color c = l.rfind("OK ", 0) == 0 ? GREEN : (l.rfind("MISSING", 0) == 0 || l.rfind("BAD", 0) == 0) ? Color{255, 120, 100, 255} : RAYWHITE;
                DrawText(l.c_str(), (int)box.x, (int)y, (int)(20 * S), c); y += lh;
            }
            y += 20 * S;
            DrawText("Files in engine folder (visible):", (int)box.x, (int)y, (int)(22 * S), SKYBLUE); y += 40 * S;
            // List BOTH copies so the user sees what they dropped into
            // Android/data/<pkg>/files/engine (visible, getExternalFilesDir/engine) as well as the
            // private runtime copy that EngineHostActivity actually System.load()s (filesDir/engine).
            // resolveEngine() returns the private dir as engine.dir.
            {
                std::string visDir = j.callStr("defaultConfigDir") + "/engine";
                DIR *vd = opendir(visDir.c_str());
                if (vd) {
                    std::vector<std::string> visNames;
                    while (dirent *ve = readdir(vd)) {
                        std::string vn = ve->d_name;
                        if (vn == "." || vn == "..") continue;
                        struct stat vst;
                        if (stat((visDir + "/" + vn).c_str(), &vst) == 0 && S_ISREG(vst.st_mode)) visNames.push_back(vn);
                    }
                    closedir(vd);
                    std::sort(visNames.begin(), visNames.end());
                    for (const auto &vn : visNames) {
                        Rectangle rowR{ box.x, y, box.width, rowH - 4 * S };
                        DrawRectangleRec(rowR, Color{20, 26, 36, 255});
                        DrawText(vn.c_str(), (int)(rowR.x + 10 * S), (int)(rowR.y + 10 * S), (int)(18 * S), RAYWHITE);
                        Rectangle btnExp{ rowR.x + rowR.width - 160 * S, rowR.y + 4 * S, 70 * S, rowH - 12 * S };
                        if (button(btnExp, "Export", true, Color{43, 100, 160, 255})) {
                            j.callVoidStr("exportFile", vn);
                            say(j.callStr("takeStatus"));
                        }
                        Rectangle btnDel{ rowR.x + rowR.width - 80 * S, rowR.y + 4 * S, 70 * S, rowH - 12 * S };
                        if (button(btnDel, "Delete", true, Color{120, 40, 40, 255})) {
                            j.callVoidStr("deleteFromEngineFolder", vn);
                            say(j.callStr("takeStatus"));
                            refreshEngine(j);
                        }
                        y += rowH;
                    }
                }
            }
            DrawText("Files in engine folder (private, runtime):", (int)box.x, (int)y, (int)(22 * S), SKYBLUE); y += 40 * S;

            for (const auto &name : fileNames) {
                Rectangle rowR{ box.x, y, box.width, rowH - 4 * S };
                DrawRectangleRec(rowR, Color{25, 30, 42, 255});
                DrawText(name.c_str(), (int)(rowR.x + 10 * S), (int)(rowR.y + 10 * S), (int)(18 * S), RAYWHITE);

                Rectangle btnExp{ rowR.x + rowR.width - 160 * S, rowR.y + 4 * S, 70 * S, rowH - 12 * S };
                if (button(btnExp, "Export", true, Color{43, 100, 160, 255})) {
                    j.callVoidStr("exportFile", name);
                    say(j.callStr("takeStatus"));
                }

                Rectangle btnDel{ rowR.x + rowR.width - 80 * S, rowR.y + 4 * S, 70 * S, rowH - 12 * S };
                if (button(btnDel, "Delete", true, Color{120, 40, 40, 255})) {
                    j.callVoidStr("deleteEngineFile", name);
                    say(j.callStr("takeStatus"));
                    refreshEngine(j);
                }

                y += rowH;
            }

            EndScissorMode();
        } else if (tab == TAB_FILES) {
            drawFilesTab(area, j);
        } else if (tab == TAB_PROFILES) {
            drawProfilesTab(area, j);
        } else if (tab == TAB_CONTROLS) {
            drawControlsTab(area);
        } else if (tab == TAB_SETTINGS) {
            drawSettingsTab(area);
        } else if (tab == TAB_ENGINELOG) {
            drawEngineLogTab(area, j);
        } else {
            float bh = 60 * S, bw = (area.width - 4 * 10 * S) / 5;
            if (button(Rectangle{ area.x, area.y, bw, bh }, "Export")) { say(j.callStr("exportLog")); }
            if (button(Rectangle{ area.x + (bw + 10 * S), area.y, bw, bh }, "Share")) j.callVoid("shareLog");
            if (button(Rectangle{ area.x + 2 * (bw + 10 * S), area.y, bw, bh }, "Refresh")) { refreshLog(j); say("Log reloaded."); }
            if (button(Rectangle{ area.x + 4 * (bw + 10 * S), area.y, bw, bh }, "Capture")) { j.callVoid("captureLog"); say("Capturing engine log..."); }
            if (button(Rectangle{ area.x + 3 * (bw + 10 * S), area.y, bw, bh }, "Clear", hasLog, Color{110, 40, 40, 255})) { j.callVoid("clearLog"); refreshLog(j); say("Log cleared."); }
            Rectangle box{ area.x, area.y + bh + 10 * S, area.width, area.height - bh - 10 * S };
            DrawRectangleRec(box, Color{10, 12, 18, 255});
            if (logShown != logText || logW != box.width) { logShown = logText; logW = box.width; logLines = wrap(hasLog ? logText : "No crash log. If the engine crashes, the report appears here and can be exported to Downloads.", (int)(16 * S), box.width - 16 * S); scroll[TAB_LOG] = 1e9f; }
            float lh = 20 * S;
            applyScroll(TAB_LOG, box, logLines.size() * lh + 8 * S);
            BeginScissorMode((int)box.x, (int)box.y, (int)box.width, (int)box.height);
            float y = box.y + 4 * S - scroll[TAB_LOG];
            for (auto &l : logLines) {
                if (y > box.y - lh && y < box.y + box.height) DrawText(l.c_str(), (int)(box.x + 8 * S), (int)y, (int)(16 * S), l.rfind("===", 0) == 0 ? Color{255, 140, 110, 255} : Color{200, 210, 220, 255});
                y += lh;
            }
            EndScissorMode();
        }

        if (GetTime() < toastUntil) {
            int tfs = (int)(20 * S);
            DrawRectangle(0, (int)(H - 44 * S), (int)W, (int)(44 * S), Color{25, 30, 42, 255});
            DrawText(toast.c_str(), (int)(16 * S), (int)(H - 34 * S), tfs, Color{255, 230, 150, 255});
        }
        EndDrawing();
    }
    saveSel();
    CloseWindow();
    return 0;
}