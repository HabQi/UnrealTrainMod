/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.track.TrackStaticBuffers.Part;
import com.unrealtrainmod.client.track.TrackStaticBuffers.Range;
import com.unrealtrainmod.model.IndexedMesh;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.RenderType;

/** A decision is local to one view, region, material and LOD. Never mix endpoint and fixed ranges. */
final class TurnoutBatching {
    private record Key(long region, RenderType material, TrackStaticMesh.PageDomain domain) {}
    private static final Comparator<Range> ORDER = Comparator
            .comparingLong((Range r) -> r.page().chunk)
            .thenComparingLong(r -> r.page().order).thenComparingInt(Range::first);

    private static boolean sameDraw(Range previous, Range next) {
        return previous.page() == next.page() && (previous.page().instances == null
                || previous.first() + previous.count() == next.first());
    }

    private static final class Candidate {
        final List<Part> parts = new ArrayList<>();
        int placements, calls;
        long saving;
        boolean promote;

        void measure(TrackStaticBuffers buffers, Plan plan) {
            plan.placements += placements;
            plan.sources++;
            if (placements < 2) { plan.singletons++; return; }
            var source = buffers.turnoutSource(parts.getFirst().rail);
            if (source.pageModules == 0) {
                plan.reason = "buffer_capacity";
                return;
            }
            // Estimate the visible geometry delta. UV2 remains per placement on either path.
            long expanded = source.iris ? (long) source.references * IrisCompat.entityVertexSize()
                    : (long) source.lightStride * com.mojang.blaze3d.vertex.DefaultVertexFormat.NEW_ENTITY.getVertexSize()
                    + (long) source.references * Short.BYTES;
            int pose = RailInstanceBuffer.STRIDE + (source.culling ? RailInstanceBuffer.BOUNDS_BYTES : 0);
            saving = (expanded - pose) * placements - source.geometryBytes();
            var ranges = new ArrayList<Range>();
            for (var part : parts) {
                var compact = part.variant(true);
                if (compact == null || !compact.usable()) {
                    // A provisional estimate can only request staging. Check real fragments before drawing.
                    calls = Math.ceilDiv(placements, source.pageModules);
                    return;
                }
                ranges.addAll(compact.ranges);
            }
            ranges.sort(ORDER);
            Range previous = null;
            for (var range : ranges) {
                if (previous == null || !sameDraw(previous, range)) calls++;
                previous = range;
            }
        }
    }

    private static final class Bucket {
        final HashMap<Long, Long> chunks = new HashMap<>();
        final LinkedHashMap<IndexedMesh, Candidate> sources = new LinkedHashMap<>();
        final List<Part> residual = new ArrayList<>();
        final HashSet<TrackStaticBuffers.Page> staticPages = new HashSet<>();
        int compactCalls;

        void add(Part part) {
            chunks.merge(part.sourceChunk, (long)part.count(), Long::sum);
            if (part.batch == null) residual.add(part);
            else {
                var candidate = sources.computeIfAbsent(part.rail, ignored -> new Candidate());
                candidate.parts.add(part);
                candidate.placements += part.batch.layout().placements().size();
            }
        }

        // Static pages use MultiDraw even across gaps. An instance page needs one call per contiguous run.
        int cost() {
            staticPages.clear();
            for (var part : residual) for (var range : part.ranges) staticPages.add(range.page());
            compactCalls = 0;
            int missing = 0;
            for (var source : sources.values()) {
                if (source.promote) compactCalls += source.calls;
                else for (var part : source.parts) {
                    var expanded = part.variant(false);
                    if (expanded == null || !expanded.usable()) missing++;
                    else for (var range : expanded.ranges) staticPages.add(range.page());
                }
            }
            return compactCalls + missing + staticPages.size();
        }

