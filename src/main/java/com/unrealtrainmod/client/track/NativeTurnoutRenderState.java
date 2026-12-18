/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.ChunkPos;

/** CPU sources and endpoint variants survive backend changes; timelines remain control-owned. */
final class NativeTurnoutRenderState implements AutoCloseable {
    final NativeTurnoutLayout layout;
    final RailPartRenderer parts;
    NativeTurnoutLoading.Trace loading;
    private final Tier full, far;
    private Tier distant;
    private final TrackStaticBuffers buffers;
    private final Endpoint[] endpoints = new Endpoint[4];
    private final TrackPartSnapshot[] poses = new TrackPartSnapshot[2];
    private record Tier(Map<NativeTurnoutLayout.Part, List<Source>> sources, List<NativeTurnoutMeshes.PreparedPart> moving,
                        Map<Long, List<NativeTurnoutMeshes.PreparedPart>> fixed) {
        static Tier prepare(NativeTurnoutLayout layout, Map<String, List<Source>> originals) {
            var sources = NativeTurnoutMeshes.prepare(layout, originals);
            try {
                var moving = new ArrayList<NativeTurnoutMeshes.PreparedPart>();
                for (var part : layout.parts()) if (part.moving())
                    moving.add(new NativeTurnoutMeshes.PreparedPart(part, sources.get(part)));
                return new Tier(sources, List.copyOf(moving), NativeTurnoutMeshes.fixedParts(layout, sources));
            } catch (RuntimeException | Error failure) {
                NativeTurnoutMeshes.release(sources);
                throw failure;
            }
        }
        void release() { NativeTurnoutMeshes.release(sources); }
    }
    record EndpointMesh(TrackStaticMesh mesh, long bytes) {}
    private static final class Endpoint {
        final TrackPartSnapshot snapshot;
        final Map<Long, List<TrackPartSnapshot.Part>> groups = new LinkedHashMap<>();
        final Map<Long, EndpointMesh> meshes = new LinkedHashMap<>();
        final Map<Long, com.unrealtrainmod.client.ModelPreparation.Ticket<com.unrealtrainmod.track.mesh.RailTrackMeshData>> pending = new LinkedHashMap<>();
        final Set<Long> failed = new java.util.HashSet<>();
        long checkedFrame = -1;
        boolean merged;

        Endpoint(TrackPartSnapshot snapshot, NativeTurnoutLayout layout) {
            this.snapshot = snapshot;
            for (var part : snapshot.parts()) {
                var matrix = part.transform();
                long chunk = part.chunk(layout.origin().x(),layout.origin().z(),matrix);
                groups.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(part);
            }
        }

        // Freeze only this endpoint's readiness across uploads, never the other view's pose.
        boolean ready(long frame, Set<Long> chunks, TrackStaticBuffers buffers) {
            if (checkedFrame == frame) return merged;
            checkedFrame = frame;
            merged = !groups.isEmpty();
            for (long chunk : groups.keySet()) {
                if (!chunks.contains(chunk)) continue;
                var cached = meshes.get(chunk);
                if (cached == null || !cached.mesh().isEmpty()
                        && (!cached.mesh().texturesReady() || !buffers.ready(cached.mesh()))) {
                    merged = false;
                    break;
                }
            }
            return merged;
        }
    }
    private float movement = Float.NaN;
    private int side;
    private boolean targetOnly, closed;

