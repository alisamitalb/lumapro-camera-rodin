# LumaPro Cutover Plan: Deprecating GLES3 Still Shaders for NDK `AHardwareBuffer` + Vulkan Compute

Target Device: **POCO X7 Pro (`rodin`) — MediaTek Dimensity 8400-Ultra (8× Cortex-A725 ARMv9, Imagiq 1080 ISP, Mali-G720, APU 880, Sony LYT-600 50MP)**

---

## 1. Cutover Guard & Flag Lifecycle (`USE_LEGACY_GL_STILLS`)

Defined in `app/build.gradle.kts` (`BuildConfig.USE_LEGACY_GL_STILLS`) and mirrored at runtime by `StillPipelineFlags.useLegacyGlStills` in `app/src/main/java/com/lumapro/camera/camera/StillPhotoPipeline.kt`:

| Phase | `BuildConfig.USE_LEGACY_GL_STILLS` | Active Still Backend | Legacy GL Still Code |
| :--- | :--- | :--- | :--- |
| **Phase 1 (Complete — v13.6.0)** | `true` | `LegacyGlStillPipeline` (safe fallback) | Intact, isolated behind `StillPhotoPipeline` seam |
| **Phase 2 (Complete — v13.7.0)** | `true` + `useNativeRawRing=true` | NDK `AImageReader` (`RAW16` `AHardwareBuffer` ring) + ARMv9 NEON IC-LK (`173ms` 15F / `416ms` 25F, `0` OOM vs Legacy Java OOM) | Intact for A/B rollback |
| **Phase 3 (Complete — v13.8.0–v13.9.0)** | `false` (verified vs LMC 8.3 `XydriCamX_V3.0`) | **`VulkanComputeStillPipeline`** (`AHardwareBuffer VK_FORMAT_R16_UINT` → Hasinoff Green-only Wiener + Wronski Color-Diff + exact `XydriCamX` 33-pt Gamma / 17-pt Tone → Streaming Q98 JPEG) | Verified parity on `rodin` |
| **Phase 4 (Complete — v14.0.0)** | **Removed** (flag deleted) | **`VulkanComputeStillPipeline` ONLY** (50MP, 12MP, Night Mode RAW, RAW+DNG, 3D `.cube` LUT) | **Deleted** from `CinemaGlEngine.kt`, `StillPhotoPipeline.kt`, `RawBurstMerger.kt`, `app/build.gradle.kts` |

---

## 2. Verified `rodin` Phase 1–3 Ground Truth (Captured 2026-12-28 / 2026-12-29)

Source: `LumaPro_Rodin_HAL_Report.txt` captured on `xiaomi 2412DPC0AG (rodin)`, Android 17 (API 37), `arm64-v8a`, `10.6 GB RAM`, `ro.hardware.vulkan=mali`, `persist.camera.privapp.list=com.lumapro.camera`:

1. **RAW Format Lock — `RAW10`/`RAW12`/`RAW_PRIVATE` are NOT exposed on ANY camera (`0, 1, 2, 3, 4`).**
   * **ONLY `ImageFormat.RAW_SENSOR` (`AIMAGE_FORMAT_RAW16`)** is supported across Camera `0` (`4096×3072`), Camera `1` (`2592×1944`), and Camera `2` (`3264×2448`).
2. **OIS Data Modes:** `OIS modes=[OFF, ON]`, `dataModes=[]`. Pure ARMv9 NEON 4-Level Gaussian Pyramid + IC-LK (`0.002 px` math precision).
3. **VERIFIED Mali-G720 MC7 Native Vulkan 1.3 Compute Capabilities:**
   * `Mali-G720 MC7` (`Vulkan 1.3.278`), `VK_ANDROID_external_memory_android_hardware_buffer = true`, `VK_FORMAT_R16_UINT` zero-copy AHB import verified `OK`, hardware-filtered `VK_IMAGE_TYPE_3D` (`VK_FORMAT_R8G8B8A8_UNORM`) 3D `.cube` LUT verified.
4. **Gate A & Gate B Visual Parity Passed (`v13.9.0` vs LMC 8.3 `XydriCamX_V3.0`):**
   * 100% zoom side-by-side verified crisp Arabic/English typography, barcode lines, zero purple/green fringing, clean Green-only Wiener flat-background SNR, and matched white balance/color.

