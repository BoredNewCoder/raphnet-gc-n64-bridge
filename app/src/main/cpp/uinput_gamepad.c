// Real Linux uinput virtual gamepad backend for RaphnetInjectorService.
// Runs inside the Shizuku shell-UID process (/dev/uinput is only writable there, not from
// the main app's UID — same constraint discovered and documented in the sibling
// 8bitdo-xbox-bridge project).
//
// Button/axis codes verified against the real kernel uapi header
// (torvalds/linux include/uapi/linux/input-event-codes.h), not assumed.
//
// The whole point of this app: raphnet's GC/N64-to-USB adapter reports D-Pad Left as raw
// BTN_MODE, which Android intercepts system-wide before any app (RetroArch included) ever
// sees it — same class of reservation as an Xbox controller's Guide button. Reading the
// adapter's raw USB HID reports directly (bypassing Android's InputManager entirely, see
// RaphnetBridgeService.kt) and re-emitting through THIS device instead lets us choose a
// different, non-reserved code for that one bit. Every other bit is re-emitted under the
// exact same code the adapter's own kernel hid-generic driver already used (confirmed via
// live evdev capture earlier this session), so existing RetroArch binds for every other
// button/axis keep working unchanged — only the previously-unbindable D-Pad Left needs a
// fresh bind, onto BTN_0 (0x100, aka BTN_MISC).
//
// Real substitute-code history: BTN_TRIGGER_HAPPY1 (0x2c0) was tried first — a real Linux
// code meant for exactly this "extra button, no standard meaning" case — but live-tested
// and confirmed dead: pulled this Shield's actual /system/usr/keylayout/Generic.kl and it
// has NO entry at all for 0x2c0/704, so Android never turns the raw EV_KEY press into a
// KeyEvent (unmapped keys aren't delivered), meaning RetroArch's bind-capture screen never
// saw it even though `getevent` on our own device showed it firing correctly. BTN_0
// (0x100/256 decimal) IS mapped in that same real file ("key 256 BUTTON_1"), confirmed by
// reading it directly rather than assumed.

#include <jni.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <string.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <linux/uinput.h>
#include <linux/input.h>
#include <android/log.h>

#define LOG_TAG "RaphnetUinput"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static void write_event(int fd, unsigned short type, unsigned short code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;
    if (write(fd, &ev, sizeof(ev)) < 0) {
        LOGE("write_event(type=%u code=%u) failed: %s", type, code, strerror(errno));
    }
}

// Second layout, used while Moonlight is streaming: the pad looks like an ordinary Xbox-style controller, so
// Sunshine's virtual Xbox 360 pad on the PC gets sensible buttons. The device name picks the layout at creation.
// N64 follows the user's own "8BitDo" profile in RMG: B = X, C buttons = right stick, Z = left bumper,
// L and R = triggers. GameCube: same letters, Z = right bumper, analog L/R = triggers, the L/R click = left
// bumper / left stick click.
static int moonlight = 0;
static int moonlight_n64 = 0;

struct key_map { int bit; int code; };
static const struct key_map moon_n64[] = {
    {0, BTN_SOUTH}, {1, BTN_NORTH /* 307 = Android X */}, {2, BTN_TL}, {3, BTN_START},
};
static const struct key_map moon_gc[] = {
    {0, BTN_SOUTH}, {1, BTN_EAST}, {7, BTN_NORTH /* X */}, {8, BTN_WEST /* 308 = Android Y */},
    {2, BTN_TR}, {3, BTN_START}, {4, BTN_TL}, {5, BTN_THUMBL},
};

static void setup_axis(struct uinput_user_dev *dev, int fd, int axis, int min, int max) {
    ioctl(fd, UI_SET_ABSBIT, axis);
    dev->absmin[axis] = min;
    dev->absmax[axis] = max;
}

