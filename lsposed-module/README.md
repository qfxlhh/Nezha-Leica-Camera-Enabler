# Leica Frame Patcher (LSPOSED)

Companion LSPOSED/Xposed module for the Nezha Leica Camera Enabler Magisk module.
The Magisk module sets the Leica system props; this module patches the app behaviour
that props alone cannot reach.

Original author: mexusbg. Current maintainer: qfxlhh.

## What it fixes

1. **Leica frames rejected after capture** — mediaeditor `2.10.43.3.4` / `2.10.43.1.4` /
   `2.10.43.0.6` rejects camera-produced Leica templates because required photo fields fail
   the common requirement check used by the gallery watermark template validation.
   Nezha photos are classified as non-Leica, producing *"unrecognized shooting
   parameters"* when the same frame was available in Camera. The error result is replaced
   with the existing success singleton so all Leica entry points agree.
   Validation and name replacement are limited to photos carrying Xiaomi 17 Ultra
   (`17 Ultra`/`nezha`) camera Make/Model metadata and `DateTimeOriginal`. Screenshots,
   imported images, and photos from other device models keep the stock behavior and name.
   The watermark config's 2000 ms network-time request is also replaced with the
   device clock; other network-time callers remain unchanged. This reduces online
   watermark loading time while retaining cached cloud config and resource download.

   The gallery targets are **not looked up by obfuscated name**: Xiaomi renames the whole
   app on every gallery update, so the module locates the three hooks from their structure
   with DexKit (see *If a HyperOS update breaks it* below). Known class names are only a
   fast path.

2. **Leica camera-island ring settings** — the Leica/Leitz variant has a control
   ring on the camera island; nezha does not, but the Leica props make its settings
   appear. Removed in two places (the Photography-Kit "Camera Grip" is a *separate*
   feature and is deliberately left working):
   - *In-camera* (`com.android.camera`): under the Leica theme (LCC),
     `MiThemeOperationCommonLC.supportHandleRing()` hard-returns `true`;
     `CameraCommonPreferenceFragment.addCurrentPreferences` (~line 240) gates the
     whole "Camera ring" block on it, as do the on-screen guide and gesture handler.
     Forced to `false`. Real (non-obfuscated) MiuiCamera name — stable.
   - *System Settings* (`com.android.settings`): a separate "Camera ring" header
     (`R.id.camera_mr_settings`, launching
     `com.miui.securitycore/…GestureShortcutCameraMrActivity`) is shown when
     `SettingsFeatures.SUPPORT_CAMERA_MR_FUNCTION` is true, which is set once from
     `miui.hardware.input.InputFeature.supportCameraMRFunction()`. The hook forces
     that method to `false` in the Settings process (before `SettingsFeatures`'
     static init runs), so `MiuiSettings` drops the header. Real framework name —
     stable. Does **not** touch `com.android.settings.cameragrip` (the Photography Kit).

