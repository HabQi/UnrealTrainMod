/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisModelRenderer;
import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;

public final class TrainEntityRenderer extends EntityRenderer<TrainEntity> {
    private record Requested(WeakReference<LoadedModel> model, Detail detail) {}
    private final Map<TrainEntity, Requested> distant = new WeakHashMap<>();

    public TrainEntityRenderer(EntityRendererProvider.Context context) { super(context); }

    @Override
    public boolean shouldRender(TrainEntity entity, Frustum frustum, double x, double y, double z) {
        boolean visible = super.shouldRender(entity, frustum, x, y, z);
        if (visible) VehiclePartCulling.capture(entity, frustum, x, y, z);
        return visible;
    }

    @Override
    public void render(TrainEntity entity, float yaw, float partialTick, PoseStack pose,
                       MultiBufferSource buffers, int light) {
        boolean iris = IrisCompat.active();
        var stats = iris ? null : TrainModelRenderer.worldStatistics();
        if (stats != null) stats.vehicle(entity.getModelId());
        long entityStart = stats == null ? 0L : System.nanoTime();
        var model = ClientModelManager.INSTANCE.model(entity.getModelId(), entity.getLivery());
        long poseStart = stats == null ? 0L : System.nanoTime();
        var vehiclePose = iris ? IrisModelRenderer.vehiclePose(entity, partialTick) : entity.renderPose(partialTick);
        if (stats != null) stats.addPose(System.nanoTime() - poseStart);
        pose.pushPose();
        try {
            if (vehiclePose != null) {
                var p = vehiclePose.body().position();
                pose.translate(p.x() - Mth.lerp((double)partialTick, entity.xOld, entity.getX()),
                        p.y() - Mth.lerp((double)partialTick, entity.yOld, entity.getY()),
                        p.z() - Mth.lerp((double)partialTick, entity.zOld, entity.getZ()));
                pose.mulPose(vehiclePose.body().rotation());
            } else {
                pose.mulPose(Axis.YP.rotationDegrees(-Mth.rotLerp(partialTick, entity.yRotO, entity.getYRot())));
                pose.mulPose(Axis.XP.rotationDegrees(Mth.lerp(partialTick, entity.xRotO, entity.getXRot())));
            }
            if (model == null) {
                if (iris) IrisVehicleInstances.beforeExternalDraw();
                var definition = VehicleCatalog.find(entity.getModelId());
                if (vehiclePose != null && definition != null) {
                    for (var part : definition.parts()) {
                        pose.pushPose();
                        try {
                            var transform = vehiclePose.partTransform(part);
                            var p = transform.position();
                            pose.translate(p.x(), p.y(), p.z());
                            pose.mulPose(transform.rotation());
                            lineBox(part.bounds(), pose, buffers);
                        } finally {
                            pose.popPose();
                        }
                    }
                } else lineBox(definition == null ? ModelBounds.MISSING : definition.bounds(), pose, buffers);
            } else {
                // A placed vehicle may have no rail pose yet. Keep the entity and partial tick anyway, so door
                // actions and scripts read authoritative state instead of the entity-less preview context.
                var detail = detail(entity, model);
                if (iris) IrisModelRenderer.render(entity, model, vehiclePose, entity, partialTick, pose, buffers, light, detail);
                else TrainModelRenderer.render(model, vehiclePose, entity, partialTick, pose, light, detail);
            }
        } finally {
            pose.popPose();
            if (stats != null) stats.addEntity(System.nanoTime() - entityStart);
        }
        super.render(entity, yaw, partialTick, pose, buffers, light);
    }

    public static double reducedReturnDistance(double scale) {
        return 64 * scale - ClientConfig.LOD_HYSTERESIS_BLOCKS;
    }

    private Detail detail(TrainEntity entity, LoadedModel model) {
        if (TrainModelRenderer.forceFullDetail(entity)) {
            distant.remove(entity);
            return Detail.FULL;
        }
        var last = distant.get(entity);
        var previous = last != null && last.model().get() == model ? last.detail() : Detail.FULL;
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
        double distanceSquared = entity.getBoundingBox().distanceToSqr(camera.getPosition());
        double scale = GpuMemory.lod(false);
        double reduced = previous == Detail.REDUCED ? reducedReturnDistance(scale) : 64 * scale;
        double rigid = 32 * scale;
        if (previous != Detail.FULL) rigid -= ClientConfig.LOD_HYSTERESIS_BLOCKS;
        var detail = distanceSquared >= reduced * reduced ? Detail.REDUCED
                : distanceSquared >= rigid * rigid ? Detail.RIGID : Detail.FULL;
        if (detail == Detail.FULL) distant.remove(entity);
        else if (detail != previous) distant.put(entity, new Requested(new WeakReference<>(model), detail));
        return detail;
    }

    private static void lineBox(ModelBounds bounds, PoseStack pose, MultiBufferSource buffers) {
        LevelRenderer.renderLineBox(pose, buffers.getBuffer(RenderType.lines()),
                bounds.minX(), bounds.minY(), bounds.minZ(), bounds.maxX(), bounds.maxY(), bounds.maxZ(), 1, 0, 1, 1);
    }

    @Override public ResourceLocation getTextureLocation(TrainEntity entity) { return ClientModelManager.WHITE; }
}