static void send_moonlight(int fd, int bits, int x, int y, int cx, int cy, int lt, int rt) {
    const struct key_map *map = moonlight_n64 ? moon_n64 : moon_gc;
    size_t count = moonlight_n64 ? sizeof(moon_n64) / sizeof(moon_n64[0]) : sizeof(moon_gc) / sizeof(moon_gc[0]);
    if ((bits & 0x3c) != 0x3c) { // 0x3c = Z, Start, L, R: the leave combo below owns the buttons then
        for (size_t i = 0; i < count; i++) {
            write_event(fd, EV_KEY, map[i].code, (bits >> map[i].bit) & 1);
        }
        if (moonlight_n64) write_event(fd, EV_KEY, BTN_TR, 0);
    }
#define BIT(n) ((bits >> (n)) & 1)
    int rx, ry;
    if (moonlight_n64) {
        rx = (BIT(9) - BIT(8)) * 16000; // C-Right / C-Left
        ry = (BIT(7) - BIT(6)) * 16000; // C-Down / C-Up
        lt = BIT(4) ? 16000 : 0;        // L
        rt = BIT(5) ? 16000 : 0;        // R
    } else {
        rx = cx;
        ry = -cy; // same extra flip the GameCube main stick needs
    }
    // Leave-the-stream combo: L + R + Z + Start (N64 and GameCube). These pads have no Select, so they cannot
    // make Moonlight's own quit combo (Start+Select+LB+RB); send that for them. Moonlight disconnects on release.
    // The order matters: Start goes down last, so Moonlight never sees Start+Select alone (its Guide shortcut).
    int leave = BIT(2) && BIT(3) && BIT(4) && BIT(5);
    if (leave) {
        write_event(fd, EV_KEY, BTN_THUMBL, 0);
        write_event(fd, EV_KEY, BTN_START, 0);
        write_event(fd, EV_KEY, BTN_TL, 1);
        write_event(fd, EV_KEY, BTN_TR, 1);
    }
    write_event(fd, EV_KEY, BTN_SELECT, leave);
    if (leave) write_event(fd, EV_KEY, BTN_START, 1);
    write_event(fd, EV_ABS, ABS_HAT0X, leave ? 0 : BIT(13) - BIT(12));
    write_event(fd, EV_ABS, ABS_HAT0Y, leave ? 0 : BIT(11) - BIT(10));
#undef BIT
    write_event(fd, EV_ABS, ABS_X, x);
    write_event(fd, EV_ABS, ABS_Y, y);
    write_event(fd, EV_ABS, ABS_Z, rx);
    write_event(fd, EV_ABS, ABS_RZ, ry);
    write_event(fd, EV_ABS, ABS_BRAKE, lt);
    write_event(fd, EV_ABS, ABS_GAS, rt);
    write_event(fd, EV_SYN, SYN_REPORT, 0);
}

