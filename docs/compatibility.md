# Vivo Camera 13.0.50.32 on Samsung SM-A556B

**Use an independent Camera2 implementation.** On this A55 the first fatal exception is a hidden Android API linking denial during application startup. The same process also fails to discover a single usable camera via Vivo’s camera framework. Fixing network initialization alone would leave the camera architecture, resources and system integrations to replace. The supplied package contains third-party license notices. We found no grant in them to modify or redistribute Vivo’s complete app, illustrations or branding.

## Reproduced startup failure

ADB captured PID 6014 on the connected A55. At 21:28:32.180 the runtime refused an app-domain link to `android.security.NetworkSecurityPolicy.setCleartextTrafficPermitted(boolean)`, marked `api=blocked,core-platform-api`. On the `task` HandlerThread, `CameraApp.k` then threw `NoSuchMethodError` for that exact method, unwinding through `n2.j.run`. The class exists in the Conscrypt APEX. Hidden API enforcement makes this method unavailable to this caller. The exception kills the process before an interactive viewfinder is available. See [the fatal stack](evidence/original-crash.txt) and [the same-PID linking diagnostic](evidence/original-dependencies.txt).

JADX independently resolves the call in `com.android.camera.CameraApp` (classes5.dex). `attachBaseContext` initializes a music library. `onCreate` initializes its platform and feature managers, setting manager, saving and vendor boost paths, then schedules work on `ThreadManager`. Runnable `n2.j` dispatches the method containing the cleartext setter, ahead of the upgrade and scene-manager initialization in that task. Other startup threads log failed reflection for `android.hardware.vivocamera.VivoCameraManager` and `VivoCameraDevice`, missing `com.vivo.framework.vperf.VivoPerfManager`, and missing `UserManager.getXspaceUserId`. At 21:28:32.206 the Vivo characteristics manager reports empty back and front camera ID lists. These diagnostics are additional integration failures. The separate public Camera2 probe successfully enumerated rear cameras on this phone. [Camera2 probe and characteristics](camera2.md)

The launcher extends `FragmentActivity`. Its `onCreate` initializes OriginUI, calls the application's boost controller, obtains its settings and saving managers, initializes orientation, and creates the renderer. `onResume` resumes rendering, registers a BlueV preview provider and conditionally passes `VCameraManager`'s current device to the save manager. `onPause` removes the preview provider and pauses rendering. `onDestroy` sends its destroy event and clears posted callbacks. These are recovered code paths. JADX emitted one decompilation error for the activity overall, so this is a selective lifecycle trace.

## Package and coverage

| Item | Observed value |
|---|---|
| Supplied archive | `com.android.camera_13.0.50.32-130050032_minAPI31(nodpi)_apkmirror.com.apk`, 293,218,778 bytes |
| SHA-256 | `900599473f88014425dcbd16eee259c68dbe199d28c5cc13fedbe93352960294` |
| Manifest | `com.android.camera`, version 130050032, min SDK 31, target and compile SDK 36 |
| Components | 22 activities, 2 activity aliases, 8 services, 5 receivers, 8 providers, 79 uses-permission elements |
| Application and launcher | `com.android.camera.CameraApp`, `com.android.camera.CameraActivity`. Launcher is exported and hardware accelerated. Separate secure, mirror and Google intent entry points exist. |
| Archive | 14,261 members including 6 DEX files with 43,090 total class definitions, 12,040 resource members and 2,036 asset members |
| Signature | Android `apksigner verify --verbose --print-certs` verified v3, one RSA-2048 signer, subject CN `bbkmobile.com.cn`, organization BBK. Certificate SHA-256 `bcc35d4d3606f154f0402ab7634e8490c0b244c2675c3c6238986987024f0c02`. No `sharedUserId` in manifest. |
| Native boundary | No ZIP member ending in `.so`. The manifest names `libapusys.so`, `libQnnHtp.so` and `libvdnn.so`, all optional. SDK-declared optionality permits installation. It establishes neither acceleration nor vendor HAL availability. No packaged shared object required Ghidra disassembly. |

## Compatibility by subsystem

