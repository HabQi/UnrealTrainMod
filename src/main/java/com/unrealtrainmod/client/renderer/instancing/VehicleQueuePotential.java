/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.model.IndexedMesh;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.slf4j.Logger;

/** Dry run over final Iris draws. No poses, command buffers or entity references survive the view. */
public final class VehicleQueuePotential {
    // RenderType includes the resolved texture, sidedness and emissive state.
    private record Key(ResourceLocation model, Detail detail, RenderType type, Object shader,
                       long identity, int alpha, Object storage, int first, int vertices) {}
    private record Multi(Key key, IntBuffer ranges, boolean multiState) {}
    private record Submission<K>(K key, Object owner) {}
    private static final int STRIDE = 16 * Float.BYTES + 2 * Integer.BYTES;
    private static long dispatch, buffered, otherDraws;
    public static void dispatch() { dispatch++; }
    public static void bufferWrite() { buffered++; }
    public static void otherDraw() { otherDraws++; }

    private static final class Window<K> {
        private final Set<K> keys = new HashSet<>(), paired = new HashSet<>();
        private K previous;
        private long adjacent, grouped, groups, bufferBreaks, slots;

        void begin(boolean dispatchBreak, boolean bufferBreak) {
            if (bufferBreak) bufferBreaks++;
            if (dispatchBreak || bufferBreak) barrier();
        }

        void add(K key, int ranges) {
            if (!keys.add(key)) {
                grouped++;
                slots += ranges;
                if (paired.add(key)) { groups++; slots += ranges; }
                if (key.equals(previous)) adjacent++;
            }
            previous = key;
        }

        void barrier() {
            previous = null;
            keys.clear();
            paired.clear();
        }

        long instances() { return grouped + groups; }
        long bytes() { return slots * STRIDE; }
    }

    private final Set<Submission<Key>> seen = new HashSet<>();
    private final Set<Submission<Multi>> multiSeen = new HashSet<>();
    private final Map<Key, Object> sourceOwners = new HashMap<>();
    private final Set<Key> view = new HashSet<>();
    private final Window<Key> strict = new Window<>(), unwrapped = new Window<>();
    private final Window<Key> acrossMulti = new Window<>(), reorder = new Window<>();
    private final Window<Multi> whole = new Window<>();
    private final Set<Multi> multiView = new HashSet<>();
    private float[] poses = new float[128 * 16];
    private int[] lights = new int[128 * 2];
    private int staged;
    private long multiEligible, multiMatches, multiDuplicates, multiExcluded, copied, copyNanos, reorderNanos;
    private Object owner;
    private MultiBufferSource buffers, original;
    private ResourceLocation model;
    private long lastDispatch, lastBuffered, lastOtherDraws;
    private long calls, excludedDecal, multi, temporal, mixedLod, duplicate, eligible;
    private long matches, dispatchBreaks, storageChecks, storageBlocked, nanos;
    private long wrapped, unwrapFailures, outerChanges, wrapperOnly, sourceChanges, cpuWriteBreaks, otherDrawBreaks;

    void begin(Object vehicle, ResourceLocation id, MultiBufferSource source) {
        long start = System.nanoTime();
        var delegate = IrisCompat.vehicleBufferSource(source);
        if (delegate == null) unwrapFailures++;
        else if (delegate != source) wrapped++;
        boolean stop = false;
        if (owner != null) {
            boolean gap = lastDispatch + 1 != dispatch;
            boolean outer = buffers != source;
            boolean known = original != null && delegate != null;
            boolean changed = known ? original != delegate : outer;
            boolean write = lastBuffered != buffered;
            boolean other = lastOtherDraws != otherDraws;
            if (gap) dispatchBreaks++;
            if (outer) outerChanges++;
            if (known && changed) sourceChanges++;
            if (known && outer && !changed) wrapperOnly++;
            if (write) cpuWriteBreaks++;
            if (other) otherDrawBreaks++;
            strict.begin(gap, outer || write || other);
            unwrapped.begin(gap, changed || write || other);
            stop = gap || changed || write || other;
        }
        owner = vehicle;
        model = id;
        buffers = source;
        original = delegate;
        lastDispatch = dispatch;
        lastBuffered = buffered;
        lastOtherDraws = otherDraws;
        nanos += System.nanoTime() - start;
        if (stop) stopReorder();
    }

