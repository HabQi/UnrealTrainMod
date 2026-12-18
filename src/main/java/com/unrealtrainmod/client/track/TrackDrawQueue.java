/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.GpuResidency;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisDrawScope;
import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.client.compat.iris.IrisRenderTypes;
import com.unrealtrainmod.client.compat.iris.IrisRenderStats;
import java.nio.IntBuffer;
import java.util.Comparator;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;

/** Per-view requests; reusable native range workspaces never own a page or cached mesh. */
final class TrackDrawQueue implements AutoCloseable {
    private record Draw(RenderType type, VertexBuffer buffer, Matrix4f modelView,
                        int source, int structure, int vertices, int triangles, int storedVertices,
                        float movement, IrisGeometryCache.Mesh cached, int light,
                        TrackStaticMesh owner, TrackStaticBuffers.Range range, NativeTurnoutLoading.Trace loading,
                        TrackLodDiagnostics.Sample lodSample, TurnoutBatching.Run fixed) {}
    private final List<Draw> requests = new ArrayList<>();
    private final List<RailTrackGpuMesh> fixedTurnouts = new ArrayList<>();
    private final List<Draw> fixedInstances = new ArrayList<>(), fixedStatic = new ArrayList<>();
    private final LinkedHashMap<RenderType, List<Draw>> groups = new LinkedHashMap<>();
    private boolean resolved, iris;
    private IntBuffer first, counts;
    private PointerBuffer offsets;
    private int capacity;
    private final Long2ObjectOpenHashMap<Matrix4f> views = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet chunks = new LongOpenHashSet(16);
    private final Matrix4f world = new Matrix4f();
    private Vec3 camera;
    private Frustum frustum;
    private RailGpuCulling worldCulling, shadowCulling, culling;
    private final RailInstanceBuffer.Binding railBinding = new RailInstanceBuffer.Binding();
    private final IdentityHashMap<TrackStaticMesh, Boolean> containment = new IdentityHashMap<>();
    private static final Comparator<Draw> PAGE_ORDER = Comparator
            .comparingLong((Draw draw) -> draw.range.page().chunk)
            .thenComparingLong(draw -> draw.range.page().order)
            .thenComparingInt(draw -> draw.range.first());

    void beginWorld(Matrix4f view, Vec3 camera, Frustum frustum, boolean shadow) {
        begin();
        this.frustum = frustum;
        if (shadow) {
            if (shadowCulling == null) shadowCulling = new RailGpuCulling(true);
            culling = shadowCulling;
        } else {
            if (worldCulling == null) worldCulling = new RailGpuCulling(false);
            culling = worldCulling;
        }
        world.set(view);
        this.camera = camera;
    }

    Matrix4f regionView(TrackStaticBuffers.Page page) {
        var view = views.get(page.chunk);
        if (view == null) {
            view = new Matrix4f(world).translate((float)(page.origin.x() - camera.x), (float)-camera.y,
                    (float)(page.origin.z() - camera.z));
            views.put(page.chunk, view);
        }
        return view;
    }

    void begin() {
        clear();
        iris = IrisCompat.active();
        resolved = false;
    }

    void addWorldStatic(TrackStaticMesh mesh, int structure) {
        // Regional ranges use their page origin at resolve time, including settled blades.
        var view = world;
        if (!TrackStaticBuffers.WORLD.regional(mesh, structure)) {
            var origin = mesh.origin();
            view = new Matrix4f(world).translate((float)(origin.x() - camera.x),
                    (float)-camera.y, (float)(origin.z() - camera.z));
        }
        addStatic(mesh, view, structure);
    }

    void addStatic(TrackStaticMesh mesh, Matrix4f modelView, int structure) {
        if (camera != null && TurnoutParts.REGIONAL && mesh instanceof RailTrackGpuMesh rail && rail.turnout()) {
            fixedTurnouts.add(rail);
            return;
        }
        requests.add(new Draw(null, null, modelView, mesh.source(), structure, 0, 0, 0,
                Float.NaN, null, 0, mesh, null, NativeTurnoutLoading.owner(mesh), null, null));
    }

