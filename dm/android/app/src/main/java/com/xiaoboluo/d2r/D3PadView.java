package com.xiaoboluo.d2r;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// [D3] On-screen controls of Diablo III (DmActivity creates this view instead of DoomPadView when D3). Two layouts, picked in the gear
// dialog ("Control layout", pref doom_controls "d3_layout"):
//   gamepad ("gamepad", default): the Joy-Con-like pad of commit abf0b6a, unchanged in behaviour: floating left stick + d-pad below,
//     A/B/X/Y + right stick (D3: evade toward the tilt) below them, L/ZL R/ZR in the top corners, "-" ⚙ "+" on top; a short tap on a
//     stick's knob is L3 / R3.
//   touch ("touch"; its editor prefs live under "touch3" since the arcs around the minimap, "touch2" was the TL2-style fan, so places saved for the old arc do not scatter it):
//     * floating left stick in the lower left (tap on its home knob = L3);
//     * touch and hold the world (any free spot below the top strip) = walk toward that point: the left stick points from the hero's
//       on-screen spot (HERO_FX, "d3_hero_y") to the finger, the vertical part divided by the camera's depth squeeze ("d3_depth");
//       tilt grows with the distance (WORLD_*); the move stick wins over a world touch;
//     * evade: a quick flick of a world finger (FLICK_DP within FLICK_MS, released or still down) = a right-stick flick of EVADE_MS toward
//       the flick (D3 console "ControllerLayoutFlickEvade", as the gamepad layout's right stick); a slow drag / hold keeps walking; the
//       double tap in the world (evade toward the tapped point) stays;
//     * skill buttons of one size on two arcs around the game's minimap (FAN_C_*): inner A B X Y (A with a gold ring), outer R (the HUD's
//       potion button) ZL ZR: every button the HUD's skill slots and potion use with the default bindings (Slot1..6 = A Y X B ZL ZR,
//       potion R); one editor group "fan";
//     * top row as TL2: "-" (inventory / map) gear "+" (menu) in the middle, R3, the MENU toggle and L top right; the small d-pad top left;
//     * MENU toggle (manual menu mode; automatic detection is phase 2): skills, A/X/Y, R3 and the stick hide; a swipe anywhere drives the
//       left stick (or the d-pad, "d3_menu_swipe") toward the swipe, a tap = A, a long press = hold A; B, L/R, ZL/ZR, d-pad, -/+ stay.
// Both layouts: skill icons on the buttons (gear "Skill icons on buttons", "d3_icons", default on): hle_d3_icons.c reads the HUD's skill
// slots from the game's UI tree (which button each slot is bound to, empty / locked, cooldown) and crops their icons out of the presented
// frame (DmActivity.nativeD3IconSerial / nativeD3Icons, polled twice a second); a button with an icon draws it inside with its letter as a
// small badge (TL2's look), darkened while the slot's cooldown cover is up; the letter of a button whose HUD slot is empty / locked is dim;
// opacity ("d3_opacity" %), size ("d3_scale" %: radii and cluster offsets), and a layout editor (TL2's / DOOM's editor UX): toolbar
// − + Grouped/Separate Hide/Show Reset Cancel Save; drag a control, a second finger resizes it, − / + with none chosen resize every
// group. Grouped (default): a control drags / resizes its whole group (a d-pad, the A/B/X/Y diamond): "d3_pos_<layout>_<group>" =
// "fx,fy[,scale]" (anchor as fractions of the view; 2 fields = older builds, scale 1). Separate ("d3_split"): every control on its own,
// "d3_btn_<layout>_<name>" = "dx;dy;scale;hidden" (dx / dy fractions of the view inside its group, scale x the group's). Hide / Show:
// the chosen button (Separate) or its group (Grouped) is neither drawn nor hit in play; the editor draws it dimmed and struck through
// so it can be shown again (the sticks never hide; ⚙ may since GitHub issue #10: Back / the system's edge swipe opens the same pause menu,
// FrontMenu.back, and with a real controller in use ⚙ is shown anyway). Nothing is written before Save; Cancel / Back drops the changes; "Reset
// layout" in the pause menu clears everything at once. [front] padl3 (owner 15.11, as DOS2 02a3c83; KB FE-PADL3): the toolbar also has Add…
// and Name…: stand-alone L3 / R3 buttons (the sticks' clicks as buttons of their own; a tap on a stick's knob still clicks it) are in both
// layouts, hidden until "Add…" shows them (defHidden: a missing key or a value without the 4th field keeps that default, so layouts saved by
// older builds load unchanged); "Name…" gives the chosen button the player's own label ("d3_btn_<layout>_<name>_lbl", at most PadEdit.MAX_LABEL
// characters; drawn in the classic look even with a skin; on a skill icon it is the corner badge). The sticks themselves are untouched.
// The ⚙ button keeps its own look
// ("gear_mode" / "gear_alpha", as in DoomPadView). With a real controller in use only ⚙ is shown and nothing is sent.
// Output: the native controller channel of the pad (DmActivity.nativePadKey / nativePadAxes, device PAD_DEVICE), keycodes as
// front_android.c maps them (Enter=A, Esc=B, R=X, F=Y, Q=L, E=R, Shift=ZL, Ctrl=ZR, Tab=+, M=-, d-pad, BUTTON_THUMBL/R = L3/R3).
public class D3PadView extends View implements FrontMenu.Pad {
    static final int PAD_DEVICE = DoomPadView.PAD_DEVICE;
    static final int SETTINGS = -1, MENU_TOGGLE = -2;   // not keys: open the gear dialog / switch menu mode
    static final String LAYOUT_TOUCH = "touch", LAYOUT_GAMEPAD = "gamepad", LAYOUT_DEFAULT = LAYOUT_GAMEPAD;
    static final int OPACITY_MIN = 10, OPACITY_MAX = 100, OPACITY_DEFAULT = 100;   // % (gear dialog sliders)
    static final int SCALE_MIN = 60, SCALE_MAX = 160, SCALE_DEFAULT = 100;
    static final int MENU_SWIPE_STICK = 0, MENU_SWIPE_DPAD = 1;

    // ---- Touch walking tuning (touch layout) ----
    // Hero anchor: D3's camera keeps the hero in the middle of the picture. x = HERO_FX of the picture width; y = "d3_hero_y" % of the
    // picture height from its top (gear slider HERO_Y_MIN..MAX, default HERO_Y_DEFAULT; calibrate from a screenshot of a standing hero).
    static final float HERO_FX = 0.5f;
    static final int HERO_Y_MIN = 40, HERO_Y_MAX = 65, HERO_Y_DEFAULT = 53;
    // Depth squeeze s ("d3_depth" %): the camera looks down at a slant, so ground depth shows shorter on screen than ground width. The
    // stick gets (dx, dy / s). Calibration (TOUCH_DESIGN.md A.2): push the stick at 45 degrees, measure the screen angle t of the walk:
    // s = tan(t). Expected 0.6..0.8.
    static final int DEPTH_MIN = 40, DEPTH_MAX = 100, DEPTH_DEFAULT = 72;
    // Tilt by distance (dp from the hero, after the depth correction): nothing within WORLD_DEAD_DP (a touch on the hero), then
    // WORLD_MIN_TILT growing linearly to full tilt at WORLD_FULL_DP.
    static final float WORLD_DEAD_DP = 36, WORLD_FULL_DP = 160, WORLD_MIN_TILT = 0.35f;
    static final float TOP_STRIP_F = 0.14f;   // touches above this fraction of the height never walk (the top button row)
    // Double tap = evade: a second touch within DOUBLE_TAP_MS of a tap (shorter than TAP_MS, moved less than TAP_SLOP_DP) and within
    // DOUBLE_TAP_DIST_DP of it; the right stick is held at full tilt toward the point for EVADE_MS.
    static final long TAP_MS = 220, DOUBLE_TAP_MS = 300, EVADE_MS = 120;
    static final float TAP_SLOP_DP = 14, DOUBLE_TAP_DIST_DP = 90;
    // Flick = evade toward the flick: a world finger that travels FLICK_DP within FLICK_MS of touching down (checked while it moves and
    // when it lifts); slower fingers walk.
    static final long FLICK_MS = 250;
    static final float FLICK_DP = 40;
    // Menu mode gestures: a move past MENU_SWIPE_DP is a swipe (stick: full tilt at MENU_STICK_DP; held at least MENU_MIN_SWIPE_MS so a
    // quick flick is seen by the game), a touch held MENU_LONG_MS without a swipe holds A, a shorter one is an A press of PULSE_MS.
    static final float MENU_SWIPE_DP = 20, MENU_STICK_DP = 70;
    static final long MENU_LONG_MS = 450, MENU_MIN_SWIPE_MS = 90, PULSE_MS = 100;

    // ---- Touch layout geometry (dp, scaled by "d3_scale") ----
    // Owner 11-11: every skill button the same size, on two arcs around the game's minimap (bottom right ~30..122 dp from the right,
    // ~30..107 dp from the bottom; its centre FAN_C_GX / FAN_C_GY from the corner); A (confirm / primary) keeps the brightest ring.
    // Angles from the right, counter-clockwise: inner arc FAN_IN A 195, B 157, X 119, Y 81; outer arc FAN_OUT R (potion) 188, ZL 160, ZR 132.
    // The minimap does not follow "d3_scale": the centre and the arcs' clearance are real dp (FAN_MAP_R = the minimap's half size), only
    // the buttons scale; buildTouch divides by the scale it was built for, and a scale change rebuilds the layout.
    static final float FAN_C_GX = -72, FAN_C_GY = -68, FAN_MAP_R = 58, FAN_GAP = 6, FAN_SKILL_R = 28;
    private float builtScale = -1;

    static final int K_A = KeyEvent.KEYCODE_ENTER, K_B = KeyEvent.KEYCODE_ESCAPE, K_X = KeyEvent.KEYCODE_R, K_Y = KeyEvent.KEYCODE_F,
        K_L = KeyEvent.KEYCODE_Q, K_R = KeyEvent.KEYCODE_E, K_ZL = KeyEvent.KEYCODE_SHIFT_LEFT, K_ZR = KeyEvent.KEYCODE_CTRL_LEFT,
        K_PLUS = KeyEvent.KEYCODE_TAB, K_MINUS = KeyEvent.KEYCODE_M, K_UP = KeyEvent.KEYCODE_DPAD_UP, K_DOWN = KeyEvent.KEYCODE_DPAD_DOWN,
        K_LEFT = KeyEvent.KEYCODE_DPAD_LEFT, K_RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT, K_L3 = KeyEvent.KEYCODE_BUTTON_THUMBL, K_R3 = KeyEvent.KEYCODE_BUTTON_THUMBR;