---

## 3. Phase-by-Phase Status

* **Phase 1 — Runtime HAL & Vendor Capability Discovery:** **COMPLETE (`v13.6.0`)**
* **Phase 2 — NDK C++20 Zero-Copy `AHardwareBuffer` `RAW16` Ring & ARMv9 NEON Alignment:** **COMPLETE (`v13.7.0`)**
* **Phase 3 — Vulkan 1.3 Compute Still Engine, XydriCamX V3.0 Wiener Calibration & Zero-Heap Streaming JPEG:** **COMPLETE (`v13.8.0–v13.9.0`)**
* **Phase 4 — Unified Migration & Removal of Legacy OpenGL ES Still-Capture Path:** **COMPLETE (`v14.0.0`)**
  * **Migrated onto Vulkan 1.3 Compute + NDK `AHardwareBuffer` Ring:**
    * **Night Mode RAW (`CameraMode.NIGHT_MFNR`):** Dedicated Night Lucky-Imaging gate, widened Green-only Wiener merge, strong night chroma/2-scale luma denoise, and sky-floor-protected bilateral shadow lift (`04_chroma_psf_finish.comp`).
    * **RAW+DNG (`PhotoCaptureFormat.RAW_PLUS_JPEG`):** Zero-heap `DirectByteBuffer` copy of the sharpest Lucky-Imaging Reference `RAW16` frame written via `DngCreator.writeByteBuffer` with exact timestamp-matched `TotalCaptureResult`, EXIF orientation, and embedded thumbnail alongside the Vulkan Q98 JPEG.
    * **Custom `.cube` 3D LUTs (`17/33/65-cube`):** Persistent hardware-filtered `VK_IMAGE_TYPE_3D` (`VK_FORMAT_R8G8B8A8_UNORM`) bound at `set=0, binding=5` in `03_hdr_resolve_grade.comp`.
  * **Deleted from `CinemaGlEngine.kt` (~1,800 lines):**
    * `CHROMA_CLEAN_FRAGMENT_SHADER`, `SABRE_UPSCALER_FRAGMENT_SHADER`, `DEMOSAIC_GREEN_FRAGMENT_SHADER`, `DEMOSAIC_CHROMA_FRAGMENT_SHADER`, `SABRE_ACCUM_FRAGMENT_SHADER`, `SABRE_BAYER_ACCUM_FRAGMENT_SHADER`, `buildSabreResolveFragmentShader()`
    * `programChromaClean`, `programSabreUp`, `programDemosaicGreen`, `programDemosaicChroma`, `programSabreAccum`, `programSabreBayerAccum`, `programSabreResolve`
    * `developMergedRawOnGpu(...)`, `developSabreBurstOnGpu(...)`, `runSabrePassOnGlThread(...)`, `lastRawError`
  * **Deleted Legacy Adapters, Flags & Java RAW Allocators:**
    * Deleted `LegacyGlStillPipeline`, `StillPipelineRouter`, `StillPipelineFlags`, and `BuildConfig.USE_LEGACY_GL_STILLS` / `USE_NATIVE_RAW_RING`.
    * Deleted Java `RawBurstMerger.StreamingSession`, `SabreBurstSession`, `MergedRawResult`, `SabreBurstResult`, `SabreFrameData`, and `rawPhotoReader` from `LumaCameraController.kt`.
    * Deleted Phase 2 legacy-GL JNI exports (`nativeFinalizeSabreBurst`, `nativeReleaseBurst`).
  * **Kept in `CinemaGlEngine.kt` (Live Viewfinder, Video & Hardware JPEG Grading Only):**
    * `VERTEX_SHADER`, `buildFragmentShader(...)` (`programOes`, `program2d`) — 60fps viewfinder, live 3D `.cube` LUTs, histogram, focus peaking, zebra, false color, GPU 4K60 video, and non-RAW `ULTRA_50MP` JPEG grading.
    * `RAW_VERTEX_SHADER`, `buildRawFragmentShader()` (`programRaw`), `BLIT_FRAGMENT_SHADER` (`programBlit`), `renderLiveRawFrame(...)` — live `VideoPipelineMode.RAW_DIRECT_LOG` video path.
