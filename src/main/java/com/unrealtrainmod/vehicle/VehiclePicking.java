/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.vehicle;

import com.unrealtrainmod.model.ModelBounds;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/** Shared immutable selection boxes in body and rail-relative bogie frames. */
public record VehiclePicking(List<AABB> body, List<AABB> staticBogies, List<AABB> frontBogies,
                             List<AABB> rearBogies, List<AABB> couplers) {
    static final VehiclePicking MISSING = new VehiclePicking(List.of(box(ModelBounds.MISSING)),
            List.of(), List.of(), List.of(), List.of());
    private static final double HIT_TOLERANCE_SQUARED = 0.125 * 0.125;

    public VehiclePicking {
        body = List.copyOf(body);
        staticBogies = List.copyOf(staticBogies);
        frontBogies = List.copyOf(frontBogies);
        rearBogies = List.copyOf(rearBogies);
        couplers = List.copyOf(couplers);
    }

    static VehiclePicking prepare(VehicleDefinition model) {
        var body = new ArrayList<AABB>();
        var fixed = new ArrayList<AABB>();
        var front = new ArrayList<AABB>();
        var rear = new ArrayList<AABB>();
        for (var part : model.parts()) {
            var b = part.bounds();
            // Bake the RTM rear mount's half-turn before applying its translation.
            var source = part.reversedBogie()
                    ? new AABB(-b.maxX(), b.minY(), -b.maxZ(), -b.minX(), b.maxY(), -b.minZ()) : box(b);
            var offset = part.offset();
            var assembled = source.move(offset.x(), offset.y(), offset.z());
            if (!part.role().followsRail()) {
                body.add(assembled);
                continue;
            }
            fixed.add(assembled);
            var local = part.bogieOffset();
            var group = part.role() == VehiclePartRole.FRONT_BOGIE ? front : rear;
            group.add(source.move(local.x(), local.y(), local.z()));
        }
        var spec = model.motionSpec();
        return new VehiclePicking(body, fixed, front, rear, List.of(coupler(spec, spec.frontCouplerOffset()),
                coupler(spec, spec.rearCouplerOffset())));
    }

    private static AABB box(ModelBounds b) {
        return new AABB(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
    }

    private static AABB coupler(VehicleMotionSpec spec, double z) {
        double rail = -spec.trackDatum();
        return new AABB(-0.75, rail + 0.25, z - 0.5, 0.75, rail + 1.75, z + 0.5);
    }

    public static Vec3 local(Vec3 relative, Quaternionf rotation) {
        var v = rotation.transformInverse(relative.x, relative.y, relative.z, new Vector3d());
        return new Vec3(v.x, v.y, v.z);
    }

    /** Server validation allows for packet rounding and differences in bogie pose between ticks. */
    public boolean containsCrowbarHit(VehiclePose pose, Vec3 point) {
        if (contains(couplers, point) || contains(body, point)) return true;
        if (pose == null) return contains(staticBogies, point);
        return containsBogie(frontBogies, pose.frontBogie(), point) || containsBogie(rearBogies, pose.rearBogie(), point);
    }

    private static boolean containsBogie(List<AABB> boxes, VehiclePose.Bogie bogie, Vec3 point) {
        if (boxes.isEmpty()) return false;
        var p = bogie.position();
        return contains(boxes, local(point.subtract(p.x(), p.y(), p.z()), bogie.rotation()));
    }

    private static boolean contains(List<AABB> boxes, Vec3 point) {
        for (var box : boxes) {
            if (box.distanceToSqr(point) <= HIT_TOLERANCE_SQUARED) return true;
        }
        return false;
    }
}
