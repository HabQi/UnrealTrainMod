/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.mixin.RailFrustumAccessor;
import java.lang.reflect.Field;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Vector4f;

/** Copy the actual culling volume, including the offset camera and Iris's off-screen casters. */
final class RailCullVolume {
    private static final String IRIS = "net.irisshaders.iris.shadows.frustum.";
    private static final String ADVANCED = IRIS + "advanced.AdvancedShadowCullingFrustum";
    private static final String SAFE_ZONE = IRIS + "advanced.SafeZoneCullingFrustum";
    private static final String BOX = IRIS + "fallback.BoxCullingFrustum";
    final float[] planes = new float[24 * 4];
    private final Vector4f plane = new Vector4f();
    double x, y, z;
    int count;
    private Class<?> type;
    private Field normals, size, originX, originY, originZ, box;
    private final Field[] limits = new Field[6];

    boolean capture(Frustum frustum, boolean shadow) throws ReflectiveOperationException {
        count = 0;
        if (frustum.getClass() == Frustum.class) {
            var vanilla = (RailFrustumAccessor)frustum;
            x = vanilla.unrealtrainmod$camX();
            y = vanilla.unrealtrainmod$camY();
            z = vanilla.unrealtrainmod$camZ();
            for (int i = 0; i < 6; i++) {
                vanilla.unrealtrainmod$matrix().frustumPlane(i, plane);
                add(plane.x, plane.y, plane.z, plane.w);
            }
        } else {
            if (!shadow) return false;
            if (type != frustum.getClass() && !resolve(frustum.getClass())) return false;
            if (normals != null) {
                x = originX.getDouble(frustum);
                y = originY.getDouble(frustum);
                z = originZ.getDouble(frustum);
                var values = (float[][])normals.get(frustum);
                int n = size.getInt(frustum);
                if (n < 1 || n > values.length || n > planes.length / 4 - 6) return false;
                for (int i = 0; i < n; i++) {
                    var p = values[i];
                    add(p[0], p[1], p[2], p[3]);
                }
            }
            var distance = box.get(frustum);
            if (distance != null) addBox(distance);
        }
        for (int i = 0; i < count * 4; i++) if (!Float.isFinite(planes[i])) return false;
        return count > 0 && Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z);
    }

    // A range wholly inside every plane gains nothing from per-module compaction.
    boolean contains(AABB box) {
        for (int i = 0; i < count * 4; i += 4) {
            double a = planes[i], b = planes[i + 1], c = planes[i + 2];
            double dx = (a >= 0 ? box.minX : box.maxX) - x;
            double dy = (b >= 0 ? box.minY : box.maxY) - y;
            double dz = (c >= 0 ? box.minZ : box.maxZ) - z;
            if (a * dx + b * dy + c * dz + planes[i + 3] < 0) return false;
        }
        return true;
    }

    // Optional Iris internals. Never approximate a custom shadow projection with the main camera.
    private boolean resolve(Class<?> next) throws ReflectiveOperationException {
        String name = next.getName();
        if (!name.equals(ADVANCED) && !name.equals(BOX) && !name.equals(SAFE_ZONE)) return false;
        normals = null;
        if (name.equals(ADVANCED)) {
            normals = field(next, "planes");
            size = field(next, "planeCount");
            originX = field(next, "x");
            originY = field(next, "y");
            originZ = field(next, "z");
        }
        // SafeZone accepts near objects even outside its planes. Only its distance limit is unconditional.
        box = field(next, name.equals(SAFE_ZONE) ? "distanceCuller" : "boxCuller");
        String[] names = {"minAllowedX", "maxAllowedX", "minAllowedY", "maxAllowedY", "minAllowedZ", "maxAllowedZ"};
        for (int i = 0; i < limits.length; i++) limits[i] = field(box.getType(), names[i]);
        type = next;
        return true;
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private void addBox(Object distance) throws IllegalAccessException {
        double x0 = limits[0].getDouble(distance), x1 = limits[1].getDouble(distance);
        double y0 = limits[2].getDouble(distance), y1 = limits[3].getDouble(distance);
        double z0 = limits[4].getDouble(distance), z1 = limits[5].getDouble(distance);
        if (normals == null) {
            x = (x0 + x1) * 0.5;
            y = (y0 + y1) * 0.5;
            z = (z0 + z1) * 0.5;
        }
        // Iris's distance check rounds world coordinates to floats before comparing.
        float pad = Math.max(Math.ulp((float)x), Math.ulp((float)z)) * 2;
        add(1, 0, 0, (float)(x - x0) + pad);
        add(-1, 0, 0, (float)(x1 - x) + pad);
        add(0, 1, 0, (float)(y - y0) + pad);
        add(0, -1, 0, (float)(y1 - y) + pad);
        add(0, 0, 1, (float)(z - z0) + pad);
        add(0, 0, -1, (float)(z1 - z) + pad);
    }

    private void add(float a, float b, float c, float d) {
        int index = count++ * 4;
        planes[index] = a;
        planes[index + 1] = b;
        planes[index + 2] = c;
        planes[index + 3] = d;
    }
}