    // A control's place: anchor = (fx, fy) fraction of the view + (gx, gy) dp, or the saved position of its group; centre = anchor +
    // (ox, oy) dp. Members of one group (d-pad, A/B/X/Y diamond) share the anchor and move together in the edit mode.
    private static class Ctl {
        final String group, name; final float fx, fy, gx, gy, ox, oy, r; final boolean menu; int pointer = -1;
        float dx, dy, ps = 1; boolean hidden;   // the player's own place inside its group (fractions of the view), size and hide (editor)
        boolean defHidden;   // [front] padl3: hidden until the player adds it (the stand-alone L3 / R3)
        Ctl(String group, String name, float fx, float fy, float gx, float gy, float ox, float oy, float r, boolean menu) {
            this.group = group; this.name = name; this.fx = fx; this.fy = fy; this.gx = gx; this.gy = gy; this.ox = ox; this.oy = oy; this.r = r; this.menu = menu;
        }
    }
    private static final class Btn extends Ctl {
        final String label; final int key;
        String custom, title;   // [front] padl3: the player's label (null = label), the Add list's name when not the label
        Btn(String label, int key, String group, float fx, float fy, float gx, float gy, float ox, float oy, float r, boolean menu) {
            super(group, group + "_" + (key < 0 ? "k" + (-key) : String.valueOf(key)), fx, fy, gx, gy, ox, oy, r, menu); this.label = label; this.key = key;
        }
        boolean canRename() { return key >= 0; }   // every game key; not ⚙ / the MENU toggle
    }
    // zoneW > 0: floating; a touch within zoneW (fraction of the width) left / right of the home and below (home - zoneUp of the height)
    // that hits nothing else puts the base under the finger. grab: touches within grab x r of the home take the stick.
    private static final class Stick extends Ctl {
        final int clickKey; final float grab, zoneW, zoneUp;
        float x, y, travel, baseX = Float.NaN, baseY; long down; boolean onKnob;
        Stick(String group, float fx, float fy, float r, int clickKey, float grab, float zoneW, float zoneUp) {
            super(group, group, fx, fy, 0, 0, 0, 0, r, false); this.clickKey = clickKey; this.grab = grab; this.zoneW = zoneW; this.zoneUp = zoneUp;
        }
    }

    private final float dp;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String layout = "";
    private final List<Btn> btns = new ArrayList<>();
    private Stick left, right;   // right: gamepad layout only
    private final Map<String, float[]> pos = new HashMap<>();   // group -> saved anchor (fractions of the view) and scale: {fx, fy, scale}
    private boolean split;   // the editor's Separate mode (every control on its own), "d3_split"
    private float deadzone, op = 1f, scale = 1f, heroFy = HERO_Y_DEFAULT / 100f, depth = DEPTH_DEFAULT / 100f;
    private int aspect;   // gear "Picture shape": 0 the 16:9 picture with bars, 1 stretched, 2 widescreen (game at the screen's aspect), 3 4:3
    private boolean stretched;   // gear "Picture shape" 1: the 16:9 picture stretched to the view; 0 bars / 2 widescreen (game at the screen's aspect) keep square pixels and the full height
    private int menuSwipe = MENU_SWIPE_STICK;
    private String menuLabel = "MENU", editHint = "", resetLabel = "Reset", doneLabel = "Done";

    static final int GEAR_NORMAL = DoomPadView.GEAR_NORMAL, GEAR_FADED = DoomPadView.GEAR_FADED;
    private int gearMode = GEAR_NORMAL, gearAlpha = DoomPadView.GEAR_ALPHA_DEFAULT;
    private boolean controllerMode, menuMode, editMode;
    // Skill icons (hle_d3_icons.c): the serial is polled twice a second while the option is on, the pad is visible, the activity resumed,
    // no controller drives the game and the editor is closed; the icons already read stay drawn meanwhile.
    private boolean iconsOn = true, padVisible = true, hostResumed = true, hideSticks = true, attached, iconsLib = true, iconTicking;
    private static final int ICON = 64, NSLOT = 7, NCODE = 8;   // codes 0 A, 1 B, 2 X, 3 Y, 4 L, 5 R, 6 ZL, 7 ZR (hle_d3_icons.c)
    private final int[] iconPx = new int[NSLOT * ICON * ICON], iconMeta = new int[NSLOT * 4], iconState = new int[NCODE];
    private final boolean[] iconCool = new boolean[NCODE];
    private final BitmapShader[] iconSh = new BitmapShader[NCODE];
    private int iconSerial = -2;
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF iconDst = new RectF(), iconSrc = new RectF(0, 0, ICON, ICON); private final Matrix iconM = new Matrix();

