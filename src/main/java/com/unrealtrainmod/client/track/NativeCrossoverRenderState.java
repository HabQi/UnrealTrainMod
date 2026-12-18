/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.NativeCrossoverLayout;
import java.util.LinkedHashMap;
import java.util.Map;

/** Each control owns two endpoint caches; all fixed ranges join the normal shared static pages. */
final class NativeCrossoverRenderState implements AutoCloseable {
    final NativeCrossoverLayout layout;
    NativeTurnoutLoading.Trace loading;
    final Map<String, NativeTurnoutRenderState> switches = new LinkedHashMap<>();
    private final NativeCrossoverMeshes fixed, far;
    final Map<Long, TrackPreparation.Mesh> distant;
    NativeCrossoverRenderState(NativeCrossoverLayout layout, ClientRailModelManager.Model model, TrackStaticBuffers buffers) {
        this.layout = layout;
        loading = NativeTurnoutLoading.current();
        var sources = NativeTurnoutModels.sources(model.parts());
        fixed = new NativeCrossoverMeshes(layout, sources);
        try {
            far = model.nativeLod().isEmpty() ? fixed
                    : new NativeCrossoverMeshes(layout, NativeTurnoutModels.lodSources(sources, model.nativeLod()));
        } catch (RuntimeException | Error failure) { fixed.close(); throw failure; }
        try {
            fixed.prepareChunks();
            if (far != fixed) far.prepareChunks();
            distant = buffers == TrackStaticBuffers.WORLD ? NativeCrossoverMeshes.distantChunks(layout, model.nativeDistant()) : Map.of();
            for (var entry : fixed.switches().entrySet()) {
                try (var operation = NativeTurnoutLoading.open(loading, "geometry/control/"+entry.getKey())) {
                    switches.put(entry.getKey(), new NativeTurnoutRenderState(entry.getValue(), fixed.sources(),
                            far == fixed ? Map.of() : far.sources(), buffers));
                }
            }
        } catch (RuntimeException | Error failure) { close(); throw failure; }
    }
    void attachLoading(NativeTurnoutLoading.Trace trace) {
        loading = trace; switches.values().forEach(value -> value.attachLoading(trace));
    }
    NativeCrossoverMeshes meshes() { return fixed; }
    NativeCrossoverMeshes farMeshes() { return far; }
    void removeChunk(long chunk) {
        switches.values().forEach(value -> value.removeChunk(chunk));
    }
    void invalidateGpu() { switches.values().forEach(NativeTurnoutRenderState::invalidateGpu); }
    @Override public void close() {
        switches.values().forEach(NativeTurnoutRenderState::close); switches.clear();
        if (far != fixed) far.close();
        fixed.close();
    }
}
