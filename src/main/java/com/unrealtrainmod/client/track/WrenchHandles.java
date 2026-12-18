/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload.ConstructionKind;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload.Input;
import com.unrealtrainmod.network.payload.TrackCurveResultPayload;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.construction.QuickTrackGeometry;
import com.unrealtrainmod.track.construction.TrackConstructionManager;
import com.unrealtrainmod.track.construction.TrackHandle;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/** Shared draft handles. Only the wrench can pick, drag or reset them. */
public final class WrenchHandles {
    private static final ClientTrackConstruction TRACK = ClientTrackConstruction.INSTANCE;
    private static final ClientTurnoutConstruction TURNOUT = ClientTurnoutConstruction.INSTANCE;
    private static WrenchHandles current;

    private final CustomPacketPayload draft;
    private final ResourceLocation dimension;
    private final UUID revision, id = UUID.randomUUID();
    private final boolean turnout;
    private final int slot, index;
    private final TrackHandle original;
    private Vec3 axis, normal, grab;
    private double length, angle, grade;
    private boolean submitted, rotatedWithAlt;

    private WrenchHandles(boolean turnout, int slot, TrackHandle handle) {
        this.turnout = turnout;
        draft = turnout ? TURNOUT.draft() : TRACK.draft();
        dimension = turnout ? TURNOUT.draft().dimension() : TRACK.draft().dimension();
        revision = turnout ? TURNOUT.draft().revision() : TRACK.draft().revision();
        this.slot = slot;
        index = handle.vertical() ? slot - 2 : slot;
        original = handle;
        length = handle.length();
        angle = handle.angle();
        grade = handle.grade();
    }