    void resolve(TrackStaticBuffers buffers, TrackRenderStats stats, TrackLodDiagnostics lodDetails) {
        for (var request : requests) {
            if (request.owner() == null) { addResolved(request); continue; }
            var lodSample = lodDetails == null ? null : lodDetails.sample(request.owner());
            if (!buffers.enqueueRanges(request.owner(), this, request.modelView(), stats, lodSample)) {
                if (stats != null) stats.pending();
            }
        }
        if (!fixedTurnouts.isEmpty()) {
            long start = stats == null ? 0 : System.nanoTime();
            for (var mesh : fixedTurnouts) buffers.visibleTurnout(mesh, stats);
            buffers.enqueueTurnouts(this, stats);
            if (stats != null) stats.turnoutInstances.resolveNanos += System.nanoTime() - start;
            fixedTurnouts.clear();
        }
        requests.clear();
        resolved = true;
    }

    void addTurnout(TurnoutBatching.Run run) {
        var page = run.first.page();
        var owner = run.owners[0];
        var target = page.instances == null ? fixedStatic : fixedInstances;
        target.add(new Draw(page.type, page.buffer, regionView(page), page.source, page.structure,
                run.references, run.references / 3, run.stored, Float.NaN, null, 0, owner,
                run.first, NativeTurnoutLoading.owner(owner), null, run));
    }

    void addStaticRange(TrackStaticMesh owner, TrackStaticBuffers.Range range, Matrix4f modelView, TrackRenderStats stats,
                        NativeTurnoutLoading.Trace loading, TrackLodDiagnostics.Sample lodSample) {
        var page = range.page();
        addResolved(new Draw(page.type, page.buffer, modelView, page.source, page.structure,
                range.count(), range.count() / 3, range.storedVertices(),
                Float.NaN, null, 0, owner, range, loading, lodSample, null));
        if (stats != null && page.source == TrackRenderStats.RAIL_MODEL
                && page.structure == TrackRenderStats.STRUCTURE_TRACK) stats.railChunkBatch(range.sourceChunk(), page.type);
    }

    void addNative(VertexBuffer buffer, Matrix4f modelView, int structure, int vertices) {
        int stored = IrisCompat.active() ? vertices / 4 * 6 : vertices;
        var type = IrisCompat.active() ? IrisRenderTypes.get(ClientModelManager.WHITE, false, false, true)
                : TrackRenderTypes.OPAQUE;
        add(new Draw(type, buffer, modelView, TrackRenderStats.NATIVE, structure,
                stored, vertices / 2, stored, Float.NaN, null, 0, null, null, null, null, null));
    }

    void addMorph(VertexBuffer buffer, Matrix4f modelView, int structure, int vertices, float movement) {
        add(new Draw(TrackRenderTypes.MORPH, buffer, modelView, TrackRenderStats.NATIVE, structure,
                vertices, vertices / 2, vertices, movement, null, 0, null, null, null, null, null));
    }

    void addCached(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f modelView, int light, NativeTurnoutLoading.Trace loading) {
        add(new Draw(type, null, modelView, TrackRenderStats.RAIL_MODEL, TrackRenderStats.STRUCTURE_ASSEMBLY,
                mesh.vertices, mesh.vertices / 3, mesh.vertices, Float.NaN, mesh, light, null, null, loading, null, null));
    }

    private void add(Draw draw) {
        if (resolved) addResolved(draw);
        else requests.add(draw);
    }

    private void addResolved(Draw draw) {
        groups.computeIfAbsent(draw.type(), ignored -> new ArrayList<>()).add(draw);
    }

