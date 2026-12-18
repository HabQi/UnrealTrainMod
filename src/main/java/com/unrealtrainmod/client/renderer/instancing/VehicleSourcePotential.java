/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.model.IrModelBinding;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.compat.ir.IrModelComponent;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.slf4j.LoggerFactory;

/** Source ranges before merging and contiguous calls after merging are independent estimates. */
public final class VehicleSourcePotential {
    private record Geometry(IndexedMesh mesh, int first, int count) {
        Geometry(RenderBatch batch) { this(batch.mesh(), batch.firstIndex(), batch.indexCount()); }
    }
    private record Material(Geometry geometry, ResourceLocation texture, boolean doubleSided, int alpha,
                            boolean directional, float emission) {}
    private record Lod(Material material, LoadedModel.Detail detail) {}
    private record Identity(Lod lod, long id) {}
    private record Temporal(Identity identity, int temporal) {}
    private record Location(Temporal temporal, Object storage, int first, int count) {}

    private static final class Role {
        final Set<Geometry> unique = new HashSet<>();
        int inputs;
        long requests, repeats;
        void add(Geometry key) { inputs++; unique.add(key); }
        void finish(boolean submitted) {
            if (submitted) {
                requests += inputs;
                repeats += inputs - unique.size();
            }
            unique.clear();
            inputs = 0;
        }
        @Override public String toString() { return repeats + "/" + requests; }
    }

    /** Append whole calls in draw order. A different light alone need not mean a different pose. */
    private static final class Runs {
        RenderType type;
        Object storage;
        int pose, size;
        long saved, poseSaved, capacityBreaks;

        void add(RenderType next, Object buffer, int nextPose, int count, int limit) {
            if (type == next && storage == buffer) {
                if (size + count <= limit) {
                    saved++;
                    if (nextPose != pose) poseSaved++;
                    pose = nextPose;
                    size += count;
                    return;
                }
                capacityBreaks++;
            }
            type = next;
            storage = buffer;
            pose = nextPose;
            size = count;
        }
        void stop() { type = null; storage = null; }
    }

    private final Map<Geometry, Object> firstOwners = new HashMap<>();
    private final Set<Material> materials = new HashSet<>();
    private final Set<Lod> lods = new HashSet<>();
    private final Set<Identity> identities = new HashSet<>();
    private final Set<Temporal> temporals = new HashSet<>();
    private final Set<Location> locations = new HashSet<>();
    private final Set<ResourceLocation> models = new HashSet<>();
    private final Set<Object> vehicles = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<IrModelBinding, Set<Geometry>> wheels = new IdentityHashMap<>();
    private final Role[] roles = new Role[VehiclePartRole.values().length];
    private final Role wheel = new Role();
    private final Runs materialRuns = new Runs(), storageRuns = new Runs();
    private Object vehicle;
    private VehicleQueuePotential queue;
    public final VehicleVisibilityPotential visibility;
    private long views, vehicleCount, sameModel, requests, unique, crossVehicle, decals;
    private long materialSplit, lodSplit, identitySplit, temporalSplit, storageSplit;
    private long calls, alreadyBatched, decalCalls, storageBreaks;
    private int viewRequests, viewCrossVehicle, viewDecals;

    VehicleSourcePotential() {
        visibility = new VehicleVisibilityPotential();
        Arrays.setAll(roles, ignored -> new Role());
    }

    public VehicleQueuePotential beginVehicle(Object owner, ResourceLocation model, MultiBufferSource buffers) {
        breakRuns();
        vehicle = owner;
        if (vehicles.add(owner)) models.add(model);
        if (queue == null) queue = new VehicleQueuePotential();
        queue.begin(owner, model, buffers);
        return queue;
    }

    public void nativeSource(RenderBatch batch, Object storage, int first, boolean directional, float emission) {
        source(batch, batch.texture(), directional, emission, null, null, storage, first, batch.indexCount(), 0, 0);
    }

    public void irisSource(RenderBatch batch, ResourceLocation texture, boolean emissive, LoadedModel.Instance instance,
                           LoadedModel.Detail detail, Object storage, int first, int count, int temporal, long identity,
                           IndexedMesh solid, int sourceFirst, Matrix4f pose) {
        boolean wheelRange = source(batch, texture, false, emissive ? 1 : 0, instance, detail, storage, first, count, temporal, identity);
        if (!batch.decal()) visibility.range(instance, detail, solid, sourceFirst, count, pose, wheelRange);
    }

    public void nativePart(LoadedModel.Instance instance, LoadedModel.Detail detail, RenderBatch batch, Matrix4f pose) {
        if (!batch.decal()) visibility.range(instance, detail, batch.mesh(), batch.firstIndex(), batch.indexCount(),
                pose, instance.irBinding() != null && isWheel(instance.irBinding(), new Geometry(batch)));
    }

    private boolean isWheel(IrModelBinding binding, Geometry geometry) {
        return wheels.computeIfAbsent(binding, VehicleSourcePotential::wheelRanges).contains(geometry);
    }