JNIEXPORT jint JNICALL
Java_com_vanzetta_raphnetbridge_GamepadInjectorService_nativeOpenUinput(JNIEnv *env, jobject thiz, jstring jname) {
    (void) thiz;
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);

    int fd = open("/dev/uinput", O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        LOGE("open /dev/uinput failed: %s", strerror(errno));
        (*env)->ReleaseStringUTFChars(env, jname, name);
        return -1;
    }

    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    ioctl(fd, UI_SET_EVBIT, EV_SYN);
    // Rumble: real request from raphnet's own vendor command RQ_RNT_SET_VIBRATION (0x07) --
    // whether that command actually reaches the adapter is unverified (this adapter's generic
    // command channel was found unresponsive to reads in earlier testing; SET_VIBRATION is a
    // fire-and-forget write, untested), this just wires the Android side so it CAN be tried.
    // Rumble is switched off (1.2, 2026-12-24): the Shield's input system froze while this device was being
    // removed with force feedback enabled. Cause not proven; this removes one suspect. To bring rumble back,
    // restore EV_FF / FF_RUMBLE, ff_effects_max = 1 and the raphnet-ff thread.

    // Bit0..15 of the raphnet report, in order, re-emitted under the SAME evdev codes the
    // adapter's own kernel driver already used (real, live-captured this session) — except
    // bit12 (D-Pad Left), the one actually broken. See file header.
    moonlight = strstr(name, "Moonlight") != NULL;
    moonlight_n64 = strstr(name, "N64") != NULL;

    static const int buttons[] = {
        BTN_SOUTH,              // bit0  A
        BTN_EAST,               // bit1  B
        BTN_C,                  // bit2  Z trigger (N64) / Z (GC)
        BTN_NORTH,              // bit3  Start
        BTN_WEST,               // bit4  L
        BTN_Z,                  // bit5  R
        BTN_TL,                 // bit6  C-Up (N64 only)
        BTN_TR,                 // bit7  C-Down (N64) / X (GC)
        BTN_TL2,                // bit8  C-Left (N64) / Y (GC)
        BTN_TR2,                // bit9  C-Right (N64 only)
        BTN_SELECT,             // bit10 D-Pad Up
        BTN_START,              // bit11 D-Pad Down
        BTN_0,                  // bit12 D-Pad Left — THE FIX (was BTN_MODE, system-reserved)
        BTN_THUMBL,             // bit13 D-Pad Right
        BTN_THUMBR,             // bit14 unused (always 0 on real hardware)
    };
    if (moonlight) {
        const struct key_map *map = moonlight_n64 ? moon_n64 : moon_gc;
        size_t count = moonlight_n64 ? sizeof(moon_n64) / sizeof(moon_n64[0]) : sizeof(moon_gc) / sizeof(moon_gc[0]);
        for (size_t i = 0; i < count; i++) ioctl(fd, UI_SET_KEYBIT, map[i].code);
        // for the leave-the-stream combo (see send_moonlight)
        ioctl(fd, UI_SET_KEYBIT, BTN_SELECT);
        ioctl(fd, UI_SET_KEYBIT, BTN_TL);
        ioctl(fd, UI_SET_KEYBIT, BTN_TR);
    } else {
        for (size_t i = 0; i < sizeof(buttons) / sizeof(buttons[0]); i++) {
            ioctl(fd, UI_SET_KEYBIT, buttons[i]);
        }
    }

    static const int absAxes[] = { ABS_X, ABS_Y, ABS_Z, ABS_RZ, ABS_BRAKE, ABS_GAS, ABS_HAT0X, ABS_HAT0Y };
    for (size_t i = 0; !moonlight && i < sizeof(absAxes) / sizeof(absAxes[0]); i++) {
        ioctl(fd, UI_SET_ABSBIT, absAxes[i]);
    }

    struct uinput_user_dev dev;
    memset(&dev, 0, sizeof(dev));
    strncpy(dev.name, name, UINPUT_MAX_NAME_SIZE - 1);
    dev.id.bustype = BUS_USB;
    dev.id.vendor = 0x289b;   // real raphnet vendor ID (10395 decimal), confirmed via dumpsys usb
    dev.id.product = 0x0060;  // real raphnet GC/N64-to-USB v3.6 product ID (96 decimal)
    dev.id.version = 1;

    // Main stick + C-stick: firmware centers both at 16000 with a ±16000 real range
    // (confirmed from raphnet's own usbpad.c: "xval += 16000" after a -16000..+16000 scale)
    // — Java side pre-subtracts the 16000 offset before calling nativeSendReport, so the
    // range declared here is the already-centered -16000..16000 real value.
    dev.absmin[ABS_X] = -16000; dev.absmax[ABS_X] = 16000;
    dev.absmin[ABS_Y] = -16000; dev.absmax[ABS_Y] = 16000;
    // C-stick on Z/RZ: Android and RetroArch read that pair as the right stick (2026-12-24).
    dev.absmin[ABS_Z] = -16000; dev.absmax[ABS_Z] = 16000;
    dev.absmin[ABS_RZ] = -16000; dev.absmax[ABS_RZ] = 16000;
    // Triggers: firmware baseline is also 16000, deflecting positive only in the default
    // (non-FULL_SLIDERS) mode — Java side pre-subtracts 16000 the same way.
    dev.absmin[ABS_BRAKE] = 0; dev.absmax[ABS_BRAKE] = 16000;
    dev.absmin[ABS_GAS] = 0; dev.absmax[ABS_GAS] = 16000;
    // D-Pad as a hat/POV axis, -1/0/1 per axis — the conventional representation nearly
    // every emulator's Android controller backend (Dolphin included) binds D-Pad to by
    // default, distinct from the discrete BTN_SELECT/BTN_0/etc bits above. Those discrete
    // bits are real, live-confirmed to fire correctly (getevent) and translate to real
    // Android keycodes (Generic.kl), but Dolphin's own Android input listener doesn't
    // treat BUTTON_SELECT/BUTTON_1 as bindable GameCube buttons the way RetroArch's does —
    // added this axis pair as a second, parallel path rather than replacing the bits, so
    // nothing already working (Down/Right via BTN_START/BTN_THUMBL) regresses.
    dev.absmin[ABS_HAT0X] = -1; dev.absmax[ABS_HAT0X] = 1;
    dev.absmin[ABS_HAT0Y] = -1; dev.absmax[ABS_HAT0Y] = 1;
    if (moonlight) {
        memset(dev.absmin, 0, sizeof(dev.absmin));
        memset(dev.absmax, 0, sizeof(dev.absmax));
        setup_axis(&dev, fd, ABS_X, -16000, 16000);
        setup_axis(&dev, fd, ABS_Y, -16000, 16000);
        setup_axis(&dev, fd, ABS_Z, -16000, 16000);  // right stick X
        setup_axis(&dev, fd, ABS_RZ, -16000, 16000); // right stick Y
        setup_axis(&dev, fd, ABS_BRAKE, 0, 16000);   // left trigger
        setup_axis(&dev, fd, ABS_GAS, 0, 16000);     // right trigger
        setup_axis(&dev, fd, ABS_HAT0X, -1, 1);
        setup_axis(&dev, fd, ABS_HAT0Y, -1, 1);
    }
    dev.ff_effects_max = 0; // one rumble effect slot, all we need for on/off vibration

    if (write(fd, &dev, sizeof(dev)) < 0) {
        LOGE("write uinput_user_dev failed: %s", strerror(errno));
        close(fd);
        (*env)->ReleaseStringUTFChars(env, jname, name);
        return -1;
    }

    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        LOGE("UI_DEV_CREATE failed: %s", strerror(errno));
        close(fd);
        (*env)->ReleaseStringUTFChars(env, jname, name);
        return -1;
    }

    (*env)->ReleaseStringUTFChars(env, jname, name);
    LOGI("uinput gamepad created, fd=%d", fd);
    return fd;
}

