/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;

/** CPU sources and endpoint variants survive backend changes; timelines remain control-owned. */
final class NativeTurnoutRenderState implements AutoCloseable {
    final NativeTurnoutLayout layout;
    final RailPartRenderer parts;
    NativeTurnoutLoading.Trace loading;
    private final Tier full, far;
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
        Endpoint(TrackPartSnapshot snapshot, NativeTurnoutLayout layout) {
            this.snapshot = snapshot;
            for (var part : snapshot.parts()) {
                var matrix = part.transform();
                long chunk = part.chunk(layout.origin().x(),layout.origin().z(),matrix);
                groups.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(part);
            }
        }
    }
    private TrackPartSnapshot snapshot;
    private float movement = Float.NaN;
    private long representationFrame = -1;
    private boolean reduced, merged, closed;

    NativeTurnoutRenderState(NativeTurnoutLayout layout, ClientRailModelManager.Model model) {
        this(layout, model, TrackStaticBuffers.WORLD);
    }
    NativeTurnoutRenderState(NativeTurnoutLayout layout, ClientRailModelManager.Model model, TrackStaticBuffers buffers) {
        this(layout, NativeTurnoutModels.sources(model.parts()), model.nativeLod(), buffers);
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
    private int endpointIndex() { return endpointIndex(reduced); }

    private int endpointIndex(boolean reduced) {
        int offset = reduced ? 2 : 0;
        return movement == 0 ? offset : movement == 1 ? offset + 1 : -1;
    }

    boolean lodReady(boolean iris, TrackRenderStats stats) { return parts.ready(pose(true), iris, stats); }

    boolean fullReady(boolean iris, TrackRenderStats stats) { return parts.ready(pose(false), iris, stats); }

    void detail(boolean reduced) {
        if (this.reduced == reduced) return;
        this.reduced = reduced;
        parts.detail(reduced);
        snapshot = pose(reduced);
        representationFrame = -1;
    }

    void movement(float value) {
        if (movement == value) return;
        movement = value;
        java.util.Arrays.fill(poses, null);
        snapshot = pose(reduced);
        representationFrame = -1;
    }

    private TrackPartSnapshot pose(boolean reduced) {
        int tier = reduced ? 1 : 0;
        var cached = poses[tier];
        if (cached != null) return cached;
        int endpoint = endpointIndex(reduced);
        if (endpoint >= 0 && endpoints[endpoint] != null) cached = endpoints[endpoint].snapshot;
        else {
            var moving = (reduced ? far : full).moving();
            var positioned = new ArrayList<TrackPartSnapshot.Part>(moving.size());
            for (var part : moving) part.appendPose(layout, movement, positioned);
            cached = new TrackPartSnapshot(positioned);
            if (endpoint >= 0) endpoints[endpoint] = new Endpoint(cached, layout);
        }
        return poses[tier] = cached;
    }

    TrackPartSnapshot drawSnapshot() {
        return merged || snapshot.parts().isEmpty() ? null : snapshot;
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

    com.unrealtrainmod.track.mesh.RailTrackMeshData buildLodData(long chunk) {
        return NativeTurnoutMeshes.build(layout, far.fixed().getOrDefault(chunk, List.of()), chunk, 0);
    }
    private static boolean loaded(long chunk, Set<Long> chunks, ClientLevel level) {
        return chunks.contains(chunk) && level.hasChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
    }
    /** Freeze the representation before uploads: all views in this frame use the same choice. */
    boolean prepareEndpoint(long frame, Set<Long> chunks, ClientLevel level, boolean shadow, TrackRenderStats stats) {
        int index = endpointIndex();
        if (representationFrame != frame) {
            representationFrame = frame; merged = index >= 0 && !endpoints[index].groups.isEmpty();
            if (merged) {
                var endpoint = endpoints[index];
                for (long chunk : endpoint.groups.keySet()) if (loaded(chunk, chunks, level)) {
                    var cached = endpoint.meshes.get(chunk);
                    if (cached == null || !cached.mesh().isEmpty() && !buffers.ready(cached.mesh())) { merged = false; break; }
                }
            }
        }
        if (index >= 0) {
            var endpoint = endpoints[index];
            for (var group : endpoint.groups.entrySet()) {
                long chunk = group.getKey(); if (!loaded(chunk, chunks, level)) continue;
                var cached = endpoint.meshes.get(chunk);
                boolean buildEndpoint = cached == null && !shadow && !endpoint.failed.contains(chunk);
                if (cached == null && !shadow && !buildEndpoint) NativeTurnoutLoading.budgetWait(loading);
                if (buildEndpoint) {
                    try (var operation = NativeTurnoutLoading.open(loading, "geometry/endpointCache")) {
                        if (operation != null) {
                            operation.value("endpoint", index & 1); operation.value("lod", index / 2);
                            operation.value("chunkX", ChunkPos.getX(chunk)); operation.value("chunkZ", ChunkPos.getZ(chunk));
                        }
                        if (!endpoint.pending.containsKey(chunk)) {
                            var captured = List.copyOf(group.getValue());
                            var ticket = com.unrealtrainmod.client.ModelPreparation.geometry(() -> NativeTurnoutMeshes.endpoint(layout, chunk, captured),
                                    TrackPreparation::size, ignored -> {});
                            if (ticket != null) {
                                endpoint.pending.put(chunk, ticket);
                                ticket.whenReady(() -> {
                                    try {
                                        var data = ticket.take();
                                        var domain = index < 2 ? TrackStaticMesh.PageDomain.ENDPOINT : TrackStaticMesh.PageDomain.REDUCED_ENDPOINT;
                                        endpoint.meshes.put(chunk, new EndpointMesh(new RailTrackGpuMesh(data, domain), TrackPreparation.size(data)));
                                        NativeTurnoutLoading.associate(endpoint.meshes.get(chunk).mesh(), loading);
                                    } catch (RuntimeException exception) {
                                        endpoint.failed.add(chunk); ticket.close();
                                        org.slf4j.LoggerFactory.getLogger(NativeTurnoutRenderState.class).warn("Cannot prepare turnout endpoint", exception);
                                    } finally { endpoint.pending.remove(chunk); }
                                });
                            }
                        }
                    } catch (RuntimeException exception) {
                        var failed = endpoint.pending.remove(chunk); if (failed != null) failed.close();
                        endpoint.failed.add(chunk);
                        org.slf4j.LoggerFactory.getLogger(NativeTurnoutRenderState.class).warn("Cannot prepare turnout endpoint", exception);
                    }
                }
                if (cached != null && !cached.mesh().isEmpty()) buffers.request(cached.mesh(), TrackRenderStats.STRUCTURE_ASSEMBLY);
            }
        }
        if (stats != null) {
            long bytes = 0;
            for (var endpoint : endpoints) if (endpoint != null) for (var cached : endpoint.meshes.values()) bytes += cached.bytes();
            stats.nativeEndpointCache(bytes, merged);
        }
        return merged;
    }
    Map<Long, EndpointMesh> endpointMeshes() { return endpoints[endpointIndex()].meshes; }
    void removeChunk(long chunk) {
        for (var endpoint : endpoints) if (endpoint != null) {
            var pending = endpoint.pending.remove(chunk); if (pending != null) pending.close();
            var mesh = endpoint.meshes.remove(chunk); if (mesh != null) buffers.remove(mesh.mesh());
        }
        representationFrame = -1; parts.removeChunk(chunk);
        if (loading != null) loading.restart("chunkRemoved");
    }
    void invalidateGpu() {
        representationFrame = -1; merged = false; parts.invalidateInstances();
        if (loading != null) loading.restart("backendInvalidated");
    }
    @Override public void close() {
        if (closed) return;
        closed = true; parts.close(); snapshot = null;
        java.util.Arrays.fill(poses, null);
        for (int i = 0; i < endpoints.length; i++) {
            var endpoint = endpoints[i]; if (endpoint == null) continue;
            endpoint.pending.values().forEach(com.unrealtrainmod.client.ModelPreparation.Ticket::close);
            for (var cached : endpoint.meshes.values()) buffers.remove(cached.mesh());
            endpoints[i] = null;
        }
        if (far != full) far.release();
        full.release();
    }
}
