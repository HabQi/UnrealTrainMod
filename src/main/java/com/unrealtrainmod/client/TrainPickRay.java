/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehiclePose;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/** Client-thread scratch. The segment parameter is unchanged by rigid frame transforms. */
final class TrainPickRay {
    private static final double EPSILON = 1.0e-7;
    private final Vector3d origin = new Vector3d();
    private final Vector3d delta = new Vector3d();
    private final Quaternionf inverse = new Quaternionf();

    void body(TrainEntity train, VehiclePose pose, float partial, Vec3 start, Vec3 end) {
        if (pose != null) {
            var body = pose.body();
            var p = body.position();
            origin.set(start.x - p.x(), start.y - p.y(), start.z - p.z());
            VehiclePose.Body.rotation(body.yaw(), body.pitch(), inverse);
        } else {
            origin.set(start.x - Mth.lerp((double)partial, train.xOld, train.getX()),
                    start.y - Mth.lerp((double)partial, train.yOld, train.getY()),
                    start.z - Mth.lerp((double)partial, train.zOld, train.getZ()));
            VehiclePose.Body.rotation(Mth.rotLerp(partial, train.yRotO, train.getYRot()),
                    Mth.lerp(partial, train.xRotO, train.getXRot()), inverse);
        }
        delta.set(end.x - start.x, end.y - start.y, end.z - start.z);
        rotateToLocal();
    }

    void bogie(TrainPickRay body, VehiclePose.Bogie bogie) {
        var p = bogie.position();
        origin.set(body.origin).sub(p.x(), p.y(), p.z());
        delta.set(body.delta);
        inverse.set(bogie.qx(), bogie.qy(), bogie.qz(), bogie.qw());
        rotateToLocal();
    }

    private void rotateToLocal() {
        inverse.conjugate();
        inverse.transform(origin);
        inverse.transform(delta);
    }

    void point(double t, Vector3d result) {
        result.set(origin).fma(t, delta);
    }

    /** Return infinity on a miss, keeping exact ties available to the entity ID tie-breaker. */
    double clip(AABB box, double limit) {
        double x = origin.x, y = origin.y, z = origin.z;
        if (x >= box.minX && x <= box.maxX && y >= box.minY && y <= box.maxY && z >= box.minZ && z <= box.maxZ) {
            return 0;
        }
        // A positive entry only exists on a face facing the origin. Ignore parallel axes.
        double dx = delta.x, dy = delta.y, dz = delta.z;
        double nearest = Double.POSITIVE_INFINITY;
        double t = entry(x, dx, box.minX, box.maxX);
        if (t > 0 && t <= limit && inside(y + dy * t, box.minY, box.maxY)
                && inside(z + dz * t, box.minZ, box.maxZ)) nearest = t;
        t = entry(y, dy, box.minY, box.maxY);
        if (t > 0 && t < nearest && t <= limit && inside(x + dx * t, box.minX, box.maxX)
                && inside(z + dz * t, box.minZ, box.maxZ)) nearest = t;
        t = entry(z, dz, box.minZ, box.maxZ);
        if (t > 0 && t < nearest && t <= limit && inside(x + dx * t, box.minX, box.maxX)
                && inside(y + dy * t, box.minY, box.maxY)) nearest = t;
        return nearest;
    }

    private static double entry(double origin, double direction, double min, double max) {
        if (origin < min && direction > EPSILON) return (min - origin) / direction;
        if (origin > max && direction < -EPSILON) return (max - origin) / direction;
        return 0;
    }

    private static boolean inside(double value, double min, double max) {
        return value > min - EPSILON && value < max + EPSILON;
    }
}