    private static boolean active(Minecraft mc) {
        var player = mc.player;
        return player != null && player.isAlive() && !player.isSpectator() && player.hasPermissions(2)
                && player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())
                && mc.screen == null && mc.getOverlay() == null && mc.isWindowActive() && mc.mouseHandler.isMouseGrabbed();
    }

    private static TrackHandle[] handles(boolean turnout) {
        return turnout ? TURNOUT.handles() : TRACK.handles();
    }

    private static AABB box(TrackHandle handle) {
        return TrackConstructionLines.handleBox(handle.tip(), .15);
    }

    static void render(MultiBufferSource.BufferSource buffers, Vec3 camera, boolean turnout) {
        var handles = handles(turnout);
        if (handles.length == 0) return;
        var mc = Minecraft.getInstance();
        int highlighted = -1;
        if (active(mc)) {
            if (current == null) highlighted = targetSlot(mc.player, handles, turnout, false);
            else if (current.turnout == turnout) highlighted = current.slot;
        }
        var lines = buffers.getBuffer(TrackRenderTypes.HANDLES);
        var pose = new PoseStack();
        for (int i = 0; i < handles.length; i++) {
            var handle = handles[i];
            if (handle == null || i == highlighted) continue;
            drawHandle(pose, lines, camera, handle, handle.vertical() ? 0xFFFF59FF : 0xFF33B2FF);
        }
        // Keep the selected handle visible at line crossings.
        if (highlighted >= 0 && handles[highlighted] != null) {
            drawHandle(pose, lines, camera, handles[highlighted], 0xFFFF9900);
        }
        buffers.endBatch(TrackRenderTypes.HANDLES);
    }

    private static void drawHandle(PoseStack pose, VertexConsumer lines, Vec3 camera, TrackHandle handle, int color) {
        TrackConstructionLines.handle(pose, lines, camera, handle.origin(), handle.tip(), box(handle), color);
    }

    public static void onMouse(InputEvent.MouseButton.Pre event) {
        var mc = Minecraft.getInstance();
        boolean reset = event.getButton() == GLFW.GLFW_MOUSE_BUTTON_RIGHT;
        if (!reset && event.getButton() != GLFW.GLFW_MOUSE_BUTTON_LEFT) return;
        if (!reset && event.getAction() == GLFW.GLFW_RELEASE && current != null && !current.submitted) {
            event.setCanceled(true);
            if (!active(mc) || Screen.hasShiftDown()) cancel();
            else current.release(mc.player);
            return;
        }
        if (event.getAction() != GLFW.GLFW_PRESS || !active(mc)) return;
        if (!reset && (event.getModifiers() & GLFW.GLFW_MOD_SHIFT) != 0) return;
        if (current == null) {
            boolean turnout = TURNOUT.isActive();
            if (!turnout && !TRACK.isActive()) return;
            current = pick(mc.player, turnout, reset);
            if (current == null) return;
            if (reset) current.submit(true);
        }
        event.setCanceled(true);
    }

    private static double hit(TrackHandle handle, Vec3 eye, Vec3 end) {
        if (handle == null || !handle.withinReach(eye)) return Double.POSITIVE_INFINITY;
        var bounds = box(handle);
        return bounds.contains(eye) ? 0 : bounds.clip(eye, end).map(eye::distanceToSqr).orElse(Double.POSITIVE_INFINITY);
    }

    private static int targetSlot(LocalPlayer player, TrackHandle[] handles, boolean turnout, boolean reset) {
        var eye = player.getEyePosition();
        var direction = player.getLookAngle().normalize();
        var end = eye.add(direction.scale(QuickTrackGeometry.HANDLE_REACH));
        double nearest = Double.POSITIVE_INFINITY;
        int slot = -1;
        for (int i = 0; i < handles.length; i++) {
            double distance = hit(handles[i], eye, end);
            if (distance < nearest) {
                nearest = distance;
                slot = i;
            }
        }
        if (slot < 0) return -1;
        if (reset) {
            // Give a nearer construction node the normal wrench interaction.
            var nodeRay = eye.add(direction.scale(player.blockInteractionRange()));
            int nodes = turnout ? handles.length : 2;
            for (int i = 0; i < nodes; i++) {
                var point = turnout ? TURNOUT.draft().points().get(i)
                        : i == 0 ? TRACK.draft().start() : TRACK.draft().end();
                if (point != null && TrackConstructionManager.hitDistance(point, eye, nodeRay) <= nearest) return -1;
            }
        }
        var tip = vec(handles[slot].tip());
        if (player.level().clip(new ClipContext(eye, tip, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
                .getType() != HitResult.Type.MISS) return -1;
        return slot;
    }

    private static WrenchHandles pick(LocalPlayer player, boolean turnout, boolean reset) {
        var handles = handles(turnout);
        int slot = targetSlot(player, handles, turnout, reset);
        if (slot < 0) return null;
        var handle = handles[slot];
        var edit = new WrenchHandles(turnout, slot, handle);
        if (reset) return edit;
        edit.normal = new Vec3(0, 1, 0);
        if (handle.vertical()) {
            double yaw = Math.toRadians(handle.angle());
            edit.axis = new Vec3(-Math.sin(yaw), 0, Math.cos(yaw)).scale(edit.index == 0 ? 1 : -1);
            edit.normal = new Vec3(-edit.axis.z, 0, edit.axis.x);
            // Edge-on, use a view-facing input plane while keeping the handle on its tangent.
            if (Math.abs(player.getLookAngle().dot(edit.normal)) < .15) {
                double viewYaw = Math.toRadians(player.getYRot());
                edit.normal = new Vec3(-Math.sin(viewYaw), 0, Math.cos(viewYaw));
                edit.axis = new Vec3(-edit.normal.z, 0, edit.normal.x);
            }
        }
        edit.grab = edit.cursor(player);
        if (edit.grab == null) return null;
        return edit;
    }

    private static Vec3 vec(TrackVector p) { return new Vec3(p.x(), p.y(), p.z()); }

    private Vec3 cursor(LocalPlayer player) {
        var eye = player.getEyePosition();
        var direction = player.getLookAngle().normalize();
        double projection = direction.dot(normal);
        if (Math.abs(projection) < 1e-6) return null;
        double distance = vec(original.tip()).subtract(eye).dot(normal) / projection;
        return distance > 0 && distance <= QuickTrackGeometry.HANDLE_REACH ? eye.add(direction.scale(distance)) : null;
    }

    public static void onTick(ClientTickEvent.Post event) {
        if (current == null) return;
        var mc = Minecraft.getInstance();
        if (!active(mc)) cancel();
        else if (!current.submitted) current.update(mc.player);
    }

    private void update(LocalPlayer player) {
        var cursor = cursor(player);
        if (cursor == null) return;
        Vec3 delta = cursor.subtract(grab);
        if (delta.lengthSqr() < 1e-12 && length == original.length() && grade == original.grade()
                && angle == original.angle()) return;
        if (original.vertical()) {
            updateProfile(player, delta);
            return;
        }
        var node = original.node();
        double x = original.tip().x() + delta.x - node.x(), z = original.tip().z() + delta.z - node.z();
        double next = Math.hypot(x, z), yaw = angle;
        boolean override = original.locked() && Screen.hasAltDown();
        if (original.locked() && !override) {
            double radians = Math.toRadians(angle);
            next = -x * Math.sin(radians) + z * Math.cos(radians);
        } else if (next > 1e-6) yaw = Math.toDegrees(Math.atan2(-x, z));
        next = clampLength(next);
        if (Math.abs(next - length) < .001 && Math.abs(Mth.wrapDegrees(yaw - angle)) < .05) return;
        var curve = new TrackCurveParameters(yaw, next);
        TrackVector other = !turnout && TRACK.draft().end() != null
                ? (index == 0 ? TRACK.draft().end() : TRACK.draft().start()).position() : null;
        var target = TrackHandle.horizontal(node, other, curve, original.locked());
        if (!target.withinReach(player.getEyePosition())) return;
        // Releasing Alt before the mouse freezes the new axis for the rest of this drag.
        if (override && Math.abs(Mth.wrapDegrees(curve.angle() - angle)) > 1e-7) rotatedWithAlt = true;
        length = next;
        angle = curve.angle();
        if (turnout) TURNOUT.editPreview(index, curve, true);
        else TRACK.editPreview(index == 0, curve, null, true, false);
    }

    private void updateProfile(LocalPlayer player, Vec3 delta) {
        boolean start = index == 0;
        boolean override = original.locked() && !TRACK.flatPort(start) && Screen.hasAltDown();
        // The telescope pivots behind the lens. Solve the angle at the pivot, then measure length from the lens.
        double initialRun = original.length() + TrackHandle.lensRun(original.grade());
        double run = initialRun + delta.dot(axis);
        double rise = original.grade() * initialRun / 1000 + (start ? delta.y : -delta.y);
        double slope = grade;
        if (original.locked() && !override) {
            // Orthogonal projection onto the current grade, including the last Alt adjustment.
            double ratio = grade / 1000;
            run = (run + rise * ratio) / (1 + ratio * ratio);
        } else {
            double limit = TrackVerticalCurveParameters.MAX_EDIT_GRADE;
            slope = Math.clamp(rise * 1000 / Math.max(run, TrackCurveParameters.MIN_LENGTH), -limit, limit);
        }
        double next = clampLength(run - TrackHandle.lensRun(slope));
        if (Math.abs(next - length) < .001 && Math.abs(slope - grade) < .01) return;
        if (!original.withProfile(start, slope, next).withinReach(player.getEyePosition())) return;
        if (override && slope != grade) rotatedWithAlt = true;
        length = next;
        grade = slope;
        TRACK.editPreview(start, null, new TrackVerticalCurveParameters(grade, length, 0), false, true);
    }

    private static double clampLength(double length) {
        return Math.clamp(length, TrackCurveParameters.MIN_LENGTH, TrackCurveParameters.MAX_LENGTH);
    }

    private void release(LocalPlayer player) {
        update(player);
        if (Math.abs(length - original.length()) < .001 && Math.abs(grade - original.grade()) < .01
                && Math.abs(Mth.wrapDegrees(angle - original.angle())) < .05) {
            cancel();
            return;
        }
        submit(false);
    }

    private void submit(boolean reset) {
        submitted = true;
        boolean vertical = original.vertical();
        PacketDistributor.sendToServer(new SetTrackCurvePayload(dimension, revision, id,
                turnout ? ConstructionKind.TURNOUT : ConstructionKind.TRACK, index,
                !vertical, vertical, reset && !vertical, angle, length, reset && vertical, grade, length,
                rotatedWithAlt ? Input.ALT_DRAG : Input.HANDLE));
    }

    static void result(TrackCurveResultPayload result) {
        if (current == null || !current.id.equals(result.editorId())) return;
        cancel();
        var player = Minecraft.getInstance().player;
        if (!result.accepted() && player != null) {
            player.displayClientMessage(Component.translatable(result.feedback().translationKey()).withStyle(ChatFormatting.RED), true);
        }
    }

    static void clear(CustomPacketPayload draft) {
        if (current != null && current.draft == draft) current = null;
    }

    private static void cancel() {
        boolean turnout = current.turnout;
        current = null;
        if (turnout) TURNOUT.restorePreview();
        else TRACK.restorePreview();
    }
}
