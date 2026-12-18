/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.IdentityHashMap;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.LoggerFactory;

/** World train submissions only. Each pass owns its camera and entity frusta, even for a shared snapshot. */
public final class VehiclePartCulling {
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehiclePartCulling", "true"));
    public static final boolean MAIN_ENABLED = ENABLED && Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleMainPartCulling", "true"));
    public static final boolean SHADOW_ENABLED = ENABLED && Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleShadowPartCulling", "true"));
    private static final VehiclePartCulling NATIVE = new VehiclePartCulling("native/world", MAIN_ENABLED);
    private static final VehiclePartCulling MAIN = new VehiclePartCulling("iris/main", MAIN_ENABLED);
    private static final VehiclePartCulling SHADOW = new VehiclePartCulling("iris/shadow", SHADOW_ENABLED);
    private static final int INDEX_BUDGET = 131_072;
    private static VehiclePartCulling active;

    private record View(Frustum frustum, double x, double y, double z) {}
    private static final class Local {
        ModelBounds.Builder builder = new ModelBounds.Builder();
        ModelBounds bounds;
        int cursor;
    }

    enum Skip { MISSING_VIEW, INVALID_POSE, PENDING }
    private final String scene;
    private final boolean enabled;
    private final IdentityHashMap<TrainEntity, View> cameras = new IdentityHashMap<>();
    private final WeakHashMap<IndexedMesh, Long2ObjectOpenHashMap<Local>> meshes = new WeakHashMap<>();
    private final Matrix4f inverse = new Matrix4f(), relative = new Matrix4f();
    private final Vector3f lower = new Vector3f(), upper = new Vector3f();
    private final Vector3f min = new Vector3f(), max = new Vector3f();
    private View captured, view;
    private Matrix4f lastPose;
    private Skip vehicleSkip, skip;
    private int budget, ranges;
    private long triangles, begun, buildAtStart;
    private Stats stats;
    long scanned, buildNanos;
    int vehicle;

    private VehiclePartCulling(String scene, boolean enabled) {
        this.scene = scene;
        this.enabled = enabled;
    }

    public static void beginView(boolean shadow) {
        var pass = shadow ? SHADOW : IrisCompat.active() ? MAIN : NATIVE;
        boolean logging = ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
        if (!logging) pass.stats = null;
        else if (pass.stats == null) pass.stats = new Stats();
        if (!pass.enabled && !logging) return;
        active = pass;
        pass.budget = INDEX_BUDGET;
        pass.scanned = pass.buildNanos = 0;
        pass.vehicle = 0;
        pass.vehicleSkip = Skip.MISSING_VIEW;
    }

    public static void endView() {
        var pass = active;
        if (pass == null) return;
        active = null;
        pass.cameras.clear();
        pass.captured = pass.view = null;
        pass.lastPose = null;
        if (pass != NATIVE && pass.stats != null) pass.stats.finish(pass);
    }

    // Native grouping runs after the entity loop. Include zero-call views when all parts were culled.
    public static void nativeSubmitted(long calls) {
        if (NATIVE.stats == null || !NATIVE.stats.submitted) return;
        NATIVE.stats.calls += calls;
        NATIVE.stats.finish(NATIVE);
    }

    public static void irisSubmitted(long calls) {
        if (active != null && active.stats != null && active.stats.submitted) active.stats.calls += calls;
    }

    public static void clear() {
        endView();
        NATIVE.reset();
        MAIN.reset();
        SHADOW.reset();
    }

    private void reset() {
        meshes.clear();
        stats = null;
    }

    public static VehiclePartCulling current() { return active; }

    /** Iris can collect all visible entities before dispatching the first one. */
    public static void capture(TrainEntity entity, Frustum frustum, double x, double y, double z) {
        var pass = active;
        if (pass == null) return;
        var last = pass.captured;
        if (last == null || last.frustum != frustum || last.x != x || last.y != y || last.z != z)
            pass.captured = new View(frustum, x, y, z);
        pass.cameras.put(entity, pass.captured);
    }

    public static void beginVehicle(TrainEntity entity, Matrix4f base) {
        var pass = active;
        if (pass == null) return;
        pass.vehicle++;
        pass.view = pass.cameras.remove(entity);
        // The dispatcher has not yet translated the train. Remove the incoming shadow model-view
        // from the final animated matrices before adding the double-precision camera position.
        pass.vehicleSkip = pass.view == null ? Skip.MISSING_VIEW
                : base.isAffine() && base.invertAffine(pass.inverse).isFinite() ? null : Skip.INVALID_POSE;
    }

    public void beginPart() {
        if (stats != null) {
            begun = System.nanoTime();
            buildAtStart = buildNanos;
        }
        skip = vehicleSkip;
        lastPose = null;
        ranges = 0;
        triangles = 0;
        min.set(Float.POSITIVE_INFINITY);
        max.set(Float.NEGATIVE_INFINITY);
    }

    /** The full mesh includes transparent surfaces and independent moving parts. Count opaque work separately. */
    public void include(IndexedMesh mesh, int first, int count, Matrix4f pose, int opaqueTriangles) {
        if (count == 0) return;
        ranges++;
        triangles += opaqueTriangles;
        if (!enabled || skip != null) return;
        skip = transform(mesh, first, count, pose);
        if (skip == null) {
            min.min(lower);
            max.max(upper);
        }
    }