    NativeTurnoutRenderState(NativeTurnoutLayout layout, ClientRailModelManager.Model model) {
        this(layout, model, TrackStaticBuffers.WORLD);
    }
    NativeTurnoutRenderState(NativeTurnoutLayout layout, ClientRailModelManager.Model model, TrackStaticBuffers buffers) {
        this(layout, NativeTurnoutModels.sources(model.parts()), model.nativeLod(), buffers);
        if (buffers == TrackStaticBuffers.WORLD && !model.nativeDistant().isEmpty()) {
            // LOD2 owns no blade shapes or endpoint caches.
            var fixed = new NativeTurnoutLayout(layout.origin(), layout.scale(),
                    layout.parts().stream().filter(part -> !part.moving()).toList(), layout.samples());
            try { distant = Tier.prepare(fixed, model.nativeDistant()); }
            catch (RuntimeException | Error failure) { close(); throw failure; }
        }
    }
    NativeTurnoutRenderState(NativeTurnoutLayout layout, Map<String, List<Source>> originals,
                             Map<String, List<Source>> alternatives, TrackStaticBuffers buffers) {
        this.layout = layout; this.buffers = buffers;
        loading = NativeTurnoutLoading.current();
        full = Tier.prepare(layout, originals);
        try {
            far = alternatives.isEmpty() ? full : Tier.prepare(layout, NativeTurnoutModels.lodSources(originals, alternatives));
        } catch (RuntimeException | Error failure) { full.release(); throw failure; }
        parts = new RailPartRenderer(layout.origin(), Math.floor(layout.origin().y()/16)*16, true);
        parts.loading(loading);
    }
    void attachLoading(NativeTurnoutLoading.Trace trace) {
        loading = trace; parts.loading(trace);
        for (var endpoint : endpoints) if (endpoint != null) for (var mesh : endpoint.meshes.values())
            NativeTurnoutLoading.associate(mesh.mesh(), trace);
    }

    void selectPose(TurnoutAnimation animation, double time, boolean targetOnly) {
        this.targetOnly = targetOnly;
        float value = targetOnly ? animation.target() : animation.position(time);
        side = value == 0 ? 0 : value == 1 ? 1 : -1;
        // A distant shadow must not evict the interpolated poses used by the main view.
        if (side < 0 && movement != value) {
            movement = value;
            java.util.Arrays.fill(poses, null);
        }
    }

    private int endpointIndex(boolean reduced) { return side < 0 ? -1 : (reduced ? 2 : 0) + side; }

    boolean ready(boolean reduced, boolean iris, long frame, Set<Long> chunks, TrackRenderStats stats) {
        var snapshot = pose(reduced);
        if (targetOnly && endpoints[endpointIndex(reduced)].ready(frame, chunks, buffers)) return true;
        return parts.ready(snapshot, iris, stats);
    }

    private TrackPartSnapshot pose(boolean reduced) {
        int tier = reduced ? 1 : 0;
        if (side < 0) {
            if (poses[tier] == null) poses[tier] = buildPose(reduced, movement);
            return poses[tier];
        }
        int index = endpointIndex(reduced);
        if (endpoints[index] == null) endpoints[index] = new Endpoint(buildPose(reduced, side), layout);
        return endpoints[index].snapshot;
    }

    private TrackPartSnapshot buildPose(boolean reduced, float value) {
        var moving = (reduced ? far : full).moving();
        var positioned = new ArrayList<TrackPartSnapshot.Part>(moving.size());
        for (var part : moving) part.appendPose(layout, value, positioned);
        return new TrackPartSnapshot(positioned);
    }

    TrackPartSnapshot drawSnapshot(boolean reduced) {
        parts.detail(reduced);
        var snapshot = pose(reduced);
        return snapshot.parts().isEmpty() ? null : snapshot;
    }

    TrackStaticMesh build(long chunk) {
        try (var operation = NativeTurnoutLoading.open(loading, "geometry/fixedChunk")) {
            if (operation != null) { operation.value("chunkX", ChunkPos.getX(chunk)); operation.value("chunkZ", ChunkPos.getZ(chunk)); }
            var data = buildData(chunk); NativeTurnoutLoading.geometry(operation, data);
            var mesh = new RailTrackGpuMesh(data);
            NativeTurnoutLoading.associate(mesh, loading);
            return mesh;
        }
    }
    com.unrealtrainmod.track.mesh.RailTrackMeshData buildData(long chunk) {
        return NativeTurnoutMeshes.build(layout, full.fixed().getOrDefault(chunk, List.of()), chunk, 0);
    }

    TrackPreparation.Mesh worldMesh(long chunk, int tier) {
        var source = tier == 2 ? distant : tier == 1 ? far : full;
        if (source == null) return null;
        var rigid = new TurnoutParts();
        var fixed = source.fixed().getOrDefault(chunk, List.of());
        return rigid.finish(NativeTurnoutMeshes.build(layout, fixed, chunk, 0, rigid));
    }