    void draw(TrackRenderState state, Matrix4f projection, TrackRenderStats stats) {
        long start = stats == null ? 0L : System.nanoTime();
        long irisStart = IrisRenderStats.clock();
        RailCullingStats metrics = null;
        long cullStart = 0, queueEnd = 0;
        try {
            // The indirect command cursor follows the exact order of the graphics passes.
            if (!fixedInstances.isEmpty()) prepareInstances(fixedInstances, stats, projection);
            for (var group : groups.values()) prepareList(group, stats, projection);
            if (culling != null && culling.hasRuns()) {
                if (stats != null) {
                    metrics = stats.culling;
                    cullStart = System.nanoTime();
                    metrics.planNanos += cullStart - start;
                    stats.beginSubmit();
                }
                culling.prepare(frustum, metrics);
            }
            railBinding.measure(metrics);
            long begin = metrics == null ? 0 : System.nanoTime();
            if (metrics != null) {
                metrics.cpuNanos += begin - cullStart;
                stats.beginQueue();
            }
            // Order opaque fixed pages by shader family. Leave all other requests in their original order.
            if (!fixedInstances.isEmpty()) {
                drawList(fixedInstances, state, projection, stats);
                railBinding.close();
            }
            for (var group : groups.values()) {
                drawList(group, state, projection, stats);
                railBinding.close();
            }
            if (!fixedStatic.isEmpty()) drawList(fixedStatic, state, projection, stats);
            if (metrics != null) {
                stats.endQueue();
                queueEnd = System.nanoTime();
                metrics.queueCpu += queueEnd - begin;
            }
        } finally {
            if (stats != null) stats.timeSource(null);
            railBinding.counter = null;
            railBinding.close();
            railBinding.measure(null);
            if (culling != null) culling.finish();
            IrisRenderStats.submit(irisStart);
            clear();
            if (stats != null) {
                long end = System.nanoTime();
                stats.submitted(end - start);
                if (queueEnd != 0) {
                    metrics.finishNanos += end - queueEnd;
                    metrics.totalNanos += end - start;
                    metrics.maxNanos = Math.max(metrics.maxNanos, end - start);
                }
            }
        }
    }

    void drawPreview(TrackRenderState state, Matrix4f projection) {
        iris = false;
        draw(state, projection, null);
    }

    private static boolean regional(Draw draw) {
        return draw.range != null && draw.range.page().regional;
    }

    private void prepareList(List<Draw> draws, TrackRenderStats stats, Matrix4f projection) {
        // Only regional opaque ranges may be sorted. Moving parts remain ordering boundaries.
        for (int i = 0; i < draws.size();) {
            if (!regional(draws.get(i))) { i++; continue; }
            int end = i + 1;
            while (end < draws.size() && regional(draws.get(end))) end++;
            if (end - i > 1) draws.subList(i, end).sort(PAGE_ORDER);
            i = end;
        }
        prepareInstances(draws, stats, projection);
    }

    private boolean inside(TrackStaticMesh owner) {
        if (!RailInstanceBuffer.OPTIMIZE) return culling.inside(owner);
        Boolean inside = containment.get(owner);
        if (inside == null) {
            inside = culling.inside(owner);
            containment.put(owner, inside);
        }
        return inside;
    }

    private void prepareInstances(List<Draw> draws, TrackRenderStats stats, Matrix4f projection) {
        if (culling == null) return;
        for (int i = 0; i < draws.size();) {
            var draw = draws.get(i);
            if (draw.range == null || draw.range.page().instances == null) { i++; continue; }
            var fixed = draw.fixed;
            int end = fixed != null ? i + 1 : rangeEnd(draws, i);
            var page = draw.range.page();
            int refs = page.instances.references;
            var last = draws.get(end - 1).range;
            var tier = stats == null ? null : stats.instanceStats((RailTrackGpuMesh)draw.owner);
            if (!culling.hasRuns()) culling.begin(frustum, world, projection, camera, stats != null);
            int count = (fixed != null ? fixed.references : last.first() + last.count() - draw.range.first()) / refs;
            var metrics = stats == null ? null : stats.culling;
            boolean select = true;
            if (culling.automatic()) {
                // Keep tiny batches on the direct path even at a frustum boundary.
                if (count < 8 || (long)count * (refs / 3) < 8192) {
                    select = false;
                    if (metrics != null) metrics.small++;
                    if (tier != null) tier.counter.small++;
                } else {
                    long boundary = 0;
                    int owners = fixed != null ? fixed.owners.length : end - i;
                    for (int j = 0; j < owners; j++) {
                        var owner = fixed != null ? fixed.owners[j] : draws.get(i + j).owner;
                        if (!inside(owner)) {
                            boundary += fixed != null ? fixed.ownerTriangles[j] : draws.get(i + j).triangles;
                            if (!RailInstanceBuffer.OPTIMIZE || boundary >= 8192) break;
                        }
                    }
                    select = boundary >= 8192 || (!RailInstanceBuffer.OPTIMIZE && boundary > 0);
                    if (!select && metrics != null) {
                        if (boundary == 0) { metrics.inside++; tier.counter.inside++; }
                        else { metrics.small++; tier.counter.boundary++; }
                    }
                }
            }
            var source = kind(draw);
            boolean ordinary = fixed == null && source.ordinary();
            var previous = i == 0 ? null : draws.get(i - 1);
            boolean joins = ordinary && previous != null && previous.range != null && previous.range.page() == page
                    && previous.type == draw.type && previous.modelView.equals(draw.modelView) && sameRail(previous, draw);
            culling.add(page, draw.range.first() / refs, count, end, tier, select, ordinary ? source : null, joins, metrics);
            i = end;
        }
    }