JNIEXPORT void JNICALL
Java_com_vanzetta_raphnetbridge_GamepadInjectorService_nativeCloseUinput(JNIEnv *env, jobject thiz, jint fd) {
    (void) env; (void) thiz;
    if (fd >= 0) {
        ioctl(fd, UI_DEV_DESTROY);
        close(fd);
    }
}

// buttons: bit N corresponds to the Nth entry in the `buttons[]` table above (bit15/the
// report's 16th button is never emitted — real hardware never sets it).
JNIEXPORT void JNICALL
Java_com_vanzetta_raphnetbridge_GamepadInjectorService_nativeSendReport(
        JNIEnv *env, jobject thiz, jint fd,
        jint buttonBits, jint x, jint y, jint cx, jint cy, jint lt, jint rt) {
    (void) env; (void) thiz;
    if (fd < 0) return;

    if (moonlight) {
        send_moonlight(fd, buttonBits, x, y, cx, cy, lt, rt);
        return;
    }

    static const int buttonCodes[] = {
        BTN_SOUTH, BTN_EAST, BTN_C, BTN_NORTH, BTN_WEST, BTN_Z,
        BTN_TL, BTN_TR, BTN_TL2, BTN_TR2, BTN_SELECT, BTN_START,
        BTN_0, BTN_THUMBL, BTN_THUMBR,
    };
    // Skip bits 10-13 (D-Pad Up/Down/Left/Right) here — real, live-confirmed 2026-08-17:
    // Dolphin's Android controller-config auto-detect captures WHATEVER changes in the same
    // input batch, so emitting both the discrete button AND the hat axis below for the same
    // D-pad press made every binding come out as a two-input "Button & Axis" chord instead of
    // a clean single input. The discrete codes for these 4 bits (BTN_SELECT/BTN_START/BTN_0/
    // BTN_THUMBL) stay registered as valid keybits at device-creation time above (harmless,
    // unused) — only emission here is suppressed, so the hat axis is the sole live signal.
    for (size_t i = 0; i < sizeof(buttonCodes) / sizeof(buttonCodes[0]); i++) {
        if (i >= 10 && i <= 13) continue;
        write_event(fd, EV_KEY, buttonCodes[i], (buttonBits & (1 << i)) ? 1 : 0);
    }

    // D-Pad hat axis, derived from the same raw bits 10-13 already unpacked above (bit10 Up,
    // bit11 Down, bit12 Left, bit13 Right — see the buttons[] table comment in
    // nativeOpenUinput). Standard Linux joystick hat convention: negative HAT0Y is up,
    // negative HAT0X is left.
    int hatY = (buttonBits & (1 << 10)) ? -1 : (buttonBits & (1 << 11)) ? 1 : 0;
    int hatX = (buttonBits & (1 << 12)) ? -1 : (buttonBits & (1 << 13)) ? 1 : 0;
    write_event(fd, EV_ABS, ABS_HAT0X, hatX);
    write_event(fd, EV_ABS, ABS_HAT0Y, hatY);

    write_event(fd, EV_ABS, ABS_X, x);
    write_event(fd, EV_ABS, ABS_Y, y);
    write_event(fd, EV_ABS, ABS_Z, cx);
    write_event(fd, EV_ABS, ABS_RZ, -cy); // same extra flip as the Moonlight layout
    write_event(fd, EV_ABS, ABS_BRAKE, lt);
    write_event(fd, EV_ABS, ABS_GAS, rt);

    write_event(fd, EV_SYN, SYN_REPORT, 0);
}

