package com.raylib.zdoom.launcher;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.libsdl.app.SDLActivity;

public class TouchPad extends View {
    private static final int LOCAL_HUD      = -1;
    private static final int LOCAL_MENU     = -2;
    private static final int LOCAL_SENS     = -3;
    private static final int LOCAL_WHEEL    = -4;
    private static final int LOCAL_QC       = -5;
    private static final int LOCAL_KB       = -6;
    private static final int LOCAL_SETTINGS = -7;
    /** Button runs a console command (Btn.cmd) through the command ring instead of sending a key. */
    private static final int LOCAL_CMD      = -8;
    /** The engine binds KP0..KP5 to "exec touch-ring-N.cfg" (see main.cpp buildArgs). Android KEYCODE_NUMPAD_0 = 144. */
    private static final int RING_SIZE      = 6;
    private static final int RING_KEY0      = KeyEvent.KEYCODE_NUMPAD_0;
    private static final int MAX_CMD_LEN    = 95;

    public static final class Btn {
        public final String label;
        public final int key;
        public float cx, cy, r;
        public final boolean extra;
        public boolean down, hidden;
        /** true = user-made button (layout line "custom ..."), false = built-in button. */
        public boolean custom;
        /** true = only shown while the Doom menu controls (MENU mode) are active. */
        public boolean menuOnly;
        /** Console command text for a custom command button (kept so a re-save does not lose it). "" = none. */
        public String cmd = "";

        Btn(String l, int k, float cx, float cy, float r, boolean extra) {
            this.label = l;
            this.key = k;
            this.cx = cx;
            this.cy = cy;
            this.r = r;
            this.extra = extra;
        }

        Btn menu() { this.menuOnly = true; return this; }
        /** Built-in console-command button (+cmd = hold, anything else = one shot). */
        Btn c(String command) { this.cmd = command; return this; }
    }

    private static final Btn[] DEFAULTS = {
        new Btn("FIRE",    KeyEvent.KEYCODE_CTRL_LEFT, 0.86f, 0.66f, 0.12f, false),
        new Btn("ALT",     KeyEvent.KEYCODE_ALT_LEFT,  0.86f, 0.48f, 0.08f, false),
        new Btn("USE",     KeyEvent.KEYCODE_SPACE,     0.72f, 0.80f, 0.08f, false),
        new Btn("JUMP",    KeyEvent.KEYCODE_Q,         0.93f, 0.36f, 0.07f, false),
        new Btn("CROUCH",  KeyEvent.KEYCODE_C,         0.93f, 0.22f, 0.06f, false),
        new Btn("RUN",     KeyEvent.KEYCODE_SHIFT_LEFT,0.72f, 0.65f, 0.06f, false),
        new Btn("WHEEL",   LOCAL_WHEEL,                0.86f, 0.84f, 0.07f, false),
        new Btn("<",       LOCAL_CMD,                  0.38f, 0.91f, 0.05f, false).c("weapprev"),
        new Btn(">",       LOCAL_CMD,                  0.62f, 0.91f, 0.05f, false).c("weapnext"),
        new Btn("RLD",     LOCAL_CMD,                  0.74f, 0.50f, 0.055f, false).c("+reload"),
        new Btn("ESC",     KeyEvent.KEYCODE_ESCAPE,    0.05f, 0.08f, 0.05f, false),
        new Btn("MENU",    LOCAL_MENU,                 0.12f, 0.08f, 0.05f, false),
        new Btn("SET",     LOCAL_SETTINGS,             0.05f, 0.22f, 0.05f, false),
        new Btn("HUD",     LOCAL_HUD,                  0.19f, 0.08f, 0.05f, false),
        new Btn("MAP",     KeyEvent.KEYCODE_TAB,       0.82f, 0.08f, 0.05f, true),
        new Btn("QC",      LOCAL_QC,                   0.75f, 0.08f, 0.05f, true),
        new Btn("CON",     KeyEvent.KEYCODE_GRAVE,     0.90f, 0.08f, 0.05f, true),
        new Btn("KB",      LOCAL_KB,                   0.97f, 0.08f, 0.05f, true),
        new Btn("OK",      KeyEvent.KEYCODE_ENTER,     0.26f, 0.08f, 0.05f, true),
        new Btn("Y",       KeyEvent.KEYCODE_Y,         0.33f, 0.08f, 0.05f, true),
        new Btn("ZIN",     KeyEvent.KEYCODE_EQUALS,    0.40f, 0.08f, 0.05f, true),
        new Btn("ZOUT",    KeyEvent.KEYCODE_MINUS,     0.47f, 0.08f, 0.05f, true),
        new Btn("SENS",    LOCAL_SENS,                 0.12f, 0.22f, 0.05f, true),
        new Btn("1",       KeyEvent.KEYCODE_1,         0.54f, 0.08f, 0.04f, true),
        new Btn("2",       KeyEvent.KEYCODE_2,         0.60f, 0.08f, 0.04f, true),
        new Btn("3",       KeyEvent.KEYCODE_3,         0.66f, 0.08f, 0.04f, true),
        new Btn("4",       KeyEvent.KEYCODE_4,         0.54f, 0.16f, 0.04f, true),
        new Btn("5",       KeyEvent.KEYCODE_5,         0.60f, 0.16f, 0.04f, true),
        new Btn("6",       KeyEvent.KEYCODE_6,         0.66f, 0.16f, 0.04f, true),
        new Btn("7",       KeyEvent.KEYCODE_7,         0.72f, 0.16f, 0.04f, true),
        // Mod / LZDoom actions (console commands; work with any mod that uses the standard user/inventory actions)
        new Btn("USR1",    LOCAL_CMD,                  0.54f, 0.24f, 0.04f, true).c("+user1"),
        new Btn("USR2",    LOCAL_CMD,                  0.60f, 0.24f, 0.04f, true).c("+user2"),
        new Btn("USR3",    LOCAL_CMD,                  0.66f, 0.24f, 0.04f, true).c("+user3"),
        new Btn("USR4",    LOCAL_CMD,                  0.72f, 0.24f, 0.04f, true).c("+user4"),
        new Btn("INV<",    LOCAL_CMD,                  0.54f, 0.32f, 0.04f, true).c("invprev"),
        new Btn("ITEM",    LOCAL_CMD,                  0.60f, 0.32f, 0.04f, true).c("invuse"),
        new Btn("INV>",    LOCAL_CMD,                  0.66f, 0.32f, 0.04f, true).c("invnext"),
        new Btn("ZOOM",    LOCAL_CMD,                  0.72f, 0.32f, 0.04f, true).c("+zoom"),
        new Btn("FLY+",    LOCAL_CMD,                  0.54f, 0.40f, 0.04f, true).c("+moveup"),
        new Btn("FLY-",    LOCAL_CMD,                  0.60f, 0.40f, 0.04f, true).c("+movedown"),
        new Btn("CNTR",    LOCAL_CMD,                  0.66f, 0.40f, 0.04f, true).c("centerview"),
        new Btn("LAND",    LOCAL_CMD,                  0.72f, 0.40f, 0.04f, true).c("land"),
        // Start-menu / Doom-menu navigation pad (only visible in MENU mode)
        new Btn("UP",      KeyEvent.KEYCODE_DPAD_UP,    0.14f, 0.58f, 0.06f, false).menu(),
        new Btn("DN",      KeyEvent.KEYCODE_DPAD_DOWN,  0.14f, 0.86f, 0.06f, false).menu(),
        new Btn("LT",      KeyEvent.KEYCODE_DPAD_LEFT,  0.05f, 0.72f, 0.06f, false).menu(),
        new Btn("RT",      KeyEvent.KEYCODE_DPAD_RIGHT, 0.23f, 0.72f, 0.06f, false).menu()
    };
    private final List<Btn> btns = new ArrayList<>();

    private final SharedPreferences prefs;
    private final Btn[] owner = new Btn[32];
    private int stickId = -1, lookId = -1, menuId = -1, wheelId = -1;
    private float sx, sy, px, py, lastLx, lastLy, downX, downY;
    private long lookDownAt;
    private boolean lookMoved;
    private boolean fw, bk, lf, rt, run;
    /** Keys we have sent KEYDOWN for and not yet KEYUP (so releaseGameInput can release them). */
    private final java.util.Set<Integer> heldKeys = new java.util.HashSet<>();
    private int stickSector = -1;   // last 8-way sector (hysteresis), -1 = stick centred
    private boolean showExtra = true, menuMode = false;
    private float sensMul = 1.0f, opacity = 0.7f;
    private boolean invertY = false;

