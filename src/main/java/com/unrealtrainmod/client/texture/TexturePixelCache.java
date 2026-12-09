/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.texture;

import com.unrealtrainmod.client.ClientConfig;
import java.util.LinkedHashSet;
import java.util.function.LongSupplier;
import org.slf4j.LoggerFactory;

/** Render-thread residency for CPU pixels that can be restored on demand. */
public final class TexturePixelCache {
    static final TexturePixelCache VEHICLE = new TexturePixelCache("Vehicle", () -> (long)ClientConfig.VEHICLE_TEXTURE_PIXELS_MIB.get() << 20);
    static final TexturePixelCache RAIL = new TexturePixelCache("Rail", () -> 32L << 20);
    private static long lastLog = System.nanoTime();
    private final LinkedHashSet<MaterialTexture> resident = new LinkedHashSet<>();
    private final String label;
    private final LongSupplier budget;
    private long bytes, peak, evictions, evictedBytes, restores, restoredBytes, restoreNanos, failures;

    private TexturePixelCache(String label, LongSupplier budget) {
        this.label = label;
        this.budget = budget;
    }

    String label() { return label; }

    void loaded(MaterialTexture texture, long size) {
        resident.add(texture);
        bytes += size;
        peak = Math.max(peak, bytes);
    }

    void used(MaterialTexture texture) {
        if (resident.remove(texture)) resident.add(texture);
    }

    void released(MaterialTexture texture) {
        if (resident.remove(texture)) bytes -= texture.pixelBytes();
    }

    void restored(long size, long nanos) { restores++; restoredBytes += size; restoreNanos += nanos; }
    void failed() { failures++; }

    public static void trim() {
        VEHICLE.trimToBudget();
        RAIL.trimToBudget();
    }

    private void trimToBudget() {
        long limit = budget.getAsLong();
        if (bytes <= limit) return;
        var entries = resident.iterator();
        while (bytes > limit && entries.hasNext()) {
            var texture = entries.next();
            if (!texture.pixelsIdle()) continue;
            long size = texture.pixelBytes();
            entries.remove();
            bytes -= size;
            evictions++;
            evictedBytes += size;
            texture.discardPixels();
        }
    }

    public static void endFrame() {
        trim();
        long now = System.nanoTime();
        if (now - lastLog < 5_000_000_000L) return;
        boolean enabled = ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean() || ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
        VEHICLE.finishWindow(enabled);
        RAIL.finishWindow(enabled);
        lastLog = now;
    }

    private void finishWindow(boolean enabled) {
        if (enabled) {
            LoggerFactory.getLogger("UnrealTrainMod/TexturePixels").info(
                    "{} texture pixels: resident={}B/{}B entries={} windowPeak={}B restored={} restoredBytes={}B failures={} evictions={} evicted={}B decodeCpu={}ms",
                    label, bytes, budget.getAsLong(), resident.size(), peak, restores, restoredBytes, failures, evictions, evictedBytes,
                    restoreNanos / 1_000_000.0);
        }
        peak = bytes;
        evictions = evictedBytes = restores = restoredBytes = restoreNanos = failures = 0;
    }
}
