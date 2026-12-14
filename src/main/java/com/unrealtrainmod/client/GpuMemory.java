/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.unrealtrainmod.client.ClientConfig.MemoryProfile;
import com.unrealtrainmod.client.ClientConfig.PbrQuality;
import java.util.Locale;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.NVXGPUMemoryInfo;
import org.slf4j.LoggerFactory;
import oshi.SystemInfo;

/** Profile selection never writes the individual settings. Only the render thread queries GL. */
public final class GpuMemory {
    public static final long MIB = 1L << 20;
    // NVX reports usable dedicated storage. Firmware may reserve part of the nominal size.
    private static final int CAPACITY_TOLERANCE_MIB = 256;
    private static final long SECOND = 1_000_000_000L;
    private record Tier(int[] budgets, int uploadMiB, int retention, double lod) {}
    private static final Tier LOW = new Tier(new int[]{640, 64, 64, 896, 128, 128}, 128, 5, 0.75);
    private static final Tier MEDIUM = new Tier(new int[]{832, 256, 128, 1088, 128, 128}, 192, 8, 0.875);
    private static final Tier LARGE = new Tier(new int[]{1152, 384, 192, 1216, 192, 192}, 256, 10, 1);
    private static final Tier HIGH = new Tier(new int[]{1536, 512, 256, 1536, 256, 256}, 384, 15, 1);
    private static volatile MemoryProfile detected = MemoryProfile.VRAM_6GB;
    static String renderer = "unknown", source = "fallback", reason = "normal";
    static long capacityMiB, availableMiB = -1, recoveries;
    private static boolean nvx;
    private static final int RECOVER_FREE_MIB = 768;
    private static long overSince, highSince;
    static int budgetPressure;
    private static int pressure;
    private static MemoryProfile last;

    private GpuMemory() {}

    public static void detect() {
        renderer = GL11.glGetString(GL11.GL_RENDERER);
        nvx = GL.getCapabilities().GL_NVX_gpu_memory_info;
        if (nvx) {
            capacityMiB = GL11.glGetInteger(NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX) / 1024L;
            if (capacityMiB > 0) source = "NVX";
            else nvx = false;
        }
        if (!nvx) {
            try {
                String name = normalize(renderer);
                var cards = new SystemInfo().getHardware().getGraphicsCards().stream().filter(card -> {
                    String id = normalize(card.getName());
                    return !id.isEmpty() && (name.equals(id) || name.startsWith(id + " "));
                }).toList();
                if (cards.size() == 1 && cards.getFirst().getVRam() > 0) {
                    capacityMiB = cards.getFirst().getVRam() / MIB;
                    source = "OSHI";
                } else source = "fallback-unmatched-or-ambiguous";
            } catch (RuntimeException | LinkageError ex) {
                source = "fallback-unavailable";
                LoggerFactory.getLogger(GpuMemory.class).warn("Cannot identify graphics memory", ex);
            }
        }
        long nominal = capacityMiB + CAPACITY_TOLERANCE_MIB;
        detected = nominal >= 16384 ? MemoryProfile.VRAM_16GB
                : nominal >= 12288 ? MemoryProfile.VRAM_12GB
                : nominal >= 8192 ? MemoryProfile.VRAM_8GB : MemoryProfile.VRAM_6GB;
        LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                "GPU={} dedicated={}MiB source={} auto={} belowMinimum={}", renderer, capacityMiB,
                source, detected, capacityMiB > 0 && nominal < 6144);
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    static MemoryProfile profile() {
        var selected = ClientConfig.GPU_MEMORY_PROFILE.get();
        return selected == MemoryProfile.AUTO ? detected : selected;
    }

    private static Tier tier(MemoryProfile profile) {
        return switch (profile) {
            case VRAM_6GB -> LOW;
            case VRAM_8GB -> MEDIUM;
            case VRAM_12GB -> LARGE;
            case VRAM_16GB -> HIGH;
            case CUSTOM -> null;
            case AUTO -> throw new IllegalStateException();
        };
    }

    public static boolean low() { return profile() == MemoryProfile.VRAM_6GB; }
    // CUSTOM keeps its own cache sizes. LOD and upload concurrency follow detected hardware.
    private static Tier hardwareTier() {
        var selected = profile();
        return tier(selected == MemoryProfile.CUSTOM ? detected : selected);
    }

    static long uploadLimit() { return hardwareTier().uploadMiB * MIB; }

    public static int textureSize() {
        return ClientConfig.MAX_PACKAGE_TEXTURE_SIZE.getAsInt();
    }

    public static PbrQuality pbr() {
        return ClientConfig.PBR_QUALITY.get();
    }

    public static boolean shadowLod() {
        return ClientConfig.IRIS_VEHICLE_SHADOW_LOD.getAsBoolean();
    }