        void select(TrackStaticBuffers buffers, TrackRenderStats stats, Plan plan) {
            int budget = 0;
            long references = 0;
            for (long refs : chunks.values()) {
                references += refs;
                budget += Math.toIntExact(Math.ceilDiv(refs, TrackStaticBuffers.MAX_REFERENCES));
            }
            plan.original += budget;
            var ranked = new ArrayList<>(sources.values());
            // No source has been promoted yet. Count the real visible regional pages, including holes.
            int regional = cost();
            if (regional != staticPages.size()) {
                // A cold static variant was retired. Do not allocate a copy just to price it.
                regional = Math.max(staticPages.size(), Math.toIntExact(Math.ceilDiv(references, TrackStaticBuffers.MAX_REFERENCES)));
                plan.estimated++;
            }
            plan.regional += regional;
            if (TurnoutParts.AUTO) budget = Math.min(budget, regional);
            for (var source : ranked) {
                source.measure(buffers, plan);
                source.promote = source.calls > 0;
            }
            // Remove the least saved geometry per call first.
            ranked.sort(Comparator.comparingDouble(c -> (double)c.saving / Math.max(1, c.calls)));
            int projected = cost();
            plan.all += projected;
            if (TurnoutParts.AUTO) for (var source : ranked) {
                // A tie only buys memory savings without a program change if the entire bucket
                // can use one path. Mixed static/instance runs must actually save a call.
                boolean mixedTie = projected == regional && compactCalls > 0 && compactCalls < projected;
                if (!source.promote) continue;
                if (projected <= budget && !mixedTie && (projected < regional || source.saving > 0)) break;
                source.promote = false;
                if (projected > budget) plan.overBudget++;
                else if (mixedTie) plan.switchTies++;
                else plan.storageTies++;
                projected = cost();
            }
            // Resolve the whole material first. A rejected variant must not switch just one source.
            boolean compatible = true;
            for (var source : ranked) {
                if (!source.promote) continue;
                var geometry = buffers.turnoutSource(source.parts.getFirst().rail);
                buffers.requestSource(geometry, stats);
                if (geometry.fallback != null) {
                    plan.reason = geometry.fallback;
                    compatible = false;
                    break;
                }
            }
            int waiting = plan.waiting;
            for (var source : ranked) {
                source.promote &= compatible;
                var geometry = source.promote ? buffers.turnoutSource(source.parts.getFirst().rail) : null;
                for (var part : source.parts) {
                    var next = part.variant(source.promote);
                    if (next == null) {
                        next = buffers.turnoutPart((RailTrackGpuMesh)part.owner, part.batch, geometry);
                        part.alternate = next;
                    }
                    if (!next.usable()) {
                        next = part.variant(!source.promote);
                        plan.waiting++;
                    }
                    plan.choices.put(part, next);
                }
            }
            // Pending uploads can fragment a promoted source. Keep the complete static material until ready.
            boolean staging = plan.waiting != waiting;
            // Ready sources already measured their contiguous runs; only replacement choices need recounting.
            int actual = staging || !compatible ? actualCalls(plan) : projected;
            if (staging || (TurnoutParts.AUTO && actual > budget)) {
                boolean complete = true;
                for (var source : ranked) for (var part : source.parts) {
                    var expanded = part.variant(false);
                    if (expanded == null || !expanded.usable()) complete = false;
                }
                if (complete) {
                    for (var source : ranked) for (var part : source.parts)
                        plan.choices.put(part, part.variant(false));
                    actual = actualCalls(plan);
                }
            }
            plan.projected += actual;
            boolean compact = false, expanded = !residual.isEmpty();
            for (var source : ranked) {
                boolean allCompact = true;
                for (var part : source.parts) {
                    if (plan.choices.get(part).instanced()) compact = true;
                    else { expanded = true; allCompact = false; }
                }
                if (allCompact) plan.savedBytes += source.saving;
            }
            if (!compact) plan.staticBuckets++;
            else if (expanded) plan.mixedBuckets++;
            else plan.compactBuckets++;
            if (TurnoutParts.AUTO && actual > budget) plan.transitionOverruns++;
        }

        private int actualCalls(Plan plan) {
            var ranges = new ArrayList<Range>();
            for (var part : residual) ranges.addAll(part.ranges);
            for (var source : sources.values()) for (var part : source.parts)
                ranges.addAll(plan.choices.get(part).ranges);
            ranges.sort(ORDER);
            int count = 0;
            Range last = null;
            for (var range : ranges) {
                if (last == null || !sameDraw(last, range)) count++;
                last = range;
            }
            return count;
        }
    }

    private record Piece(TrackStaticMesh owner, Range range) {}

    /** One draw. Static pages may have holes, instance pages must be contiguous. */
    static final class Run {
        final Range first;
        final int inputs, crossChunks;
        final int[] starts, counts;
        final TrackStaticMesh[] owners;
        final int[] ownerTriangles;
        int references, stored, expanded;