    // Fire pointer tracking
    private int lastFireId = -1;
    private float lastFx, lastFy;
    private boolean fireHeld = false;

    // Beloko Options
    private boolean precisionShoot = true;
    private boolean showSticks = true;
    private boolean fixedStick = false;
    private boolean enableWeaponWheel = true;
    private int doubleTapMove = 1;
    private int doubleTapLook = 0;

    // Audio & Engine states
    private int masterVol = 10, musicVol = 6, sfxVol = 10;
    private int rendererIdx = 0, scaleIdx = 0, fpsIdx = 0;
    private boolean vsync = false, showFps = false, crosshair = true, runAlways = true, freelook = true;
    /** True when the launcher passes +set cl_run 1 (SETTINGS -> Always run). Then the pad must
     *  not also hold SHIFT, or the engine sees speed*speed. Set from settings.txt. */
    private boolean soundOn = true, musicOn = true;   // owned by the launcher; kept so an in-game save does not reset them

    private boolean autoWorld = false;
    private long lastMoveTapTime = 0, lastLookTapTime = 0;
    private static final long DOUBLE_TAP_TIMEOUT = 280;

    private float deadZone = 0.18f;
    private float runZone = 0.70f;    // fraction of the ring that switches to run
    private float diagBias = 1.6f;
    private float zoneSplit = 0.35f;   // fraction of screen width that is the move zone
    /** true = 8-way sector output (Doom / D-pad style, recommended);
     *  false = old independent-axis output with diagBias. */
    private boolean tapFire = true;
    private boolean editLayoutMode = false;
    private Btn editDragBtn = null;
    private boolean moveLikeMouse = false;   // quick tap in the look area = mouse click (fire in game)
    private boolean stick8Way = false;
    private boolean trackpadMove = true; // True = Move via swipe trackpad (No joystick/D-pad)
    private boolean deltaTouchMove = true; // Delta Touch style smooth movement

    // Weapon Wheel
    private boolean wheelActive = false;
    private float wheelX, wheelY;
    private int selectedWheelSlot = -1;
    /** Weapon slots 1..9 and 0 (every game / mod uses the same "slot N" command). */
    private static final int WHEEL_SLOTS = 10;

    private String toast = "";
    private long toastUntil = 0;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF wheelBounds = new RectF();

    public TouchPad(Context c) {
        super(c);
        setFocusable(false);
        setHapticFeedbackEnabled(true);
        prefs = c.getSharedPreferences("touchpad", Context.MODE_PRIVATE);
        showExtra = prefs.getBoolean("extra", true);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(3f);
        txt.setTextAlign(Paint.Align.CENTER);

        for (Btn b : DEFAULTS) {
            Btn n = new Btn(b.label, b.key, b.cx, b.cy, b.r, b.extra);
            n.menuOnly = b.menuOnly;
            n.cmd = b.cmd;
            btns.add(n);
        }
        loadAllSettings(c);
        // Engine starts at the Doom main menu (Launch Target = Doom Main Menu): begin with the menu controls.
        if (!autoWorld) {
            menuMode = true;
            say("Start menu: use the pad / tap items. Tap MENU for game controls.");
        }
    }

    private int al(int argb) {
        int a = (int) (((argb >>> 24) & 0xFF) * opacity);
        return (a << 24) | (argb & 0xFFFFFF);
    }

    // The touch layout is device-level (one phone, one thumb): it stays in the shared
    // external files dir, NOT under the active profile, so switching engine builds keeps it.
    private File getLayoutFile(Context c) {
        File dir = c.getExternalFilesDir(null);
        if (dir == null || !dir.isDirectory()) dir = c.getFilesDir();
        return new File(dir, "touch-layout.txt");
    }

    private File getSettingsFile(Context c) {
        File prof = new File(c.getFilesDir(), "profile");
        prof.mkdirs();
        return new File(prof, "settings.txt");
    }

    private void parseLayoutLine(String ln) {
        String[] t = ln.trim().split("\\s+");
        if (t.length < 2) return;
        switch (t[0]) {
            case "opacity":     opacity = Math.max(0.1f, Math.min(1f, Float.parseFloat(t[1]))); break;
            case "sens":        sensMul = Math.max(0.25f, Math.min(4.0f, Float.parseFloat(t[1]))); break;
            // yawsens/pitchsens are read for backward compatibility but ignored: the new
            // model is a single multiplier. Save once and they disappear.
            case "yawsens":     break;
            case "pitchsens":   break;
            case "invy":        invertY = "1".equals(t[1]); break;
            case "precision":   precisionShoot = "1".equals(t[1]); break;
            case "showsticks":  showSticks = "1".equals(t[1]); break;
            case "fixedstick":  fixedStick = "1".equals(t[1]); break;
            case "weaponwheel": enableWeaponWheel = "1".equals(t[1]); break;
            case "dtmove":      doubleTapMove = Integer.parseInt(t[1]); break;
            case "dtlook":      doubleTapLook = Integer.parseInt(t[1]); break;
            case "deadzone":    deadZone = Math.max(0.05f, Math.min(0.5f, Float.parseFloat(t[1]))); break;
            case "zonesplit":   zoneSplit = Math.max(0.20f, Math.min(0.60f, Float.parseFloat(t[1]))); break;
            case "runzone":     runZone  = Math.max(0.5f,  Math.min(1.2f, Float.parseFloat(t[1]))); break;
            case "diagbias":    diagBias = Math.max(1.0f,  Math.min(3.0f, Float.parseFloat(t[1]))); break;
            case "stick8way":   stick8Way = "1".equals(t[1]); break;
            case "deltatouch":  deltaTouchMove = !"0".equals(t[1]); break;
            case "tapfire":     tapFire = "1".equals(t[1]); break;
            case "trackpadmove": trackpadMove = "1".equals(t[1]); break;
            case "movelikemouse": moveLikeMouse = "1".equals(t[1]); break;
            case "btn":
                if (t.length >= 6) {
                    for (Btn b : btns) {
                        if (!b.custom && b.label.equals(t[1])) {
                            b.cx = Math.max(0f, Math.min(1f, Float.parseFloat(t[2])));
                            b.cy = Math.max(0f, Math.min(1f, Float.parseFloat(t[3])));
                            b.r  = Math.max(0.02f, Math.min(0.3f, Float.parseFloat(t[4])));
                            b.hidden = "1".equals(t[5]);
                        }
                    }
                }
                break;
            case "custom":
                // custom LABEL KEYCODE cx cy r hidden [CMD~with~tildes]
                if (t.length >= 7) {
                    Btn nb = new Btn(t[1], Integer.parseInt(t[2]),
                            Math.max(0f, Math.min(1f, Float.parseFloat(t[3]))),
                            Math.max(0f, Math.min(1f, Float.parseFloat(t[4]))),
                            Math.max(0.02f, Math.min(0.3f, Float.parseFloat(t[5]))), false);
                    nb.custom = true;
                    nb.hidden = "1".equals(t[6]);
                    if (t.length >= 8 && !"-".equals(t[7])) nb.cmd = t[7];
                    btns.add(nb);
                }
                break;
        }
    }

