/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;

/** The assembled far tier owns separate pages; all controls share one selected tier per frame. */
final class NativeAssemblyLod implements AutoCloseable {
    private static final double ENTER_SQUARED = 64 * 64, EXIT_SQUARED = 48 * 48;
    final Map<Long, TrackStaticMesh> fixed = new LinkedHashMap<>();
    boolean active;
    private boolean requested, movingPrepared, failed;
    private ModelPreparation.Ticket<Prepared> pending;

    private record Prepared(Map<Long, RailTrackMeshData> fixed, Map<NativeTurnoutRenderState, NativeMovingRailLod> moving)
            implements AutoCloseable {
        long bytes() { return fixed.values().stream().mapToLong(TrackPreparation::size).sum(); }
        @Override public void close() { moving.values().forEach(NativeMovingRailLod::close); }
    }

    boolean requestDetail(double distanceSquared) {
        requested = requested ? distanceSquared > EXIT_SQUARED : distanceSquared >= ENTER_SQUARED;
        return requested;
    }

    void request(ClientTrackCache.AssemblyEntry entry, ClientRailModelManager.Model model, Set<Long> chunks,
                 List<NativeTurnoutRenderState> controls) {
        if (pending != null || failed || chunks.isEmpty()) return;
        var missing = new LinkedHashSet<>(chunks);
        missing.removeAll(fixed.keySet());
        var moving = movingPrepared ? List.<NativeTurnoutRenderState>of() : List.copyOf(controls);
        if (missing.isEmpty() && moving.isEmpty()) return;
        var turnout = entry.nativeState;
        var crossover = entry.crossoverState;
        var diamond = entry.diamondState;
        var doubleSlip = entry.doubleSlipState;
        var alternatives = model.nativeLod();
        var job = ModelPreparation.geometry(() -> {
            var result = new Prepared(new LinkedHashMap<>(), new LinkedHashMap<>());
            try {
                for (long chunk : missing) {
                    var data = turnout != null ? turnout.buildLodData(chunk, alternatives)
                            : crossover != null ? crossover.meshes().buildLodData(chunk, alternatives)
                            : diamond != null ? diamond.buildLodData(chunk, alternatives)
                            : doubleSlip.buildLodData(chunk, alternatives);
                    result.fixed().put(chunk, data);
                }
                for (var control : moving) result.moving().put(control, control.prepareLod());
                return result;
            } catch (RuntimeException | Error failure) {
                result.close();
                throw failure;
            }
        }, Prepared::bytes, Prepared::close);
        if (job == null) return;
        pending = job;
        job.whenReady(() -> {
            try {
                var result = job.take();
                result.moving().forEach(NativeTurnoutRenderState::installLod);
                movingPrepared = true;
                result.fixed().forEach((chunk, data) -> {
                    if (entry.chunks.contains(chunk)) {
                        var mesh = new RailTrackGpuMesh(data, TrackStaticMesh.PageDomain.REDUCED_TURNOUT);
                        fixed.put(chunk, mesh);
                        NativeTurnoutLoading.associate(mesh, entry.loading);
                    }
                });
            } catch (RuntimeException exception) {
                failed = true;
                LoggerFactory.getLogger(NativeAssemblyLod.class).warn("Cannot prepare far-detail R11 assembly {}", entry.data.id(), exception);
            } finally { job.close(); pending = null; }
        });
    }

    boolean covers(Set<Long> chunks) { return movingPrepared && fixed.keySet().containsAll(chunks); }

    void removeChunk(long chunk) {
        var mesh = fixed.remove(chunk);
        if (mesh != null) mesh.close();
    }

    void releaseGpu() { fixed.values().forEach(TrackStaticMesh::close); }

    @Override public void close() {
        if (pending != null) { pending.close(); pending = null; }
        releaseGpu(); fixed.clear();
        active = requested = movingPrepared = failed = false;
    }
}
