/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.TranslatableEnum;
import net.minecraft.network.chat.Component;

public final class ClientConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public enum MemoryProfile implements TranslatableEnum {
        AUTO, VRAM_6GB, VRAM_8GB, VRAM_12GB, VRAM_16GB, CUSTOM;
        @Override public Component getTranslatedName() {
            return Component.translatable("unrealtrainmod.configuration.gpuMemoryProfile." + name());
        }
    }

    public static final ModConfigSpec.EnumValue<MemoryProfile> GPU_MEMORY_PROFILE = BUILDER
            .comment("AUTO detects dedicated VRAM. CUSTOM uses individual budgets and retention times. Manual graphics settings always take priority.",
                    "Presets adjust cache budgets when free VRAM is available via NVX. The 6 GB profile targets about 5.5 GiB total usage.",
                    "Base texture and PBR limits are independent of VRAM. Reload resources after changing either limit.")
            .translation("unrealtrainmod.configuration.gpuMemoryProfile")
            .defineEnum("gpuMemoryProfile", MemoryProfile.AUTO);

    public static final ModConfigSpec.IntValue TRACK_GEOMETRY_CACHE_MIB = BUILDER
            .comment("Soft budget in MiB for ordinary package rail geometry, indices and UV2 in CUSTOM mode.")
            .translation("unrealtrainmod.configuration.trackGeometryCacheMiB")
            .defineInRange("trackGeometryCacheMiB", 128, 16, 4096);

    public static final ModConfigSpec.BooleanValue LOG_GPU_MEMORY_STATS = BUILDER
            .comment("Report managed GPU allocations, budget pressure, low VRAM and cache turnover every five seconds.",
                    "Includes upload limits, original and Iris-derived textures, duplicate geometry and shared page usage.")
            .translation("unrealtrainmod.configuration.logGpuMemoryStats")
            .define("logGpuMemoryStats", false);

    public static final ModConfigSpec.BooleanValue LOG_RENDER_DIAGNOSTICS = BUILDER
            .comment("In-world render diagnostics: long frame stacks, GPU residency, sampled GL state and Iris draw bounds.",
                    "Only for troubleshooting. Invalid Iris ranges are logged and skipped while enabled.")
            .translation("unrealtrainmod.configuration.logRenderDiagnostics")
            .define("logRenderDiagnostics", false);

    public enum PbrQuality implements TranslatableEnum {
        OFF, LITE, LOW, HIGH, FULL;

        public int maximum() {
            return switch (this) {
                case LITE -> 512;
                case LOW -> 1024;
                case HIGH -> 2048;
                case FULL -> 0;
                case OFF -> throw new IllegalStateException("PBR is disabled");
            };
        }
        @Override public Component getTranslatedName() {
            return Component.translatable("unrealtrainmod.configuration.pbrQuality." + name());
        }
    }

    public enum TranslucentRenderMode implements TranslatableEnum {
        AUTO, PERFORMANCE, SORTED;
        @Override public Component getTranslatedName() {
            return Component.translatable("unrealtrainmod.configuration.translucentRenderMode." + name());
        }
    }

    public static final double LOD_HYSTERESIS_BLOCKS = 4.0;

    public static final ModConfigSpec.DoubleValue VEHICLE_LOD_DISTANCE_SCALE = BUILDER
            .comment("Zero selects the automatic scale. Manual values 0.25 to 4 override every profile.",
                    "Scales vehicle LOD entry distances. At 1.0, switch to rigid and reduced detail at 32 and 64 blocks.",
                    "Each return threshold stays 4 blocks below its scaled entry distance (60 and 28 blocks at 1.0).")
            .translation("unrealtrainmod.configuration.vehicleLodDistanceScale")
            .defineInRange("vehicleLodDistanceScale", 0.0, 0.0, 4.0);

    public static final ModConfigSpec.BooleanValue IRIS_VEHICLE_SHADOW_LOD = BUILDER
            .comment("Use LOD2 for Iris shadows from 8 blocks and low-poly body and bogie proxies from 24 blocks.",
                    "Switch back below 20 and 6 blocks. All thresholds scale with vehicle LOD distance.",
                    "Proxy shadows can fill windows and small gaps. Main view detail is unchanged. No reload required.")
            .translation("unrealtrainmod.configuration.irisVehicleShadowLod")
            .define("irisVehicleShadowLod", true);

    public static final ModConfigSpec.BooleanValue IRIS_VEHICLE_SHADOW_LOD2 = BUILDER
            .comment("Use low-poly Iris shadow proxies at Shadow 2. Disable to keep Shadow 1 at long range for comparison.")
            .translation("unrealtrainmod.configuration.irisVehicleShadowLod2")
            .define("irisVehicleShadowLod2", true);

    public static final ModConfigSpec.DoubleValue TRACK_LOD_DISTANCE_SCALE = BUILDER
            .comment("Zero selects the automatic scale. Manual values 0.25 to 4 override every profile.",
                    "Scales R11 moving blades and their endpoints only (48 blocks at 1.0). Ordinary tracks and all fixed turnout parts use fixed main 36/72 and shadow 8/24 thresholds.",
                    "The return threshold stays 4 blocks below the scaled entry distance (44 blocks at 1.0).")
            .translation("unrealtrainmod.configuration.trackLodDistanceScale")
            .defineInRange("trackLodDistanceScale", 0.0, 0.0, 4.0);

    public static final ModConfigSpec.IntValue MAX_PACKAGE_TEXTURE_SIZE = BUILDER
            .comment("Maximum longest edge of package base textures for vehicles, rails and wiring. Zero keeps original sizes.",
                    "Default 2048 for every VRAM profile. Smaller images are never enlarged.",
                    "Requires F3+T or a restart; model alpha classification and atlases use the resized pixels.")
            .translation("unrealtrainmod.configuration.maxPackageTextureSize")
            .defineInRange("maxPackageTextureSize", 2048, 0, 16384);

    public static final ModConfigSpec.EnumValue<PbrQuality> PBR_QUALITY = BUILDER
            .comment("Default LITE for every VRAM profile. OFF uses Iris defaults. LITE, LOW and HIGH cap the longest edge at 512, 1024 and 2048.",
                    "FULL keeps the auxiliary image aligned to the prepared base texture without an additional reduction.",
                    "Nearest sampling preserves packed LabPBR channels. Applies to both normal and specular channels.",
                    "Requires F3+T or a restart. Native rendering does not load these channels.")
            .translation("unrealtrainmod.configuration.pbrQuality")
            .defineEnum("pbrQuality", PbrQuality.LITE);

    public static final ModConfigSpec.BooleanValue ELIMINATE_CONTACT_FACES = BUILDER
            .comment("Eliminate opposite coplanar opaque rectangular contact faces within each IR vehicle object. Default true.",
                    "Preserves part transforms and original texture interpolation; applies to native and Iris rendering.",
                    "Intentional opposite-facing thin sheets may be removed. Disable and reload to restore the original mesh.",
                    "Requires F3+T or a restart.")
            .translation("unrealtrainmod.configuration.eliminateContactFaces")
            .define("eliminateContactFaces", true);

    public static final ModConfigSpec.BooleanValue VEHICLE_DECAL_OFFSET = BUILDER
            .comment("Preserve side stripes and lettering in LOD2 on fixed RTM and non-voxel IR vehicle bodies.",
                    "Bias detached opaque stripes and binary cutout labels in the main view. Requires F3+T or a restart.")
            .translation("unrealtrainmod.configuration.vehicleDecalOffset")
            .define("vehicleDecalOffset", true);

    public static final ModConfigSpec.IntValue VEHICLE_TEXTURE_PIXELS_MIB = BUILDER
            .comment("Soft CPU memory budget in MiB for decoded vehicle textures and Iris alpha variants. Default 256.",
                    "Idle pixels can be discarded and restored from the source. Active decodes and uploads may exceed the budget.",
                    "Applies without a resource reload.")
            .translation("unrealtrainmod.configuration.vehicleTexturePixelsMiB")
            .defineInRange("vehicleTexturePixelsMiB", 256, 16, 4096);

    public static final ModConfigSpec.IntValue BASE_TEXTURE_CACHE_MIB = BUILDER
            .comment("Soft GPU budget in MiB for package base textures and Iris alpha-derived textures. Allocated on first use.",
                    "Decoded vehicle pixels have a separate CPU budget. Does not include vanilla textures, GUI icons or PBR.")
            .translation("unrealtrainmod.configuration.baseTextureCacheMiB")
            .defineInRange("baseTextureCacheMiB", 512, 64, 4096);

    public static final ModConfigSpec.IntValue NATIVE_GEOMETRY_CACHE_MIB = BUILDER
            .comment("Soft GPU budget in MiB for on-demand native vehicle geometry and native previews.",
                    "Does not include Iris geometry or world track buffers. CPU model data remains loaded.")
            .translation("unrealtrainmod.configuration.nativeGeometryCacheMiB")
            .defineInRange("nativeGeometryCacheMiB", 512, 64, 4096);

    public static final ModConfigSpec.IntValue PBR_TEXTURE_CACHE_MIB = BUILDER
            .comment("Separate soft GPU budget in MiB for shared package normal and specular textures. Allocated on demand.")
            .translation("unrealtrainmod.configuration.pbrTextureCacheMiB")
            .defineInRange("pbrTextureCacheMiB", 256, 16, 4096);

    public static final ModConfigSpec.DoubleValue GPU_CACHE_RETENTION_SECONDS = BUILDER
            .comment("Minimum idle seconds before over-budget base textures, native vehicle geometry or PBR can be evicted.",
                    "Quick reloads may stay longer. Low free VRAM overrides idle times but protects current and previous frames.",
                    "Budgets and retention changes apply without reloading; active/recent resources may exceed soft budgets.")
            .translation("unrealtrainmod.configuration.gpuCacheRetentionSeconds")
            .defineInRange("gpuCacheRetentionSeconds", 10.0, 0.0, 60.0);

    public static final ModConfigSpec.DoubleValue TURNOUT_ANIMATION_DURATION_SECONDS = BUILDER
            .comment("Client-only full-stroke turnout animation duration in seconds. Zero switches immediately.",
                    "Nonzero changes apply to the next throw. Routes and interlocking still switch immediately.")
            .translation("unrealtrainmod.configuration.turnoutAnimationDurationSeconds")
            .defineInRange("turnoutAnimationDurationSeconds", 1.0, 0.0, 10.0);

    public static final ModConfigSpec.EnumValue<TranslucentRenderMode> TRANSLUCENT_RENDER_MODE = BUILDER
            .comment("Vehicle transparency for all profiles. AUTO selects PERFORMANCE.",
                    "PERFORMANCE groups static batches by material, avoiding per-frame triangle sorting and dynamic uploads.",
                    "Overlapping translucent surfaces may blend incorrectly in this mode.",
                    "SORTED orders triangles from far to near, with extra CPU work and native index or Iris vertex uploads.",
                    "Changes apply on the next relevant draw without a resource reload. Light overlays remain separate.")
            .translation("unrealtrainmod.configuration.translucentRenderMode")
            .defineEnum("translucentRenderMode", TranslucentRenderMode.AUTO);

    public static final ModConfigSpec.IntValue IRIS_GEOMETRY_CACHE_MIB = BUILDER
            .comment("Soft GPU geometry cache budget in MiB for Iris vehicles, static transparency, items and track parts.",
                    "Larger budgets reduce repeated uploads when looking between detailed models; memory is allocated on demand.",
                    "Active and recently used geometry may exceed this budget. PBR textures and the separate light cache are excluded.",
                    "Menus only prepare range descriptions; geometry uploads on first use. Changes apply without reloading models.")
            .translation("unrealtrainmod.configuration.irisGeometryCacheMiB")
            .defineInRange("irisGeometryCacheMiB", 1024, 64, 4096);

    public static final ModConfigSpec.IntValue IRIS_LIGHT_GEOMETRY_CACHE_MIB = BUILDER
            .comment("Independent soft GPU geometry budget in MiB for Iris RTM light overlays, allocated on demand.",
                    "Uses the same idle retention as base geometry. Changes apply without reloading models.")
            .translation("unrealtrainmod.configuration.irisLightGeometryCacheMiB")
            .defineInRange("irisLightGeometryCacheMiB", 256, 16, 4096);

    public static final ModConfigSpec.DoubleValue IRIS_GEOMETRY_CACHE_RETENTION_SECONDS = BUILDER
            .comment("Minimum idle time in seconds before Iris base or light geometry can be evicted over its own budget.",
                    "Quick reloads may stay longer. Low free VRAM can reclaim idle geometry even below budget.",
                    "Current and previous frame geometry is always protected, including when set to zero.",
                    "Changes apply without reloading models.")
            .translation("unrealtrainmod.configuration.irisGeometryCacheRetentionSeconds")
            .defineInRange("irisGeometryCacheRetentionSeconds", 10.0, 0.0, 60.0);

    public static final ModConfigSpec.BooleanValue LOG_VEHICLE_INSTANCING_STATS = BUILDER
            .comment("Log five-second vehicle render windows for world and preview queues separately.",
                    "Vehicle picking reports picks, tracked and candidate cars, boxes checked, hits, and mean/max CPU microseconds per pick.",
                    "Reports per-frame draw and instance counts, triangles multiplied by instance count, model counts,",
                    "instance bytes, and CPU entity/pose/submission/script/enqueue/opaque/translucent timings.",
                    "CPU scopes overlap: entity includes submission; submission includes scripts and enqueueing.",
                    "Separately samples opaque and translucent GPU timeline spans every 16 pass calls without waiting.",
                    "GPU spans include instance uploads and possible idle gaps; they are not full-frame GPU times.",
                    "Reports native range-merge phase timings, workload and workspace growth without rescanning geometry.",
                    "Iris reports separate main/shadow material and shader state counts, CPU scope phases and sampled GPU direct-range times.",
                    "Iris shadow windows report train LOD, part and model totals, fallbacks, and sampled pass, vehicle and track GPU spans.",
                    "Iris state counts include actual buffer binds, requested/saved binds and window totals for preparation pool growth.",
                    "Iris opaque diagnostics compare pose runs before grouping with exact per-material pose/light groups.",
                    "Iris also reports actual opaque range calls before/after merging, merge CPU cost, and shared buffer uploads/residency.",
                    "Opaque range counts remain separate from actual API calls; multi-draw reports calls, covered ranges and saved calls.",
                    "Once per warmed-up main/shadow window, samples one train's buffer/source/range layout without scanning vertices.",
                    "Iris GPU samples cover one direct vehicle range, not an entire view or the shader pack's full frame.",
                    "IR loading reports static/animated batch layout and transform-group composition while enabled.",
                    "Vehicle batch potential estimates additional opaque calls that could be merged by geometry and texture layout.",
                    "Vehicle queue comparison estimates cross-train merges using both strict and unwrapped Iris buffer identities.",
                    "Vehicle reorder potential simulates opaque reordering across vehicles with intact Iris MultiDraw calls.",
                    "Vehicle part culling reports skipped parts and opaque triangles, final GPU calls and CPU cost.",
                    "Vehicle visibility potential samples the remaining opaque ranges in native and Iris world views.",
                    "Vehicle Hi-Z reports native and Iris main-pass occlusion, adaptive activation and indirect draws.",
                    "Iris translucent batching preserves surface order. Compare with -Dunrealtrainmod.vehicleTranslucentBatching=false.",
                    "Vehicle light layers report draw cost, skip reasons, repeated geometry and GPU-culled triangles.",
                    "Use -Dunrealtrainmod.vehicleLightHiZ=auto, on or off. Disabling vehicleMainHiZ also disables lamp culling.",
                    "Use -Dunrealtrainmod.vehicleTranslucentStats=false or -Dunrealtrainmod.vehicleLightStats=false to disable the respective diagnostics.",
                    "Vehicle MDI compares native opaque GPU calls before and after batching. Use -Dunrealtrainmod.vehicleMdi=false to disable.",
                    "Vehicle MDI plan and Vehicle VAO report batch selection, state switching, binding and cleanup costs.",
                    "Set -Dunrealtrainmod.vehicleMdiPlan=auto, legacy or unified. Override the shared VAO with -Dunrealtrainmod.vehicleSharedVao=true or false.",
                    "Use -Dunrealtrainmod.vehicleMainHiZ=auto, on or off. Iris shadows are diagnostic only.",
                    "Frame performance includes frame intervals, CPU wall time before swap and sampled GPU spans with percentiles.",
                    "Disabling skips counters/timing and releases queries at the next vehicle queue frame.")
            .translation("unrealtrainmod.configuration.logVehicleInstancingStats")
            .define("logVehicleInstancingStats", false);

    public static final ModConfigSpec.BooleanValue LOG_ITEM_RENDER_STATS = BUILDER
            .comment("Log five-second static item rendering windows for GUI, hand and world contexts.",
                    "Reports screenshot hits/generation, native/Iris GPU draws, triangles, standard fallbacks and CPU submission time.",
                    "Also splits paths and fallback reasons by display context and main/shadow view.",
                    "Screenshot generation includes readback/upload; these counters are not GPU timings or full-frame measurements.")
            .translation("unrealtrainmod.configuration.logItemRenderStats")
            .define("logItemRenderStats", false);

    public static final ModConfigSpec.BooleanValue LOG_NATIVE_TURNOUT_LOADING = BUILDER
            .comment("Log detailed native turnout/scissors loading stages independently of track render statistics.",
                    "Includes layout solving, geometry caches, page packing, uploads and first draw submission.",
                    "CPU/API timings are not GPU completion times. Enable before entering a world or reloading resources.")
            .translation("unrealtrainmod.configuration.logNativeTurnoutLoading")
            .define("logNativeTurnoutLoading", false);

    public static final ModConfigSpec.BooleanValue LOG_TRACK_RENDER_STATS = BUILDER
            .comment("Log lightweight track render statistics in roughly five-second windows.",
                    "Also reports construction instruments separately: native/Iris/fallback parts, draws, triangles,",
                    "native uploads, CPU submission time and fallback reasons; excludes preview lines and text.",
                    "Reports per-frame chunk visits, candidate/visible/empty/pending meshes, draw calls split by",
                    "native or rail-model geometry and by segment or assembly, submitted vertices and triangles,",
                    "builds, VBO uploads and bytes, render type setups, shader binds, program switches, sampled",
                    "light positions, and CPU time for the whole track stage and its sub-phases, including grouping.",
                    "Also reports stored vertex records, static vertex/index bytes, separate UV2 light bytes, and chunk/material",
                    "range counts before/after merging, actual saved calls, multi-draw coverage, shared page builds and residency.",
                    "Labels the fixed bufferMode=sharedPages and reports the actual statistics window duration.",
                    "Also samples the track GPU timeline span every 16 frames using nonblocking timestamps,",
                    "excluding builds, static uploads and empty frames; motion samples include streaming uploads.",
                    "Separates stationary and animated GPU samples, and reports turnout/JS/part/streaming metrics.",
                    "Native turnout potential compares regional pages with instance runs and reports selected strategies.",
                    "Rail Hi-Z tracks R3/R4, IR and RTM separately. Use -Dunrealtrainmod.railMainHiZ=auto, on or off.",
                    "Rail MDI compares indirect batching for ordinary rails. Use -Dunrealtrainmod.railMdi=false to disable.",
                    "Use -Dunrealtrainmod.packRailMdi=false or -Dunrealtrainmod.packRailHiZ=false to exclude IR and RTM only.",
                    "Frame performance includes frame intervals, CPU wall time before swap and sampled GPU spans with percentiles.",
                    "CPU times are submission costs; GPU spans are not full-frame times or pure shader activity.",
                    "Disabling skips counters and timing and releases the GPU queries on the next track pass.")
            .translation("unrealtrainmod.configuration.logTrackRenderStats")
            .define("logTrackRenderStats", false);

    public static final ModConfigSpec.BooleanValue LOG_TRACK_LOD_DETAILS = BUILDER
            .comment("Sample ordinary track LOD by segment and chunk in the main view every five seconds.",
                    "Prepares missing comparison meshes in the background to report all three triangle counts.")
            .translation("unrealtrainmod.configuration.logTrackLodDetails")
            .define("logTrackLodDetails", false);

    public static final ModConfigSpec.BooleanValue SHOW_ACTIVATION_WARNING = BUILDER
            .comment("Show a flashing authentication key prompt in the top-left corner of the HUD.",
                    "Visual effect only; no activation is required.")
            .translation("unrealtrainmod.configuration.showActivationWarning")
            .define("showActivationWarning", false);

    private static final ModConfigSpec.BooleanValue QUALITY_MIGRATED = BUILDER
            .comment("Internal one-time migration of legacy LOD and transparency defaults. Leave enabled.")
            .define("qualityDefaultsMigrated", false);

    public static final ModConfigSpec SPEC = BUILDER.build();

    public static void migrateQualityDefaults() {
        if (QUALITY_MIGRATED.getAsBoolean()) return;
        // Legacy files always used an explicit transparency mode, even if the preset ignored it.
        // CUSTOM already applied the saved values. Keep those choices on upgrade.
        if (GPU_MEMORY_PROFILE.get() != MemoryProfile.CUSTOM
                && TRANSLUCENT_RENDER_MODE.get() != TranslucentRenderMode.AUTO) {
            if (VEHICLE_LOD_DISTANCE_SCALE.getAsDouble() == 1) VEHICLE_LOD_DISTANCE_SCALE.set(0.0);
            if (TRACK_LOD_DISTANCE_SCALE.getAsDouble() == 1) TRACK_LOD_DISTANCE_SCALE.set(0.0);
            if (TRANSLUCENT_RENDER_MODE.get() == TranslucentRenderMode.PERFORMANCE) {
                TRANSLUCENT_RENDER_MODE.set(TranslucentRenderMode.AUTO);
            }
        }
        QUALITY_MIGRATED.set(true);
        SPEC.save();
    }

    private ClientConfig() {}
}