    // Page identity covers geometry and material, but packs can alias a mesh under different model IDs.
    private static boolean sameRail(Draw a, Draw b) {
        return ((RailTrackGpuMesh)a.owner).statsKey.equals(((RailTrackGpuMesh)b.owner).statsKey);
    }

    // Compute and graphics must consume the exact same ranges, including gaps and non-zero page starts.
    private static int rangeEnd(List<Draw> draws, int first) {
        var draw = draws.get(first);
        var page = draw.range.page();
        int end = first + 1;
        while (end < draws.size()) {
            var next = draws.get(end);
            if (next.range == null || next.range.page() != page || !next.modelView.equals(draw.modelView)) break;
            var previous = draws.get(end - 1).range;
            if (page.instances != null && (previous.first() + previous.count() != next.range.first()
                    || !sameRail(draw, next))) break;
            end++;
        }
        return end;
    }

    private void drawList(List<Draw> draws, TrackRenderState state, Matrix4f projection, TrackRenderStats stats) {
        for (int i = 0; i < draws.size();) {
            var draw = draws.get(i);
            var fixed = draw.fixed;
            if (draw.range == null || draw.range.page().instances == null
                    || (fixed != null && i > 0 && draws.get(i - 1).type != draw.type)) railBinding.close();
            if (draw.range() != null) {
                var page = draw.range().page();
                boolean instanced = page.instances != null;
                var run = instanced && culling != null ? culling.next() : null;
                int end = fixed != null ? i + 1 : run != null ? run.end() : rangeEnd(draws, i);
                int inputs = fixed == null ? end - i : fixed.inputs;
                if (!instanced) {
                    ensure(fixed == null ? inputs : fixed.starts.length);
                    first.clear(); counts.clear(); offsets.clear();
                }
                int ranges = 0, vertices = 0, triangles = 0, stored = 0;
                int crossChunks;
                if (fixed != null) {
                    vertices = fixed.references;
                    triangles = vertices / 3;
                    stored = fixed.stored;
                    crossChunks = fixed.crossChunks;
                    if (!instanced) {
                        ranges = fixed.starts.length;
                        first.put(0, fixed.starts);
                        counts.put(0, fixed.counts);
                    }
                } else {
                    boolean measure = page.regional && inputs > 1;
                    if (measure) chunks.clear();
                    for (int j = i; j < end; j++) {
                        var member = draws.get(j);
                        var range = member.range();
                        if (measure) chunks.add(range.sourceChunk());
                        vertices += member.vertices();
                        triangles += member.triangles();
                        if (instanced) continue;
                        if (ranges > 0 && first.get(ranges - 1) + counts.get(ranges - 1) == range.first()) {
                            counts.put(ranges - 1, counts.get(ranges - 1) + range.count());
                        } else {
                            first.put(ranges, range.first()); counts.put(ranges, range.count()); ranges++;
                        }
                        stored += member.storedVertices();
                    }
                    crossChunks = measure ? chunks.size() - 1 : 0;
                }
                if (!instanced) { first.limit(ranges); counts.limit(ranges); }
                SubmissionStats.Counter counter = null;
                if (stats != null) {
                    var kind = kind(draw);
                    for (int j = i + 1; j < end; j++) {
                        if (kind(draws.get(j)) != kind) { kind = SubmissionStats.Kind.SHARED; break; }
                    }
                    counter = stats.submissions.get(kind);
                    stats.timeSource(counter);
                    railBinding.counter = counter;
                }
                int applies = stats == null ? 0 : stats.applies();
                int switches = stats == null ? 0 : stats.switches();
                long submit = stats == null ? 0 : System.nanoTime();
                try (var operation = NativeTurnoutLoading.firstDraw(draw.loading())) {
                    if (operation != null) operation.value("mergedInputRanges", inputs);
                    if (instanced) {
                        var source = page.instances;
                        int start = draw.range().first() / source.references;
                        int count = vertices / source.references;
                        long instanceStart = stats == null ? 0 : System.nanoTime();
                        railBinding.plan(culling, run);
                        boolean drawn;
                        if (iris) {
                            var scope = IrisDrawScope.current();
                            drawn = scope.drawRailInstances(source.extended, draw.type(),
                                    draw.modelView(), projection, page.poses, start, count, railBinding);
                            if (stats != null) { if (scope.railTypeChanged()) stats.renderTypeSetup(); stats.irisShaderBind(); }
                        } else {
                            drawn = state.prepareParts(draw.type(), draw.modelView(), projection);
                            if (drawn) RailInstanceShader.draw(source.nativePart, page.poses, start, count,
                                    railBinding.resolve(RailInstanceShader.baseInstance), railBinding);
                        }
                        if (!drawn) {
                            railBinding.close();
                            source.rejectDraw();
                            if (stats != null) {
                                stats.instanceStats((RailTrackGpuMesh)draw.owner()).drawFailed();
                                if (kind(draw) == SubmissionStats.Kind.TURNOUT) stats.turnoutInstances.failure();
                                stats.pending();
                            }
                            i = end;
                            continue;
                        }
                        int commands = railBinding.indirectDraws();
                        if (commands > 0) {
                            int stop = culling.submitted(run, commands);
                            if (commands > 1) {
                                for (int j = end; j < stop; j++) {
                                    var member = draws.get(j);
                                    vertices += member.vertices();
                                    triangles += member.triangles();
                                }
                                end = stop;
                                inputs = end - i;
                                ranges = commands;
                                if (page.regional) {
                                    chunks.clear();
                                    for (int j = i; j < end; j++) chunks.add(draws.get(j).range.sourceChunk());
                                    crossChunks = chunks.size() - 1;
                                }
                            }
                        }
                        if (iris) IrisRenderStats.gpu(triangles);
                        if (stats != null) {
                            stored = stats.railSourceVertices(source);
                            if (railBinding.indirect()) counter.indirect++;
                            else {
                                counter.direct++;
                                if (run != null) culling.recordDirect(run, counter);
                            }
                            if (commands > 1) {
                                counter.mdiCalls++;
                                counter.mdiCommands += commands;
                            }
                            stats.culling.submitted(commands, System.nanoTime() - instanceStart);
                        }
                    } else if (iris) {
                        var scope = IrisDrawScope.current();
                        boolean changed = scope.drawTrackRanges(draw.buffer(), first, counts,
                                draw.type(), draw.modelView(), projection);
                        if (stats != null) { if (changed) stats.renderTypeSetup(); stats.irisShaderBind(); }
                        if (!scope.trackRangesSubmitted()) {
                            i = end;
                            continue;
                        }
                        IrisRenderStats.gpu(triangles);
                    } else {
                        if (!state.prepareParts(draw.type(), draw.modelView(), projection)) {
                            i = end;
                            continue;
                        }
                        draw.buffer().bind();
                        page.buffer.drawRanges(first, counts, offsets, ranges);
                    }
                }
                if (counter != null) {
                    counter.cpu += System.nanoTime() - submit;
                    counter.applies += stats.applies() - applies;
                    if (!instanced) {
                        counter.expanded++;
                        if (fixed != null ? fixed.expanded > 0 : draw.range.batch() != null) counter.fallback++;
                    }
                }
                if (fixed != null) {
                    if (stats != null) for (int j = 0; j < fixed.owners.length; j++)
                        stats.turnoutInstances.submitted(fixed.owners[j], fixed.ownerTriangles[j]);
                    if (NativeTurnoutLoading.enabled()) {
                        for (var owner : fixed.owners) NativeTurnoutLoading.submitted(NativeTurnoutLoading.owner(owner));
                    }
                } else for (int j = i; j < end; j++) {
                    var member = draws.get(j);
                    NativeTurnoutLoading.submitted(member.loading());
                    if (stats != null && member.owner() instanceof RailTrackGpuMesh rail) {
                        if (rail.turnout()) stats.turnoutInstances.submitted(rail, member.triangles());
                        else if (rail.instances != null && member.range().batch() != null) {
                            var tier = run == null ? stats.instanceStats(rail) : run.tier();
                            tier.submitted(member.range().batch(), member.range(), j == i, instanced && railBinding.indirect());
                        } else if (rail.kind.packTurnout() && j == i) {
                            stats.instanceStats(rail).staticDraw();
                        }
                        if (rail.pack != null && stats.pack != null) {
                            stats.pack.submitted(rail, member.range(), draw);
                        }
                    }
                    if (member.lodSample() != null) {
                        member.lodSample().submitted(member.range().page().domain, member.triangles());
                    }
                }
                if (crossChunks > 0) {
                    GpuResidency.crossChunk(crossChunks);
                    if (stats != null) stats.crossChunk(crossChunks);
                }
                if (stats != null) {
                    stats.ranges(inputs, instanced ? Math.max(1, ranges) : ranges, ranges > 1 ? ranges : 0);
                    stats.drawn(draw.source(), draw.structure(), 1, vertices, triangles, stored, 0);
                    if (draw.structure() == TrackRenderStats.STRUCTURE_TRACK) {
                        stats.drawnLod(page.domain.trackTier(), triangles);
                    } else {
                        stats.assemblyLodStatic(page.domain, triangles, inputs);
                        if (kind(draw) == SubmissionStats.Kind.TURNOUT)
                            stats.turnoutInstances.draw(page, vertices, inputs, ranges,
                                    fixed == null ? 0 : fixed.expanded, stats.switches() - switches);
                    }
                }
                i = end;
                continue;
            }
            i++;
            var standalone = stats == null ? null : stats.submissions.get(draw.cached() != null
                    ? SubmissionStats.Kind.CACHED_PART : SubmissionStats.Kind.MOVING);
            if (stats != null) stats.timeSource(standalone);
            long started = stats == null ? 0 : System.nanoTime();
            int initialApplies = stats == null ? 0 : stats.applies();
            try (var operation = NativeTurnoutLoading.firstDraw(draw.loading())) {
                if (iris) {
                    boolean changed = draw.cached() != null
                            ? IrisDrawScope.current().drawCached(draw.cached(), draw.type(), draw.modelView(), projection, draw.light())
                            : IrisDrawScope.draw(draw.buffer(), draw.type(), draw.modelView(), projection);
                    IrisRenderStats.gpu(draw.triangles());
                    if (stats != null) { if (changed) stats.renderTypeSetup(); stats.irisShaderBind(); }
                } else {
                    boolean drawn = Float.isNaN(draw.movement())
                            ? state.drawNative(draw.buffer(), draw.modelView(), projection)
                            : state.drawMorph(draw.buffer(), draw.modelView(), projection, draw.movement());
                    if (!drawn) continue;
                }
            }
            NativeTurnoutLoading.submitted(draw.loading());
            if (stats != null) {
                standalone.standalone++;
                standalone.cpu += System.nanoTime() - started;
                standalone.applies += stats.applies() - initialApplies;
                stats.ranges(1, 1, 0);
                stats.drawn(draw.source(), draw.structure(), 1, draw.vertices(), draw.triangles(), draw.storedVertices(), 0);
            }
        }
    }

