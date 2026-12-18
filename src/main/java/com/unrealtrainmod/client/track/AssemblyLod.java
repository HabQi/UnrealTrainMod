/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Fixed tiers select per view. Animated blades and distant targets share geometry but may be ready at different tiers. */
final class AssemblyLod implements AutoCloseable {
    final Map<Long, TrackStaticMesh> fixed = new LinkedHashMap<>();
    final Map<Long, TrackStaticMesh> distant = new LinkedHashMap<>();
    private int mainTier, shadowTier;
    int mainActive = -1, shadowActive = -1;

    boolean movingReduced, targetReduced;
    private boolean movingRequested;

    boolean requestMovingDetail(double distanceSquared, double enterSquared, double exitSquared) {
        movingRequested = distanceSquared >= (movingRequested ? exitSquared : enterSquared);
        return movingRequested;
    }

    int select(boolean shadow, double distanceSquared) {
        if (shadow) return shadowTier = ClientTrackCache.trackTier(true, shadowTier, distanceSquared);
        return mainTier = ClientTrackCache.trackTier(false, mainTier, distanceSquared);
    }

    boolean requestedDistant(boolean shadow) {
        return (shadow ? shadowTier : mainTier) == 2;
    }

    // R11 parts can change chunk ownership after simplification. Fall back as one assembly.
    int nativeTier(Set<Long> chunks, int target) {
        while (target > 0) {
            var meshes = target == 2 ? distant : fixed;
            boolean available = true;
            for (long chunk : chunks) {
                var mesh = meshes.get(chunk);
                if (mesh == null || TrackStaticBuffers.WORLD.failed(mesh)) {
                    available = false;
                    break;
                }
            }
            if (available) break;
            target--;
        }
        return target;
    }

    TrackStaticMesh customReduced(long chunk, int tier) {
        if (tier == 2) {
            var proxy = distant.get(chunk);
            if (proxy != null && !TrackStaticBuffers.WORLD.failed(proxy)) return proxy;
        }
        var mesh = fixed.get(chunk);
        return mesh != null && !TrackStaticBuffers.WORLD.failed(mesh) ? mesh : null;
    }

    void removeChunk(long chunk) {
        var mesh = fixed.remove(chunk);
        if (mesh != null) mesh.close();
        mesh = distant.remove(chunk);
        if (mesh != null) mesh.close();
    }

    void releaseGpu() {
        mainActive = shadowActive = -1;
        distant.values().forEach(TrackStaticMesh::close);
        fixed.values().forEach(TrackStaticMesh::close);
    }

    @Override public void close() {
        releaseGpu(); fixed.clear(); distant.clear();
        mainTier = shadowTier = 0;
        movingReduced = targetReduced = movingRequested = false;
    }
}