    private void loadAllSettings(Context c) {
        // 1. Load layout
        // Custom buttons are re-read from the file every time, so drop the old ones first (no removeIf: API 24).
        for (java.util.Iterator<Btn> it = btns.iterator(); it.hasNext(); ) {
            if (it.next().custom) it.remove();
        }
        File f = getLayoutFile(c);
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String ln;
                while ((ln = r.readLine()) != null) {
                    try {
                        parseLayoutLine(ln);
                    } catch (Throwable ignored) { /* one bad line must not drop the rest of the file */ }
                }
            } catch (Throwable ignored) {}
        }

        // 2. Load settings.txt
        File sf = getSettingsFile(c);
        if (sf.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(sf))) {
                String ln;
                while ((ln = r.readLine()) != null) {
                    String[] kv = ln.trim().split("=");
                    if (kv.length != 2) continue;
                    int v;
                    try { v = Integer.parseInt(kv[1].trim()); } catch (NumberFormatException nfe) { continue; }
                    switch (kv[0]) {
                        case "autoWorld": autoWorld = (v != 0); break;
                        case "sound": soundOn = (v != 0); break;
                        case "musicOn": musicOn = (v != 0); break;
                        case "master": masterVol = v; break;
                        case "music": musicVol = v; break;
                        case "sfx": sfxVol = v; break;
                        case "scale": scaleIdx = v; break;
                        case "renderer": rendererIdx = v; break;
                        case "fps": fpsIdx = v; break;
                        case "vsync": vsync = (v != 0); break;
                        case "showFps": showFps = (v != 0); break;
                        case "crosshair": crosshair = (v != 0); break;
                        case "run": runAlways = (v != 0); break;
                        case "freelook": freelook = (v != 0); break;
                        case "stick8way": stick8Way = (v != 0); break;
                        case "deltaTouchMove": deltaTouchMove = (v != 0); break;
                        case "tapfire": tapFire = (v != 0); break;
                        case "trackpadMove": trackpadMove = (v != 0); break;
                        case "moveLikeMouse": moveLikeMouse = (v != 0); break;
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private void saveAllSettings(Context c) {
        saveLayoutFile(c);
        saveSettingsFile(c);
    }

    private void saveLayoutFile(Context c) {
        File f = getLayoutFile(c);
        try (FileWriter w = new FileWriter(f)) {
            w.write(String.format(java.util.Locale.US, "version 3\nopacity %.2f\nsens %.2f\ninvy %d\n",
                    opacity, sensMul, invertY ? 1 : 0));
            w.write(String.format(java.util.Locale.US, "precision %d\nshowsticks %d\nfixedstick %d\nweaponwheel %d\ndtmove %d\ndtlook %d\n",
                    precisionShoot ? 1 : 0, showSticks ? 1 : 0, fixedStick ? 1 : 0, enableWeaponWheel ? 1 : 0, doubleTapMove, doubleTapLook));
            w.write(String.format(java.util.Locale.US, "deadzone %.3f\nrunzone %.3f\ndiagbias %.3f\nstick8way %d\ntapfire %d\nzonesplit %.3f\n",
                    deadZone, runZone, diagBias, stick8Way ? 1 : 0, tapFire ? 1 : 0, zoneSplit));
            w.write(String.format(java.util.Locale.US, "movelikemouse %d\n", moveLikeMouse ? 1 : 0));
            for (Btn b : btns) {
                if (b.custom) {
                    w.write(String.format(java.util.Locale.US, "custom %s %d %.4f %.4f %.4f %d %s\n", b.label, b.key,
                            b.cx, b.cy, b.r, b.hidden ? 1 : 0, b.cmd == null || b.cmd.isEmpty() ? "-" : b.cmd));
                } else {
                    w.write(String.format(java.util.Locale.US, "btn %s %.4f %.4f %.4f %d\n", b.label, b.cx, b.cy, b.r, b.hidden ? 1 : 0));
                }
            }
        } catch (Throwable ignored) {}

    }

    private void saveSettingsFile(Context c) {
        File sf = getSettingsFile(c);
        try (FileWriter w = new FileWriter(sf)) {
            w.write("master=" + masterVol + "\n");
            w.write("music=" + musicVol + "\n");
            w.write("sfx=" + sfxVol + "\n");
            w.write("sound=" + (soundOn ? 1 : 0) + "\nmusicOn=" + (musicOn ? 1 : 0) + "\n");
            w.write("autoWorld=" + (autoWorld ? 1 : 0) + "\n");
            w.write("scale=" + scaleIdx + "\n");
            w.write("renderer=" + rendererIdx + "\n");
            w.write("fps=" + fpsIdx + "\n");
            w.write("vsync=" + (vsync ? 1 : 0) + "\n");
            w.write("showFps=" + (showFps ? 1 : 0) + "\n");
            w.write("crosshair=" + (crosshair ? 1 : 0) + "\n");
            w.write("run=" + (runAlways ? 1 : 0) + "\n");
            w.write("freelook=" + (freelook ? 1 : 0) + "\n");
            w.write("lookSens=" + (int)(sensMul * 10f) + "\n");
            // yawSens/pitchSens were removed when look() became a single multiplier (fix_and_profile_5).
            // Reading them back is done by parseLayoutLine() for v2 layouts; writing them here made javac
            // fail because the fields no longer exist. Save once and they are gone from the file too.
            w.write("opacity=" + (int)(opacity * 10f) + "\n");
            w.write("invertY=" + (invertY ? 1 : 0) + "\n");
            w.write("precision=" + (precisionShoot ? 1 : 0) + "\n");
            w.write("showSticks=" + (showSticks ? 1 : 0) + "\n");
            w.write("fixedStick=" + (fixedStick ? 1 : 0) + "\n");
            w.write("weaponWheel=" + (enableWeaponWheel ? 1 : 0) + "\n");
            w.write("dtMove=" + doubleTapMove + "\n");
            w.write("dtLook=" + doubleTapLook + "\n");
            w.write("stick8way=" + (stick8Way ? 1 : 0) + "\ntapfire=" + (tapFire ? 1 : 0) + "\n");
            w.write("trackpadMove=" + (trackpadMove ? 1 : 0) + "\n");
            w.write("deltaTouchMove=" + (deltaTouchMove ? 1 : 0) + "\n");
            w.write("moveLikeMouse=" + (moveLikeMouse ? 1 : 0) + "\n");
        } catch (Throwable ignored) {}
    }

    private void showInGameSettingsDialog() {
        Context ctx = getContext();
        ScrollView sv = new ScrollView(ctx);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 24, 32, 24);
        sv.addView(root);

        TextView note = new TextView(ctx);
        note.setText("• Touch & audio apply immediately.\n• Items marked [Restart required] apply on next launch.");
        note.setTextColor(Color.parseColor("#90CAF9"));
        note.setTextSize(13);
        root.addView(note);

        // Section: Live Touch Settings
        addHeader(root, "TOUCH CONTROLS (LIVE)");
        SeekBar opBar = addSlider(root, "Button Opacity", (int)(opacity * 100), 10, 100, "%");
        SeekBar sensBar = addSlider(root, "Look sensitivity", (int)(sensMul * 100), 25, 400, "%");
        SeekBar zoneBar = addSlider(root, "Move-zone width", (int)(zoneSplit * 100), 20, 60, "%");
        CheckBox invCb = addCheckBox(root, "Invert Look Y", invertY);
        CheckBox precCb = addCheckBox(root, "Precision Shoot (Aim dampening)", precisionShoot);
        CheckBox stickCb = addCheckBox(root, "Show Virtual Analog Stick", showSticks);
        CheckBox fixStickCb = addCheckBox(root, "Fixed Stick Position", fixedStick);
        CheckBox wheelCb = addCheckBox(root, "Radial Weapon Wheel", enableWeaponWheel);
        CheckBox dtCb = addCheckBox(root, "Delta Touch Smooth Movement", deltaTouchMove);
        CheckBox tpCb = addCheckBox(root, "Trackpad Move (No Joystick / D-Pad)", trackpadMove);
        CheckBox stick8Cb = addCheckBox(root, "8-way stick (D-pad style)", stick8Way);
        CheckBox tapCb = addCheckBox(root, "Tap look area = click / fire", tapFire);
        CheckBox mlmCb = addCheckBox(root, "Move like mouse (Trackpad move)", moveLikeMouse);

        String[] dtMoves = {"None", "Jump", "Use", "Run Toggle"};
        Spinner dtMoveSp = addSpinner(root, "Double-Tap Move Action:", dtMoves, doubleTapMove);

        String[] dtLooks = {"None", "Attack", "Center View", "Jump"};
        Spinner dtLookSp = addSpinner(root, "Double-Tap Look Action:", dtLooks, doubleTapLook);

        // Section: Live Audio Settings
        addHeader(root, "AUDIO (LIVE)");
        SeekBar mVolBar = addSlider(root, "Master Volume", masterVol * 10, 0, 100, "%");
        SeekBar musVolBar = addSlider(root, "Music Volume", musicVol * 10, 0, 100, "%");
        SeekBar sfxVolBar = addSlider(root, "SFX Volume", sfxVol * 10, 0, 100, "%");

        // Section: Video / Engine Settings (Restart Required)
        addHeader(root, "VIDEO / ENGINE [Restart required]");
        String[] renderers = {"OpenGL ES (Fast)", "Software (SoftPoly)", "Software True Colour", "SoftPoly Hardware"};
        Spinner rendSp = addSpinner(root, "Renderer Backend:", renderers, rendererIdx);

        String[] scales = {"Half Size (Fast)", "Native (Sharp)", "640x400", "1280x800"};
        Spinner scaleSp = addSpinner(root, "Render Scale:", scales, scaleIdx);

        String[] fpsCaps = {"60 FPS", "30 FPS", "Unlimited"};
        Spinner fpsSp = addSpinner(root, "FPS Cap:", fpsCaps, fpsIdx);

                android.widget.Button moveBtn = new android.widget.Button(ctx);
        moveBtn.setText("Move Buttons on Screen (Live Drag Editor)");
        moveBtn.setBackgroundColor(Color.parseColor("#2E7D32"));
        moveBtn.setTextColor(Color.WHITE);
        root.addView(moveBtn);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        moveBtn.setOnClickListener(v -> {
            editLayoutMode = true;
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            say("DRAG MODE: Drag any button to move it. Tap SAVE button at top when done.");
        });

        dlgRef[0] = new AlertDialog.Builder(ctx)
            .setTitle("In-Game Settings")
            .setView(sv)
            .setPositiveButton("Apply", (dialog, which) -> {
                // Apply live touch values
                // Clamp on read: a drag below the slider's minimum leaves getProgress() below it.
                opacity = Math.max(10, opBar.getProgress()) / 100.0f;
                sensMul = Math.max(25, sensBar.getProgress()) / 100.0f;
                zoneSplit = Math.max(20, zoneBar.getProgress()) / 100.0f;
                invertY = invCb.isChecked();
                precisionShoot = precCb.isChecked();
                showSticks = stickCb.isChecked();
                fixedStick = fixStickCb.isChecked();
                enableWeaponWheel = wheelCb.isChecked();
                deltaTouchMove = dtCb.isChecked();
                trackpadMove = tpCb.isChecked();
                stick8Way = stick8Cb.isChecked();
                tapFire = tapCb.isChecked();
                moveLikeMouse = mlmCb.isChecked();
                doubleTapMove = dtMoveSp.getSelectedItemPosition();
                doubleTapLook = dtLookSp.getSelectedItemPosition();

                // Apply live audio cvars
                masterVol = Math.max(0, mVolBar.getProgress()) / 10;
                musicVol = Math.max(0, musVolBar.getProgress()) / 10;
                sfxVol = Math.max(0, sfxVolBar.getProgress()) / 10;
                sendConsoleCommandSilently("snd_mastervolume " + (masterVol / 10.0f));
                sendConsoleCommandSilently("snd_musicvolume " + (musicVol / 10.0f));
                sendConsoleCommandSilently("snd_sfxvolume " + (sfxVol / 10.0f));

                // Save restart-required fields
                rendererIdx = rendSp.getSelectedItemPosition();
                scaleIdx = scaleSp.getSelectedItemPosition();
                fpsIdx = fpsSp.getSelectedItemPosition();

                saveAllSettings(ctx);
                invalidate();
                say("Settings updated live!");
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void addHeader(LinearLayout root, String title) {
        TextView tv = new TextView(getContext());
        tv.setText("\n" + title);
        tv.setTextColor(Color.parseColor("#FFCC80"));
        tv.setTextSize(14);
        tv.setPadding(0, 8, 0, 4);
        root.addView(tv);
    }

    private SeekBar addSlider(LinearLayout root, String label, int current, int min, int max, String unit) {
        TextView tv = new TextView(getContext());
        tv.setText(label + ": " + current + unit);
        tv.setTextColor(Color.WHITE);
        root.addView(tv);

        SeekBar sb = new SeekBar(getContext());
        sb.setMax(max);
        sb.setProgress(current);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                int val = Math.max(min, p);
                tv.setText(label + ": " + val + unit);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        root.addView(sb);
        return sb;
    }

    private CheckBox addCheckBox(LinearLayout root, String label, boolean checked) {
        CheckBox cb = new CheckBox(getContext());
        cb.setText(label);
        cb.setChecked(checked);
        cb.setTextColor(Color.WHITE);
        root.addView(cb);
        return cb;
    }

    private Spinner addSpinner(LinearLayout root, String label, String[] items, int selected) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setPadding(0, 8, 0, 0);
        root.addView(tv);

        Spinner sp = new Spinner(getContext());
        ArrayAdapter<String> ad = new ArrayAdapter<>(getContext(), android.R.layout.simple_spinner_dropdown_item, items);
        sp.setAdapter(ad);
        sp.setSelection(selected);
        root.addView(sp);
        return sp;
    }

    private float side() { return Math.min(getWidth(), getHeight()); }
    private float rad(Btn b) { return b.r * side(); }
    private boolean visible(Btn b) {
        if (b.hidden) return false;
        if (b.menuOnly) return menuMode;
        if (menuMode) {
            return !b.custom && (b.key == KeyEvent.KEYCODE_ESCAPE || b.key == LOCAL_MENU || b.key == LOCAL_SETTINGS
                    || b.key == KeyEvent.KEYCODE_ENTER);
        }
        return !b.extra || showExtra;
    }
    /** True when the built-in's label is an "extra" (only shown with the HUD on).
     *  main.cpp uses the same list in its CONTROLS preview so the two cannot disagree. */
    public static boolean isExtraLabel(String label) {
        switch (label) {
            case "MAP": case "QC": case "CON": case "KB": case "OK": case "Y":
            case "ZIN": case "ZOUT": case "SENS": case "1": case "2": case "3":
            case "4": case "5": case "6": case "7":
            case "USR1": case "USR2": case "USR3": case "USR4":
            case "INV<": case "ITEM": case "INV>": case "ZOOM":
            case "FLY+": case "FLY-": case "CNTR": case "LAND":
                return true;
            default:
                return false;
        }
    }

    private Btn hit(float x, float y) {
        Btn best = null; float bestD = Float.MAX_VALUE;
        for (Btn b : btns) {
            if (!visible(b)) continue;
            float dx = x - b.cx * getWidth(), dy = y - b.cy * getHeight(), r = Math.max(rad(b) * 1.25f, side() * 0.065f);
            float d = dx * dx + dy * dy;
            if (d <= r * r && d < bestD) { best = b; bestD = d; }
        }
        return best;
    }

    private void key(int code, boolean down) {
        if (down) { heldKeys.add(code); SDLActivity.onNativeKeyDown(code); }
        else { heldKeys.remove(code); SDLActivity.onNativeKeyUp(code); }
    }

    private void triggerDoubleTapAction(int action) {
        switch (action) {
            case 1:
                key(KeyEvent.KEYCODE_Q, true);
                postDelayed(() -> key(KeyEvent.KEYCODE_Q, false), 80);
                break;
            case 2:
                key(KeyEvent.KEYCODE_SPACE, true);
                postDelayed(() -> key(KeyEvent.KEYCODE_SPACE, false), 80);
                break;
            case 3:
                run = !run;
                key(KeyEvent.KEYCODE_SHIFT_LEFT, run);
                say(run ? "Auto-Run: ON" : "Auto-Run: OFF");
                break;
        }
    }

    private void say(String s) {
        toast = s;
        toastUntil = SystemClock.uptimeMillis() + 1300;
        invalidate();
    }

    private void press(Btn b, boolean down) {
        b.down = down;
        // Console-command buttons (built-in ones and custom ones) go through the command ring.
        if (b.cmd != null && !b.cmd.isEmpty() && (b.key == LOCAL_CMD || b.custom)) {
            if (down) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            runHeldCommand(b.cmd.replace('~', ' '), down);
            return;
        }
        if (b.custom && b.key <= 0) { if (down) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); return; } // custom button without an action yet
        if (b.key == KeyEvent.KEYCODE_CTRL_LEFT || b.key == KeyEvent.KEYCODE_ALT_LEFT) {
            fireHeld = down;
        }

        if (b.key >= 0) {
            if (down) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            key(b.key, down);
            // ESC opens the Doom menu: switch to the menu controls (pad + tap) so the menu is usable.
            if (down && b.key == KeyEvent.KEYCODE_ESCAPE && !menuMode) postDelayed(this::enterMenuMode, 80);
            return;
        }
        if (!down) return;

        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        if (b.key == LOCAL_SETTINGS) {
            showInGameSettingsDialog();
        } else if (b.key == LOCAL_HUD) {
            showExtra = !showExtra;
            prefs.edit().putBoolean("extra", showExtra).apply();
        } else if (b.key == LOCAL_SENS) {
            float[] steps = { 0.5f, 1.0f, 1.5f, 2.0f, 3.0f };
            int i = 0;
            for (int k = 0; k < steps.length; k++) if (Math.abs(steps[k] - sensMul) < 0.01f) { i = (k + 1) % steps.length; break; }
            sensMul = steps[i];
            saveAllSettings(getContext());
            say("Look speed x" + sensMul);
        } else if (b.key == LOCAL_MENU) {
            menuMode = !menuMode;
            releaseGameInput();
            if (menuMode && stickId != -1) { stickOff(); stickId = -1; }
            loadAllSettings(getContext());
            say(menuMode ? "MENU Mode: Tap to select" : "GAME Mode");
        } else if (b.key == LOCAL_WHEEL) {
            if (enableWeaponWheel) {
                wheelActive = true;
                wheelX = b.cx * getWidth();
                wheelY = b.cy * getHeight();
                selectedWheelSlot = -1;
            }
        } else if (b.key == LOCAL_QC) {
            showQuickCommandsDialog();
        } else if (b.key == LOCAL_KB) {
            toggleKeyboard();
        }
    }

    private void enterMenuMode() {
        if (menuMode) return;
        menuMode = true;
        releaseGameInput();
        say("Menu controls - tap MENU to return to the game");
        invalidate();
    }

    private void toggleKeyboard() {
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Console commands. The engine binds KP0..KP5 to "exec touch-ring-N.cfg" (main.cpp buildArgs). To run a command
    // we write it into the next ring file and press that hidden key: no console typing, no limit on how many
    // different commands buttons can run, and it works for any mod command (netevent, event, +user1, summon ...).
    // ------------------------------------------------------------------------------------------
    private int ringNext = 0;

    private File ringDir() { return new File(getContext().getFilesDir(), "config"); }

    /** Run one console command line (may contain several commands separated by ';'). */
    private void runCmd(String cmd) {
        if (cmd == null) return;
        cmd = cmd.trim();
        if (cmd.isEmpty()) return;
        final int slot = ringNext;
        ringNext = (ringNext + 1) % RING_SIZE;
        File dir = ringDir();
        dir.mkdirs();
        File f = new File(dir, "touch-ring-" + slot + ".cfg");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(("// touch\n" + cmd + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            typeConsoleCommand(cmd);   // fallback: type it into the console
            return;
        }
        final int kc = RING_KEY0 + slot;
        key(kc, true);
        postDelayed(() -> key(kc, false), 40);
    }

    /** "+name" = held action (+name while pressed, -name on release); anything else runs once on press. */
    private void runHeldCommand(String cmd, boolean down) {
        cmd = cmd.trim();
        if (cmd.isEmpty()) return;
        if (cmd.charAt(0) == '+' && cmd.indexOf(';') < 0) {
            runCmd((down ? "+" : "-") + cmd.substring(1));
        } else if (down) {
            runCmd(cmd);
        }
    }

    private static final String[][] QUICK = {
        { "God mode", "god" },
        { "No clipping", "noclip" },
        { "No target", "notarget" },
        { "Give all (keys / weapons / ammo)", "give all" },
        { "Give health, armor & weapons", "give health; give armor; give weapons" },
        { "Fly mode", "fly" },
        { "Freeze monsters", "freeze" },
        { "Kill all monsters", "kill monsters" },
        { "Quick save", "quicksave" },
        { "Quick load", "quickload" },
        { "Screenshot", "screenshot" },
        { "Pause", "pause" },
        { "Main menu", "menu_main" }
    };

    private List<String> recentCommands() {
        List<String> out = new ArrayList<>();
        String raw = prefs.getString("recent_cmds", "");
        for (String ln : raw.split("\n")) {
            ln = ln.trim();
            if (!ln.isEmpty()) out.add(ln);
        }
        return out;
    }

    private void rememberCommand(String cmd) {
        List<String> r = recentCommands();
        r.remove(cmd);
        r.add(0, cmd);
        while (r.size() > 8) r.remove(r.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (String c : r) sb.append(c).append('\n');
        prefs.edit().putString("recent_cmds", sb.toString()).apply();
    }

    private void showQuickCommandsDialog() {
        final List<String> recent = recentCommands();
        final List<String> names = new ArrayList<>();
        final List<String> cmds = new ArrayList<>();
        for (String[] q : QUICK) { names.add(q[0]); cmds.add(q[1]); }
        for (String r : recent) { names.add("> " + r); cmds.add(r); }
        names.add("Custom command / mod command...");

        new AlertDialog.Builder(getContext())
            .setTitle("Quick Commands")
            .setItems(names.toArray(new String[0]), (dialog, which) -> {
                if (which == names.size() - 1) {
                    showCustomCommandDialog();
                } else {
                    String c = cmds.get(which);
                    runCmd(c);
                    say("Cmd: " + c);
                }
            })
            .setNegativeButton("Close", null)
            .show();
    }

    private void showCustomCommandDialog() {
        final EditText input = new EditText(getContext());
        input.setHint("e.g. netevent openmenu   or   +user1   or   summon baronofhell");
        input.setSingleLine(true);
        new AlertDialog.Builder(getContext())
            .setTitle("Console / mod command")
            .setMessage("Any console command. Commands starting with + are held while a button is pressed.")
            .setView(input)
            .setPositiveButton("Run", (d, w) -> {
                String c = input.getText().toString().trim();
                if (c.isEmpty()) return;
                rememberCommand(c);
                runHeldCommand(c, true);
                if (c.startsWith("+")) postDelayed(() -> runHeldCommand(c, false), 150);
                say("Cmd: " + c);
            })
            .setNeutralButton("Make button", (d, w) -> addCustomButton(input.getText().toString().trim()))
            .setNegativeButton("Cancel", null)
            .show();
    }

    /** Add a custom console-command button to the layout (also appears in the launcher's CONTROLS tab). */
    private void addCustomButton(String cmd) {
        if (cmd == null || cmd.isEmpty()) return;
        // The layout file stores the command as ONE token: spaces become '~'.
        String tok = cmd.replace(' ', '~');
        if (tok.length() > MAX_CMD_LEN) { say("Command too long for a button (max " + MAX_CMD_LEN + ")"); return; }
        int n = 0;
        for (Btn b : btns) if (b.custom) n++;
        if (n >= 24) { say("Too many custom buttons (max 24)"); return; }

        StringBuilder lb = new StringBuilder();
        String first = cmd.split("\\s+")[0];
        for (char ch : first.toCharArray()) {
            if (Character.isLetterOrDigit(ch) || ch == '+' || ch == '-' || ch == '<' || ch == '>') lb.append(Character.toUpperCase(ch));
            if (lb.length() >= 5) break;
        }
        String label = lb.length() == 0 ? "CMD" : lb.toString();

        Btn nb = new Btn(label, 0, 0.18f + 0.06f * (n % 6), 0.32f + 0.08f * (n / 6), 0.05f, false);
        nb.custom = true;
        nb.cmd = tok;
        btns.add(nb);
        saveLayoutFile(getContext());
        rememberCommand(cmd);
        say("Button " + label + " added (move it in the launcher: CONTROLS)");
        invalidate();
    }

    private void sendConsoleCommandSilently(final String cmd) { runCmd(cmd); }

    private void sendConsoleCommand(final String cmd) {
        runCmd(cmd);
        if (cmd != null && !cmd.trim().isEmpty()) say("Cmd: " + cmd);
    }

    /** Fallback only (ring file could not be written): types the command into the engine console. */
    /** Fallback when the command ring file cannot be written. The old code typed the
     *  command into the engine console through reflection on SDLInputConnection, which
     *  almost always threw and then fell back to per-character KEYCODE_<LETTER> -- upper-
     *  cased, so "+user1" became "+USER1" and did nothing. A toast + crash.log entry is
     *  honest: the ring is the only reliable path, and a broken ring file is a bug.
     */
    private void typeConsoleCommand(final String cmd) {
        CrashLog.append("console command dropped (ring file not writable): " + cmd);
        say("Could not run: " + cmd);
    }

    private void releaseGameInput() {
        if (stickId != -1) stickOff();
        if (run) { run = false; key(KeyEvent.KEYCODE_SHIFT_LEFT, false); }
        // Release every key we still hold down (FIRE/ALT, JUMP, ...). Without this, a crash or a mode
        // switch while FIRE was held leaves Ctrl logically down in SDL, so the next engine start fires
        // its weapon on spawn.
        for (Integer code : new java.util.ArrayList<>(heldKeys)) key(code, false);
        heldKeys.clear();
        lookId = -1;
        lastFireId = -1;
        fireHeld = false;
        wheelActive = false;
    }

        private void stick() {
        float R = side() * 0.14f;
        float dx = px - sx, dy = py - sy;
        float dist = (float) Math.hypot(dx, dy);

        // Dynamic floating base: adjust radius for trackpad mode
        float maxR = (moveLikeMouse || trackpadMove) ? (side() * 0.08f) : R;
        if (!fixedStick && dist > maxR) {
            float k = (dist - maxR) / dist;
            sx += dx * k; sy += dy * k;
            dx = px - sx; dy = py - sy;
            dist = maxR;
        }
        R = maxR;

        float n = dist / R;
        boolean f = false, b = false, l = false, r = false;

        if (n <= deadZone) {
            stickSector = -1;
        } else if (stick8Way) {
            double ang = Math.atan2(-dy, dx);
            if (ang < 0) ang += 2.0 * Math.PI;
            int sector = (int) Math.round(ang / (Math.PI / 4.0)) & 7;
            if (stickSector >= 0 && sector != stickSector) {
                double diff = Math.abs(ang - stickSector * (Math.PI / 4.0));
                if (diff > Math.PI) diff = 2.0 * Math.PI - diff;
                if (diff < Math.PI / 8.0 + Math.toRadians(8.0)) sector = stickSector;
            }
            stickSector = sector;
            switch (sector) {
                case 0: r = true; break;
                case 1: r = true; f = true; break;
                case 2: f = true; break;
                case 3: l = true; f = true; break;
                case 4: l = true; break;
                case 5: l = true; b = true; break;
                case 6: b = true; break;
                case 7: r = true; b = true; break;
            }
        } else {
            float nx = dx / dist;
            float ny = dy / dist;
            if (ny < -0.32f) f = true;
            else if (ny > 0.32f) b = true;
            if (nx < -0.32f) l = true;
            else if (nx > 0.32f) r = true;
        }

        if (f != fw) { fw = f; key(KeyEvent.KEYCODE_W, f); }
        if (b != bk) { bk = b; key(KeyEvent.KEYCODE_S, b); }
        if (l != lf) { lf = l; key(KeyEvent.KEYCODE_A, l); }
        if (r != rt) { rt = r; key(KeyEvent.KEYCODE_D, r); }

        // Proportional speed: slight deflection = Walk; outer ring = Run/Sprint
        boolean isMoving = (f || b || l || r);
        boolean wantShift;
        if (runAlways) {
            wantShift = isMoving && (n <= runZone);
        } else {
            wantShift = isMoving && (n > runZone);
        }
        if (wantShift != run) {
            run = wantShift;
            key(KeyEvent.KEYCODE_SHIFT_LEFT, wantShift);
        }
    }

    private void _old_stick_unused() {
        float R = side() * 0.14f;
        float dx = px - sx, dy = py - sy;
        float dist = (float) Math.hypot(dx, dy);

        if (moveLikeMouse) {
            // Trackpad / relative swipe movement
            float Rm = side() * 0.08f;
            if (dist > Rm) {
                float k = (dist - Rm) / dist;
                sx += dx * k; sy += dy * k;
                dx = px - sx; dy = py - sy;
                dist = Rm;
            }
            R = Rm;
        } else if (!fixedStick && dist > R) {
            float k = (dist - R) / dist;
            sx += dx * k; sy += dy * k;
            dx = px - sx; dy = py - sy;
            dist = R;
        }

        float n = dist / R;
        boolean f = false, b = false, l = false, r = false;
        if (n <= deadZone) stickSector = -1;

        if (stick8Way) {
            // 8-way output: round the thumb angle to the nearest 45 degrees.
            // Doom is a D-pad game: a 20-degree push is a clean cardinal, a 45-degree push is a
            // clean diagonal. This is what makes the stick feel like a real D-pad instead of
            // "sometimes 4-way, sometimes 8-way" depending on how the thumb arrived.
            if (n > deadZone) {
                double ang = Math.atan2(-dy, dx);          // 0 = east, +pi/2 = north
                if (ang < 0) ang += 2.0 * Math.PI;
                int sector = (int) Math.round(ang / (Math.PI / 4.0)) & 7;
                // Hysteresis: stay in the current sector until the thumb is clearly (about 8 degrees) past the
                // boundary, so a thumb resting near 22.5 degrees does not flicker between forward and forward+strafe.
                if (stickSector >= 0 && sector != stickSector) {
                    double diff = Math.abs(ang - stickSector * (Math.PI / 4.0));
                    if (diff > Math.PI) diff = 2.0 * Math.PI - diff;
                    if (diff < Math.PI / 8.0 + Math.toRadians(8.0)) sector = stickSector;
                }
                stickSector = sector;
                // 0=E, 1=NE, 2=N, 3=NW, 4=W, 5=SW, 6=S, 7=SE
                switch (sector) {
                    case 0: r = true; break;
                    case 1: r = true; f = true; break;
                    case 2: f = true; break;
                    case 3: l = true; f = true; break;
                    case 4: l = true; break;
                    case 5: l = true; b = true; break;
                    case 6: b = true; break;
                    case 7: r = true; b = true; break;
                }
            }
        } else {
            // Old analog behaviour: independent X/Y with hysteresis and diagBias.
            float ax = Math.abs(dx), ay = Math.abs(dy);
            float wx = Math.max(0f, (ax / R - deadZone) / (1f - deadZone));
            float wy = Math.max(0f, (ay / R - deadZone) / (1f - deadZone));
            f = dy < 0 && wy > (fw ? 0.05f : 0.10f);
            b = dy > 0 && wy > (bk ? 0.05f : 0.10f);
            l = dx < 0 && wx > (lf ? 0.05f : 0.10f);
            r = dx > 0 && wx > (rt ? 0.05f : 0.10f);
            if ((l || r) && (f || b)) {
                if (ay > ax * diagBias)      { l = false; r = false; }
                else if (ax > ay * diagBias) { f = false; b = false; }
            }
        }

        if (f != fw) { fw = f; key(KeyEvent.KEYCODE_W, f); }
        if (b != bk) { bk = b; key(KeyEvent.KEYCODE_S, b); }
        if (l != lf) { lf = l; key(KeyEvent.KEYCODE_A, l); }
        if (r != rt) { rt = r; key(KeyEvent.KEYCODE_D, r); }

        // Auto-run at runZone, but only when the engine's own cl_run is OFF: with cl_run 1 the
        // engine already always runs, and holding SHIFT on top of it does nothing useful.
        boolean wantRun = !runAlways && n > runZone && (f || b || l || r);
        if (wantRun != run) { run = wantRun; key(KeyEvent.KEYCODE_SHIFT_LEFT, wantRun); }
    }

    // stickOff: reset base
    private void stickOff() {
        stickSector = -1;
        px = sx; py = sy;
        stick();
        stickId = -1;
        if (!fixedStick) {
            sx = getWidth() * 0.16f;
            sy = getHeight() * 0.68f;
        }
        px = sx; py = sy;
        invalidate();
    }

    private float carryX, carryY;
    /**
     * One pixel of finger movement = exactly sensMul * density pixels of look movement.
     * sensMul is 0.25x..4.0x, set in SETTINGS (and mirrored in touch-layout.txt). No table,
     * no yaw/pitch split, no dynamic acceleration: the point is that a player can predict
     * the result and tune it with one knob. precisionShoot halves it only while FIRE/ALT is
     * held, which is the aim-dampening trick players actually use.
     */
    private void look(float dx, float dy) {
        float s = sensMul;
        if (precisionShoot && fireHeld) s *= 0.5f;
        if (invertY) dy = -dy;

        float mx = dx * s + carryX;
        float my = dy * s + carryY;
        int ix = Math.round(mx);
        int iy = Math.round(my);
        carryX = mx - ix;
        carryY = my - iy;
        if (ix != 0 || iy != 0) {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_MOVE, ix, iy, true);
        }
    }

    private void updateWheelSelection(float x, float y) {
        float dx = x - wheelX, dy = y - wheelY;
        float dist = (float) Math.hypot(dx, dy);
        if (dist < side() * 0.04f) {
            selectedWheelSlot = -1;
            return;
        }
        // Slot 0 (the "10" weapon) is at 12 o'clock; slot 1 at 1 o'clock; ... slot 9 at
        // 9 o'clock. The old code put slot 1 at 12 o'clock, so the 10th weapon sat at 10
        // o'clock and the muscle memory "straight up = last weapon" was wrong.
        double angle = Math.toDegrees(Math.atan2(dy, dx)) + 90.0;   // 0 at 12 o'clock
        if (angle < 0) angle += 360.0;
        selectedWheelSlot = (int) (angle / (360.0f / WHEEL_SLOTS)) % WHEEL_SLOTS;
    }

    private void confirmWheelSelection() {
        if (selectedWheelSlot >= 0 && selectedWheelSlot < WHEEL_SLOTS) {
            // slot index i maps to the "slot N" command N = (i+1)%10, so index 0 -> slot 1,
            // index 9 -> slot 0 (the engine's "slot 0" = fists in Doom, last weapon in some
            // mods). The label drawn on the wheel matches.
            int n = (selectedWheelSlot + 1) % 10;
            runCmd("slot " + n);
            say("Weapon slot " + n);
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }
        wheelActive = false;
        selectedWheelSlot = -1;
    }

    private void pointer(int action, float x, float y) {
        if (action == MotionEvent.ACTION_DOWN) {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_MOVE, x, y, false);
            SDLActivity.onNativeMouse(1, MotionEvent.ACTION_DOWN, x, y, false);
        } else if (action == MotionEvent.ACTION_UP) {
            SDLActivity.onNativeMouse(1, MotionEvent.ACTION_UP, x, y, false);
        } else {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_MOVE, x, y, false);
        }
    }

    private void click(float x, float y) {
        if (menuMode) {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_MOVE, x, y, false);
            SDLActivity.onNativeMouse(1, MotionEvent.ACTION_DOWN, x, y, false);
            SDLActivity.onNativeMouse(1, MotionEvent.ACTION_UP, x, y, false);
        } else {
            // In-game: trigger attack key without injecting absolute mouse coordinates
            key(KeyEvent.KEYCODE_CTRL_LEFT, true);
            postDelayed(() -> key(KeyEvent.KEYCODE_CTRL_LEFT, false), 60);
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        int source = event.getSource();

        // Let SDL's internal joystick system handle physical gamepads/controllers
        if ((source & android.view.InputDevice.SOURCE_CLASS_JOYSTICK) != 0) {
            return false;
        }

        if ((source & android.view.InputDevice.SOURCE_CLASS_POINTER) != 0 ||
            (source & android.view.InputDevice.SOURCE_MOUSE) == android.view.InputDevice.SOURCE_MOUSE) {
            int action = event.getActionMasked();

            if (action == MotionEvent.ACTION_SCROLL) {
                float h = event.getAxisValue(MotionEvent.AXIS_HSCROLL, 0);
                float v = event.getAxisValue(MotionEvent.AXIS_VSCROLL, 0);
                SDLActivity.onNativeMouse(0, action, h, v, false);
                return true;
            } else if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_MOVE) {
                // On Android 7.0+ (API 24+), physical mice in FPS mode provide relative deltas directly
                if (android.os.Build.VERSION.SDK_INT >= 24 && !menuMode) {
                    float rx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X);
                    float ry = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y);
                    if (rx != 0 || ry != 0) {
                        SDLActivity.onNativeMouse(0, action, rx, ry, true);
                        return true;
                    }
                }

                // Default: absolute pointer coordinates (for menus or devices without relative axes)
                float x = event.getX(0);
                float y = event.getY(0);
                SDLActivity.onNativeMouse(0, action, x, y, false);
                return true;
            }
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        int idx = e.getActionIndex();
        if (editLayoutMode) {
            float ex = e.getX(idx), ey = e.getY(idx);
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
                // Tap "SAVE LAYOUT" button at top center
                if (ex >= getWidth() * 0.35f && ex <= getWidth() * 0.65f && ey <= getHeight() * 0.15f) {
                    editLayoutMode = false;
                    saveLayoutFile(getContext());
                    say("Layout saved successfully!");
                    invalidate();
                    return true;
                }
                Btn b = hit(ex, ey);
                if (b != null) editDragBtn = b;
            } else if (act == MotionEvent.ACTION_MOVE && editDragBtn != null) {
                editDragBtn.cx = Math.max(0.04f, Math.min(0.96f, ex / getWidth()));
                editDragBtn.cy = Math.max(0.04f, Math.min(0.96f, ey / getHeight()));
                invalidate();
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP) {
                editDragBtn = null;
            }
            invalidate();
            return true;
        }


        // Forward physical mouse clicks and moves directly to SDL
        if ((e.getSource() & android.view.InputDevice.SOURCE_MOUSE) == android.view.InputDevice.SOURCE_MOUSE ||
            e.getToolType(idx) == MotionEvent.TOOL_TYPE_MOUSE) {
            int buttonState = e.getButtonState();
            int mouseButton = 1;
            if ((buttonState & MotionEvent.BUTTON_PRIMARY) != 0) mouseButton = 1;
            else if ((buttonState & MotionEvent.BUTTON_SECONDARY) != 0) mouseButton = 3;
            else if ((buttonState & MotionEvent.BUTTON_TERTIARY) != 0) mouseButton = 2;
            SDLActivity.onNativeMouse(mouseButton, act, e.getX(idx), e.getY(idx), false);
            return true;
        }

        long now = SystemClock.uptimeMillis();

        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int id = e.getPointerId(idx);
                float x = e.getX(idx), y = e.getY(idx);

                if (wheelActive && wheelId == -1) {
                    wheelId = id;
                    updateWheelSelection(x, y);
                    break;
                }

                Btn b = hit(x, y);
                if (b != null) {
                    if (id < owner.length) owner[id] = b;
                    press(b, true);
                    if (b.key == KeyEvent.KEYCODE_CTRL_LEFT || b.key == KeyEvent.KEYCODE_ALT_LEFT) {
                        lastFireId = id;
                        lastFx = x;
                        lastFy = y;
                    }
                    if (b.key == LOCAL_MENU) owner[id] = null;
                    if (b.key == LOCAL_WHEEL) wheelId = id;
                } else if (menuMode) {
                    if (menuId == -1) {
                        menuId = id;
                        pointer(MotionEvent.ACTION_DOWN, x, y);
                    }
                } else if (x < getWidth() * zoneSplit && stickId == -1) {
                    stickId = id;
                    if (fixedStick) {
                        sx = getWidth() * 0.16f;
                        sy = getHeight() * 0.68f;
                    } else {
                        sx = x; sy = y;
                    }
                    px = x; py = y;

                    if (now - lastMoveTapTime < DOUBLE_TAP_TIMEOUT) {
                        triggerDoubleTapAction(doubleTapMove);
                    }
                    lastMoveTapTime = now;
                } else if (lookId == -1) {
                    lookId = id;
                    lastLx = downX = x;
                    lastLy = downY = y;
                    carryX = carryY = 0f;
                    lookDownAt = now;
                    lookMoved = false;

                    if (now - lastLookTapTime < DOUBLE_TAP_TIMEOUT) {
                        if (doubleTapLook == 1) {
                            key(KeyEvent.KEYCODE_CTRL_LEFT, true);
                            postDelayed(() -> key(KeyEvent.KEYCODE_CTRL_LEFT, false), 80);
                        } else if (doubleTapLook == 2) {
                            runCmd("centerview");
                        } else if (doubleTapLook == 3) {
                            key(KeyEvent.KEYCODE_Q, true);
                            postDelayed(() -> key(KeyEvent.KEYCODE_Q, false), 80);
                        }
                    }
                    lastLookTapTime = now;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i);
                    float x = e.getX(i), y = e.getY(i);

                    if (wheelActive && id == wheelId) {
                        updateWheelSelection(x, y);
                    } else if (id == menuId) {
                        pointer(MotionEvent.ACTION_MOVE, x, y);
                    } else if (id == stickId) {
                        px = x; py = y;
                        stick();
                    } else if (id == lookId) {
                        float dx = x - lastLx;
                        float dy = y - lastLy;
                        lastLx = x;
                        lastLy = y;
                        if (!lookMoved && Math.hypot(x - downX, y - downY) > side() * 0.015f) {
                            lookMoved = true;
                        }
                        look(dx, dy);
                    } // FIRE/ALT are handled by their own pointer (owner[] above); they never
                      // steal look movement from the look pointer. Dragging a finger that is
                      // on FIRE used to be the only way to look while firing; now the look
                      // pointer and the FIRE pointer are independent, which is the normal
                      // two-thumb grip.
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (act == MotionEvent.ACTION_CANCEL) {
                    for (int i = 0; i < owner.length; i++) {
                        if (owner[i] != null) { press(owner[i], false); owner[i] = null; }
                    }
                    if (menuId != -1) { pointer(MotionEvent.ACTION_UP, downX, downY); menuId = -1; }
                    releaseGameInput();
                    break;
                }
                int id = e.getPointerId(idx);
                float x = e.getX(idx), y = e.getY(idx);

                if (wheelActive && id == wheelId) {
                    confirmWheelSelection();
                    wheelId = -1;
                }
                if (id < owner.length && owner[id] != null) {
                    press(owner[id], false);
                    owner[id] = null;
                } else if (id == menuId) {
                    pointer(MotionEvent.ACTION_UP, x, y);
                    menuId = -1;
                } else if (id == stickId) {
                    stickOff();
                } else if (id == lookId) {
                    // A tap is a click; a fast flick is a look, not a shot. The old check only
                    // looked at a 1.5%-of-screen movement threshold and a 200 ms window, so a
                    // quick flick-to-turn fired the weapon. 6 density-independent pixels and
                    // 180 ms are what a real tap looks like.
                    float dpx = Math.abs(x - downX), dpy = Math.abs(y - downY);
                    boolean tap = dpx < 6f * getResources().getDisplayMetrics().density
                               && dpy < 6f * getResources().getDisplayMetrics().density
                               && SystemClock.uptimeMillis() - lookDownAt < 180;
                    if (tapFire && tap) click(x, y);
                    lookId = -1;
                }
                if (id == lastFireId) {
                    lastFireId = -1;
                }
                break;
            }
        }
        invalidate();
        return true;
    }

@Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            releaseGameInput();
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();

        // 1. Regular Buttons
        for (Btn b : btns) {
            if (!visible(b)) continue;
            float r = rad(b);
            boolean on = b.down || (b.key == LOCAL_MENU && menuMode);
            fill.setColor(al(on ? 0x992266AA : 0x44000000));
            line.setColor(al(on ? 0xFFFFFFFF : 0xAAFFFFFF));
            txt.setColor(al(0xFFFFFFFF));

            c.drawCircle(b.cx * w, b.cy * h, r, fill);
            c.drawCircle(b.cx * w, b.cy * h, r, line);
            txt.setTextSize(r * (b.label.length() > 3 ? 0.45f : 0.65f));
            c.drawText(b.label, b.cx * w, b.cy * h + r * 0.22f, txt);
        }

                // 2. Analog Stick (Delta Touch style with walk & run rings)
        if (!menuMode && showSticks && !editLayoutMode) {
            float R = side() * 0.14f;
            float baseX = (stickId != -1) ? sx : (fixedStick ? w * 0.16f : w * 0.16f);
            float baseY = (stickId != -1) ? sy : (fixedStick ? h * 0.68f : h * 0.68f);

            // Base well
            fill.setColor(al(stickId != -1 ? 0x33000000 : 0x22FFFFFF));
            c.drawCircle(baseX, baseY, R, fill);
            // Outer max ring
            line.setColor(al(stickId != -1 ? 0xAAFFFFFF : 0x44FFFFFF));
            c.drawCircle(baseX, baseY, R, line);
            // Run threshold ring
            line.setColor(al(0x33FFFFFF));
            c.drawCircle(baseX, baseY, R * runZone, line);
            // Deadzone ring
            line.setColor(al(0x55FFFFFF));
            c.drawCircle(baseX, baseY, R * deadZone, line);

            if (stickId != -1) {
                float dx = px - sx, dy = py - sy, d = (float) Math.hypot(dx, dy);
                if (d > R) { dx *= R / d; dy *= R / d; }
                float thumbR = R * 0.38f;
                fill.setColor(al(0xEEFFFFFF));
                c.drawCircle(baseX + dx, baseY + dy, thumbR, fill);
                line.setColor(al(0xFFFFFFFF));
                c.drawCircle(baseX + dx, baseY + dy, thumbR, line);
                line.setColor(al(0xCCFFFFFF));
                c.drawLine(baseX, baseY, baseX + dx, baseY + dy, line);
            }
        }

        // Live Layout Editor Banner & Save Button
        if (editLayoutMode) {
            fill.setColor(0xEE1B5E20);
            c.drawRect(w * 0.35f, 10f, w * 0.65f, h * 0.12f, fill);
            line.setColor(Color.WHITE);
            c.drawRect(w * 0.35f, 10f, w * 0.65f, h * 0.12f, line);
            txt.setTextSize(side() * 0.045f);
            txt.setColor(Color.WHITE);
            c.drawText("SAVE BUTTONS", w * 0.50f, h * 0.08f, txt);
        }

        // 3. Radial Weapon Wheel
        if (wheelActive) {
            float outerR = side() * 0.32f;
            float innerR = side() * 0.10f;
            wheelBounds.set(wheelX - outerR, wheelY - outerR, wheelX + outerR, wheelY + outerR);

            fill.setColor(0xEE111520);
            c.drawCircle(wheelX, wheelY, outerR + 6f, fill);

            final float step = 360f / WHEEL_SLOTS;
            for (int i = 0; i < WHEEL_SLOTS; i++) {
                float startAngle = -90f + i * step;
                boolean selected = (i == selectedWheelSlot);
                fill.setColor(selected ? 0xDD2A75C0 : 0x66222836);
                c.drawArc(wheelBounds, startAngle, step, true, fill);

                line.setColor(selected ? 0xFFFFFFFF : 0x44FFFFFF);
                c.drawArc(wheelBounds, startAngle, step, true, line);

                double radAngle = Math.toRadians(startAngle + step / 2f);
                float labelR = (innerR + outerR) * 0.55f;
                float lx = wheelX + (float) Math.cos(radAngle) * labelR;
                float ly = wheelY + (float) Math.sin(radAngle) * labelR;

                txt.setColor(selected ? Color.YELLOW : Color.WHITE);
                txt.setTextSize(side() * 0.038f);
                c.drawText(String.valueOf((i + 1) % 10), lx, ly + side() * 0.012f, txt);
            }

            fill.setColor(0xFF0F131C);
            c.drawCircle(wheelX, wheelY, innerR, fill);
            line.setColor(0xFFAAAAAA);
            c.drawCircle(wheelX, wheelY, innerR, line);

            txt.setColor(Color.WHITE);
            txt.setTextSize(side() * 0.028f);
            String title = (selectedWheelSlot >= 0 && selectedWheelSlot < WHEEL_SLOTS)
                ? "SLOT " + ((selectedWheelSlot + 1) % 10) : "WEAPONS";
            c.drawText(title, wheelX, wheelY + side() * 0.01f, txt);
        }

        // 4. Toast Message
        if (SystemClock.uptimeMillis() < toastUntil) {
            txt.setTextSize(side() * 0.045f);
            txt.setColor(Color.YELLOW);
            c.drawText(toast, w / 2f, h * 0.22f, txt);
            postInvalidateDelayed(100);
        }
    }
}