    private static SubmissionStats.Kind kind(Draw draw) {
        if (draw.owner instanceof RailTrackGpuMesh rail) return rail.kind;
        return draw.structure == TrackRenderStats.STRUCTURE_TRACK
                ? SubmissionStats.Kind.GENERATED_TRACK : SubmissionStats.Kind.GENERATED_ASSEMBLY;
    }

    private void ensure(int required) {
        if (capacity >= required) return;
        if (first != null) { MemoryUtil.memFree(first); MemoryUtil.memFree(counts); MemoryUtil.memFree(offsets); }
        capacity = Math.max(16, Integer.highestOneBit(required - 1) << 1);
        first = MemoryUtil.memAllocInt(capacity);
        counts = MemoryUtil.memAllocInt(capacity);
        offsets = MemoryUtil.memAllocPointer(capacity);
    }

    void clear() {
        requests.clear(); fixedTurnouts.clear(); fixedInstances.clear(); fixedStatic.clear();
        groups.clear(); views.clear(); camera = null;
        containment.clear();
        frustum = null;
        culling = null;
    }

    @Override public void close() {
        clear();
        if (worldCulling != null) worldCulling.close();
        if (shadowCulling != null) shadowCulling.close();
        worldCulling = shadowCulling = null;
        if (first != null) {
            MemoryUtil.memFree(first); MemoryUtil.memFree(counts); MemoryUtil.memFree(offsets);
            first = counts = null; offsets = null; capacity = 0;
        }
    }
}