// Blocks up to timeoutMs for one force-feedback event on the uinput fd. Android's vibrator
// subsystem (the real FF client, not Dolphin/RetroArch directly) uploads an effect once, then
// plays/stops it by id -- upload/erase are handled right here (always accepted, we only have
// one effect slot, see ff_effects_max above), so the caller only ever sees the actual
// play(1)/stop(0) signal. Returns: 1=play, 0=stop, -2=timeout/no event/handled internally
// (just call again), -1=fd invalid.
JNIEXPORT jint JNICALL
Java_com_vanzetta_raphnetbridge_GamepadInjectorService_nativePollFFEvent(
        JNIEnv *env, jobject thiz, jint fd, jint timeoutMs) {
    (void) env; (void) thiz;
    if (fd < 0) return -1;

    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    if (poll(&pfd, 1, timeoutMs) <= 0) return -2;

    struct input_event ev;
    if (read(fd, &ev, sizeof(ev)) != (ssize_t) sizeof(ev)) return -2;

    if (ev.type == EV_UINPUT) {
        if (ev.code == UI_FF_UPLOAD) {
            struct uinput_ff_upload upload;
            memset(&upload, 0, sizeof(upload));
            upload.request_id = ev.value;
            ioctl(fd, UI_BEGIN_FF_UPLOAD, &upload);
            upload.retval = 0;
            ioctl(fd, UI_END_FF_UPLOAD, &upload);
            LOGI("FF effect uploaded (request_id=%d)", upload.request_id);
        } else if (ev.code == UI_FF_ERASE) {
            struct uinput_ff_erase erase;
            memset(&erase, 0, sizeof(erase));
            erase.request_id = ev.value;
            ioctl(fd, UI_BEGIN_FF_ERASE, &erase);
            erase.retval = 0;
            ioctl(fd, UI_END_FF_ERASE, &erase);
        }
        return -2;
    }

    if (ev.type == EV_FF) {
        return ev.value != 0 ? 1 : 0;
    }

    return -2;
}
