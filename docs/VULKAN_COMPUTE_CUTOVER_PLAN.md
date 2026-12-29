# LumaPro Cutover Plan: Deprecating GLES3 Still Shaders for NDK `AHardwareBuffer` + Vulkan Compute

Target Device: **POCO X7 Pro (`rodin`) — MediaTek Dimensity 8400-Ultra (8× Cortex-A725 ARMv9, Imagiq 1080 ISP, Mali-G720, APU 880, Sony LYT-600 50MP)**

---

## 1. Cutover Guard & Flag Lifecycle (`USE_LEGACY_GL_STILLS`)

Defined in `app/build.gradle.kts` (`BuildConfig.USE_LEGACY_GL_STILLS`) and mirrored at runtime by `StillPipelineFlags.useLegacyGlStills` in `app/src/main/java/com/lumapro/camera/camera/StillPhotoPipeline.kt`:

| Phase | `BuildConfig.USE_LEGACY_GL_STILLS` | Active Still Backend | Legacy GL Still Code |
| :--- | :--- | :--- | :--- |
| **Phase 1 (Complete — v13.6.0)** | `true` | `LegacyGlStillPipeline` (safe fallback) | Intact, isolated behind `StillPhotoPipeline` seam |
| **Phase 2 (Complete — v13.7.0)** | `true` + `useNativeRawRing=true` | NDK `AImageReader` (`RAW16` `AHardwareBuffer` ring) + ARMv9 NEON IC-LK (`173ms` 15F / `416ms` 25F, `0` OOM vs Legacy Java OOM) | Intact for A/B rollback |
| **Phase 3 (Current — v13.8.0)** | **`false`** (runtime toggleable to `true` + auto-fallback) | **`VulkanComputeStillPipeline`** (`AHardwareBuffer VK_FORMAT_R16_UINT` → Vulkan 1.3 Compute → Streaming Q98 JPEG to `fd`, `0 MB` Java Bitmap!) | Kept behind safe runtime toggle & auto-fallback until Gate B passes |
| **Phase 4 (Cutover & Deletion)** | Removed (flag deleted) | `VulkanComputeStillPipeline` only | **Deleted** from `CinemaGlEngine.kt`, `StillPhotoPipeline.kt` |

---

## 2. Verified `rodin` Phase 1 & Phase 2 Ground Truth (Captured 2026-12-28)

Source: `LumaPro_Rodin_HAL_Report.txt` (Phase 1 & Phase 2) captured on `xiaomi 2412DPC0AG (rodin)`, Android 17 (API 37), `arm64-v8a`, `10.6 GB RAM`, `ro.hardware.vulkan=mali`, `persist.camera.privapp.list=com.lumapro.camera`:

1. **RAW Format Lock — `RAW10`/`RAW12`/`RAW_PRIVATE` are NOT exposed on ANY camera (`0, 1, 2, 3, 4`).**
   * **ONLY `ImageFormat.RAW_SENSOR` (`AIMAGE_FORMAT_RAW16`)** is supported:
     * Camera `0` (Back Main Sony IMX882/LYT-600, `LEVEL_3`, `f/1.50`, `4.94mm`): `4096×3072`, `CFA=BGGR`, `White=1023`, `minFrame=50.0ms` (20 fps max), `stall=33.3ms`, `TS=REALTIME`.
     * Camera `1` (Front OV20B, `LEVEL_3`): `2592×1944`, `CFA=BGGR`, `White=1023`, `minFrame=50.0ms`.
     * Camera `2` (Ultrawide SC820CS, `LEVEL_3`): `3264×2448`, `CFA=BGGR`, `White=1023`, `minFrame=50.0ms`.
     * Camera `3` & `4` (Logical Multi-Cam `phys=[0, 2]`, `LEVEL_3`): `4096×3072`, `CFA=BGGR`, `White=1023`.