    Map<Long, EndpointMesh> prepareEndpoint(boolean reduced, long frame, Set<Long> chunks, TrackRenderStats stats) {
        int index = endpointIndex(reduced);
        var endpoint = index < 0 ? null : endpoints[index];
        boolean merged = endpoint != null && endpoint.ready(frame, chunks, buffers);
        if (endpoint != null) {
            for (var group : endpoint.groups.entrySet()) {
                long chunk = group.getKey(); if (!chunks.contains(chunk)) continue;
                var cached = endpoint.meshes.get(chunk);
                if (cached != null) {
                    if (!cached.mesh().isEmpty()) buffers.request(cached.mesh(), TrackRenderStats.STRUCTURE_ASSEMBLY);
                    continue;
                }
                // Both views share one ticket per endpoint and chunk.
                if (endpoint.pending.containsKey(chunk) || endpoint.failed.contains(chunk)) continue;
                try (var operation = NativeTurnoutLoading.open(loading, "geometry/endpointCache")) {
                    if (operation != null) {
                        operation.value("endpoint", index & 1); operation.value("lod", index / 2);
                        operation.value("chunkX", ChunkPos.getX(chunk)); operation.value("chunkZ", ChunkPos.getZ(chunk));
                    }
                    var captured = List.copyOf(group.getValue());
                    var ticket = com.unrealtrainmod.client.ModelPreparation.track(
                            () -> NativeTurnoutMeshes.endpoint(layout, chunk, captured), TrackPreparation::size, ignored -> {});
                    if (ticket == null) {
                        NativeTurnoutLoading.budgetWait(loading);
                        continue;
                    }
                    if (stats != null) stats.nativeEndpointBuilt();
                    endpoint.pending.put(chunk, ticket);
                    ticket.whenReady(() -> {
                        try {
                            var data = ticket.take();
                            var domain = index < 2 ? TrackStaticMesh.PageDomain.ENDPOINT : TrackStaticMesh.PageDomain.REDUCED_ENDPOINT;
                            var mesh = new RailTrackGpuMesh(data, domain);
                            endpoint.meshes.put(chunk, new EndpointMesh(mesh, TrackPreparation.size(data)));
                            NativeTurnoutLoading.associate(mesh, loading);
                        } catch (RuntimeException exception) {
                            endpoint.failed.add(chunk);
                            ticket.close();
                            org.slf4j.LoggerFactory.getLogger(NativeTurnoutRenderState.class).warn("Cannot prepare turnout endpoint", exception);
                        } finally { endpoint.pending.remove(chunk); }
                    });
                } catch (RuntimeException exception) {
                    var failed = endpoint.pending.remove(chunk);
                    if (failed != null) failed.close();
                    endpoint.failed.add(chunk);
                    org.slf4j.LoggerFactory.getLogger(NativeTurnoutRenderState.class).warn("Cannot prepare turnout endpoint", exception);
                }
            }
        }
        if (stats != null) {
            long bytes = 0;
            for (var variant : endpoints) if (variant != null) for (var cached : variant.meshes.values()) bytes += cached.bytes();
            stats.nativeEndpointCache(bytes, merged);
        }
        return merged ? endpoint.meshes : null;
    }
    void removeChunk(long chunk) {
        for (var endpoint : endpoints) if (endpoint != null) {
            endpoint.checkedFrame = -1;
            var pending = endpoint.pending.remove(chunk); if (pending != null) pending.close();
            var mesh = endpoint.meshes.remove(chunk); if (mesh != null) buffers.remove(mesh.mesh());
        }
        parts.removeChunk(chunk);
        if (loading != null) loading.restart("chunkRemoved");
    }
    void invalidateGpu() {
        for (var endpoint : endpoints) if (endpoint != null) endpoint.checkedFrame = -1;
        parts.invalidateInstances();
        if (loading != null) loading.restart("backendInvalidated");
    }
    @Override public void close() {
        if (closed) return;
        closed = true; parts.close();
        java.util.Arrays.fill(poses, null);
        for (int i = 0; i < endpoints.length; i++) {
            var endpoint = endpoints[i]; if (endpoint == null) continue;
            endpoint.pending.values().forEach(com.unrealtrainmod.client.ModelPreparation.Ticket::close);
            for (var cached : endpoint.meshes.values()) buffers.remove(cached.mesh());
            endpoints[i] = null;
        }
        if (distant != null) distant.release();
        if (far != full) far.release();
        full.release();
    }
}
