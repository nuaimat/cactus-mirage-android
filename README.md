# Cactus Mirage Live

An **offline, on-device** Android camera app that runs [Cactus Compute's Mirage](https://github.com/cactus-compute/cactus) vision model directly on the phone and overlays what it sees onto the live camera preview: bounding boxes with labels and confidence, instance segmentation masks, OCR text boxes, and a scene description.

**No INTERNET permission exists in the manifest** — verified with `aapt2 dump badging` (only `android.permission.CAMERA` is declared). Model load, inference, and overlay rendering all happen locally; camera frames never leave the device. No accounts, no telemetry, no storage permissions.

Tested on a Pixel 7 Pro (Android 16). arm64-v8a only.

## Model & engine links

- **Blog post:** [Mirage — Cactus Compute](https://cactuscompute.com/blog/mirage)
- **Model weights:** [Hugging Face — Cactus-Compute/mirage](https://huggingface.co/Cactus-Compute/mirage)
- **Engine source & releases:** [GitHub — cactus-compute/cactus](https://github.com/cactus-compute/cactus)

## Features

- Live camera preview (CameraX) with real-time overlay layer
- **Front/back camera switch** button
- **Objects**: labeled, colored bounding boxes with confidence scores
- **Segmentation**: per-object masks rendered as translucent polygon fills
- **OCR**: text-line boxes with recognized strings (Latin script)
- **Scene**: short scene description line (setting/background/style)
- Settings: confidence slider (0.15–0.80), masks/OCR/scene toggles, description language (EN/DE/FR/ES/IT/NL/PL), frame-rate cap
- Raw JSON viewer button to inspect the exact `describe()` payload
- On-screen diagnostics: `frames=… ok=… fail=… · ms · fps · objects`, plus a watchdog that distinguishes "no frames" from "describe in flight"
- Immersive mode: system status bar hidden while the app is open

## Architecture

```
CameraX ImageAnalysis ──► FrameConverter (YUV_420_888 → upright packed RGB24, 480x640)
        │
        ▼ (single-threaded executor; engine is not thread-safe)
JNI bridge (cactus_bridge.c) ──► libcactus.a (cactus_load / cactus_describe)
        │
        ▼ JSON (bbox normalized 0..1000, score, mask polygons, text, scene)
MirageJson parser ──► OverlayView (boxes, label chips, masks, dashed OCR boxes)
```

- `mirage.cact` (21.6 MB) is bundled in `app/src/main/assets/`, stored uncompressed (`noCompress += "cact"`).
- The engine is linked statically into `libcactusbridge.so` (NDK static libc++ + clang builtins, `-Wl,--exclude-libs,ALL`).
- All `describe()` calls are serialized on one analysis thread; `KEEP_ONLY_LATEST` drops stale frames.
- describe options: sections `scene`/`objects`/`text`, fields `bbox`/`score`/`mask` (polygons), `conf`/`text_conf` from slider, `max_objects` 20, `max_text_lines` 12, `max_tokens` 256.

## Build

Requirements: Android SDK (platform 35, build-tools 35.0.0, NDK r27), a JDK 17 with a compiler (if system java is JRE-only, pin `org.gradle.java.home` in `gradle.properties`), Gradle wrapper included, no device needed for building.

```bash
export ANDROID_HOME=~/android-sdk
./gradlew --no-daemon assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk (~27 MB, model stored uncompressed)
# install: adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew --no-daemon assembleRelease   # R8-minified, debug-signed for sideloading; swap in a real key before publishing
```

Note on `CMakeLists.txt`: NDK r27 ships no `libc++_static.a`; static libc++ lives per API level at
`sysroot/usr/lib/aarch64-linux-android/<api>/libc++.a`. The CMake glob deliberately selects the
**lowest** API level ≥ minSdk (sorted glob, first match) so the archive links against the oldest
supported runtime. If you change `minSdk`, keep that glob in sync.

Prebuilt engine + model are pinned in `deps/` (see `NOTICE`). Verify checksums against upstream before use:

| File | Size | sha256 prefix |
|---|---|---|
| `deps/mirage.cact` | 21,611,043 B | `4249a0f7…` (matches HuggingFace LFS oid) |
| `deps/libcactus_android_arm64.a` | 3,455,054 B | `c46f6455…` (matches release manifest) |

## Performance & model reality (measured / benchmarked)

- Engine latency on desktop CPU (8 threads, 384×512 frame, obj+text): avg **1.57 s**, min 1.24 s per frame. On-device (Pixel 7 Pro, 4 threads) expect roughly **1 overlay update per second or two**; the preview itself stays smooth. Expect ~1 fps overlay refresh.
- The public Cactus engine is **CPU-only** (no NPU backend). Heavy inference throttles phones (78 °C observed at 6 threads — the app defaults to 4).
- Mirage is a *perception/scene-labeling* model, not a YOLO-class detector. Independent COCO benchmark: ~34% class-agnostic recall, ~1/3 names wrong vs YOLO26n; detection list is unstable across frames (box jitter); dark/night scenes perform poorly; OCR reads Latin script only (306 chars); `extract()` answers come from wording, not pixels.

## Gotchas learned while building (for contributors)

- `cactus_describe` / `cactus_load` return **byte count ≥ 0 on success**; only `<0` is failure. A JNI bridge that checks `!= 0` silently fails every call. Verify semantics against the reference Python wrapper, not intuition.
- Kotlin DSL (AGP 8.x): `abiFilters` belongs inside `defaultConfig.ndk`; `androidResources { noCompress += … }` belongs inside the `android {}` block.
- NDK r27 has no `libc++_static.a`; static libc++ is the per-API-level `sysroot/usr/lib/aarch64-linux-android/<api>/libc++.a`, and clang builtins live at `toolchains/llvm/prebuilt/linux-x86_64/lib/clang/<ver>/lib/linux/` (note lowercase `linux-x86_64` — `CMAKE_HOST_SYSTEM_NAME` is `Linux`).
- `libcactus.a` is C++ (`std::__ndk1` symbols): default `c++_shared` link does not satisfy it.

## Credits & License

**Thank you to [Cactus Compute](https://github.com/cactus-compute) for the Mirage model and the Cactus engine** — and for making powerful on-device vision approachable with a tiny, well-documented C API. The engine (`libcactus.a`, `cactus.h`, version 4.2.2) and the Mirage model weights (`mirage.cact`) are their work, licensed under **Apache-2.0** (see `NOTICE`). The model also lives at https://huggingface.co/Cactus-Compute/mirage.

This app is an independent, unofficial project. The original application code in this repository is licensed under **Apache License 2.0** (`LICENSE`); model and engine artifacts remain under their upstream Apache-2.0 license.
