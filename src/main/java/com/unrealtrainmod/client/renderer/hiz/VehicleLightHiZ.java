/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import java.nio.ByteBuffer;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL40;
import org.slf4j.LoggerFactory;

/** Deferred world lamps share the opaque pyramid, never a previous frame's visibility. */
public final class VehicleLightHiZ {
    private static VehicleHiZPotential.Sample sample;
    private static HiZDepth depth;
    private static ByteBuffer rows;
    private static boolean dispatched, failed;
    private static Object checkedScope, checkedMaterial;
    private static int checkedProgram;
    private static final Matrix4f scratch = new Matrix4f();
    private static final float[] uniform = new float[16];

    private VehicleLightHiZ() {}

    static boolean failed() { return failed; }

    static void arm(VehicleHiZPotential.Sample view, HiZDepth pyramid) {
        sample = view;
        depth = pyramid;
    }

    static void resetView() {
        sample = null;
        depth = null;
        dispatched = false;
        checkedScope = checkedMaterial = null;
        if (rows != null) rows.clear();
    }

    static void clear() {
        resetView();
        rows = null;
        failed = false;
    }

    public static boolean planning() { return sample != null && sample.lightApplied && !failed && !dispatched; }

    static void reject(String reason) {
        var stats = VehicleLayerStats.lights();
        if (stats != null) stats.lightRejected(reason);
    }

    /** Append only actual split ranges. Each half conservatively uses the whole source bounds. */
    public static int add(VehicleHiZPotential.Box box, int first, int vertices) {
        if (!sample.ownsLight(box)) {
            reject(box == null ? "no_testable_box" : "other_view");
            return -1;
        }
        if (rows == null) rows = BufferUtils.createByteBuffer(VehicleHiZReadback.LIMIT * VehicleHiZReadback.STRIDE);
        int command = rows.position() / VehicleHiZReadback.STRIDE;
        if (command >= VehicleHiZReadback.LIMIT) {
            reject("command_limit");
            return -1;
        }
        rows.putInt(vertices).putInt(1).putInt(first).putInt(0);
        rows.putFloat(box.left).putFloat(box.bottom).putFloat(box.right).putFloat(box.top).putFloat(box.nearest);
        return command;
    }

    public static void submitted(int vertices, int passes) {
        if (sample == null || sample.slot == null) return;
        sample.lightCalls += passes;
        sample.lightTris += (long)(vertices / 3) * passes;
    }

    private static String check(Matrix4f projection, int program, boolean background) {
        if (!sample.projection.equals(projection)) return "projection_changed";
        if (!sample.view.equals(RenderSystem.getModelViewMatrix())) return "view_changed";
        if (program <= 0 || GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != program) return "program_changed";
        String reason = HiZDepth.checkProjection(program, projection, scratch, uniform);
        return reason == null ? depth.checkLight(sample.depthGeneration, background) : reason;
    }

    public static boolean draw(int command, GpuModel.Mesh indexed, Matrix4f projection, int program,
                               boolean background, Object scope, Object material) {
        if (command < 0 || failed || sample == null) return false;
        var stats = VehicleLayerStats.lights();
        long start = stats == null ? 0 : System.nanoTime();
        try {
            // Consecutive poses within a material share the same projection and render target.
            if (checkedScope != scope || checkedMaterial != material || checkedProgram != program) {
                checkedScope = null;
                String reason = check(projection, program, background);
                if (reason != null) {
                    reject(reason);
                    return false;
                }
                checkedScope = scope;
                checkedMaterial = material;
                checkedProgram = program;
            }
            if (!dispatched) {
                int count = rows.position() / VehicleHiZReadback.STRIDE;
                depth.prepareLights(rows.flip(), count, indexed != null, sample.slot);
                dispatched = true;
            }
        } catch (RuntimeException | LinkageError failure) {
            failed = true;
            reject("commands_failed");
            LoggerFactory.getLogger("UnrealTrainMod/Vehicle").warn("Vehicle light Hi-Z disabled", failure);
            return false;
        } finally {
            if (stats != null) stats.lightSetup(System.nanoTime() - start);
        }
        // Never replay a submitted command. Restore the caller's binding even on a draw error.
        int previous = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        try {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, depth.commandBuffer());
            long offset = (long)command * VehicleHiZReadback.STRIDE;
            if (indexed != null) {
                indexed.bindIndexedSource();
                GL40.glDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, offset);
            } else GL40.glDrawArraysIndirect(GL11.GL_TRIANGLES, offset);
        } finally {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, previous);
        }
        if (sample.slot != null) sample.slot.drawnLight(command);
        if (stats != null) stats.lightIndirect();
        return true;
    }
}
