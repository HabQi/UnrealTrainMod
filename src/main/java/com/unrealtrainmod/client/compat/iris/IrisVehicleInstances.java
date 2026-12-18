/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.FrameRenderStats;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.entity.TrainEntity;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;

/** One contiguous world entity stream. Only the expected group size survives into the next view. */
public final class IrisVehicleInstances {
    public static final boolean MAIN_ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleMainInstancing", "true"));
    public static final boolean SHADOW_ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleShadowInstancing", "true"));
    private static final IrisVehicleInstances MAIN = new IrisVehicleInstances(false, MAIN_ENABLED);
    private static final IrisVehicleInstances SHADOW = new IrisVehicleInstances(true, SHADOW_ENABLED);
    private static IrisVehicleInstances active;

    private record Key(ResourceLocation model, Detail lod, boolean dedicated, RenderType type, int alpha,
                       IrisGeometryCache.Storage storage, int first, int vertices) {}

    private static final class Entry {
        final Matrix4f view = new Matrix4f();
        IrisGeometryCache.Mesh mesh;
        Key key;
        int light;
        void clear() { mesh = null; key = null; }
    }

    private static final class Plan {
        int segment, seen, largest, expected, size;
        Object owner;
        ShaderInstance shader;
        Entry[] entries;
    }

    private final boolean shadow, enabled;
    private final Map<Key, Plan> plans = new HashMap<>();
    private final Map<ShaderInstance, String> rejected = new IdentityHashMap<>();
    private final ArrayList<Entry> pool = new ArrayList<>();
    private final IrisVehicleBatch batch = new IrisVehicleBatch();
    private final Matrix4f projection = new Matrix4f();
    private final int[] identity = new int[3], incoming = new int[3];
    private final IrisVehicleInstanceStats metrics;
    private MultiBufferSource source;
    private int segment, used, pending;
    private boolean awaitingTrain;
    IrisVehicleInstanceStats stats;

    private IrisVehicleInstances(boolean shadow, boolean enabled) {
        this.shadow = shadow;
        this.enabled = enabled;
        metrics = new IrisVehicleInstanceStats(shadow, enabled);
    }

    public static void beginEntities(boolean shadow) {
        if (!IrisCompat.active()) return;
        var stream = shadow ? SHADOW : MAIN;
        boolean logging = ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
        if (!logging && stream.stats != null) stream.metrics.release();
        stream.stats = logging ? stream.metrics : null;
        if (!stream.enabled && !logging && (shadow || !VehicleHiZPotential.ENABLED)) return;
        active = stream;
        if (logging) stream.stats.beginView();
        VehicleHiZPotential.beginView(shadow, logging);
    }

    public static void endEntities(boolean shadow) {
        var stream = active;
        if (stream == null || stream.shadow != shadow) return;
        try {
            stream.boundary(false);
            long start = stream.stats == null ? 0 : System.nanoTime();
            var iterator = stream.plans.values().iterator();
            while (iterator.hasNext()) {
                var plan = iterator.next();
                if (plan.largest == 0) { iterator.remove(); continue; }
                plan.expected = Math.min(plan.largest, IrisVehicleBatch.LIMIT);
                plan.largest = 0;
                plan.owner = null;
                plan.shader = null;
            }
            if (stream.stats != null) stream.stats.endView(start);
            VehicleHiZPotential.endView();
        } finally {
            stream.awaitingTrain = false;
            active = null;
        }
    }

    public static void dispatch(Entity entity) {
        var stream = active;
        if (stream == null || !stream.enabled) return;
        boolean train = entity instanceof TrainEntity;
        if (stream.awaitingTrain || !train) stream.boundary(false);
        stream.awaitingTrain = train;
    }

    static IrisVehicleInstances enter(boolean train, boolean shadow, MultiBufferSource buffers, int temporal) {
        var stream = active;
        if (stream == null) return null;
        boolean dispatched = stream.awaitingTrain;
        stream.awaitingTrain = false;
        if (!train || stream.shadow != shadow) {
            stream.boundary(false);
            return null;
        }
        if (!stream.enabled) return stream;
        var delegate = dispatched && temporal == 0 ? IrisCompat.vehicleBufferSource(buffers) : null;
        if (delegate == null) {
            stream.boundary(false);
            return stream;
        }
        IrisCompat.currentIdentity(stream.incoming);
        var projection = RenderSystem.getProjectionMatrix();
        if (stream.source != null && (stream.source != delegate || !Arrays.equals(stream.identity, stream.incoming)
                || !stream.projection.equals(projection))) stream.boundary(false);
        if (stream.source == null) {
            stream.source = delegate;
            System.arraycopy(stream.incoming, 0, stream.identity, 0, 3);
            stream.projection.set(projection);
        }
        return stream;
    }

    boolean accepts() { return source != null; }

