/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import java.util.LinkedHashMap;
import java.util.Map;

/** World preparation supplies the far pages; every view uses the same selected tier per frame. */
final class AssemblyLod implements AutoCloseable {
    final Map<Long, TrackStaticMesh> fixed = new LinkedHashMap<>();
    boolean active;
    private boolean requested;

    boolean requestDetail(double distanceSquared, double enterSquared, double exitSquared) {
        requested = distanceSquared >= (requested ? exitSquared : enterSquared);
        return requested;
    }

    void removeChunk(long chunk) {
        var mesh = fixed.remove(chunk);
        if (mesh != null) mesh.close();
    }

    void releaseGpu() { fixed.values().forEach(TrackStaticMesh::close); }

    @Override public void close() {
        releaseGpu(); fixed.clear();
        active = requested = false;
    }
}