2. **OIS Data Modes:** `OIS modes=[OFF, ON]`, **`dataModes=[]` (empty)**. Pure ARMv9 NEON 4-Level Gaussian Pyramid + IC-LK (`0.002 px` verified math precision, `173ms`–`416ms` real on-device runtime on `rodin`).
3. **Hardware Reprocessing & Extensions Confirmed:** `PRIVATE_REPROCESSING=true`, `YUV_REPROCESSING=true` (`maxIn=1`, `pipeDepth=8`), `BOKEH (id=2)` + `HDR (id=3)` at `4096×3072`.
4. **VERIFIED Mali-G720 MC7 Native Vulkan 1.3 Compute Capabilities (Phase 2 Smoke Test):**
   * `Mali-G720 MC7` (`vendor=0x13b5`, `device=0xc8700010`, `driver=0xc401000`), **`Vulkan 1.3.278 (0x403116)`**, `queueFamily=0 (count=2)`.
   * `maxComputeSharedMemorySize = 32768 B (32 KB)`, `maxInvocations = 1024`, `wgSize = [1024,1024,1024]`, `maxSSBO = 2048 MB`.
   * `shaderFloat16 = true`, `shaderInt8 = true`, `storageBuffer16Bit = true`.
   * `VK_ANDROID_external_memory_android_hardware_buffer = true`, `samplerYcbcr = true`, `queueFamilyForeign = true`.
   * **Zero-Copy AHB Import Verified:** `BLOB(GPU_DATA_BUFFER) = OK (memBits=0x2)` and **`RAW16(GPU_SAMPLED) = OK (memBits=0x2, vkFmt=74 [VK_FORMAT_R16_UINT], extFmt=80)`**!
5. **Phase 2 A/B OOM Proof on `rodin` (`25F 50.3 MP`):**
   * Phase 2 NDK Zero-Copy Ring: `6144×8192 (50.3 MP · NDK-NEON 416ms 20F + HDR+) ✓` — `0` OOM.
   * Legacy Java `ImageReader` + `201 MB` Java `Bitmap`: `Failed to allocate a ...` OOM on 25F.
   * **Phase 3 Solution:** Tiled Vulkan 1.3 Compute strips (`6144×512`) streamed directly into a native C++20 Q98 4:4:4 JPEG encoder writing straight to the MediaStore file descriptor (`0 MB` Java Bitmap allocation!).

---

## 3. Phase-by-Phase Execution Plan

### Phase 1 — Runtime HAL & Vendor Capability Discovery (**COMPLETE in v13.6.0**)
* **Exit Gate Passed:** Real `LumaPro_Rodin_HAL_Report.txt` & `.json` captured on `rodin`.

### Phase 2 — NDK C++20 Zero-Copy `AHardwareBuffer` `RAW16` Ring, ARMv9 NEON Alignment & Vulkan 1.3 Probe (**COMPLETE in v13.7.0**)
* **Exit Gate Passed:** Verified `173ms` (15F) / `416ms` (25F 20-kept) on `rodin`, `0` OOM on 25F, and Mali-G720 MC7 `VK_FORMAT_R16_UINT` zero-copy `AHardwareBuffer` import verified `OK`.

---

### Phase 3 — Vulkan 1.3 Compute Still Engine & Zero-Heap Streaming JPEG (**IMPLEMENTED in v13.8.0**)
* **Offline SPIR-V Compute Shaders (`app/src/main/cpp/shaders/*.comp`, compiled via NDK `glslc` into embedded C headers):**
  1. `01_ref_demosaic.comp` — Direct zero-copy import of Reference `AHardwareBuffer` as `VK_FORMAT_R16_UINT` `VkImage` + 4-channel black level + LSC + AWB + shared-memory directional AHD demosaic → `RGBA16F` Reference guidance.
  2. `02_sabre_bayer_accum.comp` — Wronski (SIGGRAPH 2019) channel-wise anisotropic Raw-Bayer multi-frame splat directly from zero-copy `VK_FORMAT_R16_UINT` `AHardwareBuffer`s onto tiled `50.3 MP` (`6144×8192`) or `12.6 MP` (`3072×4096`) `RGBA16F` strip accumulators (`accRGB`, `accW`) with ARMv9 NEON IC-LK `10×8` flow and Shasta `-1.85 EV` highlight recovery.
  3. `03_hdr_resolve_grade.comp` — Per-channel Wronski resolve + green-clip neutralizer + Sony LYT-600 CCM + HDR+ filmic shoulder + LMC-calibrated S-curve + chromaticity-gated vibrance + full user color grade & presets → `RGBA16F` graded strip.
  4. `04_chroma_psf_finish.comp` — Spike-only 3×3 chroma impulse guard + edge-stopping chroma bilateral + HDR+ multi-scale bilateral LTM + zero-halo `f/1.5` optical PSF deconvolution → packed `RGB8` host-visible strip buffer (`9.4 MB`).