    public void barrier() {
        strict.barrier();
        unwrapped.barrier();
        stopReorder();
    }

    private void stopReorder() {
        long start = System.nanoTime();
        acrossMulti.barrier();
        reorder.barrier();
        whole.barrier();
        reorderNanos += System.nanoTime() - start;
    }

    /** Keep every multi-range command intact. The ordered range copy belongs to BatchPotential. */
    public boolean multiDraw(RenderType type, Object shader, long identity, Detail detail, int alpha,
                             Object storage, IntBuffer ranges, boolean multiState, boolean decal, boolean compatible) {
        long start = System.nanoTime();
        calls++;
        if (decal) excludedDecal++; else multi++;
        strict.barrier();
        unwrapped.barrier();
        nanos += System.nanoTime() - start;
        if (!compatible) {
            multiExcluded++;
            stopReorder();
            return false;
        }
        start = System.nanoTime();
        int count = ranges.remaining() / 2;
        var key = new Multi(new Key(model, detail, type, shader, identity, alpha, storage,
                ranges.get(0), ranges.get(count)), ranges, multiState);
        boolean first = multiSeen.add(new Submission<>(key, owner));
        if (first) {
            multiEligible++;
            if (!multiView.add(key)) multiMatches++;
            whole.add(key, count);
        } else multiDuplicates++;
        reorderNanos += System.nanoTime() - start;
        return first;
    }

    public boolean draw(RenderType type, Object shader, long identity, Detail detail, int alpha, Object storage,
                        int first, int vertices, boolean decal, int slot, boolean mixed,
                        IndexedMesh mesh, int sourceFirst, int sourceCount) {
        long start = System.nanoTime();
        calls++;
        if (decal) excludedDecal++;
        else if (slot != 0) temporal++;
        else if (mixed) mixedLod++;
        else {
            var key = new Key(model, detail, type, shader, identity, alpha, storage, first, vertices);
            // Reserve at most one copy per car. Never credit a duplicate within that car.
            if (seen.add(new Submission<>(key, owner))) {
                eligible++;
                boolean newLocation = view.add(key);
                if (!newLocation) matches++;
                // A contiguous merge can cover several source meshes. Never attribute it to the first one.
                if (vertices == sourceCount) {
                    storageChecks++;
                    var source = new Key(model, detail, type, shader, identity, alpha, mesh, sourceFirst, sourceCount);
                    var firstOwner = sourceOwners.putIfAbsent(source, owner);
                    if (firstOwner != null && firstOwner != owner && newLocation) storageBlocked++;
                }
                strict.add(key, 1);
                unwrapped.add(key, 1);
                nanos += System.nanoTime() - start;
                start = System.nanoTime();
                acrossMulti.add(key, 1);
                reorder.add(key, 1);
                reorderNanos += System.nanoTime() - start;
                return true;
            }
            duplicate++;
        }
        strict.barrier();
        unwrapped.barrier();
        nanos += System.nanoTime() - start;
        // The wider simulation skips same-car duplicates without ever crediting them.
        if (decal || slot != 0 || mixed) stopReorder();
        else {
            start = System.nanoTime();
            acrossMulti.barrier();
            reorderNanos += System.nanoTime() - start;
        }
        return false;
    }

    /** Simulate capturing the mutable pose/light values, without touching an upload buffer. */
    public void capture(Matrix4f pose, int light) {
        long start = System.nanoTime();
        if (staged * 16 == poses.length) {
            poses = Arrays.copyOf(poses, poses.length * 2);
            lights = Arrays.copyOf(lights, lights.length * 2);
        }
        pose.get(poses, staged * 16);
        lights[staged * 2] = light & 0xffff;
        lights[staged * 2 + 1] = light >>> 16;
        staged++;
        copied++;
        copyNanos += System.nanoTime() - start;
    }

