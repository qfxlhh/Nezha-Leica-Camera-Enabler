package io.github.mexusbg.leicaframes;

import android.util.Log;
import android.util.SparseArray;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.AnnotationMatcher;
import org.luckypray.dexkit.query.matchers.AnnotationsMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassDataList;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

/**
 * Modern (libxposed API 100+) Xposed module for the Xiaomi 17 Ultra (nezha) Leica tweaks.
 *
 * <ul>
 *   <li><b>Frames</b> — keeps camera-produced Leica frames eligible for editing in
 *       the gallery, even though nezha photos classify as xiaomi_series.</li>
 *   <li><b>Ring</b> — hides the Leica camera-island "Camera ring" settings (in the camera
 *       and in system Settings); the Photography-Kit "Camera Grip" is left working.</li>
 *   <li><b>Watermark</b> — renames the device name to "XIAOMI 17 Ultra by Leica" in the
 *       camera and the gallery editor.</li>
 * </ul>
 *
 * <p>Gallery hooks are resolved by <b>structure</b> (method shape + result-type shape) with
 * DexKit, not by the obfuscated class names that Xiaomi reshuffles on every gallery update.
 * Known names are kept only as a fast path; when they no longer match, discovery installs
 * the same hooks from the dex itself.
 *
 * <p>Hooks use the interceptor-chain API: {@code hook(method).intercept(chain -> result)}.
 * Returning a value without calling {@code chain.proceed()} replaces the result and skips
 * the original. libxposed provides no XposedHelpers, so reflection is done by hand below.
 */
public class HookEntry extends XposedModule {

    static final String TAG = "LeicaFramePatcher";

    private static final String PKG_MEDIAEDITOR = "com.miui.mediaeditor";
    private static final String PKG_CAMERA = "com.android.camera";
    private static final String PKG_SETTINGS = "com.android.settings";

    // MiuiCamera Leica-theme (LCC) operation. Real (non-obfuscated) name.
    private static final String CLS_THEME_LC =
            "com.android.camera2.compat.theme.custom.lc.MiThemeOperationCommonLC";
    // System Settings "Camera ring" (camera_mr) gate. Real framework name.
    private static final String CLS_INPUT_FEATURE = "miui.hardware.input.InputFeature";

    // Fast-path hints for known mediaeditor builds, newest first. These are only an
    // accelerator: when a gallery update reshuffles the obfuscated names, the DexKit
    // discovery below locates the same targets from their shape, so no source change is
    // needed for a re-obfuscated build.
    //   2.10.43.3.4 (versionCode 210994334) -> y60.e1 / q80.i / ca0.a
    //   2.10.43.1.4 (versionCode 210994314) -> x60.c1 / p80.i / ba0.a
    //   2.10.43.0.6 (versionCode 210430006) -> w60.x0 / o80.h / aa0.a
    private static final String[] WM_VERIFY_CLASSES = {"y60.e1", "x60.c1", "w60.x0"};
    private static final String[] WM_NAME_CLASSES = {"q80.i", "p80.i", "o80.h"};
    private static final String[] NETWORK_TIME_CLASSES = {"ca0.a", "ba0.a", "aa0.a"};

    // Watermark device name. The frame renders a brand line ("XIAOMI", logo font) ahead
    // of the device text, so the device slot omits the leading "Xiaomi".
    private static final String WATERMARK_MFR = "";
    private static final String WATERMARK_DEV = "17 Ultra by Leica";

    /** Methods already intercepted in this process, so the fast path and DexKit never stack. */
    private final Set<String> hookedMethods =
            Collections.synchronizedSet(new HashSet<String>());

