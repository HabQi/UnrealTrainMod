/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.track.ClientTrackCache.OrdinaryChunk;
import com.unrealtrainmod.compat.rtm.script.RailStaticSnapshot;
import com.unrealtrainmod.model.MeshOptimizer;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.mesh.NativeDiamondLayout;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout;
import com.unrealtrainmod.track.mesh.NativeCrossoverLayout;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import com.unrealtrainmod.track.mesh.TrackMeshBuilder;
import com.unrealtrainmod.track.mesh.TrackMeshData;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.track.model.RailDefinition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;

/** Immutable inputs in, complete CPU appearances out. No worker accesses a level or a live cache. */
final class TrackPreparation {
    record Mesh(TrackMeshData normal, TrackMeshData reverse, RailTrackMeshData rail, int[] triangles) {
        Mesh(TrackMeshData normal, TrackMeshData reverse, RailTrackMeshData rail) {
            this(normal, reverse, rail, null);
        }

        TrackRenderMesh create(TrackStaticMesh.PageDomain domain) {
            return rail != null ? new RailTrackGpuMesh(rail, domain) : reverse != null
                    ? new TrackMorphMesh(normal, reverse) : new TrackGpuMesh(normal, triangles, domain);
        }
        long bytes() {
            if (rail != null) return size(rail);
            return (long)normal.vertexCount() * 32 + (reverse == null ? 0 : (long)reverse.vertexCount() * 32);
        }
    }

    record OrdinaryRequest(long chunk, OrdinaryChunk owner, boolean reduced, boolean comparison) {}
    record OrdinaryMesh(OrdinaryRequest request, Mesh mesh, RuntimeException failure, long comparisonTriangles) {
        long bytes() { return mesh == null ? 0 : mesh.bytes(); }
    }

    record ScriptedTurnoutMesh(RailTrackMeshData full, RailTrackMeshData reduced) {
        long bytes() { return size(full) + (full == reduced ? 0 : size(reduced)); }
    }