        Run(List<Piece> pieces, int from, int end) {
            first = pieces.get(from).range;
            inputs = end - from;
            boolean instanced = first.page().instances != null;
            int[] offsets = new int[instanced ? 0 : inputs];
            int[] lengths = new int[offsets.length];
            var chunks = new HashSet<Long>();
            var triangles = new LinkedHashMap<TrackStaticMesh, Integer>();
            int spans = 0;
            for (int i = from; i < end; i++) {
                var piece = pieces.get(i);
                var range = piece.range;
                chunks.add(range.sourceChunk());
                triangles.merge(piece.owner, range.count() / 3, Integer::sum);
                references += range.count();
                if (instanced) continue;
                stored += range.storedVertices();
                if (range.batch() != null) expanded++;
                if (spans > 0 && offsets[spans - 1] + lengths[spans - 1] == range.first()) {
                    lengths[spans - 1] += range.count();
                } else {
                    offsets[spans] = range.first();
                    lengths[spans++] = range.count();
                }
            }
            crossChunks = chunks.size() - 1;
            starts = spans == offsets.length ? offsets : Arrays.copyOf(offsets, spans);
            counts = spans == lengths.length ? lengths : Arrays.copyOf(lengths, spans);
            owners = triangles.keySet().toArray(TrackStaticMesh[]::new);
            ownerTriangles = new int[owners.length];
            for (int i = 0; i < owners.length; i++) ownerTriangles[i] = triangles.get(owners[i]);
        }
    }

    static final class Plan {
        final IdentityHashMap<Part, Part> choices = new IdentityHashMap<>();
        final List<Part> visible;
        final List<Run> runs = new ArrayList<>();
        final List<Part> selected = new ArrayList<>();
        int original, all, projected, placements, sources, singletons, overBudget, waiting, transitionOverruns;
        int regional, estimated, switchTies, storageTies, staticBuckets, mixedBuckets, compactBuckets;
        long savedBytes;
        String reason;

        Plan(List<Part> visible) { this.visible = List.copyOf(visible); }
        boolean matches(List<Part> parts) {
            if (!visible.equals(parts)) return false;
            // Page replacement and eviction invalidate both plans. Source readiness is view-specific.
            for (var run : runs) {
                var source = run.first.page().instances;
                if (source != null && (!source.ready || source.fallback != null)) return false;
            }
            return true;
        }

        void compile() {
            var materials = new LinkedHashMap<RenderType, List<Piece>>();
            for (var part : visible) {
                var chosen = part.batch == null ? part : choices.get(part);
                if (part.batch != null) selected.add(chosen);
                for (var range : chosen.ranges) {
                    materials.computeIfAbsent(range.page().type, ignored -> new ArrayList<>())
                            .add(new Piece(part.owner, range));
                }
            }
            choices.clear();
            for (var pieces : materials.values()) {
                pieces.sort(Comparator.comparing(Piece::range, ORDER));
                for (int start = 0; start < pieces.size();) {
                    int end = start + 1;
                    while (end < pieces.size() && sameDraw(pieces.get(end - 1).range, pieces.get(end).range)) end++;
                    runs.add(new Run(pieces, start, end));
                    start = end;
                }
            }
        }
    }

    private final ArrayList<Part> visible = new ArrayList<>();
    private Plan world, shadow;

    void add(List<Part> parts) { visible.addAll(parts); }
    void clear() { visible.clear(); }
    void invalidate() { world = shadow = null; }

    void enqueue(TrackStaticBuffers buffers, TrackDrawQueue queue, TrackRenderStats stats, long now) {
        if (visible.isEmpty()) return;
        boolean shadows = IrisCompat.shadowPass();
        var plan = shadows ? shadow : world;
        boolean hit = plan != null && plan.matches(visible);
        if (!hit) {
            plan = new Plan(visible);
            if (TurnoutParts.ENABLED) {
                var buckets = new LinkedHashMap<Key, Bucket>();
                for (var part : visible) {
                    var key = new Key(part.region(), part.staticType, part.owner.pageDomain());
                    buckets.computeIfAbsent(key, ignored -> new Bucket()).add(part);
                }
                for (var bucket : buckets.values()) bucket.select(buffers, stats, plan);
            }
            plan.compile();
            // A source VBO may finish after its page. Reconsider pending choices on the next view.
            var reuse = plan.waiting == 0 ? plan : null;
            if (shadows) shadow = reuse; else world = reuse;
        }
        for (var part : plan.selected) part.lastUsed = now;
        for (var run : plan.runs) queue.addTurnout(run);
        if (stats != null) stats.turnoutInstances.plan(plan, hit);
    }
}