    public boolean finishPart(VehiclePartRole role) {
        lastPose = null;
        if (ranges == 0) return false;
        boolean culled = enabled && skip == null && !view.frustum.isVisible(worldBox(min, max));
        if (stats != null) stats.record(this, role, culled);
        return culled;
    }

    // The sampled finer-grained comparison uses the same cache and camera after whole-part rejection.
    Skip sample(IndexedMesh mesh, int first, int count, Matrix4f pose) {
        if (vehicleSkip != null) return vehicleSkip;
        var result = transform(mesh, first, count, pose);
        lastPose = null;
        return result;
    }

    AABB sampleBox() { return worldBox(lower, upper); }
    boolean visible(AABB box) { return view.frustum.isVisible(box); }

    private AABB worldBox(Vector3f lo, Vector3f hi) {
        return new AABB(view.x + lo.x, view.y + lo.y, view.z + lo.z,
                view.x + hi.x, view.y + hi.y, view.z + hi.z).inflate(0.0625);
    }

    private Skip transform(IndexedMesh mesh, int first, int count, Matrix4f pose) {
        if (lastPose != pose) {
            if (!pose.isAffine()) return Skip.INVALID_POSE;
            inverse.mul(pose, relative);
            lastPose = pose;
        }
        var b = bounds(mesh, first, count);
        if (b == null) return Skip.PENDING;
        relative.transformAab(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ(), lower, upper);
        return lower.isFinite() && upper.isFinite() ? null : Skip.INVALID_POSE;
    }

    /** Diagnostics must not advance the index budget or change the next part's culling decision. */
    public ModelBounds cachedBounds(IndexedMesh mesh, int first, int count) {
        var cache = meshes.get(mesh);
        if (cache == null) return null;
        var local = cache.get((long) first << 32 | (count & 0xffffffffL));
        return local == null ? null : local.bounds;
    }

    private ModelBounds bounds(IndexedMesh mesh, int first, int count) {
        var cache = meshes.computeIfAbsent(mesh, ignored -> new Long2ObjectOpenHashMap<>());
        long key = (long) first << 32 | (count & 0xffffffffL);
        var local = cache.get(key);
        if (local == null) {
            local = new Local();
            cache.put(key, local);
        }
        if (local.bounds != null || budget == 0) return local.bounds;
        long start = stats == null ? 0 : System.nanoTime();
        int amount = Math.min(count - local.cursor, budget);
        int stop = local.cursor + amount;
        int[] indices = mesh.indices();
        float[] vertices = mesh.vertices();
        for (; local.cursor < stop; local.cursor++) {
            int i = indices[first + local.cursor] * 8;
            local.builder.include(vertices[i], vertices[i + 1], vertices[i + 2]);
        }
        budget -= amount;
        scanned += amount;
        if (stop == count) {
            local.bounds = local.builder.build();
            local.builder = null;
        }
        if (stats != null) buildNanos += System.nanoTime() - start;
        return local.bounds;
    }

    private static final class Stats {
        long start, views, complete, parts, culled, inputs, skipped, tris, saved, calls, build, cpu, scanned;
        long pending, missing, invalid, bodies, bogies;
        boolean submitted, incomplete;

        void record(VehiclePartCulling pass, VehiclePartRole role, boolean outside) {
            submitted = true;
            parts++;
            inputs += pass.ranges;
            tris += pass.triangles;
            if (outside) {
                culled++;
                skipped += pass.ranges;
                saved += pass.triangles;
                if (role == VehiclePartRole.BODY) bodies++; else bogies++;
            } else if (pass.enabled && pass.skip != null) {
                incomplete = true;
                switch (pass.skip) {
                    case MISSING_VIEW -> missing++;
                    case INVALID_POSE -> invalid++;
                    case PENDING -> pending++;
                }
            }
            build += pass.buildNanos - pass.buildAtStart;
            cpu += System.nanoTime() - pass.begun;
        }

        void finish(VehiclePartCulling pass) {
            if (!submitted) return;
            views++;
            if (pass.enabled && !incomplete) complete++;
            submitted = incomplete = false;
            scanned += pass.scanned;
            long now = System.nanoTime();
            if (start == 0) start = now;
            if (now - start < 5_000_000_000L) return;
            double scale = 1.0 / views;
            LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                    "Vehicle part culling [{}] enabled={} views={} completeViews={} | perView parts={} culledParts={} "
                            + "bodiesCulled={} bogiesCulled={} ranges={} culledRanges={} opaqueTrisBefore={} "
                            + "opaqueTrisAfter={} opaqueTrisSaved={} savedPct={} opaqueGpuCalls={} checkCpuMs={} buildCpuMs={} "
                            + "| window pendingBounds={} missingView={} invalidPose={} scannedIndices={}",
                    pass.scene, pass.enabled, views, complete, parts * scale, culled * scale, bodies * scale,
                    bogies * scale, inputs * scale, skipped * scale, tris * scale, (tris - saved) * scale,
                    saved * scale, 100.0 * saved / Math.max(1, tris), calls * scale, (cpu - build) * scale / 1e6, build * scale / 1e6,
                    pending, missing, invalid, scanned);
            pass.stats = new Stats();
        }
    }
}
