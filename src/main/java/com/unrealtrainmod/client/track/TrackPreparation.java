/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.track.ClientTrackCache.OrdinaryChunk;
import com.unrealtrainmod.compat.rtm.script.RailScriptRuntime;
import com.unrealtrainmod.compat.rtm.script.RailStaticSnapshot;
import com.unrealtrainmod.model.MeshOptimizer;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.assembly.TrackAssemblyType;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.mesh.NativeDiamondLayout;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout;
import com.unrealtrainmod.track.mesh.NativeCrossoverLayout;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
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
    record Mesh(TrackMeshData normal, TrackMeshData reverse, RailTrackMeshData rail, int[] triangles,
                RailInstanceLayout.Group instances) {
        Mesh(TrackMeshData normal, TrackMeshData reverse, RailTrackMeshData rail) {
            this(normal, reverse, rail, null, null);
        }

        RailTrackGpuMesh railMesh(TrackStaticMesh.PageDomain domain, SubmissionStats.Kind kind, String modelId) {
            return new RailTrackGpuMesh(rail, domain, instances, null, kind, modelId);
        }

        TrackRenderMesh create(TrackStaticMesh.PageDomain domain, SubmissionStats.Kind kind, String modelId) {
            if (rail != null || instances != null) return railMesh(domain, kind, modelId);
            return reverse != null
                    ? new TrackMorphMesh(normal, reverse) : new TrackGpuMesh(normal, triangles, domain);
        }
        long bytes() {
            if (instances != null) return (rail == null ? 0 : size(rail)) + instances.payloadBytes();
            if (rail != null) return size(rail);
            return (long)normal.vertexCount() * 32 + (reverse == null ? 0 : (long)reverse.vertexCount() * 32);
        }
    }

    record OrdinaryRequest(long chunk, OrdinaryChunk owner, int tier, boolean comparison, RailInstanceLayout layout) {
        OrdinaryRequest(long chunk, OrdinaryChunk owner, int tier, boolean comparison) {
            // Capture immutable chord placements on the render thread. Script layouts depend on the selection.
            this(chunk, owner, tier, comparison, sharedLayout(owner));
        }

        private static RailInstanceLayout sharedLayout(OrdinaryChunk owner) {
            for (var mesh : owner.meshes) {
                if (mesh instanceof RailTrackGpuMesh rail && rail.instances != null
                        && (rail.pack == null || rail.pack.snapshot() == null)) {
                    return rail.instances.batches().getFirst().layout();
                }
            }
            return null;
        }
    }
    record OrdinaryMesh(OrdinaryRequest request, Mesh mesh, RuntimeException failure, long comparisonTriangles,
                        PackRailPotential.Source pack) {
        long bytes() {
            return mesh == null || (mesh.instances() != null && request.layout() != null) ? 0 : mesh.bytes();
        }
    }

    record ScriptedTurnoutMesh(Mesh full, Mesh reduced, Mesh distant) {
        long bytes() {
            return full.bytes() + (full == reduced ? 0 : reduced.bytes()) + (distant == null ? 0 : distant.bytes());
        }
    }

    static final class Result implements AutoCloseable {
        final Map<Long, List<Mesh>> meshes = new LinkedHashMap<>();
        final Map<Long, Mesh> far = new LinkedHashMap<>();
        final Map<Long, Mesh> distant = new LinkedHashMap<>();
        NativeTurnoutRenderState turnout;
        NativeCrossoverRenderState crossover;
        NativeDiamondRenderState diamond;
        NativeDoubleSlipRenderState doubleSlip;
        long bytes() {
            long bytes = 0;
            for (var group : meshes.values()) for (var mesh : group) bytes += mesh.bytes();
            for (var entry : far.entrySet()) {
                var mesh = entry.getValue();
                if (mesh == meshes.get(entry.getKey()).getFirst()) continue;
                // Pure IR layouts share the full tier's placements. R11 retains separate residual geometry.
                if (mesh.rail() != null) bytes += mesh.bytes();
                else if (mesh.triangles() != null) bytes += (long)mesh.triangles().length * Integer.BYTES;
            }
            for (var mesh : distant.values()) {
                if (mesh.triangles() != null) bytes += (long)mesh.triangles().length * Integer.BYTES;
                else if (mesh.rail() != null || !PackRailLayouts.TURNOUTS) bytes += mesh.bytes();
            }
            return bytes;
        }
        void fixedMeshes(long chunk, Mesh full, Mesh reduced, Mesh proxy) {
            meshes.put(chunk, List.of(full));
            far.put(chunk, reduced);
            if (proxy != null) distant.put(chunk, proxy);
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
        var pack = model == null || model.format() == RailDefinition.Format.NATIVE_OBJ ? null
                : new PackRailPotential.Source(entry.data.modelId(), model.format(), model.batches(), model.lod(), snapshot);
        var requests = List.copyOf(missing);
        entry.preparation = ModelPreparation.track(() -> {
            var result = new ArrayList<OrdinaryMesh>(requests.size());
            for (var request : requests) {
                try {
                    if (request.comparison() && request.layout() != null
                            && (request.tier() != 2 || model.format() == RailDefinition.Format.NATIVE_OBJ)) {
                        long module = 0;
                        if (model.format() == RailDefinition.Format.NATIVE_OBJ) {
                            module = nativeSource(model, request.tier()).mesh().indices().length / 3;
                        } else for (var batch : model.batches()) {
                            var mesh = request.tier() == 1 ? model.lod().rigid(batch.mesh()) : batch.mesh();
                            module += mesh.indices().length / 3;
                        }
                        long triangles = request.layout().placements().size() * module;
                        result.add(new OrdinaryMesh(request, null, null, triangles, null));
                        continue;
                    }
                    var mesh = trackMesh(geometry, gauge, model, snapshot, request.chunk(), request);
                    if (mesh == null) {
                        // The selected pack parts do not describe a complete ordinary rail module.
                        result.add(new OrdinaryMesh(request, null, null, OrdinaryChunk.UNSUPPORTED, null));
                    } else if (request.comparison()) {
                        long triangles = mesh.instances() == null ? mesh.rail().triangleCount() : mesh.instances().triangles();
                        result.add(new OrdinaryMesh(request, null, null, triangles, null));
                    } else {
                        result.add(new OrdinaryMesh(request, mesh, null, OrdinaryChunk.COMPARISON_UNBUILT, pack));
                    }
                } catch (RuntimeException exception) {
                    result.add(new OrdinaryMesh(request, null, exception, OrdinaryChunk.COMPARISON_FAILED, null));
                    if (snapshot != null && request.tier() == 0 && !request.comparison()) break;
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
                int tier = request.tier();
                if (output.comparisonTriangles() == OrdinaryChunk.UNSUPPORTED) {
                    owner.comparisons[tier] = OrdinaryChunk.UNSUPPORTED;
                    owner.failed[tier] = true;
                    continue;
                }
                if (request.comparison()) {
                    owner.comparisons[tier] = output.comparisonTriangles();
                    continue;
                }
                if (output.failure() != null) {
                    owner.failed[tier] = true;
                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare track {} chunk {} LOD{}",
                            entry.data.id(), new ChunkPos(request.chunk()), tier, output.failure());
                    if (request.tier() == 0 && entry.staticSnapshot != null) {
                        model.script().close(); entry.staticSnapshot = null;
                        ClientTrackCache.INSTANCE.invalidateScriptedModel(model);
                    }
                    continue;
                }
                var mesh = output.mesh();
                if (mesh.rail() == null && mesh.instances() == null) {
                    owner.meshes[0] = new TrackGpuMesh(mesh.normal());
                    owner.failed[1] = owner.failed[2] = true;
                } else {
                    var domain = switch (tier) {
                        case 2 -> TrackStaticMesh.PageDomain.DISTANT_TRACK;
                        case 1 -> TrackStaticMesh.PageDomain.REDUCED_TRACK;
                        default -> TrackStaticMesh.PageDomain.FIXED;
                    };
                    owner.meshes[tier] = new RailTrackGpuMesh(mesh.rail(), domain, mesh.instances(), output.pack());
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
            var crossoverData = crossover == null ? Map.<Long, Mesh>of() : crossover.meshes().chunkData();
            var crossoverFar = crossover == null ? Map.<Long, Mesh>of() : crossover.farMeshes().chunkData();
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
                                missing.addAll(state.distant.keySet());
                            }
                            for (long chunk : missing) result.fixedMeshes(chunk, state.worldMesh(chunk, 0), state.worldMesh(chunk, 1), state.worldMesh(chunk, 2));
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
                                missing.addAll(state.distant.keySet());
                            }
                            for (long chunk : missing) {
                                var empty = new RailTrackMeshData(new com.unrealtrainmod.track.geometry.TrackVector(
                                        ChunkPos.getX(chunk) * 16.0, Math.floor(state.layout.origin().y() / 16) * 16, ChunkPos.getZ(chunk) * 16.0),
                                        new TrackMeshData.Bounds(0, 0, 0, 0, 0, 0), List.of());
                                var absent = new Mesh(null, null, empty);
                                result.fixedMeshes(chunk, full.getOrDefault(chunk, absent), far.getOrDefault(chunk, absent),
                                        state.distant.isEmpty() ? null : state.distant.getOrDefault(chunk, absent));
                            }
                        } else if (NativeTurnoutCatalog.isDiamond(data.modelId())) {
                            if (diamond == null) result.diamond = new NativeDiamondRenderState(NativeDiamondLayout.build(data.geometry(), data.gauge()), model);
                            var state = diamond == null ? result.diamond : diamond;
                            if (diamond == null) {
                                missing.addAll(state.layout.chunks());
                                missing.addAll(state.railChunks());
                            }
                            for (long chunk : missing) result.fixedMeshes(chunk, state.worldMesh(chunk, 0), state.worldMesh(chunk, 1), state.worldMesh(chunk, 2));
                        } else {
                            if (turnout == null) result.turnout = new NativeTurnoutRenderState(NativeTurnoutLayout.build(data.geometry(), data.gauge()), model);
                            var state = turnout == null ? result.turnout : turnout;
                            for (long chunk : missing) result.fixedMeshes(chunk, state.worldMesh(chunk, 0), state.worldMesh(chunk, 1), state.worldMesh(chunk, 2));
                        }
                    } else if (custom || data.definition().type() == TrackAssemblyType.SIMPLE_TURNOUT) {
                        boolean simple = data.definition().type() == TrackAssemblyType.SIMPLE_TURNOUT;
                        if (custom && model != null && (simple ? model.format() == RailDefinition.Format.IR_OBJ : !model.scripted())
                                && packTurnout(result, data, model, missing, simple)) return result;
                        boolean reduce = custom && MeshOptimizer.available();
                        for (long chunk : missing) {
                            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
                            var fixed = simple ? TrackMeshBuilder.buildTurnout(data, x, z, false)
                                    : TrackMeshBuilder.buildAssembly(geometries, x, z);
                            var base = new Mesh(fixed, null, null);
                            result.meshes.put(chunk, simple ? List.of(base,
                                    new Mesh(TrackMeshBuilder.buildTurnout(data, x, z, true, 0), TrackMeshBuilder.buildTurnout(data, x, z, true, 1), null))
                                    : List.of(base));
                            if (custom) {
                                int[] triangles = null;
                                try {
                                    if (reduce) triangles = RailMeshLod.reducePlacedTrack(fixed);
                                } catch (RuntimeException exception) {
                                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                                            "Cannot simplify custom turnout {} chunk {}; keeping its fixed geometry",
                                            data.id(), new ChunkPos(chunk), exception);
                                }
                                if (triangles != null) result.far.put(chunk, new Mesh(fixed, null, null, triangles, null));
                                int[] tops = RailMeshLod.turnoutTops(fixed, triangles);
                                if (tops != null) result.distant.put(chunk, new Mesh(fixed, null, null, tops, null));
                            }
                        }
                    } else for (long chunk : missing) {
                        var group = new ArrayList<Mesh>();
                        for (var geometry : geometries) {
                            group.add(trackMesh(geometry, data.gauge(), nativeFailed ? null : model, null, chunk, null));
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
            var staticKind = custom && model != null && model.format() == RailDefinition.Format.IR_OBJ
                    ? SubmissionStats.Kind.IR_TURNOUT : SubmissionStats.Kind.ASSEMBLY_MODEL;
            var domain = nativeLayout ? TrackStaticMesh.PageDomain.FIXED_TURNOUT
                    : custom ? TrackStaticMesh.PageDomain.CUSTOM_TURNOUT : TrackStaticMesh.PageDomain.FIXED;
            for (var group : result.meshes.entrySet()) if (entry.chunks.contains(group.getKey())) {
                var meshes = group.getValue().stream().map(mesh -> mesh.create(domain, staticKind, entry.data.modelId())).toList();
                entry.meshes.put(group.getKey(), meshes.stream().filter(mesh -> !(mesh instanceof TrackMorphMesh)).toList());
                var moving = meshes.stream().filter(mesh -> mesh instanceof TrackMorphMesh).toList();
                if (!moving.isEmpty()) entry.tongues.put(group.getKey(), moving);
                entry.lod.removeChunk(group.getKey());
                var far = result.far.get(group.getKey());
                if (far != null) {
                    var mesh = (TrackStaticMesh)far.create(custom ? TrackStaticMesh.PageDomain.REDUCED_CUSTOM_TURNOUT
                            : TrackStaticMesh.PageDomain.REDUCED_TURNOUT, staticKind, entry.data.modelId());
                    entry.lod.fixed.put(group.getKey(), mesh);
                    NativeTurnoutLoading.associate(mesh, entry.loading);
                }
                var distant = result.distant.get(group.getKey());
                if (distant != null) {
                    var mesh = (TrackStaticMesh)distant.create(custom ? TrackStaticMesh.PageDomain.DISTANT_CUSTOM_TURNOUT
                            : TrackStaticMesh.PageDomain.DISTANT_TURNOUT, staticKind, entry.data.modelId());
                    entry.lod.distant.put(group.getKey(), mesh);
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

    private static boolean packTurnout(Result result, TrackAssemblyInstance data,
                                       ClientRailModelManager.Model model, Set<Long> chunks, boolean simple) {
        var paths = data.geometry().paths();
        var sources = railSources(model);
        double scale = model.scaleForGauge(data.gauge()), period = model.period();
        var id = data.id();
        try {
            var routes = simple ? List.of(paths.get("straight").getFirst(), paths.get("diverging").getFirst())
                    : paths.values().stream().map(List::getFirst).toList();
            var turnout = new RailTrackMeshBuilder.TurnoutLayout(routes, simple, scale, period,
                    simple || RailScriptRuntime.TURNOUT_JOINTS ? model.fit() : null);
            for (long chunk : chunks) {
                int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
                var layout = turnout.chunk(x, z);
                var full = packTurnoutTier(model, layout, sources, null);
                var reduced = full;
                try { reduced = packTurnoutTier(model, layout, sources, model.lod()); }
                catch (RuntimeException exception) {
                    org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                            "Cannot simplify pack turnout {} chunk {}; keeping its static model",
                            id, new ChunkPos(chunk), exception);
                }
                result.fixedMeshes(chunk, full, reduced, layout.placements().isEmpty()
                        ? null : distantTurnout(model, layout, null, chunk));
            }
            return true;
        } catch (IllegalArgumentException exception) {
            org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                    "Cannot prepare pack turnout {}; using generated geometry", id, exception);
            result.meshes.clear();
            result.far.clear();
            result.distant.clear();
            return false;
        }
    }

    static Mesh distantTurnout(ClientRailModelManager.Model model, RailInstanceLayout layout,
                               RailStaticSnapshot snapshot, long chunk) {
        try {
            var group = PackRailLayouts.distant(model, layout, snapshot, chunk, true);
            return group == null ? null : new Mesh(null, null, null, null, group);
        } catch (RuntimeException exception) {
            org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                    "Cannot build turnout proxy for chunk {}; keeping LOD1", new ChunkPos(chunk), exception);
            return null;
        }
    }

    private static Mesh packTurnoutTier(ClientRailModelManager.Model model, RailInstanceLayout layout,
                                      List<RailTrackMeshBuilder.Source> sources, RailMeshLod lod) {
        if (PackRailLayouts.TURNOUTS && !layout.placements().isEmpty()) {
            var group = PackRailLayouts.chords(model, layout, lod);
            if (group != null) return new Mesh(null, null, null, null, group);
        }
        return new Mesh(null, null, RailTrackMeshBuilder.expandChords(layout, sources, lod));
    }

    static Mesh scriptedTurnoutTier(ClientRailModelManager.Model model, RailStaticSnapshot snapshot,
                                    long chunk, RailMeshLod lod) {
        if (PackRailLayouts.TURNOUTS) {
            try {
                var group = PackRailLayouts.scripted(model, snapshot, chunk, lod);
                if (group != null) return new Mesh(null, null, null, null, group);
            } catch (RuntimeException exception) {
                org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn(
                        "Cannot instance scripted turnout chunk {}; using static replay", new ChunkPos(chunk), exception);
            }
        }
        return new Mesh(null, null, snapshot.build(ChunkPos.getX(chunk), ChunkPos.getZ(chunk), lod));
    }

    private static List<RailTrackMeshBuilder.Source> railSources(ClientRailModelManager.Model model) {
        return model.batches().stream().map(batch -> new RailTrackMeshBuilder.Source("", batch.texture(),
                batch.doubleSided(), batch.mesh())).toList();
    }

    // NativeRailResources merges R3/R4 into one textured source per authored LOD.
    private static RailTrackMeshBuilder.Source nativeSource(ClientRailModelManager.Model model, int tier) {
        if (tier > 0) return model.nativeLod().get(NativeRailResources.TRACK).get(tier - 1);
        var batch = model.batches().getFirst();
        return new RailTrackMeshBuilder.Source(NativeRailResources.TRACK, batch.texture(), batch.doubleSided(), batch.mesh());
    }

    private static Mesh trackMesh(TrackGeometry geometry, double gauge, ClientRailModelManager.Model model,
                                  RailStaticSnapshot snapshot, long chunk, OrdinaryRequest ordinary) {
        int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
        int tier = ordinary == null ? 0 : ordinary.tier();
        var lod = tier == 1 && model != null ? model.lod() : null;
        if (snapshot != null) {
            if (tier == 2) {
                var group = PackRailLayouts.distant(model, null, snapshot, chunk, false);
                return group == null ? null : new Mesh(null, null, null, null, group);
            }
            if (ordinary != null && PackRailLayouts.ENABLED) {
                var group = PackRailLayouts.scripted(model, snapshot, chunk, lod);
                if (group != null) return new Mesh(null, null, null, null, group);
            }
            return new Mesh(null, null, snapshot.build(x, z, lod));
        }
        if (model != null) {
            double scale = model.scaleForGauge(gauge), period = model.period();
            try {
                if (ordinary != null) {
                    var layout = ordinary.layout();
                    if (layout == null) layout = RailTrackMeshBuilder.layout(geometry, x, z, scale, period,
                            model.fits() == null ? null : model.fits().ordinary());
                    if (model.format() == RailDefinition.Format.NATIVE_OBJ) {
                        var batch = RailTrackMeshBuilder.batch(layout, nativeSource(model, tier));
                        int count = layout.placements().size();
                        return new Mesh(null, null, null, null, new RailInstanceLayout.Group(List.of(batch), count, count));
                    }
                    if (tier == 2) {
                        var group = PackRailLayouts.distant(model, layout, null, chunk, false);
                        return group == null ? null : new Mesh(null, null, null, null, group);
                    }
                    if (PackRailLayouts.ENABLED) {
                        var group = PackRailLayouts.chords(model, layout, lod);
                        if (group != null) return new Mesh(null, null, null, null, group);
                    }
                    return new Mesh(null, null, RailTrackMeshBuilder.expandChords(layout, railSources(model), lod));
                }
                var mesh = RailTrackMeshBuilder.build(geometry, railSources(model), x, z, scale, period, RailTrackMeshBuilder.Filter.ALL);
                return new Mesh(null, null, mesh);
            }
            catch (IllegalArgumentException exception) {
                if (tier != 0 || (ordinary != null && ordinary.comparison())) throw exception;
                org.slf4j.LoggerFactory.getLogger(TrackPreparation.class).warn("Cannot prepare rail model; using native geometry", exception);
            }
        }
        try { return new Mesh(TrackMeshBuilder.build(geometry, x, z, ordinary != null), null, null); }
        catch (IllegalArgumentException exception) { return new Mesh(TrackMeshData.EMPTY, null, null); }
    }
}
