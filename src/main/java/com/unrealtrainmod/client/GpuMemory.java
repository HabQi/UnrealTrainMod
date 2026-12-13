/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.unrealtrainmod.client.ClientConfig.MemoryProfile;
import java.util.Locale;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.NVXGPUMemoryInfo;
import org.slf4j.LoggerFactory;
import oshi.SystemInfo;

/** Profile selection never writes the individual settings. Only the render thread queries GL. */
public final class GpuMemory {
    public static final long MIB = 1L << 20;
    private static final long SECOND = 1_000_000_000L;
    private record Tier(int[] budgets, int retention, double lod) {}
    private static final Tier LOW = new Tier(new int[]{384, 128, 0, 768, 128, 128}, 5, 0.75);
    private static final Tier MEDIUM = new Tier(new int[]{512, 256, 128, 896, 128, 128}, 8, 0.875);
    private static final Tier LARGE = new Tier(new int[]{768, 384, 192, 1024, 192, 192}, 10, 1);
    private static final Tier HIGH = new Tier(new int[]{1024, 512, 256, 1280, 256, 256}, 15, 1);
    private static volatile MemoryProfile detected = MemoryProfile.VRAM_6GB;
    static String renderer = "unknown", source = "fallback", reason = "normal";
    static long capacityMiB, availableMiB = -1, recoveries;
    private static boolean nvx;
    private static long recoveryStart;
    private static final long[] since = new long[4];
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
        detected = capacityMiB >= 16384 ? MemoryProfile.VRAM_16GB
                : capacityMiB >= 12288 ? MemoryProfile.VRAM_12GB
                : capacityMiB >= 8192 ? MemoryProfile.VRAM_8GB : MemoryProfile.VRAM_6GB;
        LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                "GPU={} dedicated={}MiB source={} auto={} belowMinimum={}", renderer, capacityMiB,
                source, detected, capacityMiB > 0 && capacityMiB < 6144);
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    static MemoryProfile profile() {
        var selected = ClientConfig.GPU_MEMORY_PROFILE.get();
        return selected == MemoryProfile.AUTO ? detected : selected;
    }

    private static Tier tier() {
        return switch (profile()) {
            case VRAM_6GB -> LOW;
            case VRAM_8GB -> MEDIUM;
            case VRAM_12GB -> LARGE;
            case VRAM_16GB -> HIGH;
            case CUSTOM -> null;
            case AUTO -> throw new IllegalStateException();
        };
    }

    public static boolean low() { return profile() == MemoryProfile.VRAM_6GB; }
    public static int textureSize() {
        return profile() == MemoryProfile.CUSTOM ? ClientConfig.MAX_PACKAGE_TEXTURE_SIZE.get() : low() ? 1024 : 2048;
    }
    public static ClientConfig.PbrQuality pbr() {
        return profile() == MemoryProfile.CUSTOM ? ClientConfig.PBR_QUALITY.get()
                : low() ? ClientConfig.PbrQuality.OFF : ClientConfig.PbrQuality.LOW;
    }
    public static boolean shadowLod() {
        return profile() != MemoryProfile.CUSTOM || ClientConfig.IRIS_VEHICLE_SHADOW_LOD.getAsBoolean();
    }
    public static ClientConfig.TranslucentRenderMode transparency() {
        return profile() == MemoryProfile.CUSTOM ? ClientConfig.TRANSLUCENT_RENDER_MODE.get()
                : ClientConfig.TranslucentRenderMode.PERFORMANCE;
    }
    public static double lod(boolean track) {
        Tier tier = tier();
        if (tier == null) return (track ? ClientConfig.TRACK_LOD_DISTANCE_SCALE : ClientConfig.VEHICLE_LOD_DISTANCE_SCALE).get();
        return critical() ? 0.5 : tier.lod;
    }
    public static double retention(boolean iris) {
        Tier tier = tier();
        return tier != null ? tier.retention : (iris ? ClientConfig.IRIS_GEOMETRY_CACHE_RETENTION_SECONDS
                : ClientConfig.GPU_CACHE_RETENTION_SECONDS).get();
    }
    public static long limit(GpuResidency.Kind kind) {
        if (kind == GpuResidency.Kind.FIXED) return 0;
        Tier tier = tier();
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
    static int pressure() { return pressure; }
    public static boolean constrained() { return pressure >= 2; }
    public static boolean critical() { return pressure == 3; }

    static long recoveryTarget(long budget) { return (budget * 85 - 1) / 100; }

    static boolean thumbnailAllowed(boolean selectedPreview) {
        if (!constrained()) return true;
        return recoveryStart != 0 || selectedPreview && (availableMiB < 0 || availableMiB >= 768);
    }

    static void sample(long now, long bytes, long budget) {
        var selected = profile();
        if (selected != last) {
            pressure = 0;
            recoveryStart = 0;
            java.util.Arrays.fill(since, 0);
            reason = "normal";
            last = selected;
        }
        if (nvx) {
            int free = GL11.glGetInteger(NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX);
            availableMiB = free >= 0 && free / 1024L <= capacityMiB ? free / 1024L : -1;
        }
        int demand = bytes * 6 >= budget * 8 ? 3 : bytes * 6 >= budget * 7 ? 2 : bytes >= budget ? 1 : 0;
        int previous = pressure;
        for (int i = 1; i <= 3; i++) {
            if (demand < i) since[i] = 0;
            else if (since[i] == 0) since[i] = now;
            else if (now - since[i] >= 3 * SECOND && pressure < i) {
                pressure = i;
                reason = "managed-bytes";
            }
        }
        if (availableMiB >= 0 && availableMiB < 512) {
            pressure = 3;
            reason = "low-free-vram";
        }
        if (pressure > 0 && bytes <= recoveryTarget(budget) && (availableMiB < 0 || availableMiB >= 768)) {
            if (recoveryStart == 0) recoveryStart = now;
            if (now - recoveryStart >= 15 * SECOND) {
                pressure--;
                recoveries++;
                recoveryStart = now;
                reason = pressure == 0 ? "normal" : "recovering";
            }
        } else recoveryStart = 0;
        if (previous != pressure) LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                "GPU pressure {} -> {} reason={} managed={}B budget={}B free={}MiB",
                previous, pressure, reason, bytes, budget, availableMiB);
    }
}