* **Zero-Heap Output (`jpeg_encoder.h/.cpp`):** Streams each `512`-row Vulkan strip directly into a native C++20 baseline 4:4:4 Q98 JPEG encoder writing straight to the MediaStore `ParcelFileDescriptor` (`0 MB` Java `Bitmap` allocation!) + builds a `160×160` preview thumbnail in parallel.
* **Cutover Flag (`USE_LEGACY_GL_STILLS = false`):** Enabled by default in `v13.8.0` with 1-tap runtime toggle back to `LegacyGLES3` in Settings and automatic crash-proof fallback if Vulkan Compute ever errors.
* **Gate A (Before Phase 4 Deletion of Legacy GL Still Passes):**
  1. Side-by-side comparison vs. LMC 8.3 & LumaPro v13.7 across daylight, dim indoor (`ISO 1600+`), bright metal speculars (heater grille / chrome), and night scenes.
  2. Zero black specks, zero rainbow moiré, equal or higher text acutance than LMC 8.3, and `0` OOM/ANR across 20 consecutive 25-frame `50.3 MP` captures.
  3. End-to-end capture-to-JPEG latency `<= 1.2s` for `15F 50MP` and `<= 2.0s` for `25F 50MP`.

---

### Phase 4 — Deprecation & Removal of Legacy OpenGL ES Still-Capture Path
Once `BuildConfig.USE_LEGACY_GL_STILLS = false` passes **Gate B** (72h real-world dogfooding across Photo, 50MP Sabre, 12MP Sabre, Night, Front, Ultrawide, and RAW+DNG without fallback), execute the exact deletion manifest below.

#### Exact Deletion Manifest in `CinemaGlEngine.kt` (Still-Capture Only)
**DELETE:**
* Shaders:
  * `CHROMA_CLEAN_FRAGMENT_SHADER`
  * `SABRE_UPSCALER_FRAGMENT_SHADER`
  * `DEMOSAIC_GREEN_FRAGMENT_SHADER`
  * `DEMOSAIC_CHROMA_FRAGMENT_SHADER`
  * `SABRE_ACCUM_FRAGMENT_SHADER`
  * `SABRE_BAYER_ACCUM_FRAGMENT_SHADER`
  * `buildSabreResolveFragmentShader()`
* Program handles & compile/delete calls:
  * `programChromaClean`, `programSabreUp`, `programDemosaicGreen`, `programDemosaicChroma`, `programSabreAccum`, `programSabreBayerAccum`, `programSabreResolve`
* Still-capture methods & fields:
  * `developMergedRawOnGpu(...)`
  * `developSabreBurstOnGpu(...)`
  * `runSabrePassOnGlThread(...)`
  * `gradeBitmapOnGpu(...)` (if superseded by Vulkan/CPU JPEG pass)
  * `lastRawError`
* Legacy Kotlin adapters / flags:
  * Delete `LegacyGlStillPipeline`, `StillPipelineRouter`, `StillPipelineFlags`, and `buildConfigField("boolean", "USE_LEGACY_GL_STILLS", ...)` from `app/build.gradle.kts`.
  * Remove `RawBurstMerger.SabreBurstSession` and `RawBurstMerger.StreamingSession` Java direct-`ByteBuffer` allocators once `zsl_raw_ring.cpp` handles all RAW still bursts.

**KEEP in `CinemaGlEngine.kt` (Live Viewfinder & Video Only):**
* `VERTEX_SHADER`, `buildFragmentShader(...)` (`programOes`, `program2d`) — 60fps viewfinder, 3D `.cube` LUTs, live histogram, focus peaking, zebra, false color, and GPU 4K60 video recording.
* `RAW_VERTEX_SHADER`, `buildRawFragmentShader()` (`programRaw`), `BLIT_FRAGMENT_SHADER` (`programBlit`) — live RAW DirectLog video path (`VideoPipelineMode.RAW_DIRECT_LOG`) until video is separately migrated.