    /** Never defer a speculative first occurrence until a previous view has shown a real match. */
    boolean single(IrisDrawScope scope, Object owner, ResourceLocation model, Detail lod, boolean dedicated, RenderType type, int alpha,
                   IrisGeometryCache.Mesh mesh, int first, int vertices, Matrix4f view, int light) {
        long start = stats == null ? 0 : System.nanoTime();
        var key = new Key(model, lod, dedicated, type, alpha, mesh.storage, first, vertices);
        var plan = plans.computeIfAbsent(key, ignored -> new Plan());
        if (plan.owner == owner) {
            barrier(scope);
            return false;
        }
        plan.owner = owner;
        if (plan.segment != segment) {
            plan.segment = segment;
            plan.seen = plan.size = 0;
            plan.shader = null;
        }
        plan.largest = Math.max(plan.largest, ++plan.seen);
        if (plan.expected < 2) {
            if (stats != null) stats.planNanos += System.nanoTime() - start;
            return false;
        }

        // Resolve through the same wrapped RenderType as the ordinary path before taking ownership.
        var shader = scope.selectVehicle(type);
        if (shader == null || (plan.size != 0 && plan.shader != shader)) {
            barrier(scope);
            return false;
        }
        String reason = rejected.get(shader);
        if (reason != null) {
            if (plan.size != 0) barrier(scope);
            if (stats != null) stats.fallback(reason, 1);
            return false;
        }
        plan.shader = shader;
        if (plan.entries == null) plan.entries = new Entry[IrisVehicleBatch.LIMIT];
        if (used == pool.size()) pool.add(new Entry());
        var entry = pool.get(used++);
        entry.mesh = mesh;
        entry.key = key;
        entry.view.set(view);
        entry.light = light;
        plan.entries[plan.size++] = entry;
        pending++;
        if (stats != null) {
            stats.queued++;
            stats.planNanos += System.nanoTime() - start;
        }
        if (plan.size == plan.expected) submit(scope, plan, key);
        return true;
    }

    private void submit(IrisDrawScope scope, Plan plan, Key key) {
        long start = stats == null ? 0 : System.nanoTime();
        int count = plan.size;
        for (int i = 0; i < count; i++) {
            var entry = plan.entries[i];
            batch.set(i, entry.view, entry.light);
        }
        var first = plan.entries[0];
        String failure = scope.drawVehicleInstances(first.mesh, key.first, key.vertices, count, key.type,
                first.view, first.light, batch, shadow);
        if (failure == null) {
            if (stats != null) {
                stats.batches++;
                stats.instances += count;
                stats.triangles += (long) count * (key.vertices / 3);
                IrisRenderStats.crossSaved(count - 1, shadow && key.storage.shadowPage);
            }
        } else {
            if (!failure.equals("invalid_range") && !failure.equals("shader_changed")) rejected.put(plan.shader, failure);
            if (stats != null) stats.fallback(failure, count);
            for (int i = 0; i < count; i++) replay(scope, plan.entries[i]);
        }
        for (int i = 0; i < count; i++) plan.entries[i].clear();
        plan.size = 0;
        pending -= count;
        if (stats != null) stats.batchNanos += System.nanoTime() - start;
    }

    private void replay(IrisDrawScope scope, Entry entry) {
        scope.drawCachedRange(entry.mesh, entry.key.first, entry.key.vertices, entry.key.type,
                entry.view, projection, entry.light);
    }

    /** A predicted partner went missing. Replay the still-owned ranges in original insertion order. */
    void barrier(IrisDrawScope scope) {
        if (pending != 0) {
            long start = stats == null ? 0 : System.nanoTime();
            for (int i = 0; i < used; i++) {
                var entry = pool.get(i);
                if (entry.mesh == null) continue;
                replay(scope, entry);
                entry.clear();
            }
            if (stats != null) {
                stats.replayed += pending;
                stats.replayNanos += System.nanoTime() - start;
            }
        }
        pending = used = 0;
        segment++;
    }

    static void beforeBuffer() {
        if (active != null) active.boundary(true);
    }

    public static void beforeExternalDraw() {
        if (active != null) active.boundary(false);
    }

    static void beforeRelease(IrisGeometryCache.Storage storage) {
        var stream = active;
        if (stream == null || stream.pending == 0) return;
        for (int i = 0; i < stream.used; i++) {
            var entry = stream.pool.get(i);
            if (entry.mesh != null && entry.key.storage == storage) {
                stream.boundary(false);
                return;
            }
        }
    }

    private void boundary(boolean insideVehicle) {
        if (source == null) return;
        source = null;
        if (pending == 0) {
            used = 0;
            segment++;
            return;
        }
        var previous = IrisCompat.currentIdentity();
        IrisCompat.restoreTrackIdentity(identity);
        if (stats != null) stats.beginOpaque();
        try (var timer = insideVehicle ? null : shadow ? IrisShadowStats.timeVehicle() : FrameRenderStats.timeVehicle();
             var scope = IrisDrawScope.vehicleOpaque(true)) {
            barrier(scope);
        } finally {
            if (stats != null) stats.endOpaque();
            IrisCompat.restoreTrackIdentity(previous);
        }
    }

    static void clear() {
        active = null;
        MAIN.reset();
        SHADOW.reset();
    }

    private void reset() {
        metrics.release();
        plans.clear();
        rejected.clear();
        pool.clear();
        source = null;
        stats = null;
        awaitingTrain = false;
        used = pending = segment = 0;
    }
}