3. **Watermark device name** — shows **"XIAOMI 17 Ultra by Leica"** (brand "XIAOMI"
   in the logo font, from the frame's own brand line) in both apps, replacing the
   stock "Leitzphone Powered by Xiaomi":
   - *Gallery* (`com.miui.mediaeditor`): the model line is produced by
     `o80.h.o(...)` in mediaeditor `2.10.43.0.6` and is forced to `WATERMARK_DEV`.
     Obfuscated names are version-specific — see the re-mapping note below.
   - *Camera* (`com.android.camera`): the live-shot watermark text comes from a family
     of provider classes (subclasses of `C15705`) whose `mo26211d()` returns a
     `SparseArray<String[]>` = `[manufacturer, device]`. Both the class and method
     names are **non-ASCII obfuscated and shift every build**, so they're located at
     runtime with **DexKit** (shape: `SparseArray`-returning, zero-arg, with the
     `SparseArray<String[]>` signature annotation) — exactly as HyperCeiler's
     `camera/CustomWatermark` does. The device slot is set to `WATERMARK_DEV`
     (`"17 Ultra by Leica"`); the frame prepends its own "XIAOMI" brand line.

   To change the text, edit `WATERMARK_DEV` in `HookEntry.java`
   and rebuild.

4. **Stock camera + 徕卡一瞬 only** — the Leica system props are still present (the
   gallery/watermark side needs them), but inside the camera process the module now
   reports the LCC theme as off (`Te.b.V()` → `false`). That restores the stock Xiaomi
   camera UI and the original filter panel (原图/正片/负片/鲜艳), and leaves other
   camera behaviour unchanged. To keep the Leica "徕卡一瞬" (Leica Essential) mode in that
   stock UI, the module forces `LegendaryEnter.support()` to `true` and overrides the
   stock mode-title resource (`a7.l.L0()`) to the Leica string (`module_name_legendary`),
   so the mode reads "徕卡一瞬" instead of the stock "传奇一瞬". The mode's own camera
   simulations (LEICA M9 etc.) are unchanged. Camera class names in this paragraph are
   from MiuiCamera `6.7.000500.0`; the mode entry class and `LegendaryEnter.support()`
   are the stable public names, while `Te.b.V` / `a7.l.L0` are version-specific.

   The control-ring hooks (in-camera `supportHandleRing` and Settings
   `supportCameraMRFunction`) are untouched.

## Build

Open `lsposed-module/` in Android Studio, or from a shell (the Gradle wrapper is
committed):

```sh
cd lsposed-module
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk` (debug-signed → installable).

This is a **modern Xposed module** (libxposed API 100+): it extends `XposedModule`,
hooks via the `hook(method).intercept(chain -> …)` interceptor API, and is configured
by `app/src/main/resources/META-INF/xposed/{module.prop,java_init.list,scope.list}`
(not the legacy manifest meta-data). **Requires an LSPOSED that supports API 100+.**

Dependencies: the API is `compileOnly 'io.github.libxposed:api:102.0.0'` (Maven
Central, provided by LSPOSED at runtime — not bundled); **DexKit**
(`org.luckypray:dexkit`) *is* bundled (native lib, ~4 MB APK) and powers the camera
watermark hook. libxposed provides no `XposedHelpers`, so reflection is done by hand.

## Install

1. Install the APK.
2. In the LSPOSED manager: enable the module, tick scope **Gallery editor**
   (`com.miui.mediaeditor`), **Camera** (`com.android.camera`), and **Settings**
   (`com.android.settings`). (Recommended scope is declared in `scope.list`.)
3. **Force-stop** all three (or reboot) so the hooks load. Check the LSPosed log
   for `gallery requirement hook active`, `gallery watermark name override active`,
   and `watermark network-time hook active`.
4. Verify: a Leica frame selected in Camera remains editable after reopening the
   photo in Gallery; the "Camera ring" entry is gone from both the camera settings and system Settings;
   the watermark reads "XIAOMI 17 Ultra by Leica" (camera + gallery); and the camera
   shows the stock Xiaomi filter panel plus a "徕卡一瞬" mode tab.

## If a HyperOS update breaks it

A gallery update re-obfuscates the whole mediaeditor package (every class moves and is
renamed), so name-based hooks break on every release. This module therefore resolves the
three gallery targets **from the dex itself** with DexKit, falling back to it whenever a
known name no longer matches:

- **Requirement check** — a static method whose return type is an abstract class with
  exactly two variants: a success singleton (static self-typed field) and an int-coded
  error (constructor taking an `int`). One of its parameters is the EXIF reader
  (an app class exposing `String get(String)`). The success/error classes are read from the
  return type, so the result shape needs no mapping.
- **Device-name builder** — among the `static String (EXIF, WatermarkGroup, boolean)`
  helpers, the right one is identified by behaviour: it upper-cases the composed name and
  then switches on the resulting `hashCode` to translate brand names. Date/lens/parameter
  helpers share the signature but do not have that fingerprint.
- **Network-time helper** — the static `long (long)` method that builds an HTTP `HEAD`
  request.

Known class names (`WM_VERIFY_CLASSES`, `WM_NAME_CLASSES`, `NETWORK_TIME_CLASSES`) remain as
a fast path for the builds listed below; they save the DexKit scan but are not required:

| mediaeditor | requirement check | watermark name | network time |
|-------------|-------------------|----------------|--------------|
| 2.10.43.3.4 (versionCode 210994334) | `y60.e1.a(Watermark, String, ExifReader, WatermarkGroup)` → `g70.a` | `q80.i.o(ExifReader, WatermarkGroup, boolean)` | `ca0.a.a(long)` |
| 2.10.43.1.4 (versionCode 210994314) | `x60.c1.a(...)` → `f70.a` | `p80.i.o(...)` | `ba0.a.a(long)` |
| 2.10.43.0.6 (versionCode 210430006) | `w60.x0.a(...)` → `e70.a` | `o80.h.o(...)` | `aa0.a.a(long)` |

A re-obfuscated build needs no source change as long as the logic keeps the same shape;
only an actual logic change (new parameters, new verification stage, different result
model) requires updating the discovery rules. Stable log markers at runtime:

- `gallery requirement hook active on …` (plus `result=` / `success=`)
- `gallery watermark name override active via …`
- `watermark network-time hook active on …`

If one disappears from logcat after an update, that lookup missed and the corresponding
class name needs refreshing.