    public static ClientConfig.TranslucentRenderMode transparency() {
        var value = ClientConfig.TRANSLUCENT_RENDER_MODE.get();
        return value == ClientConfig.TranslucentRenderMode.AUTO ? ClientConfig.TranslucentRenderMode.PERFORMANCE : value;
    }

    public static double lod(boolean track) {
        double value = (track ? ClientConfig.TRACK_LOD_DISTANCE_SCALE : ClientConfig.VEHICLE_LOD_DISTANCE_SCALE).getAsDouble();
        if (value > 0) return Math.max(0.25, value);
        return critical() ? 0.5 : hardwareTier().lod;
    }

    static void logResourceQuality() {
        LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                "Resource quality: profile={} baseLimit={} pbrQuality={} pbrBudgetMiB={} vehicleLod={} trackLod={} shadowLod={} transparency={}",
                profile(), textureSize(), pbr(), limit(GpuResidency.Kind.PBR) / MIB, lod(false), lod(true),
                shadowLod(), transparency());
    }

    public static double retention(boolean iris) {
        Tier tier = tier(profile());
        return tier != null ? tier.retention : (iris ? ClientConfig.IRIS_GEOMETRY_CACHE_RETENTION_SECONDS
                : ClientConfig.GPU_CACHE_RETENTION_SECONDS).get();
    }
    public static long limit(GpuResidency.Kind kind) {
        if (kind == GpuResidency.Kind.FIXED) return 0;
        Tier tier = tier(profile());
        if (tier != null) return MIB * tier.budgets[kind.ordinal()];
        return MIB * switch (kind) {
            case BASE_TEXTURE -> ClientConfig.BASE_TEXTURE_CACHE_MIB.get();
            case NATIVE_GEOMETRY -> ClientConfig.NATIVE_GEOMETRY_CACHE_MIB.get();
            case PBR -> ClientConfig.PBR_TEXTURE_CACHE_MIB.get();
            case IRIS -> ClientConfig.IRIS_GEOMETRY_CACHE_MIB.get();
            case LIGHT -> ClientConfig.IRIS_LIGHT_GEOMETRY_CACHE_MIB.get();
            case TRACK -> ClientConfig.TRACK_GEOMETRY_CACHE_MIB.get();
            case FIXED -> 0;
        };
    }
    /** Part of the managed budget, never an additional allocation. */
    static long previewLimit() {
        return switch (profile()) {
            case VRAM_6GB -> 96 * MIB;
            case VRAM_8GB -> 128 * MIB;
            case VRAM_12GB -> 192 * MIB;
            case VRAM_16GB -> 256 * MIB;
            case CUSTOM -> Math.min(256 * MIB, limit(GpuResidency.Kind.NATIVE_GEOMETRY));
            case AUTO -> throw new IllegalStateException();
        };
    }
    static int pressure() { return pressure; }
    public static boolean constrained() { return pressure >= 2; }
    public static boolean critical() { return pressure == 3; }

    static long highBudget(long budget) { return budget * 7 / 6; }

    /** Only a measured shortage can bypass idle retention. Keep the hysteresis across profile changes. */
    static long sampleShortfall() {
        if (!nvx) return 0;
        int free = GL11.glGetInteger(NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX);
        availableMiB = free >= 0 && free / 1024L <= capacityMiB ? free / 1024L : -1;
        if (availableMiB < 0 || availableMiB >= (critical() ? RECOVER_FREE_MIB : 512)) return 0;
        return (RECOVER_FREE_MIB - availableMiB) * MIB;
    }

    static void updatePressure(long now, long bytes, long budget, boolean lowVram) {
        int previous = pressure;
        var selected = profile();
        if (selected != last) {
            overSince = highSince = 0;
            last = selected;
        }
        // Debounce increases only. Ordinary trimming stops at the budget, so recovery must too.
        if (bytes <= budget) overSince = 0;
        else if (overSince == 0) overSince = now;
        if (bytes < highBudget(budget)) highSince = 0;
        else if (highSince == 0) highSince = now;
        budgetPressure = highSince != 0 && now - highSince >= 3 * SECOND ? 2
                : overSince != 0 && now - overSince >= 3 * SECOND ? 1 : 0;

        pressure = lowVram ? 3 : budgetPressure;
        reason = lowVram ? "low-free-vram" : budgetPressure > 0 ? "managed-bytes" : "normal";
        if (pressure < previous) recoveries++;
        if (previous != pressure) LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                "GPU pressure {} -> {} reason={} budgetPressure={} managed={}B budget={}B free={}MiB",
                previous, pressure, reason, budgetPressure, bytes, budget, availableMiB);
    }
}