    private boolean source(RenderBatch batch, ResourceLocation texture, boolean directional, float emission,
                        LoadedModel.Instance instance, LoadedModel.Detail detail, Object storage, int first, int count,
                        int temporal, long identity) {
        if (batch.decal()) {
            viewDecals++;
            return false;
        }
        viewRequests++;
        var geometry = new Geometry(batch);
        var owner = firstOwners.putIfAbsent(geometry, vehicle == null ? this : vehicle);
        if (vehicle != null && owner != null && owner != vehicle) viewCrossVehicle++;
        boolean wheelRange = false;
        if (instance != null) {
            roles[instance.definition().role().ordinal()].add(geometry);
            wheelRange = instance.irBinding() != null && isWheel(instance.irBinding(), geometry);
            if (wheelRange) wheel.add(geometry);
        }
        // Count additional groups introduced by each constraint, in this order.
        var material = new Material(geometry, texture, batch.doubleSided(), batch.alphaPass(false), directional, emission);
        var lod = new Lod(material, detail);
        var entity = new Identity(lod, identity);
        var time = new Temporal(entity, temporal);
        materials.add(material);
        lods.add(lod);
        identities.add(entity);
        temporals.add(time);
        locations.add(new Location(time, storage, first, count));
        return wheelRange;
    }

    private static Set<Geometry> wheelRanges(IrModelBinding binding) {
        var ranges = new HashSet<Geometry>();
        for (var parts : binding.parts().values()) for (var part : parts) {
            if (part.definition() != null && part.definition().kind() == IrModelComponent.Kind.WHEEL) {
                for (var batch : part.selection().irisBatches()) ranges.add(new Geometry(batch));
                for (var batch : part.selection().batches()) ranges.add(new Geometry(batch));
            }
        }
        return ranges;
    }

    void nativeCall() { calls++; }

    public void irisCall(RenderType type, Object storage, long state, int count, int limit, boolean decal, boolean batched) {
        calls++;
        if (batched || decal) {
            if (batched) alreadyBatched++;
            if (decal) decalCalls++;
            breakRuns();
            return;
        }
        int pose = (int)(state >>> 32);
        if (storageRuns.type == type && storageRuns.storage != storage) storageBreaks++;
        materialRuns.add(type, null, pose, count, limit);
        storageRuns.add(type, storage, pose, count, limit);
    }

    public void breakRuns() {
        materialRuns.stop();
        storageRuns.stop();
    }

    void finishView(boolean submitted) {
        visibility.finishView();
        if (queue != null) queue.finishView();
        if (submitted && (viewRequests > 0 || viewDecals > 0)) {
            views++;
            vehicleCount += vehicles.size();
            sameModel += vehicles.size() - models.size();
            requests += viewRequests;
            crossVehicle += viewCrossVehicle;
            decals += viewDecals;
            unique += firstOwners.size();
            materialSplit += materials.size() - firstOwners.size();
            lodSplit += lods.size() - materials.size();
            identitySplit += identities.size() - lods.size();
            temporalSplit += temporals.size() - identities.size();
            storageSplit += locations.size() - temporals.size();
        }
        breakRuns();
        vehicle = null;
        viewRequests = viewCrossVehicle = viewDecals = 0;
        vehicles.clear();
        models.clear();
        wheels.clear();
        for (var role : roles) role.finish(submitted);
        wheel.finish(submitted);
        firstOwners.clear();
        materials.clear();
        lods.clear();
        identities.clear();
        temporals.clear();
        locations.clear();
    }

    void log(String scene) {
        if (views == 0) return;
        var logger = LoggerFactory.getLogger("UnrealTrainMod/Vehicle");
        visibility.log(logger, scene);
        long repeated = requests - unique;
        long compatible = repeated - materialSplit - lodSplit - identitySplit - temporalSplit - storageSplit;
        logger.info("Vehicle source potential [{}] sampledViews={} opaqueCalls={} sourceRequests={} uniqueRanges={} "
                        + "repeatRate={}% sameGeometryPotential={} compatibleSourcePotential={} excludedDecals={} "
                        + "materialSplit={} lodSplit={} identitySplit={} temporalSplit={} storageSplit={} (sample totals)",
                scene, views, calls, requests, unique, String.format(Locale.ROOT, "%.1f", 100.0 * repeated / Math.max(1, requests)),
                repeated, compatible, decals, materialSplit, lodSplit, identitySplit, temporalSplit, storageSplit);
        if (vehicleCount == 0) return;
        if (queue != null) queue.log(logger, scene, views);
        logger.info("Vehicle source roles [{}] vehicles={} sameModelExtra={} crossVehicleRepeats={} "
                        + "body={} frontBogie={} rearBogie={} additionalBogie={} irWheel={} (repeats/requests)",
                scene, vehicleCount, sameModel, crossVehicle, roles[VehiclePartRole.BODY.ordinal()],
                roles[VehiclePartRole.FRONT_BOGIE.ordinal()], roles[VehiclePartRole.REAR_BOGIE.ordinal()],
                roles[VehiclePartRole.ADDITIONAL_BOGIE.ordinal()], wheel);
        logger.info("Vehicle pose potential [{}] sampledViews={} opaqueCalls={} alreadyBatched={} decalCalls={} "
                        + "sameMaterialPotential={} poseBatchPotential={} multiPoseSaved={} storageBreaks={} capacityBreaks={} "
                        + "(sample totals, additional calls saved)",
                scene, views, calls, alreadyBatched, decalCalls, materialRuns.saved, storageRuns.saved,
                storageRuns.poseSaved, storageBreaks, storageRuns.capacityBreaks);
    }
}