    static final class Result implements AutoCloseable {
        final Map<Long, List<Mesh>> meshes = new LinkedHashMap<>();
        final Map<Long, Mesh> far = new LinkedHashMap<>();
        NativeTurnoutRenderState turnout;
        NativeCrossoverRenderState crossover;
        NativeDiamondRenderState diamond;
        NativeDoubleSlipRenderState doubleSlip;
        long bytes() {
            long bytes = 0;
            for (var group : meshes.values()) for (var mesh : group) bytes += mesh.bytes();
            for (var mesh : far.values()) {
                if (mesh.rail() != null) bytes += size(mesh.rail());
                else if (mesh.triangles() != null) bytes += (long)mesh.triangles().length * Integer.BYTES;
            }
            return bytes;
        }
        void fixedMeshes(long chunk, RailTrackMeshData full, RailTrackMeshData reduced) {
            meshes.put(chunk, List.of(new Mesh(null, null, full)));
            far.put(chunk, new Mesh(null, null, reduced));
        }
        @Override public void close() {
            if (turnout != null) turnout.close();
            if (crossover != null) crossover.close();
            if (doubleSlip != null) doubleSlip.close();
        }
    }
    private TrackPreparation() {}
    static long size(RailTrackMeshData data) {
        long bytes = 0;
        for (var batch : data.batches()) bytes += (long)batch.mesh().vertices().length * 4
                + (long)(batch.mesh().colors().length + batch.mesh().indices().length) * 4;
        return bytes;
    }
    static Set<Long> loaded(Set<Long> chunks, ClientLevel level) {
        var result = new LinkedHashSet<Long>();
        for (long chunk : chunks) if (level.hasChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk))) result.add(chunk);
        return Set.copyOf(result);
    }

    static void requestTrack(ClientTrackCache.Entry entry, ClientRailModelManager.Model model, List<OrdinaryRequest> missing) {
        if (entry.preparation != null || missing.isEmpty()) return;
        var geometry = entry.geometry;
        double gauge = entry.data.gauge();
        var snapshot = entry.staticSnapshot;
        var requests = List.copyOf(missing);
        entry.preparation = ModelPreparation.track(() -> {
            var result = new ArrayList<OrdinaryMesh>(requests.size());
            for (var request : requests) {
                try {
                    var mesh = trackMesh(geometry, gauge, model, snapshot, request.chunk(), true,
                            request.reduced(), request.comparison());
                    if (request.comparison()) {
                        result.add(new OrdinaryMesh(request, null, null, mesh.rail().triangleCount()));
                    } else {
                        result.add(new OrdinaryMesh(request, mesh, null, OrdinaryChunk.COMPARISON_UNBUILT));
                    }
                } catch (RuntimeException exception) {
                    result.add(new OrdinaryMesh(request, null, exception, OrdinaryChunk.COMPARISON_FAILED));
                    if (snapshot != null && !request.reduced() && !request.comparison()) break;
                }
            }
            return result;
        }, result -> result.stream().mapToLong(OrdinaryMesh::bytes).sum(), ignored -> {});
    }

    static void finishTrack(ClientTrackCache.Entry entry, ClientRailModelManager.Model model) {
        if (entry.preparation == null || !entry.preparation.ready()) return;
        try {
            for (var output : entry.preparation.take()) {
                var request = output.request();
                var owner = request.owner();
                if (entry.variants.get(request.chunk()) != owner) continue;
                if (request.comparison()) {
                    owner.comparisonTriangles(request.reduced(), output.comparisonTriangles());
                    continue;
                }
                if (output.failure() != null) {
                    owner.fail(request.reduced());
                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare track {} chunk {} LOD{}",
                            entry.data.id(), new ChunkPos(request.chunk()), request.reduced() ? 1 : 0, output.failure());
                    if (!request.reduced() && entry.staticSnapshot != null) {
                        model.script().close(); entry.staticSnapshot = null;
                        ClientTrackCache.INSTANCE.invalidateScriptedModel(model);
                    }
                    continue;
                }
                var mesh = output.mesh();
                if (mesh.rail() == null) {
                    owner.publish(false, new TrackGpuMesh(mesh.normal()));
                    owner.fail(true);
                } else {
                    var domain = request.reduced() ? TrackStaticMesh.PageDomain.REDUCED_TRACK : TrackStaticMesh.PageDomain.FIXED;
                    owner.publish(request.reduced(), new RailTrackGpuMesh(mesh.rail(), domain));
                }
            }
        } catch (RuntimeException exception) {
            org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare track {}", entry.data.id(), exception);
        } finally { entry.preparation.close(); entry.preparation = null; }
    }

    static boolean assembly(ClientTrackCache.AssemblyEntry entry, ClientRailModelManager.Model model, ClientLevel level) {
        var chunks = loaded(entry.chunks, level);
        if (entry.meshes.keySet().containsAll(chunks)) return true;
        if (entry.preparation == null) {
            var data = entry.data;
            var geometries = entry.geometries;
            boolean custom = entry.customGeometry();
            var missing = new LinkedHashSet<>(chunks); missing.removeAll(entry.meshes.keySet());
            var turnout = entry.nativeState;
            var crossover = entry.crossoverState;
            var crossoverData = crossover == null ? Map.<Long, RailTrackMeshData>of() : crossover.meshes().chunkData();
            var crossoverFar = crossover == null ? Map.<Long, RailTrackMeshData>of() : crossover.farMeshes().chunkData();
            var diamond = entry.diamondState;
            var doubleSlip = entry.doubleSlipState;
            boolean nativeFailed = entry.nativeFailed;
            // Retain the state while the worker reads its immutable fixed geometry.
            entry.preparation = ModelPreparation.track(() -> {
                var result = new Result();
                try (var trace = NativeTurnoutLoading.start("background", data.modelId(), data.id());
                     var operation = NativeTurnoutLoading.open(trace, "geometry/completeAssembly")) {
                    if (!nativeFailed && NativeTurnoutCatalog.contains(data.modelId())) {
                        if (model == null) throw new IllegalArgumentException("native model unavailable");
                        if (NativeTurnoutCatalog.isDoubleSlip(data.modelId())) {
                            if (doubleSlip == null) result.doubleSlip = new NativeDoubleSlipRenderState(
                                    NativeDoubleSlipLayout.build(data.geometry(), data.gauge()), model);
                            var state = doubleSlip == null ? result.doubleSlip : doubleSlip;
                            if (doubleSlip == null) {
                                missing.addAll(state.fixed.keySet());
                                missing.addAll(state.fixedLod.keySet());
                            }
                            for (long chunk : missing) result.fixedMeshes(chunk, state.fixedData(chunk), state.buildLodData(chunk));
                        } else if (NativeTurnoutCatalog.isCrossover(data.modelId())) {
                            if (crossover == null) result.crossover = new NativeCrossoverRenderState(
                                    NativeCrossoverLayout.build(data.geometry(), data.gauge()), model, TrackStaticBuffers.WORLD);
                            var state = crossover == null ? result.crossover : crossover;
                            var full = crossover == null ? state.meshes().chunkData() : crossoverData;
                            var far = crossover == null ? state.farMeshes().chunkData() : crossoverFar;
                            if (crossover == null) {
                                missing.addAll(state.layout.chunks());
                                missing.addAll(full.keySet());
                                missing.addAll(far.keySet());
                            }
                            for (long chunk : missing) {
                                var empty = new RailTrackMeshData(new com.unrealtrainmod.track.geometry.TrackVector(
                                        ChunkPos.getX(chunk) * 16.0, Math.floor(state.layout.origin().y() / 16) * 16, ChunkPos.getZ(chunk) * 16.0),
                                        new TrackMeshData.Bounds(0, 0, 0, 0, 0, 0), List.of());
                                result.fixedMeshes(chunk, full.getOrDefault(chunk, empty), far.getOrDefault(chunk, empty));
                            }
                        } else if (NativeTurnoutCatalog.isDiamond(data.modelId())) {
                            if (diamond == null) result.diamond = new NativeDiamondRenderState(NativeDiamondLayout.build(data.geometry(), data.gauge()), model);
                            var state = diamond == null ? result.diamond : diamond;
                            if (diamond == null) {
                                missing.addAll(state.layout.chunks());
                                missing.addAll(state.railChunks());
                            }
                            for (long chunk : missing) result.fixedMeshes(chunk, state.buildData(chunk), state.buildLodData(chunk));
                        } else {
                            if (turnout == null) result.turnout = new NativeTurnoutRenderState(NativeTurnoutLayout.build(data.geometry(), data.gauge()), model);
                            var state = turnout == null ? result.turnout : turnout;
                            for (long chunk : missing) result.fixedMeshes(chunk, state.buildData(chunk), state.buildLodData(chunk));
                        }
                    } else if (data.definition().type() == com.unrealtrainmod.track.assembly.TrackAssemblyType.SIMPLE_TURNOUT) {
                        if (custom && model != null && model.format() == RailDefinition.Format.IR_OBJ
                                && irTurnout(result, data, model, missing)) return result;
                        boolean reduce = custom && MeshOptimizer.available();
                        for (long chunk : missing) {
                            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
                            var fixed = TrackMeshBuilder.buildTurnout(data, x, z, false);
                            result.meshes.put(chunk, List.of(new Mesh(fixed, null, null),
                                    new Mesh(TrackMeshBuilder.buildTurnout(data, x, z, true, 0), TrackMeshBuilder.buildTurnout(data, x, z, true, 1), null)));
                            if (reduce) {
                                int[] triangles = null;
                                try { triangles = RailMeshLod.reducePlacedTrack(fixed); }
                                catch (RuntimeException exception) {
                                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                                            "Cannot simplify custom turnout {} chunk {}; keeping its fixed geometry",
                                            data.id(), new ChunkPos(chunk), exception);
                                }
                                result.far.put(chunk, new Mesh(fixed, null, null, triangles));
                            }
                        }
                    } else for (long chunk : missing) {
                        var group = new ArrayList<Mesh>();
                        for (var geometry : geometries) {
                            group.add(trackMesh(geometry, data.gauge(), nativeFailed ? null : model, null, chunk,
                                    false, false, false));
                        }
                        result.meshes.put(chunk, List.copyOf(group));
                    }
                    return result;
                } catch (RuntimeException | Error exception) {
                    // Constructors here have no GPU storage; source-release operations marshal themselves.
                    result.close(); throw exception;
                }
            }, Result::bytes, Result::close);
        }
        if (entry.preparation == null || !entry.preparation.ready()) return false;
        try {
            var result = entry.preparation.take();
            if (result.turnout != null) entry.nativeState = result.turnout;
            if (result.crossover != null) entry.crossoverState = result.crossover;
            if (result.diamond != null) entry.diamondState = result.diamond;
            if (result.doubleSlip != null) entry.doubleSlipState = result.doubleSlip;
            if (result.crossover != null || result.diamond != null || result.doubleSlip != null) entry.chunks.addAll(result.far.keySet());
            boolean nativeLayout = entry.nativeState != null || entry.crossoverState != null || entry.diamondState != null
                    || entry.doubleSlipState != null;
            boolean custom = entry.customGeometry();
            var domain = nativeLayout ? TrackStaticMesh.PageDomain.FIXED_TURNOUT
                    : custom ? TrackStaticMesh.PageDomain.CUSTOM_TURNOUT : TrackStaticMesh.PageDomain.FIXED;
            for (var group : result.meshes.entrySet()) if (entry.chunks.contains(group.getKey())) {
                var meshes = group.getValue().stream().map(mesh -> mesh.create(domain)).toList();
                entry.meshes.put(group.getKey(), meshes.stream().filter(mesh -> !(mesh instanceof TrackMorphMesh)).toList());
                var moving = meshes.stream().filter(mesh -> mesh instanceof TrackMorphMesh).toList();
                if (!moving.isEmpty()) entry.tongues.put(group.getKey(), moving);
                var far = result.far.get(group.getKey());
                if (far != null) {
                    var mesh = (TrackStaticMesh)far.create(custom ? TrackStaticMesh.PageDomain.REDUCED_CUSTOM_TURNOUT
                            : TrackStaticMesh.PageDomain.REDUCED_TURNOUT);
                    entry.lod.removeChunk(group.getKey());
                    entry.lod.fixed.put(group.getKey(), mesh);
                    NativeTurnoutLoading.associate(mesh, entry.loading);
                }
            }
        } catch (RuntimeException exception) {
            org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare assembly {}", entry.data.id(), exception);
            if (!entry.nativeFailed && NativeTurnoutCatalog.contains(entry.data.modelId())) entry.nativeFailed = true;
            else for (long chunk : chunks) entry.meshes.putIfAbsent(chunk, List.of(new TrackGpuMesh(TrackMeshData.EMPTY)));
        } finally { entry.preparation.close(); entry.preparation = null; }
        return entry.meshes.keySet().containsAll(chunks);
    }

    private static boolean irTurnout(Result result, TrackAssemblyInstance data,
                                     ClientRailModelManager.Model model, Set<Long> chunks) {
        var paths = data.geometry().paths();
        var main = paths.get("straight").getFirst();
        var branch = paths.get("diverging").getFirst();
        var sources = railSources(model);
        double scale = model.scaleForGauge(data.gauge()), period = model.period();
        var id = data.id();
        try {
            for (long chunk : chunks) {
                int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
                var full = RailTrackMeshBuilder.buildTurnout(main, branch, sources, x, z, scale, period, null);
                var reduced = full;
                try { reduced = RailTrackMeshBuilder.buildTurnout(main, branch, sources, x, z, scale, period, model.lod()); }
                catch (RuntimeException exception) {
                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                            "Cannot simplify IR turnout {} chunk {}; keeping its static model",
                            id, new ChunkPos(chunk), exception);
                }
                result.fixedMeshes(chunk, full, reduced);
            }
            return true;
        } catch (IllegalArgumentException exception) {
            org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                    "Cannot prepare IR turnout {}; using the simple turnout geometry", id, exception);
            result.meshes.clear();
            result.far.clear();
            return false;
        }
    }

    private static List<RailTrackMeshBuilder.Source> railSources(ClientRailModelManager.Model model) {
        return model.batches().stream().map(batch -> new RailTrackMeshBuilder.Source("", batch.texture(),
                batch.doubleSided(), batch.mesh())).toList();
    }

    private static Mesh trackMesh(TrackGeometry geometry, double gauge, ClientRailModelManager.Model model,
                                  RailStaticSnapshot snapshot, long chunk, boolean chordModules,
                                  boolean reduced, boolean comparison) {
        int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
        var lod = reduced && model != null ? model.lod() : null;
        if (snapshot != null) return new Mesh(null, null, snapshot.build(x, z, lod));
        if (model != null) {
            // Authored modules carry their own atlas and need no further mesh reduction.
            var authored = reduced ? model.nativeLod().get(NativeRailResources.TRACK) : null;
            var sources = authored == null ? railSources(model) : authored;
            if (authored != null) lod = null;
            double scale = model.scaleForGauge(gauge), period = model.period();
            try {
                var mesh = chordModules
                        ? RailTrackMeshBuilder.buildChords(geometry, sources, x, z, scale, period, RailTrackMeshBuilder.Filter.ALL, lod)
                        : RailTrackMeshBuilder.build(geometry, sources, x, z, scale, period, RailTrackMeshBuilder.Filter.ALL, lod);
                return new Mesh(null, null, mesh);
            }
            catch (IllegalArgumentException exception) {
                if (reduced || comparison) throw exception;
                org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare rail model; using native geometry", exception);
            }
        }
        try { return new Mesh(TrackMeshBuilder.build(geometry, x, z), null, null); }
        catch (IllegalArgumentException exception) { return new Mesh(TrackMeshData.EMPTY, null, null); }
    }
}