    void finishView() {
        stopReorder();
        long start = System.nanoTime();
        multiSeen.clear();
        multiView.clear();
        staged = 0;
        reorderNanos += System.nanoTime() - start;
        start = System.nanoTime();
        strict.barrier();
        unwrapped.barrier();
        seen.clear();
        sourceOwners.clear();
        view.clear();
        owner = model = null;
        buffers = original = null;
        nanos += System.nanoTime() - start;
    }

    void log(Logger logger, String scene, long views) {
        // Keep the original fields on the strict baseline for comparisons with earlier logs.
        logger.info("Vehicle queue potential [{}] sampledViews={} calls={} eligible={} crossVehicleMatches={} "
                        + "adjacentSaved={} windowSaved={} orderBlocked={} groups={} instances={} estimatedBytes={} "
                        + "multiDraw={} temporal={} decals={} mixedLod={} duplicates={} dispatchBreaks={} bufferBreaks={} "
                        + "storageChecks={} storageBlocked={} cpuMsPerSample={} mode=strict (sample totals, hypothetical)",
                scene, views, calls, eligible, matches, strict.adjacent, strict.grouped, matches - strict.grouped,
                strict.groups, strict.instances(), strict.bytes(), multi, temporal, excludedDecal, mixedLod,
                duplicate, dispatchBreaks, strict.bufferBreaks, storageChecks, storageBlocked, nanos / (views * 1e6));
        logger.info("Vehicle queue comparison [{}] sampledViews={} crossVehicleMatches={} "
                        + "strictAdjacentSaved={} unwrappedAdjacentSaved={} strictWindowSaved={} unwrappedWindowSaved={} "
                        + "windowGain={} unwrappedOrderBlocked={} unwrappedGroups={} unwrappedInstances={} unwrappedEstimatedBytes={} "
                        + "strictBufferBreaks={} unwrappedBufferBreaks={} wrappedSubmissions={} unwrapFailures={} "
                        + "outerChanges={} wrapperOnlyChanges={} sourceChanges={} cpuWriteBreaks={} otherDrawBreaks={} dispatchBreaks={} "
                        + "(sample totals, hypothetical)",
                scene, views, matches, strict.adjacent, unwrapped.adjacent, strict.grouped, unwrapped.grouped,
                unwrapped.grouped - strict.grouped, matches - unwrapped.grouped, unwrapped.groups, unwrapped.instances(),
                unwrapped.bytes(), strict.bufferBreaks, unwrapped.bufferBreaks, wrapped, unwrapFailures,
                outerChanges, wrapperOnly, sourceChanges, cpuWriteBreaks, otherDrawBreaks, dispatchBreaks);
        logger.info("Vehicle reorder potential [{}] sampledViews={} calls={} singleMatches={} unwrappedSaved={} acrossMultiSaved={} "
                        + "singleSaved={} singleGroups={} singleInstances={} multiEligible={} multiDuplicates={} multiExcluded={} "
                        + "multiMatches={} wholeMultiSaved={} multiGroups={} multiSlots={} combinedSaved={} "
                        + "projectedCalls={} estimatedBytes={} capturedBytes={} reorderMsPerSample={} copyMsPerSample={} "
                        + "(sample totals, hypothetical)",
                scene, views, calls, matches, unwrapped.grouped, acrossMulti.grouped, reorder.grouped, reorder.groups,
                reorder.instances(), multiEligible, multiDuplicates, multiExcluded, multiMatches, whole.grouped, whole.groups,
                whole.slots, reorder.grouped + whole.grouped, calls - reorder.grouped - whole.grouped,
                reorder.bytes() + whole.bytes(), copied * STRIDE, reorderNanos / (views * 1e6), copyNanos / (views * 1e6));
    }
}