    public D3PadView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE); line.setStrokeWidth(2 * dp);
        text.setTextAlign(Paint.Align.CENTER);
        fpsView = new FpsOverlay(this, DmActivity::nativeFrameStats, this::legacyFps, () -> false);   // [front] drawn on the window: a small View
        reloadSettings();
    }

    // ---------------- layouts ----------------
    private void addBtn(String label, int key, String group, float fx, float fy, float gx, float gy, float ox, float oy, float r, boolean menu) {
        btns.add(new Btn(label, key, group, fx, fy, gx, gy, ox, oy, r, menu));
    }
    private void addDpad(String group, float fx, float fy, float gx, float gy, float gap, float r) {
        addBtn("↑", K_UP, group, fx, fy, gx, gy, 0, -gap, r, true); addBtn("→", K_RIGHT, group, fx, fy, gx, gy, gap, 0, r, true);
        addBtn("↓", K_DOWN, group, fx, fy, gx, gy, 0, gap, r, true); addBtn("←", K_LEFT, group, fx, fy, gx, gy, -gap, 0, r, true);
    }
    private void buildGamepad() {   // = DoomPadView's D3 pad (abf0b6a); 2400x1080 ~ 914x411 dp
        left = new Stick("lstick", 0.125f, 0.52f, 64, K_L3, 1.6f, 0.295f, 0.30f);   // floating zone: x < 0.42, y > 0.22 at home
        right = new Stick("rstick", 0.735f, 0.80f, 50, K_R3, 1.5f, 0.26f, 0.40f);   // floating too (owner: the fixed one reacted only near the minimap): x 0.475..0.995, y > 0.40 at home, buttons win
        final float ax = 0.875f, ay = 0.48f, g = 50;   // right Joy-Con: diamond X top, A right (largest), B bottom, Y left
        addBtn("X", K_X, "abxy", ax, ay, 0, 0, 0, -g, 27, true); addBtn("A", K_A, "abxy", ax, ay, 0, 0, g, 0, 30, true);
        addBtn("B", K_B, "abxy", ax, ay, 0, 0, 0, g, 27, true); addBtn("Y", K_Y, "abxy", ax, ay, 0, 0, -g, 0, 27, true);
        addBtn("R", K_R, "r", 0.81f, 0.09f, 0, 0, 0, 0, 26, true); addBtn("ZR", K_ZR, "zr", 0.935f, 0.09f, 0, 0, 0, 0, 28, true);
        addBtn("+", K_PLUS, "plus", 0.62f, 0.09f, 0, 0, 0, 0, 22, true);
        addDpad("dpad", 0.265f, 0.82f, 0, 0, 40, 21);   // left Joy-Con: d-pad below the stick
        addBtn("L", K_L, "l", 0.19f, 0.09f, 0, 0, 0, 0, 26, true); addBtn("ZL", K_ZL, "zl", 0.065f, 0.09f, 0, 0, 0, 0, 28, true);
        addBtn("-", K_MINUS, "minus", 0.38f, 0.09f, 0, 0, 0, 0, 22, true);
        addBtn("⚙", SETTINGS, "gear", 0.50f, 0.09f, 0, 0, 0, 0, 20, true);
        addStickClick("L3", K_L3, "l3", 0.30f, 0.55f, 0, 0);   // [front] padl3: hidden until "Add…"
        addStickClick("R3", K_R3, "r3", 0.70f, 0.55f, 0, 0);
    }
    // [front] padl3: a stand-alone stick click (its own group, radius 22 dp), hidden until the editor's "Add…" shows it
    private void addStickClick(String label, int key, String group, float fx, float fy, float gx, float gy) {
        addBtn(label, key, group, fx, fy, gx, gy, 0, 0, 22, true);
        Btn b = btns.get(btns.size() - 1); b.defHidden = true; b.hidden = true;
        b.title = key == K_L3 ? (tr("L3 (нажатие левого стика)", "L3 (left stick click)")) : (tr("R3 (нажатие правого стика)", "R3 (right stick click)"));
    }
    private void buildTouch() {   // TL2's layout (Tl2Touch "tl2"): the fan for the right thumb, top row, D3's floating stick
        left = new Stick("lstick", 0.12f, 0.68f, 64, K_L3, 1.4f, 0.18f, 0.30f);   // floating zone: x < 0.30, y > 0.38 at home
        right = null;
        String[] l = {"A", "B", "X", "Y", "R", "ZL", "ZR"}; int[] k = {K_A, K_B, K_X, K_Y, K_R, K_ZL, K_ZR};
        float sc = scale > 0 ? scale : 1, br = FAN_SKILL_R * sc, in = FAN_MAP_R + br + FAN_GAP, out = in + 2 * br + 8 * sc;   // real dp
        builtScale = scale;
        float cgx = FAN_C_GX / sc, cgy = FAN_C_GY / sc, rin = in / sc, rout = out / sc;   // stored in layout units (x dp x scale at draw)
        float[] ang = {195, 157, 119, 81, 188, 160, 132}, rad = {rin, rin, rin, rin, rout, rout, rout};
        boolean[] menu = {false, true, false, false, true, true, true};
        for (int i = 0; i < l.length; i++) {   // one editor group "fan": the arcs move / resize together
            double t = Math.toRadians(ang[i]);
            addBtn(l[i], k[i], "fan", 1, 1, cgx, cgy, rad[i] * (float) Math.cos(t), -rad[i] * (float) Math.sin(t), FAN_SKILL_R, menu[i]);
        }
        addDpad("dpad", 0, 0, 165, 75, 30, 17);
        addBtn("-", K_MINUS, "minus", 0.5f, 0, -55, 30, 0, 0, 22, true);
        addBtn("\u2699", SETTINGS, "gear", 0.5f, 0, 0, 30, 0, 0, 20, true);
        addBtn("+", K_PLUS, "plus", 0.5f, 0, 55, 30, 0, 0, 22, true);
        addBtn("R3", K_R3, "tr", 1, 0, -30, 30, 0, 0, 19, false);   // TL2: R3 at the top right, the rest of the row to its left
        addBtn(menuLabel, MENU_TOGGLE, "tr", 1, 0, -30, 30, -52, 0, 22, true);
        addBtn("L", K_L, "tr", 1, 0, -30, 30, -104, 0, 20, true);
        addStickClick("L3", K_L3, "l3", 0.30f, 0.55f, 0, 0);   // [front] padl3: hidden until "Add…" (R3 is in the top row already)
    }
    private boolean touch() { return LAYOUT_TOUCH.equals(layout); }
    private List<Ctl> all() { List<Ctl> a = new ArrayList<>(btns); a.add(left); if (right != null) a.add(right); return a; }
    // editor prefs per layout; the touch layout's are "touch2" since the TL2 fan (the old arc's places would scatter it)
    private String prefLayout() { return touch() ? "touch3" : layout; }   // touch3: the arcs around the minimap (11-11)
    private String posKey(String group) { return "d3_pos_" + prefLayout() + "_" + group; }
    private String btnKey(Ctl k) { return "d3_btn_" + prefLayout() + "_" + k.name; }

    // Gear dialog options (DmActivity.showD3Settings), all "doom_controls" except the picture shape.
    @Override public void reloadSettings() {
        Context c = getContext();
        SharedPreferences p = c.getSharedPreferences("doom_controls", Context.MODE_PRIVATE);
        Context ui = c instanceof DmActivity ? ((DmActivity) c).d3Ui() : c;
        menuLabel = ui.getString(R.string.d3_pad_menu); editHint = ui.getString(R.string.d3_pad_edit_hint);
        resetLabel = ui.getString(R.string.d3_pad_reset); doneLabel = ui.getString(R.string.d3_pad_done);
        deadzone = p.getFloat("move_dz", 0f);
        showFps = p.getBoolean("fps", true); fpsView.set(showFps, p.getBoolean(FpsOverlay.PREF_DOT, true));
        gearMode = p.getInt("gear_mode", GEAR_NORMAL) == GEAR_NORMAL ? GEAR_NORMAL : GEAR_FADED;
        gearAlpha = clamp(p.getInt("gear_alpha", DoomPadView.GEAR_ALPHA_DEFAULT), 0, 100);   // issue #45: 0 = invisible, still touchable
        op = clamp(p.getInt("d3_opacity", OPACITY_DEFAULT), OPACITY_MIN, OPACITY_MAX) / 100f;
        scale = clamp(p.getInt("d3_scale", SCALE_DEFAULT), SCALE_MIN, SCALE_MAX) / 100f;
        heroFy = clamp(p.getInt("d3_hero_y", HERO_Y_DEFAULT), HERO_Y_MIN, HERO_Y_MAX) / 100f;
        depth = clamp(p.getInt("d3_depth", DEPTH_DEFAULT), DEPTH_MIN, DEPTH_MAX) / 100f;
        menuSwipe = p.getInt("d3_menu_swipe", MENU_SWIPE_STICK) == MENU_SWIPE_DPAD ? MENU_SWIPE_DPAD : MENU_SWIPE_STICK;
        aspect = c.getSharedPreferences("doom_graphics", Context.MODE_PRIVATE).getInt("aspect", 0); stretched = aspect == 1;
        iconsOn = p.getBoolean("d3_icons", true); iconSerial = -2;
        hideSticks = p.getBoolean("d3_hide_sticks", true);
        skinPack = p.getString("skin", PadSkin.CLASSIC);   // [front] PadSkin pack or classic
        edRu = "ru".equals(ui.getResources().getConfiguration().getLocales().get(0).getLanguage()); edZh = "zh".equals(ui.getResources().getConfiguration().getLocales().get(0).getLanguage());
        String want = LAYOUT_TOUCH.equals(p.getString("d3_layout", LAYOUT_DEFAULT)) ? LAYOUT_TOUCH : LAYOUT_GAMEPAD;
        if (!want.equals(layout) || (LAYOUT_TOUCH.equals(want) && scale != builtScale)) {   // the minimap arcs follow the button size
            releaseAll(); menuMode = false; layout = want; btns.clear();
            if (touch()) buildTouch(); else buildGamepad();
        }
        split = p.getBoolean("d3_split", false);
        edRu = "ru".equals(ui.getResources().getConfiguration().getLocales().get(0).getLanguage()); edZh = "zh".equals(ui.getResources().getConfiguration().getLocales().get(0).getLanguage());
        if (!editMode) loadPlaces(p);
        iconGate(); invalidate();
    }

    // group anchors "fx,fy[,scale]" and every control's "dx;dy;scale;hidden" (the sticks never hidden)
    private void loadPlaces(SharedPreferences p) {
        pos.clear();
        for (Ctl k : all()) {
            String v = p.getString(posKey(k.group), null);
            if (v != null) {
                String[] f = v.split(",");
                try { if (f.length >= 2) pos.put(k.group, new float[] {clampF(Float.parseFloat(f[0])), clampF(Float.parseFloat(f[1])), f.length >= 3 ? clampS(Float.parseFloat(f[2])) : 1f}); }
                catch (NumberFormatException e) { /* ignore */ }
            }
            k.dx = k.dy = 0; k.ps = 1; k.hidden = k.defHidden;
            if (k instanceof Btn) { Btn bt = (Btn) k; bt.custom = bt.canRename() ? PadEdit.clean(p.getString(btnKey(k) + "_lbl", null)) : null; }   // [front] padl3
            String b = p.getString(btnKey(k), null);
            if (b == null) continue;
            String[] f = b.split(";");
            // [front] padl3: a value without the 4th field (older builds) keeps the default hide (the stand-alone L3 / R3 hidden)
            try { if (f.length >= 3) { k.dx = Float.parseFloat(f[0]); k.dy = Float.parseFloat(f[1]); k.ps = clampS(Float.parseFloat(f[2])); k.hidden = canHide(k) && (f.length >= 4 ? "1".equals(f[3]) : k.defHidden); } }
            catch (NumberFormatException e) { k.dx = k.dy = 0; k.ps = 1; k.hidden = k.defHidden; }
        }
    }
    private void savePlaces() {
        SharedPreferences.Editor ed = getContext().getSharedPreferences("doom_controls", Context.MODE_PRIVATE).edit();
        for (Ctl k : all()) {
            float[] o = pos.get(k.group);
            if (o == null) ed.remove(posKey(k.group));
            else ed.putString(posKey(k.group), o[2] == 1f ? String.format(Locale.ROOT, "%.4f,%.4f", o[0], o[1]) : String.format(Locale.ROOT, "%.4f,%.4f,%.4f", o[0], o[1], o[2]));
            if (k.dx == 0 && k.dy == 0 && k.ps == 1 && k.hidden == k.defHidden) ed.remove(btnKey(k));
            else ed.putString(btnKey(k), String.format(Locale.ROOT, "%.5f;%.5f;%.4f;%d", k.dx, k.dy, k.ps, k.hidden ? 1 : 0));
            if (k instanceof Btn) { String l = ((Btn) k).custom; if (l == null) ed.remove(btnKey(k) + "_lbl"); else ed.putString(btnKey(k) + "_lbl", l); }   // [front] padl3
        }
        ed.apply();
    }
    static final float EDIT_SCALE_MIN = 0.5f, EDIT_SCALE_MAX = 2.5f;   // DOOM's / TL2's editor limits
    private static float clampS(float v) { return Math.max(EDIT_SCALE_MIN, Math.min(EDIT_SCALE_MAX, v)); }
    // ⚙ too (issue #10): the pause menu also opens by Back (the key, the system's edge swipe: FrontMenu.back), and shown() keeps it with a controller
    private static boolean canHide(Ctl k) { return k instanceof Btn; }

    // ---------------- skill icons (hle_d3_icons.c) ----------------
    private static int codeOf(int key) {
        switch (key) { case K_A: return 0; case K_B: return 1; case K_X: return 2; case K_Y: return 3; case K_L: return 4; case K_R: return 5; case K_ZL: return 6; case K_ZR: return 7; default: return -1; }
    }
    // a new serial: every slot's button code, state (1 icon / 2 empty or locked), cooldown, and its 64 x 64 pixels as a shader
    private boolean pollIcons() {
        if (!iconsOn || !iconsLib) return false;
        int s; try { s = DmActivity.nativeD3IconSerial(); } catch (UnsatisfiedLinkError e) { iconsLib = false; return false; }
        if (s < 0 || s == iconSerial) return false;
        iconSerial = DmActivity.nativeD3Icons(iconPx, iconMeta);
        Arrays.fill(iconState, 0); Arrays.fill(iconCool, false); Arrays.fill(iconSh, null);
        for (int i = 0; i < NSLOT; i++) {
            int code = iconMeta[i * 4], st = iconMeta[i * 4 + 1];
            if (code < 0 || code >= NCODE) continue;
            if (st != 1 && iconState[code] == 1) continue;   // a hidden (empty / locked) slot's default binding may name the same button: the filled slot wins
            iconState[code] = st; iconCool[code] = iconMeta[i * 4 + 2] != 0;
            if (st == 1) iconSh[code] = new BitmapShader(Bitmap.createBitmap(iconPx, i * ICON * ICON, ICON, ICON, ICON, Bitmap.Config.ARGB_8888), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }
        return true;
    }
    private final Runnable iconTick = new Runnable() { public void run() { if (!iconTicking) return; if (pollIcons()) invalidate(); postDelayed(this, 500); } };
    private void iconGate() {
        boolean on = attached && iconsOn && iconsLib && padVisible && hostResumed && !controllerMode && !editMode;
        if (on == iconTicking) return;
        iconTicking = on; removeCallbacks(iconTick);
        if (on) post(iconTick);
    }
    // DmActivity.onResume / onPause: no polling while paused
    void setHostResumed(boolean on) { hostResumed = on; iconGate(); }
    @Override public void onVisibilityAggregated(boolean visible) { super.onVisibilityAggregated(visible); padVisible = visible; iconGate(); fpsShown(); }
    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); attached = true; iconGate(); fpsView.sync(); }
    @Override protected void onDetachedFromWindow() { attached = false; iconGate(); super.onDetachedFromWindow(); fpsView.sync(); }
    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static float clampF(float v) { return Math.max(0f, Math.min(1f, v)); }

    // A real controller is in use (DmActivity.updatePadVisibility): only ⚙ stays; everything held is released.
    void setControllerMode(boolean on) {
        if (on == controllerMode) return;
        controllerMode = on;   // first: no axes from releaseAll (they would make the touch pad the active controller in front_android.c)
        if (on) releaseAll();
        iconGate(); invalidate();
    }

    // ---------------- geometry ----------------
    private float u() { return dp * scale; }
    private float ax(Ctl c) { float[] o = pos.get(c.group); return o != null ? o[0] * getWidth() : c.fx * getWidth() + c.gx * u(); }
    private float ay(Ctl c) { float[] o = pos.get(c.group); return o != null ? o[1] * getHeight() : c.fy * getHeight() + c.gy * u(); }
    private float gs(Ctl c) { float[] o = pos.get(c.group); return o != null ? o[2] : 1f; }   // the group's own size (editor)
    private float cx(Ctl c) { return ax(c) + (c.ox * u() + c.dx * getWidth()) * gs(c); }
    private float cy(Ctl c) { return ay(c) + (c.oy * u() + c.dy * getHeight()) * gs(c); }
    private float rad(Ctl c) { return c.r * u() * gs(c) * c.ps; }
    private float sx(Stick s) { return Float.isNaN(s.baseX) ? cx(s) : s.baseX; }
    private float sy(Stick s) { return Float.isNaN(s.baseX) ? cy(s) : s.baseY; }

    private boolean shown(Btn b) {
        if (editMode) return true;
        if (controllerMode) return b.key == SETTINGS && !b.hidden;   // issue #45: the editor's Hide of ⚙ holds with a controller too (Back opens the menu)
        if (b.hidden) return false;   // the editor's Hide: neither drawn nor hit in play
        return !menuMode || b.menu;
    }
    private Btn hit(float x, float y) {
        Btn best = null; float bestD = Float.MAX_VALUE;
        for (Btn b : btns) {   // nearest shown button whose (enlarged) circle holds the touch
            if (!shown(b)) continue;
            float dx = x - cx(b), dy = y - cy(b), r = rad(b) * 1.25f, d = dx * dx + dy * dy;
            if (d <= r * r && d < bestD) { best = b; bestD = d; }
        }
        return best;
    }
    private boolean near(Stick s, float x, float y, float k) { float dx = x - sx(s), dy = y - sy(s), r = rad(s) * k; return dx * dx + dy * dy <= r * r; }
    private boolean floatZone(Stick s, float x, float y) {
        return s.zoneW > 0 && Math.abs(x - cx(s)) < s.zoneW * getWidth() && y > cy(s) - s.zoneUp * getHeight();
    }

    // ---------------- output ----------------
    private static void key(int k, boolean down) { DmActivity.nativePadKey(PAD_DEVICE, k, down); }
    private void pulse(final int k) { key(k, true); postDelayed(() -> key(k, false), PULSE_MS); }

    private void moveStick(Stick s, float x, float y) {
        float dx = x - sx(s), dy = y - sy(s), d = (float) Math.sqrt(dx * dx + dy * dy), r = rad(s);
        if (d > r) { dx *= r / d; dy *= r / d; }
        s.x = dx; s.y = dy; s.travel = Math.max(s.travel, d);
    }
    // A touch near the home also puts the base under the finger: tilting from the home centre made a touch beside the knob start at
    // full tilt in a "random" direction (issue #6). onKnob still tells a tap on the knob (L3 / R3) from a drag.
    private void grab(Stick s, int id, float x, float y) { boolean knob = near(s, x, y, 1.0f); grabFloating(s, id, x, y); s.onKnob = knob; }
    private void grabFloating(Stick s, int id, float x, float y) { s.baseX = x; s.baseY = y; s.onKnob = false; s.pointer = id; s.down = SystemClock.uptimeMillis(); s.x = s.y = 0; s.travel = 0; }
    private void release(Stick s, boolean click) {   // a short tap on a stick's home knob presses L3 / R3
        if (click && s.onKnob && s.travel < 0.5f * rad(s) && SystemClock.uptimeMillis() - s.down < 300) pulse(s.clickKey);
        s.pointer = -1; s.x = s.y = 0; s.baseX = Float.NaN;
    }

    // Radial dead-zone compensation (gear "dead-zone compensation"): a small deflection maps to just past the game's dead zone.
    private float[] shape(float x, float y) {
        float m = (float) Math.sqrt(x * x + y * y);
        if (m < 0.04f) return new float[] {0, 0};
        float o = Math.min(1f, deadzone + (1f - deadzone) * Math.min(1f, m));
        return new float[] {x / m * o, y / m * o};
    }

    // World point -> ground direction from the hero (screen-down = +y, as the sticks), in the 16:9 picture's own proportions.
    // Returns {x, y, distance in dp}.
    private float[] ground(float x, float y) {
        float[] b = box(); float pw = b[2], ph = b[3];
        float xs = stretched && ph > 0 ? (pw / ph) / (16f / 9f) : 1f;   // stretched: screen x is wider than the game's
        float hx = b[0] + HERO_FX * pw, hy = b[1] + heroFy * ph;
        float dx = (x - hx) / xs, dy = (y - hy) / depth;
        return new float[] {dx, dy, (float) Math.sqrt(dx * dx + dy * dy) / dp};
    }
    private float[] worldTilt(float x, float y) {
        float[] g = ground(x, y);
        if (g[2] < WORLD_DEAD_DP) return new float[] {0, 0};
        float m = WORLD_MIN_TILT + (1 - WORLD_MIN_TILT) * Math.min(1f, (g[2] - WORLD_DEAD_DP) / (WORLD_FULL_DP - WORLD_DEAD_DP)), d = g[2] * dp;
        return new float[] {g[0] / d * m, g[1] / d * m};
    }

    private long evadeUntil; private float evadeX, evadeY;
    private void evade(float x, float y) {
        float[] g = ground(x, y);
        if (g[2] < WORLD_DEAD_DP * 0.5f) return;   // on the hero: no direction
        float d = g[2] * dp; evadeX = g[0] / d; evadeY = g[1] / d; evadeUntil = SystemClock.uptimeMillis() + EVADE_MS;
        postDelayed(this::axes, EVADE_MS + 4);
    }
    // the flick: the finger's screen travel (dx, dy) turned into a ground direction the way ground() does (stretch, depth squeeze)
    private void evadeToward(float dx, float dy) {
        float[] b = box(); float pw = b[2], ph = b[3];
        float xs = stretched && ph > 0 ? (pw / ph) / (16f / 9f) : 1f, gx = dx / xs, gy = dy / depth, d = (float) Math.sqrt(gx * gx + gy * gy);
        if (d <= 0) return;
        evadeX = gx / d; evadeY = gy / d; evadeUntil = SystemClock.uptimeMillis() + EVADE_MS;
        postDelayed(this::axes, EVADE_MS + 4);
    }

    private void axes() {
        if (controllerMode || editMode) return;   // a real controller / the edit mode: nothing from this pad
        float[] lv = {0, 0}, rv = {0, 0};
        if (left.pointer >= 0) lv = shape(left.x / rad(left), left.y / rad(left));
        else if (menuMode) lv = shape(menuSx, menuSy);
        else if (worldPtr >= 0) { float[] w = worldTilt(worldX, worldY); lv = shape(w[0], w[1]); }
        if (right != null && right.pointer >= 0) rv = shape(right.x / rad(right), right.y / rad(right));
        if (SystemClock.uptimeMillis() < evadeUntil) { rv[0] = evadeX; rv[1] = evadeY; }
        DmActivity.nativePadAxes(PAD_DEVICE, lv[0], lv[1], rv[0], rv[1], 0, 0, 0, 0);
    }

    // ---------------- world touch (touch layout, play mode) ----------------
    private int worldPtr = -1; private float worldX, worldY, worldX0, worldY0; private long worldT0, lastTapT; private float lastTapX, lastTapY; private boolean worldMoved, worldEvaded, worldFlicked;
    private void worldStart(int id, float x, float y) {
        long now = SystemClock.uptimeMillis();
        worldEvaded = now - lastTapT < DOUBLE_TAP_MS && Math.hypot(x - lastTapX, y - lastTapY) < DOUBLE_TAP_DIST_DP * dp;
        if (worldEvaded) { evade(x, y); lastTapT = 0; }   // the finger may stay down: it then walks on toward the point
        worldPtr = id; worldX = worldX0 = x; worldY = worldY0 = y; worldT0 = now; worldMoved = worldFlicked = false;
    }
    private void worldMove(float x, float y) {
        worldX = x; worldY = y; if (Math.hypot(x - worldX0, y - worldY0) > TAP_SLOP_DP * dp) worldMoved = true;
        flick();
    }
    // a quick flick (FLICK_DP within FLICK_MS of the touch-down) evades toward it, once per finger (while it moves or as it lifts)
    private void flick() {
        if (worldFlicked || worldEvaded || SystemClock.uptimeMillis() - worldT0 > FLICK_MS) return;
        float dx = worldX - worldX0, dy = worldY - worldY0;
        if (Math.hypot(dx, dy) < FLICK_DP * dp) return;
        worldFlicked = true; evadeToward(dx, dy);
    }
    private void worldEnd(boolean cancel) {
        long now = SystemClock.uptimeMillis();
        if (!cancel) flick();
        if (!cancel && !worldMoved && !worldEvaded && now - worldT0 < TAP_MS) { lastTapT = now; lastTapX = worldX0; lastTapY = worldY0; }   // a tap: the first half of a double tap
        worldPtr = -1;
    }

    // ---------------- menu mode gestures ----------------
    private int menuPtr = -1, menuDpad; private float menuX0, menuY0, menuSx, menuSy; private long swipeT0; private boolean menuSwiping, menuHoldA;
    private int swipeKey; private boolean swipeStick;   // what the last swipe still holds until MENU_MIN_SWIPE_MS has passed
    private final Runnable swipeEnd = () -> { finishSwipe(); axes(); };
    private final Runnable menuLong = () -> { if (menuPtr >= 0 && !menuSwiping && !menuHoldA) { menuHoldA = true; key(K_A, true); invalidate(); } };
    private void finishSwipe() {
        removeCallbacks(swipeEnd);
        if (swipeKey != 0) key(swipeKey, false);
        if (swipeStick) menuSx = menuSy = 0;
        swipeKey = 0; swipeStick = false;
    }
    private void menuStart(int id, float x, float y) {
        finishSwipe();
        menuPtr = id; menuX0 = x; menuY0 = y; menuSwiping = menuHoldA = false; menuSx = menuSy = 0; menuDpad = 0;
        postDelayed(menuLong, MENU_LONG_MS);
    }
    private void menuMove(float x, float y) {
        float dx = x - menuX0, dy = y - menuY0, d = (float) Math.sqrt(dx * dx + dy * dy);
        if (!menuSwiping && !menuHoldA && d > MENU_SWIPE_DP * dp) { menuSwiping = true; swipeT0 = SystemClock.uptimeMillis(); removeCallbacks(menuLong); }
        if (!menuSwiping || d <= 0) return;
        if (menuSwipe == MENU_SWIPE_STICK) { float m = Math.min(1f, d / (MENU_STICK_DP * dp)); menuSx = dx / d * m; menuSy = dy / d * m; }
        else {
            int k = Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? K_RIGHT : K_LEFT) : (dy > 0 ? K_DOWN : K_UP);
            if (k != menuDpad) { if (menuDpad != 0) key(menuDpad, false); key(k, true); menuDpad = k; }
        }
    }
    // cancel: the touch was taken away (focus lost, mode switch): release at once, no A.
    private void menuEnd(boolean cancel) {
        if (menuPtr < 0) return;
        removeCallbacks(menuLong); menuPtr = -1;
        if (menuHoldA) { key(K_A, false); menuHoldA = false; }
        else if (menuSwiping) {
            swipeKey = menuDpad; swipeStick = true; menuDpad = 0; menuSwiping = false;
            long wait = cancel ? 0 : MENU_MIN_SWIPE_MS - (SystemClock.uptimeMillis() - swipeT0);
            if (wait > 0) postDelayed(swipeEnd, wait); else finishSwipe();
        } else if (!cancel && !uiTap(menuX0, menuY0)) pulse(K_A);
    }
    void setMenuMode(boolean on) {
        releaseAll(); menuMode = on; axes(); invalidate();
    }

    // Lets go of everything this pad holds (focus lost, layout / mode switch, a controller took over, edit mode).
    @Override public void releaseAll() {
        boolean any = false;
        for (Btn b : btns) if (b.pointer >= 0) { if (b.key >= 0) key(b.key, false); b.pointer = -1; any = true; }
        if (left != null && left.pointer >= 0) { release(left, false); any = true; }
        if (right != null && right.pointer >= 0) { release(right, false); any = true; }
        if (worldPtr >= 0) { worldPtr = -1; any = true; }
        if (menuPtr >= 0) { menuEnd(true); any = true; }
        uiPtr = -1; uiScrolling = uiPanning = false; pinchPtr = -1;
        if (swipeKey != 0 || swipeStick) { finishSwipe(); any = true; }
        if (evadeUntil > SystemClock.uptimeMillis()) any = true;
        evadeUntil = 0;
        lastTapT = 0; edPtr = edPtr2 = edBtnDown = -1;
        if (any && !controllerMode && !editMode) DmActivity.nativePadAxes(PAD_DEVICE, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    // [front] the gear opens the unified pause menu (FrontMenu: game settings, gamepad, saves, mode, quit)
    private void openSettings() { if (getContext() instanceof FrontMenu.Owner && ((FrontMenu.Owner) getContext()).frontMenu() != null) ((FrontMenu.Owner) getContext()).frontMenu().open(); else if (getContext() instanceof DmActivity) ((DmActivity) getContext()).showDoomSettings(); }
    // ---- [front] FrontMenu.Pad
    private Runnable editDone;
    @Override public void startEdit(Runnable done) { editDone = done; startEdit(); }
    @Override public boolean editing() { return editMode; }
    @Override public void endEdit(boolean save) { endEdit(save, true); }   // Back in the editor = Cancel
    @Override public void resetLayout() { clearPlaces(); savePlaces(); invalidate(); }   // pause menu "Reset layout": saved at once
    @Override public String prefsName() { return "doom_controls"; }
    @Override public String[] sliderKeys() { return new String[] {"d3_opacity", "d3_scale"}; }
    @Override public int[] sliderDefaults() { return new int[] {OPACITY_DEFAULT, SCALE_DEFAULT}; }
    @Override public String[] presets() { return null; }   // the touch / gamepad layouts stay in the gear dialog
    @Override public View view() { return this; }
    private PadSkin skin; private String skinPack = PadSkin.CLASSIC;
    private PadSkin skin() { if (skin == null) skin = new PadSkin(getContext()); skin.select(skinPack, PadSkin.layoutFor(getWidth(), getHeight())); return skin; }
    private static String skinName(Btn b) {
        switch (b.label) { case "A": return "a"; case "B": return "b"; case "X": return "x"; case "Y": return "y"; case "L": return "l"; case "R": return "r";
            case "ZL": return "zl"; case "ZR": return "zr"; case "+": return "plus"; case "-": return "minus"; case "\u2699": return "menu"; case "R3": return "rs"; default: return null; }
    }

    // ---------------- edit mode ----------------
    // TL2's / DOOM's layout editor: drag a control; a second finger resizes it; toolbar − + Grouped/Separate Hide/Show Add… Name… Reset Cancel Save.
    // Grouped moves / resizes the chosen control's whole group, Separate the chosen control alone (inside its group). − / + with nothing
    // chosen resize every group. Nothing is written before Save.
    private static final int ED_BUTTONS = 9;   // [front] padl3: + Add… Name…
    private static final int ED_ADD = 4, ED_NAME = 5, ED_RESET = 6, ED_CANCEL = 7;
    private int edPtr = -1, edPtr2 = -1, edBtnDown = -1; private Ctl edSel; private boolean edRu, edZh;
    // editor / pad texts: Russian, English or Simplified Chinese (UiZh maps the English text; issue #28)
    private String tr(String ru, String en) { return edRu ? ru : zh(en); }
    private String zh(String en) { return edZh ? UiZh.or(en) : en; }
    private float edX0, edY0, edD0, edDx0, edDy0, edPs0; private float[] edO0 = {0, 0, 1};
    private final Map<String, float[]> edSavedPos = new HashMap<>(); private final Map<Ctl, float[]> edSavedCtl = new HashMap<>();
    private final Map<Btn, String> edSavedLbl = new HashMap<>();   // [front] padl3: the labels when the editor opened (Cancel)
    private final RectF[] edRects = new RectF[ED_BUTTONS]; private final RectF selRect = new RectF();
    void startEdit() {
        releaseAll(); editMode = true; edSel = null; edPtr = edPtr2 = edBtnDown = -1;
        edSavedPos.clear(); for (Map.Entry<String, float[]> en : pos.entrySet()) edSavedPos.put(en.getKey(), en.getValue().clone());
        edSavedCtl.clear(); for (Ctl k : all()) edSavedCtl.put(k, new float[] {k.dx, k.dy, k.ps, k.hidden ? 1 : 0});
        edSavedLbl.clear(); for (Btn b : btns) edSavedLbl.put(b, b.custom);
        iconGate(); fpsShown(); invalidate();
    }
    // save: write every place / size / hide (Save); else back to what it was when the editor opened (Cancel, Back)
    private void endEdit(boolean save, boolean notify) {
        if (!editMode) return;
        if (save) savePlaces();
        else {
            pos.clear(); for (Map.Entry<String, float[]> en : edSavedPos.entrySet()) pos.put(en.getKey(), en.getValue().clone());
            for (Ctl k : all()) { float[] v = edSavedCtl.get(k); if (v != null) { k.dx = v[0]; k.dy = v[1]; k.ps = v[2]; k.hidden = v[3] != 0; } }
            for (Btn b : btns) if (edSavedLbl.containsKey(b)) b.custom = edSavedLbl.get(b);
        }
        editMode = false; edPtr = edPtr2 = edBtnDown = -1; edSel = null; iconGate(); fpsShown(); invalidate();
        Runnable d = editDone; editDone = null; if (notify && d != null) d.run();
    }
    private void clearPlaces() { pos.clear(); for (Ctl k : all()) { k.dx = k.dy = 0; k.ps = 1; k.hidden = k.defHidden; if (k instanceof Btn) ((Btn) k).custom = null; } }   // + padl3: default hides and labels
    private boolean selOne() { return edSel != null && (split || edSel instanceof Stick); }   // Separate (a stick is its own group anyway)
    private boolean inSel(Ctl k) { return editMode && edSel != null && (k == edSel || (!selOne() && k.group.equals(edSel.group))); }
    private Ctl hitAny(float x, float y) {   // hidden buttons too: the editor shows them so they can be shown again
        Ctl best = null; float bestD = Float.MAX_VALUE;
        for (Ctl c : all()) {
            float dx = x - cx(c), dy = y - cy(c), r = Math.max(rad(c), 18 * dp) * (c instanceof Stick ? 1.0f : 1.25f), d = dx * dx + dy * dy;
            if (d <= r * r && d < bestD) { best = c; bestD = d; }
        }
        return best;
    }
    private void edGrab(float x, float y) {   // the chosen control's place / size when the finger went down (or the pinch changed)
        edX0 = x; edY0 = y;
        if (edSel == null) return;
        float[] o = pos.get(edSel.group);
        edO0 = o != null ? o.clone() : new float[] {ax(edSel) / getWidth(), ay(edSel) / getHeight(), 1f};
        edDx0 = edSel.dx; edDy0 = edSel.dy; edPs0 = edSel.ps;
    }
    private void edMove(float x, float y) {
        float w = getWidth(), h = getHeight(); if (w <= 0 || h <= 0 || edSel == null) return;
        float ddx = x - edX0, ddy = y - edY0;
        if (selOne() && !(edSel instanceof Stick)) { float g = gs(edSel); edSel.dx = edDx0 + ddx / (g * w); edSel.dy = edDy0 + ddy / (g * h); }
        else pos.put(edSel.group, new float[] {clampF(edO0[0] + ddx / w), clampF(edO0[1] + ddy / h), edO0[2]});
    }
    private void edScale(float f) {   // f relative to the grab
        if (edSel == null) return;
        if (selOne() && !(edSel instanceof Stick)) edSel.ps = clampS(edPs0 * f);
        else pos.put(edSel.group, new float[] {edO0[0], edO0[1], clampS(edO0[2] * f)});
    }
    private void edScaleAll(float f) {
        java.util.Set<String> done = new java.util.HashSet<>();
        for (Ctl k : all()) {
            if (!done.add(k.group)) continue;
            float[] o = pos.get(k.group);
            pos.put(k.group, o != null ? new float[] {o[0], o[1], clampS(o[2] * f)} : new float[] {ax(k) / getWidth(), ay(k) / getHeight(), clampS(f)});
        }
    }
    private boolean canHideSel() { for (Ctl k : all()) if (inSel(k) && canHide(k)) return true; return false; }
    private boolean selHidden() {   // the toolbar says Show when everything chosen is hidden
        boolean any = false;
        for (Ctl k : all()) if (inSel(k) && canHide(k)) { if (!k.hidden) return false; any = true; }
        return any;
    }
    private void edToggleHide() {
        if (!canHideSel()) return;
        boolean hide = !selHidden();
        boolean gear = false; for (Ctl k : all()) if (inSel(k) && canHide(k)) { k.hidden = hide; gear |= hide && ((Btn) k).key == SETTINGS; }
        if (gear) android.widget.Toast.makeText(getContext(), tr("Без ⚙ меню открывается жестом «Назад» (свайп от края экрана)", "Without ⚙ the menu opens with the Back gesture (a swipe from the screen edge)"), android.widget.Toast.LENGTH_LONG).show();
    }
    // [front] padl3 "Add…": the hidden buttons (the stand-alone L3 / R3 first, then the ones the player hid; a group is one row while grouped);
    // a pick shows it (its group while grouped) and chooses it
    private String edTitle(Btn b) { String d = b.title != null ? b.title : b.label; return b.custom != null ? b.custom + " (" + d + ")" : d; }
    private void edAdd() {
        if (!editMode) return;
        final List<Btn> pick = new ArrayList<>(); List<String> labels = new ArrayList<>(); java.util.Set<String> seen = new java.util.HashSet<>();
        for (int pass = 0; pass < 2; pass++) for (Btn b : btns) {
            if (!b.hidden || b.defHidden != (pass == 0)) continue;
            boolean asGroup = !split && !b.defHidden;
            if (asGroup) { if (!seen.add(b.group)) continue;
                StringBuilder g = new StringBuilder(); for (Btn o : btns) if (o.group.equals(b.group)) { if (g.length() > 0) g.append(' '); g.append(o.custom != null ? o.custom : o.label); }
                labels.add(g.toString()); }
            else labels.add(edTitle(b));
            pick.add(b);
        }
        PadEdit.addMenu(getContext(), tr("Добавить кнопку", "Add a button"), labels.toArray(new String[0]), tr("Все кнопки уже на экране", "Every button is on the screen already"), i -> {
            if (!editMode || i < 0 || i >= pick.size()) return;
            Btn sel = pick.get(i); boolean asGroup = !split && !sel.defHidden;
            for (Btn o : btns) if (o == sel || (asGroup && o.group.equals(sel.group))) o.hidden = false;
            edSel = sel; android.util.Log.i("dm", "[java] layout editor: added " + sel.name);
            invalidate();
        });
    }
    // [front] padl3 "Name…": the chosen button's own label (OK / Default / Cancel); kept on Save, dropped by Cancel / Reset
    private void edRename() {
        if (!editMode) return;
        if (!(edSel instanceof Btn) || !((Btn) edSel).canRename()) {
            android.widget.Toast.makeText(getContext(), tr("Сначала выберите кнопку", "Choose a button first"), android.widget.Toast.LENGTH_SHORT).show(); return; }
        final Btn b = (Btn) edSel;
        PadEdit.rename(getContext(), tr("Имя кнопки", "Button name"),
            edRu ? "До " + PadEdit.MAX_LABEL + " символов; пусто — как было (" + b.label + ")" : String.format(Locale.ROOT, zh("Up to %d characters; empty = the default (%s)"), PadEdit.MAX_LABEL, b.label),
            b.custom, b.label, tr("Готово", "OK"), tr("По умолчанию", "Default"), tr("Отмена", "Cancel"), t -> {
                if (!editMode) return;
                b.custom = PadEdit.clean(t);
                android.util.Log.i("dm", "[java] layout editor: " + b.name + " label " + (b.custom == null ? "default" : "set"));
                invalidate();
            });
    }
    private RectF edButton(int i) {   // the toolbar (DOOM's / TL2's look), centred a little above the middle
        float W = getWidth(), H = getHeight(), gap = H * 0.02f, bw = Math.min(H * 0.17f, (W - 32 * dp - (ED_BUTTONS - 1) * gap) / ED_BUTTONS), bh = H * 0.085f;
        float total = ED_BUTTONS * bw + (ED_BUTTONS - 1) * gap, x0 = (W - total) / 2, y0 = H * 0.30f;
        if (edRects[i] == null) edRects[i] = new RectF();
        edRects[i].set(x0 + i * (bw + gap), y0, x0 + i * (bw + gap) + bw, y0 + bh); return edRects[i];
    }
    private int edButtonAt(float x, float y) { for (int i = 0; i < ED_BUTTONS; i++) if (edButton(i).contains(x, y)) return i; return -1; }
    private boolean edAction(int bt) {   // true = the editor closed
        switch (bt) {
        case 0: case 1: { float f = bt == 1 ? 1.1f : 1 / 1.1f; if (edSel == null) edScaleAll(f); else { edGrab(edX0, edY0); edScale(f); } break; }
        case 2: split = !split; getContext().getSharedPreferences("doom_controls", Context.MODE_PRIVATE).edit().putBoolean("d3_split", split).apply(); break;
        case 3: edToggleHide(); break;
        case ED_ADD: post(this::edAdd); break;
        case ED_NAME: post(this::edRename); break;
        case ED_RESET: clearPlaces(); edSel = null; break;
        case ED_CANCEL: endEdit(false, true); return true;
        default: endEdit(true, true); return true;
        }
        return false;
    }
    private void editTouch(MotionEvent e, int a, int id, float x, float y) {
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN) {
            int bt = edButtonAt(x, y);
            if (bt >= 0 && edPtr < 0) { edBtnDown = bt; edPtr = id; }
            else if (edPtr >= 0 && edBtnDown < 0 && edPtr2 < 0 && edSel != null) {   // a second finger pinches the chosen control
                int k1 = e.findPointerIndex(edPtr);
                if (k1 >= 0) { edD0 = (float) Math.hypot(x - e.getX(k1), y - e.getY(k1)); edPtr2 = id; edGrab(e.getX(k1), e.getY(k1)); }
            } else if (edPtr < 0) {   // a control (hidden ones too); elsewhere = none chosen
                edSel = hitAny(x, y); edBtnDown = -1;
                edPtr = edSel != null ? id : -1;
                if (edSel != null) edGrab(x, y);
            }
        } else if (a == MotionEvent.ACTION_MOVE) {
            if (edPtr >= 0 && edBtnDown < 0 && edSel != null) {
                int k1 = e.findPointerIndex(edPtr), k2 = edPtr2 >= 0 ? e.findPointerIndex(edPtr2) : -1;
                if (k1 >= 0 && k2 >= 0 && edD0 > 1) edScale((float) Math.hypot(e.getX(k1) - e.getX(k2), e.getY(k1) - e.getY(k2)) / edD0);
                else if (k1 >= 0) edMove(e.getX(k1), e.getY(k1));
            }
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_POINTER_UP || a == MotionEvent.ACTION_CANCEL) {
            if (a == MotionEvent.ACTION_POINTER_UP && id == edPtr2) {   // the pinch ends: the drag goes on from where the first finger is now
                edPtr2 = -1; int k1 = e.findPointerIndex(edPtr); if (k1 >= 0) edGrab(e.getX(k1), e.getY(k1));
            } else if (id == edPtr || a != MotionEvent.ACTION_POINTER_UP) {
                int bt = edBtnDown; edPtr = edPtr2 = edBtnDown = -1;
                if (bt >= 0 && a != MotionEvent.ACTION_CANCEL && bt == edButtonAt(x, y) && edAction(bt)) return;
            }
        }
        invalidate();
    }

    // ---------------- touches ----------------
    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked(), i = e.getActionIndex(), id = e.getPointerId(i);
        float x = e.getX(i), y = e.getY(i);
        if (editMode) { editTouch(e, a, id, x, y); return true; }
        if (controllerMode) {   // a real controller drives the game: only the settings button, and no axes from this pad
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN) { Btn b = hit(x, y); if (b != null && b.key == SETTINGS) openSettings(); else if (b == null) fpsView.pressDown(id, x, y); }
            else if (a == MotionEvent.ACTION_MOVE) fpsView.pressMove(e);
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_POINTER_UP || a == MotionEvent.ACTION_CANCEL) fpsView.pressUp(id, a != MotionEvent.ACTION_POINTER_UP);
            return true;
        }
        switch (a) {
        case MotionEvent.ACTION_DOWN: case MotionEvent.ACTION_POINTER_DOWN: {
            Btn b = hit(x, y);
            if (b != null && b.key == SETTINGS) openSettings();
            else if (b != null && b.key == MENU_TOGGLE) setMenuMode(!menuMode);
            else if (b != null) { if (b.pointer < 0) { b.pointer = id; key(b.key, true); } }
            else if (menuMode) { if (menuPtr < 0) menuStart(id, x, y); }
            else if (uiPtr >= 0 && pinchPtr < 0 && mapOpen()) pinchStart(e, id, x, y);   // a second finger on the big map: pinch zoom
            else if (uiPtr < 0 && (gameMenuOpen() || minimapHit(x, y))) { uiPtr = id; uiX0 = x; uiY0 = y; uiT0 = SystemClock.uptimeMillis(); uiScrolling = uiPanning = false; }
            else freeDown(id, x, y);
            if (b == null && id != left.pointer && (right == null || id != right.pointer) && id != uiPtr && id != menuPtr && id != worldPtr) fpsView.pressDown(id, x, y);   // [front] long press on the counter: the dot's explanation
            break;
        }
        case MotionEvent.ACTION_MOVE:
            fpsView.pressMove(e);
            if (pinchPtr >= 0) pinchMove(e);
            for (int k = 0; k < e.getPointerCount(); k++) {
                int pid = e.getPointerId(k); float px = e.getX(k), py = e.getY(k);
                if (pid == left.pointer) moveStick(left, px, py);
                if (right != null && pid == right.pointer) moveStick(right, px, py);
                if (pid == worldPtr) worldMove(px, py);
                if (pid == menuPtr) menuMove(px, py);
                if (pid == uiPtr && pinchPtr < 0) uiMove(pid, px, py);
            }
            break;
        case MotionEvent.ACTION_UP: case MotionEvent.ACTION_POINTER_UP: case MotionEvent.ACTION_CANCEL: {
            boolean all = a != MotionEvent.ACTION_POINTER_UP, cancel = a == MotionEvent.ACTION_CANCEL;
            fpsView.pressUp(id, all);
            for (Btn b : btns) if (b.pointer >= 0 && (b.pointer == id || all)) { key(b.key, false); b.pointer = -1; }
            if (left.pointer >= 0 && (id == left.pointer || all)) release(left, !cancel);
            if (right != null && right.pointer >= 0 && (id == right.pointer || all)) release(right, !cancel);
            if (worldPtr >= 0 && (id == worldPtr || all)) worldEnd(cancel);
            if (menuPtr >= 0 && (id == menuPtr || all)) menuEnd(cancel);
            if (pinchPtr >= 0 && (id == pinchPtr || id == uiPtr || all)) { pinchPtr = -1; uiPtr = -1; uiScrolling = uiPanning = false; }   // a pinch ends both fingers' gesture, no tap
            if (uiPtr >= 0 && (id == uiPtr || all)) { if (!cancel && !uiScrolling && !uiPanning && SystemClock.uptimeMillis() - uiT0 < UI_TAP_MS) uiTap(uiX0, uiY0); uiPtr = -1; uiScrolling = uiPanning = false; }
            break;
        }
        }
        axes(); invalidate();
        return true;
    }

    // ---------------- touch on the game's own menus (hle_d3_ui.c) ----------------
    // While a console menu is open (hle_d3_ui.c menu-open signal) or on the minimap, a free finger (not on a pad button) waits: a short still tap goes to the
    // game's UI as a tap on the element under it (its own select / press / tab / ring code, no pad buttons); moved past the slop mostly
    // vertically over a list, it scrolls that list (nativeD3UiScroll, the list's own selection move, one row per row height of travel);
    // otherwise it becomes the stick / world finger it would have been without the menu. The manual MENU mode taps there too, A as fallback.
    static final long UI_TAP_MS = 400;
    private int uiPtr = -1; private float uiX0, uiY0, uiLastY; private long uiT0; private boolean uiScrolling;
    private static boolean gameMenuOpen() { try { return DmActivity.nativeD3UiMenuOpen(); } catch (UnsatisfiedLinkError e) { return false; } }
    // In play a finger on the HUD minimap waits the same way: a short still tap opens the game's big map (nativeD3UiTap), a drag is the stick.
    private boolean minimapHit(float x, float y) {
        float[] f = picture(x, y);
        if (f[0] < 0 || f[0] > 1 || f[1] < 0 || f[1] > 1) return false;
        try { return DmActivity.nativeD3UiMinimapHit(f[0], f[1]); } catch (UnsatisfiedLinkError e) { return false; }
    }
    // The game picture in this view's pixels {left, top, width, height}: the game SurfaceView's own bounds (DmActivity.applyAspectLayout sizes
    // it: the centred 16:9 box with bars, the whole view stretched / widescreen, the game's own shape for 4:3 and screens below 4:3, issue #8);
    // before it is laid out, the 16:9 box with bars or the whole view.
    private float[] box() {
        Context c = getContext(); View sv = c instanceof DmActivity ? ((DmActivity) c).gameSurface() : null;
        if (sv != null && sv.getWidth() > 0 && sv.getHeight() > 0) return new float[] {sv.getLeft() - getLeft(), sv.getTop() - getTop(), sv.getWidth(), sv.getHeight()};
        float w = getWidth(), h = getHeight(), pw = w, ph = h;
        if (aspect == 0) { if (w * 9 > h * 16) pw = h * 16 / 9; else ph = w * 9 / 16; }
        return new float[] {(w - pw) * 0.5f, (h - ph) * 0.5f, pw, ph};
    }
    // View point -> {fx, fy, picture height}
    private float[] picture(float x, float y) {
        float[] b = box();
        return new float[] {(x - b[0]) / b[2], (y - b[1]) / b[3], b[3]};
    }
    private boolean uiTap(float x, float y) {
        float[] f = picture(x, y);
        if (f[0] < 0 || f[0] > 1 || f[1] < 0 || f[1] > 1) return false;
        try { return DmActivity.nativeD3UiTap(f[0], f[1]); } catch (UnsatisfiedLinkError e) { return false; }
    }
    private boolean uiScroll(float dyPx) {
        float[] f = picture(uiX0, uiY0);
        if (f[0] < 0 || f[0] > 1 || f[1] < 0 || f[1] > 1 || f[2] <= 0) return false;
        try { return DmActivity.nativeD3UiScroll(f[0], f[1], dyPx / f[2]); } catch (UnsatisfiedLinkError e) { return false; }
    }
    private void uiMove(int id, float x, float y) {
        if (uiScrolling) { uiScroll(y - uiLastY); uiLastY = y; return; }
        if (uiPanning) { mapPan(x - uiLastX, y - uiLastY); uiLastX = x; uiLastY = y; return; }
        if (Math.hypot(x - uiX0, y - uiY0) <= TAP_SLOP_DP * dp) return;
        if (Math.abs(y - uiY0) > Math.abs(x - uiX0) && uiScroll(y - uiY0)) { uiScrolling = true; uiLastY = y; return; }
        if (mapOpen() && mapPan(x - uiX0, y - uiY0)) { uiPanning = true; uiLastX = x; uiLastY = y; return; }   // the big map: one finger pans it
        uiPtr = -1; freeDown(id, uiX0, uiY0); freeMove(id, x, y);
    }
    // ---- the game's big map (zone view): one finger drags it, two fingers pinch-zoom it about their middle (and drag it along)
    private boolean uiPanning; private float uiLastX; private int pinchPtr = -1; private float pinchD, pinchMx, pinchMy;
    private static boolean mapOpen() { try { return DmActivity.nativeD3UiMapOpen(); } catch (UnsatisfiedLinkError e) { return false; } }
    private boolean mapPan(float dxPx, float dyPx) {
        float[] b = box(); float pw = b[2], ph = b[3];
        if (pw <= 0 || ph <= 0) return false;
        try { return DmActivity.nativeD3UiMapPan(dxPx / pw, dyPx / ph); } catch (UnsatisfiedLinkError e) { return false; }
    }
    private void pinchStart(MotionEvent e, int id, float x, float y) {
        int k1 = e.findPointerIndex(uiPtr); if (k1 < 0) return;
        float x1 = e.getX(k1), y1 = e.getY(k1);
        pinchPtr = id; pinchD = (float) Math.hypot(x - x1, y - y1); pinchMx = (x + x1) / 2; pinchMy = (y + y1) / 2;
        uiScrolling = false; uiPanning = true;   // no tap from the first finger any more
    }
    private void pinchMove(MotionEvent e) {
        int k1 = e.findPointerIndex(uiPtr), k2 = e.findPointerIndex(pinchPtr); if (k1 < 0 || k2 < 0) return;
        float x1 = e.getX(k1), y1 = e.getY(k1), x2 = e.getX(k2), y2 = e.getY(k2);
        float d = (float) Math.hypot(x2 - x1, y2 - y1), mx = (x1 + x2) / 2, my = (y1 + y2) / 2;
        if (pinchD > 8 * dp && d > 8 * dp && Math.abs(d / pinchD - 1) > 0.01f) {
            float[] c = picture(mx, my);
            try { DmActivity.nativeD3UiMapZoom(d / pinchD, c[0], c[1]); } catch (UnsatisfiedLinkError ex) { /* old library */ }
            pinchD = d;
        }
        if (Math.hypot(mx - pinchMx, my - pinchMy) > 1) { mapPan(mx - pinchMx, my - pinchMy); pinchMx = mx; pinchMy = my; }
    }
    private void freeDown(int id, float x, float y) {
        if (left.pointer < 0 && near(left, x, y, left.grab)) grab(left, id, x, y);   // the stick takes touches around its home
        else if (left.pointer < 0 && floatZone(left, x, y)) grabFloating(left, id, x, y);
        else if (right != null) { if (right.pointer < 0 && near(right, x, y, right.grab)) grab(right, id, x, y); else if (right.pointer < 0 && floatZone(right, x, y)) grabFloating(right, id, x, y); }   // gamepad: other free taps do nothing
        else if (worldPtr < 0 && y > TOP_STRIP_F * getHeight()) worldStart(id, x, y);
    }
    private void freeMove(int id, float x, float y) {
        if (id == left.pointer) moveStick(left, x, y);
        if (right != null && id == right.pointer) moveStick(right, x, y);
        if (id == worldPtr) worldMove(x, y);
    }

    // ---------------- drawing ----------------
    // [front] The counter and the throttle dot are drawn by FpsOverlay in a small view of their own (frontend-common, PNH-C04: this full-screen
    // view is no longer recorded and drawn again twice a second for them). drawFps below is the old way, used only when FpsOverlay hands the
    // numbers over (DM_FPS_VIEW=0 for A/B runs, or a parent that is not a FrameLayout).
    private boolean showFps, legacyFps; private final float[] fstats = new float[4];
    private final FpsOverlay fpsView;
    private void legacyFps(float[] s) { legacyFps = s != null; if (s != null) System.arraycopy(s, 0, fstats, 0, 4); invalidate(); }   // UI thread
    private void fpsShown() { fpsView.shown(padVisible && !editMode); }
    // The top left screen corner as the window insets report it (Android 12+): the rounded corner's centre and radius and the cutout's
    // safe left inset. Phones with a bigger corner radius than the Mi 14 Ultra's cut the counter off at the fixed 18 dp (issue #1, Poco F8 Ultra).
    private float cornerCx, cornerCy, cornerR, safeLeft;
    @Override public android.view.WindowInsets onApplyWindowInsets(android.view.WindowInsets in) {
        cornerR = 0; safeLeft = 0;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.view.RoundedCorner rc = in.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT);
            if (rc != null) { cornerR = rc.getRadius(); cornerCx = rc.getCenter().x; cornerCy = rc.getCenter().y; }
            safeLeft = in.getInsets(android.view.WindowInsets.Type.displayCutout()).left;
        }
        invalidate();
        return super.onApplyWindowInsets(in);
    }
    // Leftmost x at which a line at height y (view coordinates) is inside the rounded top left corner.
    private float cornerLeft(float y) {
        if (cornerR <= 0 || y >= cornerCy) return 0;
        float dy = cornerCy - y; return dy >= cornerR ? cornerCx : cornerCx - (float) Math.sqrt(cornerR * cornerR - dy * dy);
    }
    private void drawFps(Canvas c) {
        if (!showFps || !legacyFps || fstats[0] <= 0) return;
        String t = String.format(Locale.ROOT, "%.0f fps  %.1f ms (max %.0f)%s", fstats[0], fstats[1], fstats[2],
            fstats[3] >= 0 ? String.format(Locale.ROOT, "  GPU %.1f", fstats[3]) : "");
        text.setTextSize(15 * dp); text.setColor(0xd0ffffff);
        float y = text.getTextSize(), top = y + text.ascent();   // top of the glyphs
        float left = Math.max(18 * dp, Math.max(safeLeft, cornerLeft(top)) + 6 * dp);   // clear of the rounded screen corner and the cutout
        float w = text.measureText(t), x = left + w / 2;
        fill.setColor(0x80000000); c.drawRect(0, 0, x + w / 2 + 6 * dp, y + 5 * dp, fill);
        c.drawText(t, x, y, text);
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        drawFps(c);
        if (editMode) {
            c.drawColor(0x50000000);
            drawStick(c, left); if (right != null) drawStick(c, right);
            for (Btn b : btns) drawBtn(c, b);
            drawEditor(c);
            return;
        }
        if (!controllerMode && !menuMode) {
            drawStick(c, left); if (right != null) drawStick(c, right);
            if (worldPtr >= 0) {   // where the hero is walking to
                line.setColor(0xffffffff); line.setAlpha(Math.round(0x90 * op)); c.drawCircle(worldX, worldY, 22 * dp, line);
            }
        }
        for (Btn b : btns) if (shown(b)) drawBtn(c, b);
    }
    private float k() { return editMode ? Math.max(op, 0.5f) : op; }
    private float k(Ctl b) { return editMode ? (inSel(b) ? 1f : Math.max(op, 0.5f)) * (b.hidden ? 0.4f : 1f) : op; }
    private void strike(Canvas c, float x, float y, float r) {   // the editor's mark on a hidden control: a red slash across it
        line.setColor(0xffff5050); line.setAlpha(0xe0); float d = r * 0.75f; c.drawLine(x - d, y + d, x + d, y - d, line);
    }
    // Hidden sticks ("d3_hide_sticks", default on, as D2R Mobile): an idle stick is not drawn at all; while a finger holds it, a faint
    // ring (half the layout opacity) shows where its base is. The edit mode always draws them so they can be placed.
    private void drawStick(Canvas c, Stick s) {
        if (hideSticks && !editMode && s.pointer < 0) return;
        float x = sx(s), y = sy(s), r = rad(s), k = hideSticks && !editMode ? k() * 0.5f : k();
        if (skin().draw(c, s == right ? "stick_r" : "stick_l", x, y, r, r, s.pointer >= 0, 0, s.x / r, s.y / r, k * skin.packAlpha(), getHeight())) return;   // [front]
        fill.setColor(0xffffffff); fill.setAlpha(Math.round(0x20 * k)); c.drawCircle(x, y, r, fill);
        line.setColor(editMode ? 0xffffd040 : 0xffffffff); line.setAlpha(editMode ? 0xe0 : Math.round(0x90 * k)); c.drawCircle(x, y, r, line);
        fill.setAlpha(Math.round((s.pointer >= 0 ? 0x80 : 0x40) * k)); c.drawCircle(x + s.x, y + s.y, r * 0.42f, fill);
    }
    private void drawBtn(Canvas c, Btn b) {
        boolean gear = b.key == SETTINGS, on = b.pointer >= 0 || (b.key == MENU_TOGGLE && menuMode);
        float k = gear ? (editMode ? (b.hidden ? 0.4f : 1f) : gearMode == GEAR_FADED ? gearAlpha / 100f : 1f) : k(b);   // a hidden ⚙ dimmed in the editor as the rest
        float x = cx(b), y = cy(b), r = rad(b);
        if (editMode && b.hidden) { drawBtnBody(c, b, x, y, r, k, on); strike(c, x, y, r); return; }
        drawBtnBody(c, b, x, y, r, k, on);
    }
    private void drawBtnBody(Canvas c, Btn b, float x, float y, float r, float k, boolean on) {
        fill.setColor(b.key == MENU_TOGGLE && menuMode ? 0xffffb030 : 0xffffffff); fill.setAlpha(Math.round((on ? 0x80 : 0x30) * k));
        line.setColor(editMode ? 0xffffd040 : 0xffffffff); line.setAlpha(editMode ? 0xe0 : Math.round(0x90 * k));
        int code = iconsOn && b.key >= 0 ? codeOf(b.key) : -1;
        if (code >= 0 && iconSh[code] != null) { drawIconBtn(c, b, code, x, y, r, k, on); accent(c, b, x, y, r, k); return; }
        boolean empty = code >= 0 && iconState[code] == 2;   // the HUD slot on this button is empty / locked: dim letter
        if (b.custom == null && drawSkinned(c, b, x, y, r, k, on)) return;   // [front] the pad's skin (a renamed button: the classic look with its label)
        c.drawCircle(x, y, r, fill); c.drawCircle(x, y, r, line); accent(c, b, x, y, r, k);
        String l = lab(b);
        float ts = touch() ? Math.max(12 * u(), 0.55f * r) : 15 * u();   // gamepad: the labels of DoomPadView's D3 pad
        text.setTextSize(ts); float w = text.measureText(l);
        if (w > 1.7f * r) { ts *= 1.7f * r / w; text.setTextSize(ts); }   // long labels (MENU / МЕНЮ, the player's) fit the circle
        text.setColor(0xffffffff); text.setAlpha(Math.round((empty ? 0x70 : 0xd0) * k));
        c.drawText(l, x, y + ts * 0.35f, text);
    }
    private static String lab(Btn b) { return b.custom != null ? b.custom : b.label; }   // [front] padl3: the player's label or the default
    // Touch layout: A (confirm / primary) is as big as the others, a brighter gold ring tells it apart.
    private void accent(Canvas c, Btn b, float x, float y, float r, float k) {
        if (!touch() || b.key != K_A || editMode) return;
        float w = line.getStrokeWidth(); line.setStrokeWidth(3.5f * dp); line.setColor(0xffffc840); line.setAlpha(Math.round(0xf0 * k));
        c.drawCircle(x, y, r, line); line.setStrokeWidth(w);
    }
    // A button with the HUD's icon of its skill (TL2's look): the icon as a shader-filled circle inside the ring at the pad's opacity (players
    // set it low to read the game's menus under the buttons, Reddit 11-13), darkened while the slot's cooldown cover is up, full while
    // pressed, the button's letter as a small badge lower right.
    private void drawIconBtn(Canvas c, Btn b, int code, float x, float y, float r, float k, boolean on) {
        c.drawCircle(x, y, r, fill); c.drawCircle(x, y, r, line);
        float ir = r * 0.86f, kk = k;
        iconDst.set(x - ir, y - ir, x + ir, y + ir);
        iconM.setRectToRect(iconSrc, iconDst, Matrix.ScaleToFit.FILL); iconSh[code].setLocalMatrix(iconM);
        iconPaint.setShader(iconSh[code]); iconPaint.setAlpha(on ? 0xff : Math.round(0xff * kk));
        c.drawCircle(x, y, ir, iconPaint);
        if (iconCool[code]) { fill.setColor(0xff000000); fill.setAlpha(Math.round(0x90 * kk)); c.drawCircle(x, y, ir, fill); }
        if (on) { fill.setColor(0xffffffff); fill.setAlpha(0x50); c.drawCircle(x, y, ir, fill); }
        float bs = Math.max(9 * dp, 0.32f * r); text.setTextSize(bs); text.setColor(0xffffffff); text.setAlpha(Math.round(0xe0 * kk));
        float bx = x + r * 0.55f, by = y + r * 0.62f;
        fill.setColor(0xff000000); fill.setAlpha(Math.round(0xa0 * kk)); c.drawCircle(bx, by - bs * 0.35f, bs * 0.85f, fill);
        String l = lab(b); if (b.custom != null) PadEdit.fit(text, l, 1.9f * bs);   // [front] padl3: the player's label in the badge
        c.drawText(l, bx, by, text);
    }
    // [front] a button in the skin: by its label's name; the d-pad's four buttons are drawn as the skin's one d-pad, by the up button, at the group's centre,
    // unless its arrows are apart (dpadApart): then each arrow is the skin's own arrow sprite at its own place and size (GitHub issue #17)
    private boolean drawSkinned(Canvas c, Btn b, float x, float y, float r, float k, boolean on) {
        PadSkin s = skin(); if (!s.on()) return false;
        float sa = (b.key == SETTINGS ? 1 : s.packAlpha()) * k;
        if (dpadKey(b.key)) {
            if (!s.has("dpad")) return false;
            // the box the whole d-pad would have for this arrow's default offset, so an arrow apart keeps the size it has in the whole d-pad
            if (dpadApart(b)) return s.drawDpadPart(c, dpadDir(b.key), x, y, (float) Math.hypot(b.ox, b.oy) * u() * gs(b) * b.ps + r, on, sa, getHeight());
            if (b.key != K_UP) return true;
            int bits = 0; float gap = 0;
            for (Btn d : btns) if (d.group.equals(b.group)) { gap = Math.max(gap, (float) Math.hypot(cx(d) - ax(d), cy(d) - ay(d)));
                if (d.pointer >= 0) bits |= d.key == K_UP ? PadTheme.UP : d.key == K_DOWN ? PadTheme.DOWN : d.key == K_LEFT ? PadTheme.LEFT : PadTheme.RIGHT; }
            return s.draw(c, "dpad", ax(b), ay(b), gap + r, gap + r, false, bits, 0, 0, sa, getHeight());
        }
        String n = skinName(b); if (n == null) return false;
        float w = n.equals("l") || n.equals("r") || n.equals("zl") || n.equals("zr") || n.equals("menu") ? r * 1.6f : r;
        return s.draw(c, n, x, y, w, r, on, 0, 0, 0, sa, getHeight());
    }
    private static boolean dpadKey(int key) { return key == K_UP || key == K_DOWN || key == K_LEFT || key == K_RIGHT; }
    private static int dpadDir(int key) { return key == K_RIGHT ? 0 : key == K_LEFT ? 1 : key == K_DOWN ? 2 : 3; }   // PadTheme.DPAD_PARTS
    // The d-pad's arrows are drawn one by one (issue #17: in Separate mode the skin's one d-pad image did not follow a moved / resized / hidden arrow):
    // in the editor's Separate mode, and whenever an arrow of the group has its own place, size or is hidden (then the rest is drawn, the hidden one not)
    private boolean dpadApart(Btn b) {
        if (editMode && split) return true;
        for (Btn d : btns) if (d.group.equals(b.group) && dpadKey(d.key) && (d.dx != 0 || d.dy != 0 || d.ps != 1 || d.hidden || d.custom != null)) return true;   // + padl3: a renamed arrow
        return false;
    }
    private void drawEditor(Canvas c) {   // DOOM's / TL2's toolbar look, the chosen control (or its group) framed
        boolean sh = selHidden(), ch = canHideSel();
        String[] names = edRu ? new String[] {"−", "+", split ? "Раздельно" : "Группами", sh ? "Показать" : "Скрыть", "Добавить…", "Имя…", "Сброс", "Отмена", "Сохранить"}
                              : new String[] {"−", "+", split ? "Separate" : "Grouped", sh ? "Show" : "Hide", "Add…", "Name…", "Reset", "Cancel", "Save"};
        if (edZh) for (int i = 0; i < names.length; i++) names[i] = UiZh.or(names[i]);
        boolean cr = edSel instanceof Btn && ((Btn) edSel).canRename();
        float H = getHeight(), W = getWidth();
        line.setStrokeWidth(1.5f * dp);
        for (int i = 0; i < ED_BUTTONS; i++) {
            RectF r = edButton(i);
            fill.setColor(i == edBtnDown ? 0xff1fb6c9 : i == ED_BUTTONS - 1 ? 0xe0157c8a : 0xd0202833); line.setColor(0xff7fe3f0);
            float rr = r.height() / 2; c.drawRoundRect(r, rr, rr, fill); c.drawRoundRect(r, rr, rr, line);
            float ts = H * 0.04f; text.setTextSize(ts); float tw = text.measureText(names[i]); if (tw > r.width() * 0.9f) { ts *= r.width() * 0.9f / tw; text.setTextSize(ts); }
            text.setColor(0xffffffff); text.setAlpha((i == 3 && !ch) || (i == ED_NAME && !cr) ? 0x60 : 0xff);   // Hide / Name… are grey while nothing they act on is chosen
            c.drawText(names[i], r.centerX(), r.centerY() + ts * 0.35f, text);
        }
        line.setStrokeWidth(2 * dp);
        selRect.setEmpty();
        for (Ctl k : all()) if (inSel(k)) { float x = cx(k), y = cy(k), r = rad(k); selRect.union(x - r, y - r, x + r, y + r); }
        if (!selRect.isEmpty()) { line.setColor(0xff7fe3f0); selRect.inset(-4 * dp, -4 * dp); c.drawRoundRect(selRect, 12 * dp, 12 * dp, line); }
        String hint = edRu ? (split ? "Тяните кнопку пальцем (каждая отдельно)" : "Тяните кнопку пальцем (группа — целиком)") + ", второй палец — размер; −/+ без выбора меняют все; «Скрыть» убирает выбранное из игры; «Добавить…» — L3 / R3 и скрытые; «Имя…» — своя подпись"
                           : zh(split ? "Drag a button (every button on its own)" : "Drag a button (its group moves as one)") + zh("; a second finger resizes it; − / + with none chosen resize all; Hide takes the chosen out of the game; Add… brings L3 / R3 and hidden ones; Name… sets a label");
        float ts = H * 0.032f; text.setTextSize(ts); float tw = text.measureText(hint); if (tw > W * 0.96f) { ts *= W * 0.96f / tw; text.setTextSize(ts); }
        text.setColor(0xffffffff); text.setAlpha(220);
        c.drawText(hint, W / 2f, edButton(0).bottom + H * 0.06f, text);
    }
}