    private volatile boolean wmRequirementsHooked;
    private volatile boolean wmNameHooked;
    private volatile boolean wmNetworkHooked;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "loaded in " + param.getProcessName());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        ClassLoader cl = param.getDefaultClassLoader();
        if (cl == null) return;
        String apk = param.getApplicationInfo() != null ? param.getApplicationInfo().sourceDir : null;

        if (PKG_MEDIAEDITOR.equals(pkg)) {
            safe("gallery watermark-requirements", () -> hookGalleryWatermarkRequirements(cl));
            safe("gallery watermark-name", () -> hookGalleryWatermarkName(cl));
            safe("watermark network-time", () -> hookWatermarkNetworkTime(cl));
            if (apk != null && !(wmRequirementsHooked && wmNameHooked && wmNetworkHooked)) {
                final String apkPath = apk;
                safe("gallery structure discovery", () -> discoverGalleryHooks(cl, apkPath));
            }
        } else if (PKG_CAMERA.equals(pkg)) {
            safe("ring", () -> hookHideHandleRing(cl));
            safe("camera stock theme", () -> hookCameraStockTheme(cl));
            safe("camera legendary mode", () -> hookLegendaryMode(cl));
            if (apk != null) {
                final String apkPath = apk;
                safe("camera watermark-name", () -> hookCameraWatermarkName(cl, apkPath));
            }
        } else if (PKG_SETTINGS.equals(pkg)) {
            safe("camera-ring entry", () -> hookHideCameraRingEntry(cl));
        }
    }

    private interface HookInstall {
        void run() throws Throwable;
    }

    private void safe(String what, HookInstall install) {
        try {
            install.run();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "failed to install " + what + " hook: " + t);
        }
    }

    // ---------------------------------------------------------------- ring (camera) -----

    /**
     * Hide the in-camera control-ring UI by forcing {@code supportHandleRing()} to false.
     * One method gates the settings entry, the on-screen guide, and the gesture handler.
     */
    private void hookHideHandleRing(ClassLoader cl) {
        Class<?> theme = findClass(CLS_THEME_LC, cl);
        if (theme == null) {
            log(Log.WARN, TAG, CLS_THEME_LC + " not found — ring hook skipped.");
            return;
        }
        Method m = findMethod(theme, "supportHandleRing", 0);
        if (m == null) {
            log(Log.WARN, TAG, "supportHandleRing() not found — ring hook skipped.");
            return;
        }
        hook(m).intercept(chain -> Boolean.FALSE);
        log(Log.INFO, TAG, "camera control-ring UI hidden (supportHandleRing=false).");
    }

    // ---------------------------------------------------------------- stock camera -----

    /**
     * Keep the stock Xiaomi camera UI and filter set while the system still carries the
     * Leica theme props (needed by the gallery). {@code Te.b.V()} is the camera's LCC theme
     * gate; forcing it off in this process restores the original camera UI and filters.
     */
    private void hookCameraStockTheme(ClassLoader cl) {
        Class<?> feature = findClass("Te.b", cl);
        if (feature == null) {
            log(Log.WARN, TAG, "Te.b not found — stock camera theme hook skipped.");
            return;
        }
        Method v = findMethod(feature, "V", 0);
        if (v == null || v.getReturnType() != boolean.class
                || !Modifier.isStatic(v.getModifiers())) {
            log(Log.WARN, TAG, "Te.b.V() not found — stock camera theme hook skipped.");
            return;
        }
        hook(v).intercept(chain -> Boolean.FALSE);
        log(Log.INFO, TAG, "camera stock theme forced (Te.b.V=false).");
    }

    /**
     * Add only the Leica Essential ("徕卡一瞬") mode entry to the stock camera UI. The real
     * module class name is stable; the mode is hidden on stock builds because its
     * {@code support()} delegates to the LCC theme gate.
     */
    private void hookLegendaryMode(ClassLoader cl) {
        Class<?> enter = findClass(
                "com.android.camera.features.mode.legendary.LegendaryEnter", cl);
        if (enter == null) {
            log(Log.WARN, TAG, "LegendaryEnter not found — 徕卡一瞬 entry hook skipped.");
            return;
        }
        Method support = findMethod(enter, "support", 0);
        if (support == null || support.getReturnType() != boolean.class) {
            log(Log.WARN, TAG, "LegendaryEnter.support() not found — 徕卡一瞬 entry skipped.");
            return;
        }
        hook(support).intercept(chain -> Boolean.TRUE);
        log(Log.INFO, TAG, "徕卡一瞬 mode entry forced on (LegendaryEnter.support=true).");

        // On the stock theme the mode-config provider (a7.l, the non-LCC variant chosen by
        // a7.j when Te.b.V() is false) titles the mode "传奇一瞬". Keep the Leica title
        // "徕卡一瞬" by resolving the Leica string resource at runtime.
        Class<?> stockConfig = findClass("a7.l", cl);
        if (stockConfig != null) {
            Method title = findMethod(stockConfig, "L0", 0);
            if (title != null && title.getReturnType() == int.class) {
                hook(title).intercept(chain -> {
                    int id = leicaLegendaryTitle(cl);
                    return id != 0 ? id : chain.proceed();
                });
                log(Log.INFO, TAG, "徕卡一瞬 mode title override active (a7.l.L0).");
            }
        }
    }

    /**
     * Resolve the Leica mode title ({@code R.string.module_name_legendary}). The camera
     * resource names are obfuscated in the resource table, so read the R field from the
     * known R classes instead of looking the name up.
     */
    private int leicaLegendaryTitle(ClassLoader cl) {
        String[] rClasses = {
                "ci.e", "ap.d", "Eo.j", "f6.T", "jp.e", "Jp.b", "Kn.c", "Y5.i",
                "Om.b", "ro.f", "So.b", "Uq.t", "up.d", "Un.i"
        };
        for (String name : rClasses) {
            Class<?> r = findClass(name, cl);
            if (r == null) continue;
            try {
                Field f = r.getDeclaredField("module_name_legendary");
                f.setAccessible(true);
                int id = f.getInt(null);
                if (id != 0) return id;
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread", false, cl);
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app instanceof android.content.Context) {
                int id = ((android.content.Context) app).getResources()
                        .getIdentifier("module_name_legendary", "string", "com.android.camera");
                if (id != 0) return id;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // ------------------------------------------------------------- ring (settings) ------

    /**
     * Hide the system-Settings "Camera ring" (camera_mr) entry by forcing
     * {@code miui.hardware.input.InputFeature.supportCameraMRFunction()} to false.
     * Runs before SettingsFeatures' static init, so the header is dropped. Does not touch
     * the Photography-Kit "Camera Grip" (a separate feature).
     */
    private void hookHideCameraRingEntry(ClassLoader cl) {
        Class<?> inputFeature = findClass(CLS_INPUT_FEATURE, cl);
        if (inputFeature == null) {
            log(Log.WARN, TAG, CLS_INPUT_FEATURE + " not found — camera-ring entry hook skipped.");
            return;
        }
        Method m = findMethod(inputFeature, "supportCameraMRFunction", 0);
        if (m == null) {
            log(Log.WARN, TAG, "supportCameraMRFunction() not found — camera-ring entry hook skipped.");
            return;
        }
        hook(m).intercept(chain -> Boolean.FALSE);
        log(Log.INFO, TAG, "system-settings Camera ring entry hidden (supportCameraMRFunction=false).");
    }

    // ------------------------------------------------------- watermark name (gallery) ---

    /** Fast path: known mediaeditor class names (newest first). */
    private void hookGalleryWatermarkName(ClassLoader cl) {
        for (String candidate : WM_NAME_CLASSES) {
            Class<?> cls = findClass(candidate, cl);
            if (cls == null) continue;
            Method m = findStaticStringMethod(cls, "o", 3);
            if (m == null) m = findStaticStringWithExif(cls, 3);
            if (m != null) {
                installNameHook(cl, m, "name-hint " + candidate);
                return;
            }
        }
        log(Log.WARN, TAG, "gallery watermark-name fast path missed ("
                + Arrays.toString(WM_NAME_CLASSES) + ") — trying structure discovery.");
    }

    /**
     * Hook the watermark device-name builder. The method is {@code static String
     * build(EXIF, WatermarkGroup, boolean)}; its first parameter is the EXIF reader.
     */
    private void installNameHook(ClassLoader cl, Method nameMethod, String source) {
        if (nameMethod == null) return;
        Method getter = findStringGetter(nameMethod.getParameterTypes()[0]);
        if (getter == null) {
            log(Log.WARN, TAG, "gallery watermark-name EXIF getter not found — skipped.");
            return;
        }
        if (!markHooked(nameMethod)) {
            log(Log.INFO, TAG, "gallery watermark name already hooked (" + source + ").");
            return;
        }
        hook(nameMethod).intercept(chain ->
                isTargetCameraPhoto(chain.getArg(0), getter)
                        ? WATERMARK_DEV
                        : chain.proceed());
        wmNameHooked = true;
        log(Log.INFO, TAG, "gallery watermark name override active on " + nameMethod
                + " via " + source + " -> '" + WATERMARK_DEV + "'.");
    }

    // -------------------------------------------------------- watermark name (camera) ---

    /**
     * Camera watermark device name. A family of provider classes (subclasses of C15705)
     * return a {@code SparseArray<String[]>} = [manufacturer, device] from {@code mo26211d()}.
     * Class + method names are non-ASCII obfuscated, so they are located at runtime with
     * DexKit (SparseArray-returning, zero-arg, with the SparseArray&lt;String[]&gt; signature
     * annotation) and forced to {@link #WATERMARK_MFR} / {@link #WATERMARK_DEV}.
     */
    private void hookCameraWatermarkName(final ClassLoader cl, final String apkPath) {
        new Thread(() -> {
            try {
                System.loadLibrary("dexkit");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "could not load libdexkit — camera watermark skipped: " + t);
                return;
            }
            try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
                MethodDataList providers = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create()
                                .returnType(SparseArray.class)
                                .paramCount(0)
                                .annotations(AnnotationsMatcher.create()
                                        .add(AnnotationMatcher.create()
                                                .usingStrings("Ljava/lang/String;")))));
                int hooked = 0;
                for (MethodData md : providers) {
                    try {
                        Method m = md.getMethodInstance(cl);
                        hook(m).intercept(chain -> {
                            SparseArray<String[]> sa = new SparseArray<>(1);
                            sa.put(0, new String[]{WATERMARK_MFR, WATERMARK_DEV});
                            return sa;
                        });
                        hooked++;
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "failed to hook watermark provider " + md + ": " + t);
                    }
                }
                log(Log.INFO, TAG, "camera watermark providers hooked = " + hooked
                        + " ('" + WATERMARK_MFR + "' / '" + WATERMARK_DEV + "').");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "DexKit camera watermark search failed: " + t);
            }
        }, "LeicaFP-DexKit").start();
    }

    // ------------------------------------------------------------- frames (gallery) -----

    /** Fast path: known mediaeditor class names (newest first). */
    private void hookGalleryWatermarkRequirements(ClassLoader cl) {
        for (String candidate : WM_VERIFY_CLASSES) {
            Class<?> cls = findClass(candidate, cl);
            if (cls == null) continue;
            for (Method m : cls.getDeclaredMethods()) {
                if (isRequirementMethod(m)) {
                    installRequirementsHook(cl, m, "requirement-hint " + candidate);
                    return;
                }
            }
        }
        log(Log.WARN, TAG, "gallery requirement fast path missed ("
                + Arrays.toString(WM_VERIFY_CLASSES) + ") — trying structure discovery.");
    }

    /**
     * Structural test for the gallery requirement check: a static method whose non-primitive
     * return type owns exactly two result variants (one success singleton, one int-coded
     * error) and that receives the EXIF reader as one of its parameters.
     */
    private boolean isRequirementMethod(Method m) {
        if (!Modifier.isStatic(m.getModifiers())) return false;
        Class<?>[] p = m.getParameterTypes();
        if (p.length < 3 || p.length > 6) return false;
        Class<?> r = m.getReturnType();
        if (r.isPrimitive() || r.isArray()) return false;
        Class<?>[] variants = r.getDeclaredClasses();
        if (variants.length != 2) return false;
        if (findSuccessInstance(variants, r) == null) return false;
        boolean intCoded = false;
        for (Class<?> variant : variants) intCoded |= hasIntConstructor(variant);
        if (!intCoded) return false;
        return exifParamIndex(m) >= 0;
    }

    /**
     * The gallery requirement check ({@code static Result check(Watermark, String, EXIF,
     * WatermarkGroup)}) returns an error verdict when a required photo field is absent,
     * which surfaces as “未识别到拍摄参数，请更换图片后重试”. Keep the original evaluation,
     * then turn that verdict into its existing success singleton for photos the Xiaomi 17
     * Ultra camera produced, so the Leica frame renders despite empty fields.
     */
    private void installRequirementsHook(ClassLoader cl, Method requirements, String source) {
        if (requirements == null) return;
        if (!markHooked(requirements)) {
            log(Log.INFO, TAG, "gallery requirement already hooked (" + source + ").");
            return;
        }
        Class<?> resultType = requirements.getReturnType();
        Class<?>[] variants = resultType.getDeclaredClasses();
        Object success = findSuccessInstance(variants, resultType);
        Class<?> errorType = findErrorVariant(variants, success);
        int exifIndex = exifParamIndex(requirements);
        Method exifGetter = exifIndex >= 0
                ? findStringGetter(requirements.getParameterTypes()[exifIndex]) : null;
        if (success == null || errorType == null || exifGetter == null) {
            log(Log.WARN, TAG, "gallery requirement shape incomplete on " + requirements
                    + " (success=" + success + ", error=" + errorType
                    + ", exifIndex=" + exifIndex + ") — skipped.");
            return;
        }

        final Object successResult = success;
        final Class<?> errorClass = errorType;
        final int photoArg = exifIndex;
        requirements.setAccessible(true);
        hook(requirements).intercept(chain -> {
            Object original = chain.proceed();
            if (errorClass.isInstance(original)
                    && isTargetCameraPhoto(chain.getArg(photoArg), exifGetter)) {
                return successResult;
            }
            return original;
        });
        wmRequirementsHooked = true;
        log(Log.INFO, TAG, "gallery requirement hook active on " + requirements
                + " via " + source + " (result=" + resultType.getName()
                + ", photoArg=" + exifIndex + ", getter=" + exifGetter.getName()
                + ", success=" + success.getClass().getName() + ").");
    }

    /**
     * Only bypass the gallery/EXIF classification for photos carrying original
     * Xiaomi 17 Ultra camera metadata. Screenshots and imported images without a
     * camera capture timestamp keep the stock unsupported-photo error.
     */
    private boolean isTargetCameraPhoto(Object photo, Method getter) {
        String make = exif(photo, getter, "Make");
        String model = exif(photo, getter, "Model");
        String date = exif(photo, getter, "DateTimeOriginal");
        String product = exif(photo, getter, "XiaomiProduct");

        boolean xiaomi = containsIgnoreCase(make, "Xiaomi") || nonEmpty(product);
        boolean targetDevice = containsIgnoreCase(model, "17 Ultra")
                || containsIgnoreCase(model, "nezha")
                || containsIgnoreCase(product, "17 Ultra")
                || containsIgnoreCase(product, "nezha");
        return xiaomi && targetDevice && nonEmpty(date);
    }

    private String exif(Object photo, Method getter, String key) {
        if (photo == null) return null;
        try {
            Object value = getter.invoke(photo, key);
            return value instanceof String ? ((String) value).trim() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean containsIgnoreCase(String value, String expected) {
        return value != null
                && value.toLowerCase(java.util.Locale.ROOT)
                .contains(expected.toLowerCase(java.util.Locale.ROOT));
    }

    private boolean nonEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * Watermark config transformation asks Xiaomi for network time with a
     * 2000 ms timeout. Substitute the device clock only for that exact call;
     * other app features use 1500/5000 ms and remain unchanged.
     */
    private void hookWatermarkNetworkTime(ClassLoader cl) {
        for (String candidate : NETWORK_TIME_CLASSES) {
            Class<?> cls = findClass(candidate, cl);
            if (cls == null) continue;
            for (Method m : cls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if (m.getReturnType() != long.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 1 && p[0] == long.class && "a".equals(m.getName())) {
                    installNetworkTimeHook(m, "time-hint " + candidate);
                    return;
                }
            }
        }
        log(Log.WARN, TAG, "network-time fast path missed ("
                + Arrays.toString(NETWORK_TIME_CLASSES) + ") — trying structure discovery.");
    }

    private void installNetworkTimeHook(Method target, String source) {
        if (target == null) return;
        if (!markHooked(target)) {
            log(Log.INFO, TAG, "watermark network-time already hooked (" + source + ").");
            return;
        }
        target.setAccessible(true);
        hook(target).intercept(chain -> {
            Object arg = chain.getArg(0);
            if (arg instanceof Number && ((Number) arg).longValue() == 2000L) {
                return System.currentTimeMillis();
            }
            return chain.proceed();
        });
        wmNetworkHooked = true;
        log(Log.INFO, TAG, "watermark network-time hook active on " + target
                + " via " + source + " (2000 ms only).");
    }

    // ------------------------------------------------------- structure discovery ------

    /**
     * Fallback for re-obfuscated gallery builds: find the same three targets in the dex by
     * shape. Runs on its own thread because {@link DexKitBridge} parses the whole APK.
     */
    private void discoverGalleryHooks(final ClassLoader cl, final String apkPath) {
        new Thread(() -> {
            try {
                System.loadLibrary("dexkit");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "could not load libdexkit — gallery discovery skipped: " + t);
                return;
            }
            try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
                log(Log.INFO, TAG, "gallery structure discovery started on " + apkPath);

                Method requirements = null;
                if (!wmRequirementsHooked) {
                    requirements = discoverRequirementMethod(bridge, cl);
                    if (requirements != null) {
                        installRequirementsHook(cl, requirements, "dexkit-structure");
                    } else {
                        log(Log.WARN, TAG, "dexkit: no requirement method matched the shape.");
                    }
                }

                if (!wmNameHooked) {
                    Method name = discoverNameMethod(bridge, cl, requirements);
                    if (name != null) {
                        installNameHook(cl, name, "dexkit-structure");
                    } else {
                        log(Log.WARN, TAG, "dexkit: no watermark-name method matched the shape.");
                    }
                }

                if (!wmNetworkHooked) {
                    Method time = discoverNetworkTimeMethod(bridge, cl);
                    if (time != null) {
                        installNetworkTimeHook(time, "dexkit-structure");
                    } else {
                        log(Log.WARN, TAG, "dexkit: no network-time method matched the shape.");
                    }
                }

                log(Log.INFO, TAG, "gallery structure discovery done (requirements="
                        + wmRequirementsHooked + ", name=" + wmNameHooked
                        + ", time=" + wmNetworkHooked + ").");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "gallery structure discovery failed: " + t);
            }
        }, "LeicaFP-GalleryDexKit").start();
    }

    /**
     * Find the requirement check by result-type shape: the return type is an abstract class
     * with exactly two variants — a success singleton and an int-coded error — and one of the
     * parameters is the EXIF reader.
     */
    private Method discoverRequirementMethod(DexKitBridge bridge, ClassLoader cl) {
        for (int paramCount : new int[]{4, 5, 6, 3}) {
            MethodDataList methods;
            try {
                methods = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create().paramCount(paramCount)));
            } catch (Throwable t) {
                continue;
            }
            if (methods == null || methods.isEmpty()) continue;

            Map<String, List<MethodData>> byReturn = new LinkedHashMap<>();
            for (MethodData md : methods) {
                if (!Modifier.isStatic(md.getModifiers())) continue;
                String ret = md.getReturnTypeName();
                if (ret == null || ret.isEmpty() || ret.charAt(0) == '[') continue;
                List<MethodData> bucket = byReturn.get(ret);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    byReturn.put(ret, bucket);
                }
                bucket.add(md);
            }

            for (Map.Entry<String, List<MethodData>> entry : byReturn.entrySet()) {
                Class<?> result = findClass(entry.getKey(), cl);
                if (result == null) continue;
                Class<?>[] variants = result.getDeclaredClasses();
                if (variants.length != 2) continue;
                if (findSuccessInstance(variants, result) == null) continue;
                boolean intCoded = false;
                for (Class<?> variant : variants) intCoded |= hasIntConstructor(variant);
                if (!intCoded) continue;

                for (MethodData md : entry.getValue()) {
                    if (exifParamIndex(md, cl) < 0) continue;
                    try {
                        Method m = md.getMethodInstance(cl);
                        log(Log.INFO, TAG, "dexkit: requirement candidate " + m);
                        return m;
                    } catch (Throwable ignored) {
                        // not instantiable in this process; keep looking
                    }
                }
            }
        }
        return null;
    }

    /**
     * Find the device-name builder among methods with the same
     * {@code (EXIF, WatermarkGroup, boolean) -> String} signature. Several helpers share that
     * signature (date, lens, params, …), so the right one is identified by behaviour: it is
     * the only one that upper-cases the composed name and then switches on the resulting
     * {@code hashCode} to map brand names. That fingerprint survives class renaming.
     */
    private Method discoverNameMethod(DexKitBridge bridge, ClassLoader cl, Method requirements) {
        Class<?> exif = null;
        Class<?> group = null;
        if (requirements != null) {
            Class<?>[] params = requirements.getParameterTypes();
            int exifIndex = exifParamIndex(requirements);
            if (exifIndex >= 0) {
                exif = params[exifIndex];
                for (Class<?> c : params) {
                    if (c == exif || c == String.class || c == boolean.class || c.isPrimitive()) {
                        continue;
                    }
                    group = c;
                    break;
                }
            }
        }

        List<MethodData> candidates = new ArrayList<>();
        if (exif != null && group != null) {
            try {
                MethodDataList exact = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create()
                                .returnType(String.class)
                                .paramTypes(exif, group, boolean.class)));
                for (MethodData md : exact) candidates.add(md);
            } catch (Throwable ignored) {
                // fall through to the looser query
            }
        }
        if (candidates.isEmpty() && exif != null) {
            try {
                MethodDataList loose = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create()
                                .returnType(String.class)
                                .paramCount(3)));
                for (MethodData md : loose) {
                    if (!Modifier.isStatic(md.getModifiers())) continue;
                    List<String> types = md.getParamTypeNames();
                    if (types.isEmpty() || !exif.getName().equals(types.get(0))) continue;
                    candidates.add(md);
                }
            } catch (Throwable ignored) {
                // no candidate
            }
        }

        MethodData best = null;
        int bestScore = 0;
        for (MethodData md : candidates) {
            if (!Modifier.isStatic(md.getModifiers())) continue;
            int score = 0;
            for (MethodData inv : md.getInvokes()) {
                if (!"java.lang.String".equals(inv.getDeclaredClassName())) continue;
                String name = inv.getName();
                if ("toUpperCase".equals(name)) score += 2;
                if ("hashCode".equals(name)) score += 3;
            }
            if (score > bestScore) {
                bestScore = score;
                best = md;
            }
        }
        if (best == null || bestScore < 5) {
            log(Log.WARN, TAG, "dexkit: watermark-name builder not distinguishable (best="
                    + bestScore + "/5) — skipping to avoid wrong text.");
            return null;
        }
        try {
            return best.getMethodInstance(cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Find the 2000 ms network-time helper: a static {@code long a(long)} that builds an
     * HTTP HEAD request. The "HEAD" literal is stable across builds; the class name is not.
     */
    private Method discoverNetworkTimeMethod(DexKitBridge bridge, ClassLoader cl) {
        MethodDataList list;
        try {
            list = bridge.findMethod(FindMethod.create()
                    .matcher(MethodMatcher.create()
                            .returnType(long.class)
                            .paramTypes(long.class)
                            .usingStrings("HEAD")));
        } catch (Throwable t) {
            list = null;
        }
        Method m = firstStaticMethod(list, cl);
        if (m != null) return m;

        try {
            MethodDataList longs = bridge.findMethod(FindMethod.create()
                    .matcher(MethodMatcher.create()
                            .returnType(long.class)
                            .paramTypes(long.class)));
            for (MethodData md : longs) {
                if (!Modifier.isStatic(md.getModifiers())) continue;
                if (!md.getUsingStrings().contains("HEAD")) continue;
                try {
                    return md.getMethodInstance(cl);
                } catch (Throwable ignored) {
                    // keep looking
                }
            }
        } catch (Throwable ignored) {
            // no candidate
        }
        return null;
    }

    private Method firstStaticMethod(MethodDataList list, ClassLoader cl) {
        if (list == null) return null;
        for (MethodData md : list) {
            if (!Modifier.isStatic(md.getModifiers())) continue;
            try {
                return md.getMethodInstance(cl);
            } catch (Throwable ignored) {
                // try the next candidate
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ helpers -------

    /** Success variant = nested class holding a static instance of the result type. */
    private Object findSuccessInstance(Class<?>[] variants, Class<?> resultType) {
        for (Class<?> variant : variants) {
            Object value = firstStaticAssignable(variant, resultType);
            if (value != null) return value;
        }
        return null;
    }

    /** Error variant = the other nested class, preferring one with an {@code (int)} ctor. */
    private Class<?> findErrorVariant(Class<?>[] variants, Object success) {
        Class<?> fallback = null;
        for (Class<?> variant : variants) {
            if (success != null && variant.isInstance(success)) continue;
            if (hasIntConstructor(variant)) return variant;
            if (fallback == null) fallback = variant;
        }
        return fallback;
    }

    private boolean hasIntConstructor(Class<?> cls) {
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 1 && p[0] == int.class) return true;
        }
        return false;
    }

    /** Index of the EXIF-reader parameter (a class exposing {@code String get(String)}). */
    private int exifParamIndex(Method m) {
        Class<?>[] p = m.getParameterTypes();
        for (int i = 0; i < p.length; i++) {
            if (findStringGetter(p[i]) != null) return i;
        }
        return -1;
    }

    private int exifParamIndex(MethodData md, ClassLoader cl) {
        ClassDataList types = md.getParamTypes();
        for (int i = 0; i < types.size(); i++) {
            Class<?> c = findClass(types.get(i).getName(), cl);
            if (c != null && findStringGetter(c) != null) return i;
        }
        return -1;
    }

    /** Find the success singleton without depending on its field name. */
    private Object firstStaticAssignable(Class<?> cls, Class<?> type) {
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (!type.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object value = f.get(null);
                if (value != null) return value;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private Method findStaticStringMethod(Class<?> cls, String name, int paramCount) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (m.getReturnType() != String.class) continue;
            if (!m.getName().equals(name)) continue;
            if (m.getParameterTypes().length != paramCount) continue;
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    /**
     * Static {@code String} method of the given arity whose first parameter looks like the
     * gallery EXIF reader — name-independent fallback for re-obfuscated mediaeditor builds.
     */
    private Method findStaticStringWithExif(Class<?> cls, int paramCount) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (m.getReturnType() != String.class) continue;
            if (m.getParameterTypes().length != paramCount) continue;
            if (findStringGetter(m.getParameterTypes()[0]) == null) continue;
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    /**
     * The mediaeditor EXIF reader exposes {@code String get(String key)}; the obfuscated
     * name changes between builds (2.10.43.x uses {@code f}), so match the shape instead.
     * Platform classes are excluded — {@code String.concat(String)} would otherwise look
     * like a getter and shadow the real EXIF reader.
     */
    private Method findStringGetter(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isArray()) return null;
        String className = cls.getName();
        if (className.startsWith("java.") || className.startsWith("javax.")
                || className.startsWith("android.") || className.startsWith("kotlin.")) {
            return null;
        }
        Method fallback = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getParameterTypes().length != 1) continue;
            if (m.getParameterTypes()[0] != String.class) continue;
            if (m.getReturnType() != String.class) continue;
            m.setAccessible(true);
            // 2.10.43.x exposes the EXIF reader as f(String); keep it first and only fall
            // back to any other String->String method if a future build renames it.
            if ("f".equals(m.getName())) return m;
            if (fallback == null) fallback = m;
        }
        return fallback;
    }

    /** Record a method once so the fast path and DexKit never double-hook it. */
    private boolean markHooked(Method m) {
        StringBuilder key = new StringBuilder(m.getDeclaringClass().getName())
                .append('#').append(m.getName()).append('(');
        for (Class<?> p : m.getParameterTypes()) {
            key.append(p.getName()).append(';');
        }
        return hookedMethods.add(key.toString());
    }

    // ----------------------------------------------------------------- reflection -------

    private Class<?> findClass(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Method by name and parameter count (searches the class only). */
    private Method findMethod(Class<?> cls, String name, int paramCount) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

}
