/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.train.TrainConsist;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehiclePicking;
import com.unrealtrainmod.vehicle.VehiclePose;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

public final class TrainPicking {
    private static final TrainPickRay BODY = new TrainPickRay();
    private static final TrainPickRay BOGIE = new TrainPickRay();
    private static final Vector3d LOCAL_HIT = new Vector3d();
    private enum Group { BODY, BOGIE, COUPLER }

    private TrainPicking() {}

    /** Keep the rendered world point for the crosshair and the body point for the interaction packet. */
    public static final class CrowbarHit extends EntityHitResult {
        private final Vec3 local;

        private CrowbarHit(TrainEntity train, Vec3 world, Vec3 local) {
            super(train, world);
            this.local = local;
        }

        public Vec3 relativeHit() {
            var train = getEntity();
            var rotation = VehiclePose.Body.rotation(train.getYRot(), train.getXRot());
            var point = rotation.transform(local.x, local.y, local.z, new Vector3d());
            return new Vec3(point.x, point.y, point.z);
        }
    }

    /** Vanilla already clipped this segment at the first block and picked the nearest non-train. */
    public static EntityHitResult pick(Entity camera, Vec3 start, Vec3 end, Predicate<Entity> filter,
                                       double reach, float partialTick, EntityHitResult other) {
        var stats = TrainPickingStats.active();
        long begin = stats == null ? 0 : System.nanoTime();
        var tracked = TrainPoseClient.trackedTrains();
        EntityHitResult result = other;
        double lengthSquared = start.distanceToSqr(end);
        if (!tracked.isEmpty() && lengthSquared > 0) {
            var player = Minecraft.getInstance().player;
            boolean crowbar = !player.isShiftKeyDown() && player.getMainHandItem().is(UnrealTrainMod.CROWBAR.get());
            double rangeSquared = reach * reach;
            if (other != null) rangeSquared = Math.min(rangeSquared, start.distanceToSqr(other.getLocation()));
            // Convert the shorter range to a segment fraction just once, outside the vehicle loop.
            double best = rangeSquared < lengthSquared ? Math.sqrt(rangeSquared / lengthSquared) : 1;
            TrainEntity selected = null;
            var root = camera.getRootVehicle();
            double search = reach + TrainConsist.MAX_SPEED / 20 + 1;
            double searchSquared = search * search;
            for (var train : tracked) {
                if (train == camera || train.level() != camera.level()
                        || train.getBoundingBox().distanceToSqr(start) > searchSquared || !filter.test(train)) continue;
                if (train.getRootVehicle() == root && !train.canRiderInteract()) continue;
                if (stats != null) stats.candidates++;
                var pose = train.renderPose(partialTick);
                BODY.body(train, pose, partialTick, start, end);
                double t = clip(VehicleCatalog.picking(train.getModelId()), pose, best,
                        crowbar && player.canInteractWithEntity(train.getBoundingBox(), 1), stats);
                if (t < best || t == best && selected != null && train.getId() < selected.getId()) {
                    best = t;
                    selected = train;
                    if (crowbar) BODY.point(t, LOCAL_HIT);
                }
            }
            if (selected != null) {
                var world = start.lerp(end, best);
                result = crowbar ? new CrowbarHit(selected, world, new Vec3(LOCAL_HIT.x, LOCAL_HIT.y, LOCAL_HIT.z))
                        : new EntityHitResult(selected, world);
            }
        }
        if (stats != null) stats.finish(begin, tracked.size(), result != other);
        return result;
    }

    private static double clip(VehiclePicking geometry, VehiclePose pose, double limit, boolean couplers,
                               TrainPickingStats stats) {
        double nearest = group(geometry.body(), Group.BODY, null, limit, Double.POSITIVE_INFINITY, stats);
        if (couplers) nearest = group(geometry.couplers(), Group.COUPLER, null, limit, nearest, stats);
        if (pose == null) {
            return group(geometry.staticBogies(), Group.BOGIE, null, limit, nearest, stats);
        }
        nearest = group(geometry.frontBogies(), Group.BOGIE, pose.frontBogie(), limit, nearest, stats);
        return group(geometry.rearBogies(), Group.BOGIE, pose.rearBogie(), limit, nearest, stats);
    }

    private static double group(List<AABB> boxes, Group group, VehiclePose.Bogie bogie, double limit,
                                double nearest, TrainPickingStats stats) {
        if (nearest == 0 || boxes.isEmpty()) return nearest;
        var ray = BODY;
        if (bogie != null) {
            BOGIE.bogie(BODY, bogie);
            ray = BOGIE;
        }
        // The global limit can be another car's hit. Only count actual intersections on this car.
        int i = 0;
        while (i < boxes.size() && nearest > 0) {
            double t = ray.clip(boxes.get(i++), Math.min(limit, nearest));
            if (t < nearest) nearest = t;
        }
        if (stats != null) {
            switch (group) {
                case BODY -> stats.bodyBoxes += i;
                case BOGIE -> stats.bogieBoxes += i;
                case COUPLER -> stats.couplerBoxes += i;
            }
        }
        return nearest;
    }
}
