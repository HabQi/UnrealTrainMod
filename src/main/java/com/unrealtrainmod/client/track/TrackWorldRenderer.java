/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.GpuMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisDrawScope;
import com.unrealtrainmod.client.compat.iris.IrisRenderStats;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.model.RailCatalog;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;

/** Independent opaque pass; static geometry is reused, with budgeted light updates. */
public final class TrackWorldRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(TrackWorldRenderer.class);
    private static final int BUILDS_PER_FRAME = 4;
    private static final int UPLOADS_PER_FRAME = 4;
    private static final long BUILD_BUDGET_NANOS = 2_000_000L;
    private static final long SLOW_BUILD_NANOS = 8_000_000L;
    private record LodView(Vec3 camera, double enterSquared, double exitSquared) {}
    private record SlowBuild(String resource, String type) {}
    private static final Set<SlowBuild> REPORTED_SLOW_BUILDS = new HashSet<>();

    /** Geometry creation and page packing share the task/time budget; cached draws do not consume it. */
    static final class BuildBudget {
        private int remaining = BUILDS_PER_FRAME;
        private long elapsed;
        private TrackRenderStats stats;

        private BuildBudget(TrackRenderStats stats) { this.stats = stats; }

        boolean available() {
            // Leave one task for pages already requested by this view, rather than spending every slot on new sources.
            int reserved = TrackStaticBuffers.WORLD.needsPageBuild() ? 1 : 0;
            if (remaining > reserved && elapsed < BUILD_BUDGET_NANOS) return true;
            if (stats != null) stats.budgetSkipped();
            return false;
        }

        boolean pageAvailable() {
            if (remaining > 0 && elapsed < BUILD_BUDGET_NANOS) return true;
            if (stats != null) stats.budgetSkipped();
            return false;
        }

        void pageFinished(long start) {
            remaining--;
            elapsed += System.nanoTime() - start;
        }

        private void finished(long start, String modelId, UUID id, int x, int z, String type) {
            long nanos = System.nanoTime() - start;
            remaining--;
            elapsed += nanos;
            if (stats != null) stats.built(nanos);
            if (nanos <= SLOW_BUILD_NANOS) return;
            var definition = RailCatalog.find(modelId == null ? null : ResourceLocation.parse(modelId));
            String resource = definition == null ? (modelId == null ? "native" : modelId)
                    : definition.source().model().toString();
            if (stats != null) stats.slowBuild(nanos, resource);
            if (REPORTED_SLOW_BUILDS.add(new SlowBuild(resource, type))) {
                LOGGER.warn("Slow track build: resource={} model={} track={} chunk={},{} type={} elapsed={}ms",
                        resource, modelId, id, x, z, type, nanos / 1_000_000.0);
            }
        }
    }

    static void resetSlowBuilds() { REPORTED_SLOW_BUILDS.clear(); }

    private static BuildBudget frameBudget = new BuildBudget(null);
    private static int frameUploads = UPLOADS_PER_FRAME;
    private static double frameTime = Double.NaN;
    private static long frame;
    private static long failureFlushFrame = -1;
    private static final TrackDrawQueue DRAW_QUEUE = new TrackDrawQueue();

    static void releaseDrawQueue() { DRAW_QUEUE.close(); }

    public static void beginFrame() {
        frame++;
        TrackStaticBuffers.WORLD.beginFrame();
        NativeTurnoutLoading.beginFrame(frame);
        frameBudget = new BuildBudget(null);
        frameUploads = UPLOADS_PER_FRAME;
        frameTime = Double.NaN;
    }

    public static void endFrame() { TrackStaticBuffers.WORLD.endFrame(); }

    private record NativeDynamic(NativeTurnoutRenderState state, TrackPartSnapshot snapshot, Set<Long> chunks) {}
    private TrackWorldRenderer() {}

    public static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS || IrisCompat.shadowPass()) return;
        renderView(event, false);
    }

    public static void renderShadow(RenderLevelStageEvent event) { renderView(event, true); }

    private static void renderView(RenderLevelStageEvent event, boolean shadow) {
        var cache = ClientTrackCache.INSTANCE;
        var level = Minecraft.getInstance().level;
        if (level == null || cache.world() != level || (cache.entries.isEmpty() && cache.assemblies.isEmpty())) return;
        RenderSystem.assertOnRenderThread();
        RenderDiagnostics.mark(shadow ? "shadowTrack" : "mainTrack");
        boolean iris = IrisCompat.active();
        NativeTurnoutLoading.view(shadow);
        var stats = TrackRenderStats.begin(level, shadow ? "shadow" : "world", iris ? "IrisCachedGroups" : "materialGroups");
        boolean compareLods = !shadow && ClientConfig.LOG_TRACK_LOD_DETAILS.getAsBoolean();
        var lodDetails = compareLods ? TrackLodDiagnostics.begin() : null;
        long stageStart = stats == null ? 0 : System.nanoTime();
        var queue = DRAW_QUEUE;
        queue.beginWorld(event.getModelViewMatrix(), event.getCamera().getPosition());
        TrackStaticBuffers.WORLD.beginView();
        var budget = frameBudget; budget.stats = stats;
        int uploads = frameUploads;
        if (Double.isNaN(frameTime)) frameTime = cache.time(event.getPartialTick().getGameTimeDeltaPartialTick(level.tickRateManager().runsNormally()));
        double time = frameTime;
        var dynamic = new ArrayList<ClientTrackCache.TurnoutEntry>();
        var nativeDynamic = new ArrayList<NativeDynamic>();
        var camera = event.getCamera().getPosition();
        double enter = 48 * GpuMemory.lod(true);
        double exit = enter - ClientConfig.LOD_HYSTERESIS_BLOCKS;
        var lodView = new LodView(Minecraft.getInstance().gameRenderer.getMainCamera().getPosition(),
                enter * enter, exit * exit);
        var modelView = new Matrix4f();
        try (var metrics = iris ? IrisRenderStats.begin(IrisRenderStats.TRACK, shadow) : null;
             var irisScope = iris ? new IrisDrawScope() : null;
             var state = iris ? null : new TrackRenderState(stats)) {
            if (failureFlushFrame != frame) {
                failureFlushFrame = frame;
                cache.flushScriptFailures();
            }
            RenderSystem.setShaderColor(1, 1, 1, 1);
            for (var entry : cache.entries.values()) {
                uploads = drawOrdinary(entry, event, level, camera, lodView, modelView, queue, budget, stats, shadow,
                        compareLods, lodDetails, uploads);
            }
            for (var entry : cache.assemblies.values()) {
                if (!entry.rendersModel()) continue;
                if (!event.getFrustum().isVisible(entry.broadBounds())) {
                    if (entry.preparation != null) TrackPreparation.assembly(entry, ClientRailModelManager.INSTANCE.model(entry.data.modelId()), level);
                    if (entry.script != null && entry.script.preparation != null)
                        prepareTurnoutMeshes(entry, ClientRailModelManager.INSTANCE.model(entry.data.modelId()), level);
                    continue;
                }
                var model = ClientRailModelManager.INSTANCE.model(entry.data.modelId());
                NativeTurnoutLoading.observe(entry);
                boolean hadNative = entry.nativeState != null || entry.crossoverState != null || entry.diamondState != null
                        || entry.doubleSlipState != null;
                boolean complete = entry.scriptActive || TrackPreparation.assembly(entry, model, level);
                if (!hadNative && stats != null) {
                    if (entry.nativeState != null) stats.nativeLayout(entry.nativeState.layout.samples(), entry.nativeState.layout.parts().size());
                    else if (entry.crossoverState != null) stats.nativeLayout(entry.crossoverState.layout.samples(), entry.crossoverState.layout.partCount());
                    else if (entry.diamondState != null) stats.nativeLayout(entry.diamondState.layout.samples(), entry.diamondState.layout.partCount());
                    else if (entry.doubleSlipState != null) {
                        var layout = entry.doubleSlipState.layout;
                        int parts = layout.fixed().size()+layout.fittings().parts().size();
                        for (var machine : entry.doubleSlipState.machines.values()) parts += machine.layout.parts().size();
                        stats.nativeLayout(parts, parts);
                    }
                }
                var chunks = TrackPreparation.loaded(entry.chunks, level);
                var natives = new ArrayList<NativeTurnoutRenderState>();
                if (entry.nativeState != null) {
                    if (entry.nativeState.loading != entry.loading) entry.nativeState.attachLoading(entry.loading);
                    entry.nativeState.movement(entry.animations.get("main").position(time));
                    natives.add(entry.nativeState);
                }
                if (entry.crossoverState != null) {
                    if (entry.crossoverState.loading != entry.loading) entry.crossoverState.attachLoading(entry.loading);
                    for (var control : entry.crossoverState.switches.entrySet()) {
                        control.getValue().movement(entry.animations.get(control.getKey()).position(time));
                        natives.add(control.getValue());
                    }
                }
                if (entry.doubleSlipState != null) {
                    if (entry.doubleSlipState.loading != entry.loading) entry.doubleSlipState.attachLoading(entry.loading);
                    for (var machine : entry.doubleSlipState.machines.entrySet()) {
                        machine.getValue().movement(entry.animations.get(machine.getKey()).position(time));
                        natives.add(machine.getValue());
                    }
                }
                boolean scripted = entry.script != null && model != null && model.scripted() && !entry.scriptFailed;
                if (scripted && !entry.prepared() && !shadow && entry.scriptPrepareFrame != frame && budget.available()) {
                    entry.scriptPrepareFrame = frame;
                    long start = System.nanoTime();
                    try { prepareAssemblyScript(entry.script, model, time); }
                    finally { budget.finished(start, entry.data.modelId(), entry.data.id(), 0, 0, "turnoutScriptPrepare"); }
                }
                if (scripted && !entry.scriptFailed && entry.prepared()) {
                    boolean wasActive = entry.scriptActive;
                    boolean scriptsReady = prepareTurnoutMeshes(entry, model, level);
                    if (wasActive && entry.scriptFailed) complete = TrackPreparation.assembly(entry, model, level);
                    if (!entry.scriptFailed && !entry.scriptActive && !entry.scriptActivating) {
                        scriptsReady &= stage(entry.script.meshes, chunks, level, stats);
                        scriptsReady &= entry.script.parts.ready(entry.script.currentSnapshot, iris, stats);
                        if (scriptsReady) {
                            entry.scriptActivating = true;
                            int version = entry.generation;
                            com.unrealtrainmod.client.ModelUploads.commit(() -> {
                                if (version != entry.generation) return;
                                entry.scriptActivating = false;
                                if (entry.prepared() && !entry.scriptFailed) entry.activateScripts();
                            });
                        }
                    }
                }
                var lod = entry.lod;
                var activeScript = entry.scriptActive ? entry.script : null;
                var reducedMeshes = activeScript == null ? lod.fixed : activeScript.reducedMeshes;
                boolean custom = entry.customGeometry();
                boolean nativeLayout = entry.nativeState != null || entry.crossoverState != null || entry.diamondState != null
                        || entry.doubleSlipState != null;
                boolean customLod = custom && !reducedMeshes.isEmpty();
                boolean hasLod = nativeLayout || customLod;
                boolean preferLod = hasLod && lod.requestDetail(entry.broadBounds().distanceToSqr(lodView.camera()),
                        lodView.enterSquared(), lodView.exitSquared());
                boolean customPartsReady = !custom || (activeScript == null ? stageTongues(entry, chunks, level, stats, time)
                        : activeScript.parts.ready(activeScript.currentSnapshot, iris, stats));
                boolean lodReady = false;
                if (hasLod && (preferLod || lod.active)) {
                    lodReady = stage(reducedMeshes, chunks, level, stats) && customPartsReady;
                    for (var nativeState : natives) lodReady &= nativeState.lodReady(iris, stats);
                }
                boolean keepFull = entry.visibilityFrame == frame ? !lod.active : !preferLod || !lodReady;
                boolean ready = false;
                if (keepFull) {
                    ready = (activeScript == null ? stageGroups(entry.meshes, chunks, level, stats)
                            : stage(activeScript.meshes, chunks, level, stats)) && customPartsReady;
                    if (!custom) ready &= stageTongues(entry, chunks, level, stats, time);
                    for (var nativeState : natives) ready &= nativeState.fullReady(iris, stats);
                }
                if (entry.visibilityFrame != frame) {
                    entry.visibilityFrame = frame;
                    boolean fullReady = (entry.scriptActive || complete) && ready;
                    lod.active = lodReady && (preferLod || !fullReady);
                    entry.visible = lod.active || fullReady;
                    if (preferLod && !lodReady && stats != null) {
                        if (customLod) stats.customLodPending();
                        else stats.nativeLodPending();
                    }
                }
                if (!entry.visible) { if (stats != null) stats.pending(); continue; }
                if (activeScript != null) {
                    dynamic.add(activeScript);
                    var meshes = lod.active ? reducedMeshes : activeScript.meshes;
                    for (long chunk : chunks) uploads = draw(stats, queue, event, level, camera, modelView, uploads,
                            meshes.get(chunk), TrackRenderStats.STRUCTURE_ASSEMBLY);
                    continue;
                }
                for (var nativeState : natives) {
                    nativeState.detail(lod.active);
                    prepareNativeEndpoint(nativeState, entry.chunks, event, level, queue, shadow, stats);
                    var snapshot = nativeState.drawSnapshot();
                    if (snapshot != null) nativeDynamic.add(new NativeDynamic(nativeState, snapshot, entry.chunks));
                }
                for (long chunk : chunks) {
                    if (stats != null) stats.chunk();
                    if (lod.active) {
                        var reduced = reducedMeshes.get(chunk);
                        if (reduced != null) uploads = draw(stats, queue, event, level, camera, modelView, uploads, reduced,
                                TrackRenderStats.STRUCTURE_ASSEMBLY);
                    } else {
                        var fixed = entry.meshes.get(chunk);
                        if (fixed != null) uploads = drawAll(stats, queue, event, level, camera, modelView, uploads, fixed);
                    }
                    var moving = entry.tongues.get(chunk);
                    if (moving != null) uploads = drawAll(stats, queue, event, level, camera, modelView, uploads, moving);
                }
                if (entry.nativeFailed && stats != null) stats.nativeFallback("layout_or_resource");
            }
            if (iris) {
                for (var entry : nativeDynamic) uploads = entry.state.parts.drawIris(entry.snapshot, null, 1,
                        entry.chunks, event, level, queue, uploads, stats, budget, shadow);
                for (var entry : dynamic) uploads = entry.parts.drawIris(entry.currentSnapshot, entry.previousSnapshot,
                        entry.snapshotFraction(time), entry.chunks, event, level, queue, uploads, stats, budget, shadow);
            }
            uploads = TrackStaticBuffers.WORLD.prepare(level, budget, uploads, stats);
            queue.resolve(TrackStaticBuffers.WORLD, stats, lodDetails);
            TrackStaticBuffers.WORLD.collectStats(stats);
            if (irisScope != null) irisScope.beginTrackBatch();
            queue.draw(state, event.getProjectionMatrix(), stats);
            if (!iris) {
                for (var entry : nativeDynamic) uploads = entry.state.parts.draw(state, entry.snapshot, null, 1,
                        entry.chunks, event, level, uploads, stats);
                for (var entry : dynamic) uploads = entry.parts.draw(state, entry.currentSnapshot, entry.previousSnapshot,
                        entry.snapshotFraction(time), entry.chunks, event, level, uploads, stats);
            }
            cache.collectStats(stats, time);
        } finally {
            queue.clear(); frameUploads = uploads;
            RenderDiagnostics.mark(shadow ? "afterShadowTrack" : "afterMainTrack");
            if (stats != null) { stats.stage(System.nanoTime() - stageStart); stats.endFrame(); }
        }
        if (stats != null) stats.logIfDue();
        if (lodDetails != null) lodDetails.log();
    }

    private static boolean stage(java.util.Map<Long, ? extends TrackRenderMesh> meshes, Set<Long> chunks,
                                 ClientLevel level, TrackRenderStats stats) {
        return stage(meshes, chunks, level, stats, TrackRenderStats.STRUCTURE_ASSEMBLY);
    }
    private static boolean stage(java.util.Map<Long, ? extends TrackRenderMesh> meshes, Set<Long> chunks,
                                 ClientLevel level, TrackRenderStats stats, int structure) {
        boolean ready = meshes.keySet().containsAll(chunks);
        for (long chunk : chunks) {
            var mesh = meshes.get(chunk);
            if (mesh != null) ready &= stage(mesh, level, stats, structure);
        }
        return ready;
    }
    private static boolean stageGroups(java.util.Map<Long, List<TrackRenderMesh>> groups, Set<Long> chunks,
                                       ClientLevel level, TrackRenderStats stats) {
        boolean ready = true;
        for (long chunk : chunks) {
            var group = groups.get(chunk);
            if (group != null) for (var mesh : group) ready &= stage(mesh, level, stats);
        }
        return ready;
    }

    private static boolean stageTongues(ClientTrackCache.AssemblyEntry entry, Set<Long> chunks,
                                       ClientLevel level, TrackRenderStats stats, double time) {
        if (entry.tongues.isEmpty()) return true;
        float movement = entry.animations.get("main").position(time);
        for (var group : entry.tongues.values()) for (var mesh : group)
            ((TrackMorphMesh)mesh).movement(movement);
        return stageGroups(entry.tongues, chunks, level, stats);
    }
    private static boolean stage(TrackRenderMesh mesh, ClientLevel level, TrackRenderStats stats) {
        return stage(mesh, level, stats, TrackRenderStats.STRUCTURE_ASSEMBLY);
    }
    private static boolean stage(TrackRenderMesh mesh, ClientLevel level, TrackRenderStats stats, int structure) {
        if (mesh.isEmpty()) return true;
        boolean textures = mesh.texturesReady();
        if (mesh instanceof TrackStaticMesh fixed) {
            TrackStaticBuffers.WORLD.request(fixed, structure);
            return textures && TrackStaticBuffers.WORLD.ready(fixed);
        }
        var moving = (TrackMorphMesh)mesh;
        moving.upload(level, frameUploads, stats);
        return textures && moving.isUploaded();
    }

    private static void prepareAssemblyScript(ClientTrackCache.TurnoutEntry entry, ClientRailModelManager.Model model, double time) {
        if (model.script() == null) {
            entry.owner.failScripts(entry, "script unavailable", null);
            return;
        }
        String phase = entry.assemblyScript == null ? "script init"
                : entry.staticSnapshot == null ? "static capture" : "dynamic capture";
        try {
            if (entry.assemblyScript == null) {
                entry.assemblyScript = model.script().newTurnout(entry.view, entry.animation.position(time));
                return;
            }
            if (entry.staticSnapshot == null) {
                entry.staticSnapshot = entry.assemblyScript.captureAssemblyStatic(entry.animation.position(time),
                        model.scaleForGauge(entry.owner.data.gauge()));
                if (entry.staticSnapshot == null) entry.owner.failScripts(entry, "static capture", null);
                return;
            }
            var a = entry.view.origin();
            var anchor = BlockPos.containing(a.x(), a.y() + 0.0625, a.z());
            entry.parts = new RailPartRenderer(new TrackVector(
                    anchor.getX(), anchor.getY(), anchor.getZ()), Math.floor(a.y() / 16) * 16);
            entry.scriptAttempted = true;
            entry.captureDynamic(time);
        } catch (IOException | RuntimeException | LinkageError exception) {
            entry.owner.failScripts(entry, phase, exception);
        }
    }

    /** Stage the ordinary-turnout static replay before replacing its fallback appearance. */
    private static boolean prepareTurnoutMeshes(ClientTrackCache.AssemblyEntry entry, ClientRailModelManager.Model model,
                                               ClientLevel level) {
        var turnout = entry.script;
        var chunks = TrackPreparation.loaded(entry.chunks, level);
        if (turnout.meshes.keySet().containsAll(chunks)) return true;
        if (turnout.preparation == null) {
            var missing = new HashSet<>(chunks); missing.removeAll(turnout.meshes.keySet());
            var snapshot = turnout.staticSnapshot;
            var lod = model.lod();
            var id = entry.data.id();
            turnout.preparation = com.unrealtrainmod.client.ModelPreparation.track(() -> {
                var result = new java.util.LinkedHashMap<Long, TrackPreparation.ScriptedTurnoutMesh>();
                for (long chunk : missing) {
                    int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
                    var full = snapshot.build(x, z);
                    var reduced = full;
                    try { reduced = snapshot.build(x, z, lod); }
                    catch (RuntimeException exception) {
                        LOGGER.warn("Cannot simplify scripted turnout {} chunk {}; keeping its static mesh",
                                id, new ChunkPos(chunk), exception);
                    }
                    result.put(chunk, new TrackPreparation.ScriptedTurnoutMesh(full, reduced));
                }
                return java.util.Map.copyOf(result);
            }, values -> values.values().stream().mapToLong(TrackPreparation.ScriptedTurnoutMesh::bytes).sum(), ignored -> {});
        }
        if (turnout.preparation == null || !turnout.preparation.ready()) return false;
        try {
            var prepared = turnout.preparation.take();
            for (var value : prepared.entrySet()) if (entry.chunks.contains(value.getKey())) {
                var mesh = value.getValue();
                turnout.meshes.put(value.getKey(), new RailTrackGpuMesh(mesh.full(), TrackStaticMesh.PageDomain.CUSTOM_TURNOUT));
                turnout.reducedMeshes.put(value.getKey(), new RailTrackGpuMesh(mesh.reduced(),
                        TrackStaticMesh.PageDomain.REDUCED_CUSTOM_TURNOUT));
            }
        } catch (RuntimeException exception) { entry.failScripts(turnout, "static replay", exception); return false; }
        finally {
            if (turnout.preparation != null) { turnout.preparation.close(); turnout.preparation = null; }
        }
        return turnout.meshes.keySet().containsAll(chunks);
    }

    private static void prepareNativeEndpoint(NativeTurnoutRenderState nativeState, Set<Long> chunks,
                                              RenderLevelStageEvent event, ClientLevel level, TrackDrawQueue queue,
                                              boolean shadow, TrackRenderStats stats) {
        if (!nativeState.prepareEndpoint(frame, chunks, level, shadow, stats)) return;
        var camera = event.getCamera().getPosition();
        for (var entry : nativeState.endpointMeshes().entrySet()) {
            long chunk = entry.getKey();
            if (!chunks.contains(chunk) || !level.hasChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk))) continue;
            var mesh = entry.getValue().mesh();
            if (stats != null) stats.candidate();
            if (mesh.isEmpty() || !event.getFrustum().isVisible(mesh.bounds())) continue;
            var origin = mesh.origin();
            var view = new Matrix4f(event.getModelViewMatrix()).translate((float)(origin.x()-camera.x),
                    (float)-camera.y, (float)(origin.z()-camera.z));
            queue.addStatic(mesh, view, TrackRenderStats.STRUCTURE_ASSEMBLY);
            if (stats != null) stats.visible();
        }
    }

    private static int drawOrdinary(ClientTrackCache.Entry entry, RenderLevelStageEvent event, ClientLevel level,
                                    Vec3 camera, LodView lodView, Matrix4f modelView, TrackDrawQueue queue,
                                    BuildBudget budget, TrackRenderStats stats, boolean shadow, boolean compareLods,
                                    TrackLodDiagnostics lodDetails, int uploads) {
        var model = ClientRailModelManager.INSTANCE.model(entry.data.modelId());
        TrackPreparation.finishTrack(entry, model);
        boolean needsScript = entry.staticSnapshot == null && model != null && model.script() != null && !model.script().failed();
        boolean tryCapture = needsScript && !shadow;
        var missing = new ArrayList<TrackPreparation.OrdinaryRequest>();
        var comparisons = compareLods ? new ArrayList<TrackPreparation.OrdinaryRequest>() : null;
        for (long chunk : TrackPreparation.loaded(entry.chunks, level)) {
            var bounds = entry.broadBounds(ChunkPos.getX(chunk), ChunkPos.getZ(chunk), model);
            var previous = entry.variants.get(chunk);
            var retained = previous == null || previous.active == null ? entry.retired.get(chunk) : previous.active;
            if (!event.getFrustum().isVisible(bounds)
                    && (retained == null || retained.isEmpty() || !event.getFrustum().isVisible(retained.bounds()))) continue;
            if (tryCapture) {
                tryCapture = false;
                if (budget.available()) {
                    long start = System.nanoTime();
                    try { prepareTrackScript(entry, model); }
                    finally { budget.finished(start, entry.data.modelId(), entry.data.id(), 0, 0, "railStaticCapture"); }
                    needsScript = false;
                }
            }

            if (stats != null) stats.chunk();
            var variants = entry.variants.computeIfAbsent(chunk, ignored -> new ClientTrackCache.OrdinaryChunk());
            boolean firstView = variants.frame != frame;
            if (firstView) {
                double threshold = variants.preferReduced ? lodView.exitSquared() : lodView.enterSquared();
                var full = variants.full;
                var reference = full != null && !full.isEmpty() ? full : variants.reduced;
                var lodBounds = reference == null || reference.isEmpty() ? bounds : reference.bounds();
                variants.lodDistanceSquared = lodBounds.distanceToSqr(lodView.camera());
                variants.preferReduced = model != null && variants.lodDistanceSquared >= threshold;
                variants.frame = frame;
            }
            boolean reduced = variants.preferReduced;
            if (model != null && (variants.failed(reduced) || TrackStaticBuffers.WORLD.failed(variants.mesh(reduced)))) {
                reduced = !reduced;
            }
            var target = variants.mesh(reduced);
            if (target == null && !variants.failed(reduced) && !needsScript && entry.preparation == null) {
                missing.add(new TrackPreparation.OrdinaryRequest(chunk, variants, reduced, false));
            }
            if (comparisons != null && entry.preparation == null && !needsScript && model != null && target != null
                    && target.source() == TrackRenderStats.RAIL_MODEL && variants.mesh(!reduced) == null
                    && !variants.failed(!reduced)
                    && variants.comparisonTriangles(!reduced) == ClientTrackCache.OrdinaryChunk.COMPARISON_UNBUILT) {
                comparisons.add(new TrackPreparation.OrdinaryRequest(chunk, variants, !reduced, true));
            }
            boolean ready = ordinaryReady(target, level, stats);
            if (!ready && stats != null) stats.pendingLod(reduced);
            if (firstView) {
                var other = variants.mesh(!reduced);
                if (ready) variants.active = target;
                else variants.active = ordinaryReady(other, level, stats) ? other : null;
                if (variants.active != null) {
                    var retired = entry.retired.remove(chunk);
                    if (retired != null) retired.close();
                }
            }
            var display = variants.active == null ? entry.retired.get(chunk) : variants.active;
            if (lodDetails != null) lodDetails.observe(entry, chunk, variants, display, model != null);
            if (display != null) {
                uploads = draw(stats, queue, event, level, camera, modelView, uploads, display, TrackRenderStats.STRUCTURE_TRACK);
            }
        }
        TrackPreparation.requestTrack(entry, model, missing.isEmpty() && comparisons != null ? comparisons : missing);
        return uploads;
    }

    private static boolean ordinaryReady(TrackStaticMesh mesh, ClientLevel level, TrackRenderStats stats) {
        return mesh != null && stage(mesh, level, stats, TrackRenderStats.STRUCTURE_TRACK);
    }

    private static int drawAll(TrackRenderStats stats, TrackDrawQueue queue, RenderLevelStageEvent event,
                               ClientLevel level, Vec3 camera, Matrix4f modelView, int uploads,
                               List<TrackRenderMesh> group) {
        for (var mesh : group) {
            uploads = draw(stats, queue, event, level, camera, modelView, uploads, mesh,
                    TrackRenderStats.STRUCTURE_ASSEMBLY);
        }
        return uploads;
    }

    private static int draw(TrackRenderStats stats, TrackDrawQueue queue, RenderLevelStageEvent event,
                            ClientLevel level, Vec3 camera, Matrix4f modelView, int uploads,
                            TrackRenderMesh mesh, int structure) {
        if (stats != null) stats.candidate();
        if (mesh.isEmpty()) {
            if (stats != null) stats.empty();
            return uploads;
        }
        if (!event.getFrustum().isVisible(mesh.bounds())) return uploads;
        if (stats != null) stats.visible();
        if (mesh instanceof TrackStaticMesh fixed) {
            TrackStaticBuffers.WORLD.request(fixed, structure);
            var view = event.getModelViewMatrix();
            if (!TrackStaticBuffers.WORLD.regional(fixed, structure)) {
                var origin = mesh.origin();
                view = new Matrix4f(view).translate((float)(origin.x() - camera.x),
                        (float)-camera.y, (float)(origin.z() - camera.z));
            }
            long start = stats == null ? 0 : System.nanoTime();
            queue.addStatic(fixed, view, structure);
            if (stats != null) stats.grouped(System.nanoTime() - start);
        } else {
            var moving = (TrackMorphMesh)mesh;
            uploads -= moving.upload(level, uploads, stats);
            if (!moving.isUploaded()) {
                if (stats != null) stats.pending();
                return uploads;
            }
            var origin = moving.origin();
            modelView.set(event.getModelViewMatrix()).translate((float)(origin.x() - camera.x),
                    (float)(origin.y() - camera.y), (float)(origin.z() - camera.z));
            long start = stats == null ? 0 : System.nanoTime();
            moving.enqueue(queue, new Matrix4f(modelView), structure);
            if (stats != null) stats.grouped(System.nanoTime() - start);
        }
        return uploads;
    }

    private static void prepareTrackScript(ClientTrackCache.Entry entry, ClientRailModelManager.Model model) {
        var start = entry.geometry.sample(0).position();
        var point = BlockPos.containing(start.x(), start.y() + 0.0625, start.z());
        entry.staticSnapshot = model.script().captureStatic(entry.geometry, point,
                model.scaleForGauge(entry.data.gauge()), false);
        if (entry.staticSnapshot == null) ClientTrackCache.INSTANCE.invalidateScriptedModel(model);
    }
}