| Subsystem | Shipped evidence | Treatment on Samsung |
|---|---|---|
| Android facilities | Handlers, animation XML, layouts, `SurfaceView`, file providers and AndroidX components | Standard view, animation, lifecycle and storage APIs are available. Custom UI classes and artwork require independent implementation. |
| Camera discovery and sessions | Missing Vivo manager and device classes at runtime, empty facing map. DEX strings include `com.vivo.MultiCameraSATSelectSessionId`, `com.vivo.PhysicalCameraCombination`, `vendor.vivo.hardware.nativecamera.provider` and `vendor.vivo.hardware.camera3rd.provider`. | Enumerate `CameraManager` IDs and `CameraCharacteristics` at runtime. Select only openable lenses, use public session/output types, AF/AE controls and per-lens field-of-view calculations. The vendor strings establish references, not binder calls witnessed on the A55. |
| Sensor and ISP features | DEX strings include `com.vivo.RemosaicType`, `com.vivo.OISPanningControl`, `com.vivo.JPEGNeedUpscale`. Optional accelerator libraries include MediaTek and Qualcomm paths. | Sensor access, vendor tuning, proprietary fusion, actuator controls and factory remosaic depend on the HAL and OEM calibration. Recreate user-facing framing and restoration. Samsung's public streams bound accessible detail. |
| OriginOS UI and services | `vivo:nightMode` attributes, unresolved framework resource package ID 3 in Apktool. Manifest requests Vivo RMS, PEM, toolbar, gallery `MediaExtraProvider`, ABE provider and SystemUI permissions. | Independently draw controls, use app-local settings, public haptics, MediaStore and Android gallery intents. OEM profiles, deep gallery/lockscreen integrations and Vivo boost services are impractical to port. Which optional services would have been exercised later is unobserved. |
| Network policy | Hidden setter directly invoked from startup task | Paired TLS client using public APIs. An ordinary application can declare network security policy in its own manifest. |
| Privileged operations | Manifest requests `SYSTEM_CAMERA`, `WRITE_SECURE_SETTINGS`, `MANAGE_USERS`, `READ_PRIVILEGED_PHONE_STATE`, `INTERNAL_SYSTEM_WINDOW` and others. It defines signature-level custom permissions including `com.vivo.permission.LID_SWITCH`, and signature/privileged provider gates. | An ordinary installation cannot acquire Samsung platform identity by being signed by BBK. Request only public runtime permissions needed for exposed cameras. Requests alone establish neither grants nor a signature-check crash. A replacement has a separate package and signing identity. |

## Interface evidence

Apktool recovered 884 files in the unqualified `res/layout` directory before encountering the missing Vivo framework package. `zoom_layout` anchors a circle-button group at the bottom center of the viewfinder with alternate scroll and circular rulers. `zoom_group` places custom round controls horizontally with spacers. `sat_pip_focus_layout` stacks an auxiliary surface, framing overlay and close affordance. `focus_indicator`, `camera_preview_cover`, `preview_transition_cover_layout`, and gallery viewpager layouts distinguish the preview, focusing, camera switching and browsing layers. Drawables include lens presets, focal lengths, shutter states and a zoom-help illustration. Shutter press and release animate both scale axes between 1.0 and 0.9 over 50 ms each. These observations inform the replacement layout and gestures. Exact OEM animations, font metrics and timing across all modes require a functioning Vivo handset for comparison.

The packaged VivoCamera Open-Source Software License Declaration, AndroidX license files and JUnit notice identify component-specific licenses. The original signed APK stays outside the distributable project. Bytecode decompilation is selective, some identifiers are obfuscated, and reflection, external native implementations and unexecuted modes have incomplete coverage.

## Reproduce the inspection

Run in the project directory with Android build-tools, JADX, Apktool, a JDK and ADB on PATH. The log filters scope collection to the launched process. Use a fresh timestamp before launching since old crash buffers survive process termination.

```bash
apk=(com.android.camera_*.apk)
sha256sum "${apk[0]}"
apksigner verify --verbose --print-certs "${apk[0]}"
aapt2 dump badging "${apk[0]}"
aapt2 dump xmltree --file AndroidManifest.xml "${apk[0]}"
unzip -Z1 "${apk[0]}"
jadx -r --single-class com.android.camera.CameraApp --single-class-output /tmp/VivoCameraApp.java "${apk[0]}"
jadx -r --single-class com.android.camera.CameraActivity --single-class-output /tmp/VivoCameraActivity.java "${apk[0]}"
apktool d -s -o /tmp/vivo-camera-resources "${apk[0]}"
start=$(adb shell date '+%m-%d %H:%M:%S.000' | tr -d '\r')
adb shell am force-stop com.android.camera
adb shell am start -n com.android.camera/.CameraActivity
adb logcat -T "$start" -d -b crash AndroidRuntime:E '*:S'
# Take the PID from the matching crash and filter the other buffers.
# adb logcat -T "$start" --pid=PID -d
```
