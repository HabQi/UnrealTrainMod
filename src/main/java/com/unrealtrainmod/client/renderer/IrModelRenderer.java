/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.IrModelPart;
import com.unrealtrainmod.client.model.VehicleLod;
import com.unrealtrainmod.compat.ir.IrAnimationDefinition;
import com.unrealtrainmod.compat.ir.IrLightingDefinition;
import com.unrealtrainmod.compat.ir.IrModelComponent;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleSnapshot;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehiclePose;
import com.unrealtrainmod.vehicle.VehicleRuntimeState;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** One immutable animation snapshot per vehicle/frame, shared by the native and Iris passes. */
public final class IrModelRenderer {
    // Values retain no entity/world reference. Model reload and world unload also clear this map.
    private static final Map<TrainEntity, RenderState> STATES = new WeakHashMap<>();
    private static long generation;
    public record Frame(double distance, IrVehicleDefinition definition, IrVehicleSnapshot controls,
                        VehicleRuntimeState runtime, int lights, float[] percentages, double time) {
        private float lightStrength(IrLightingDefinition.Rule rule) {
            return rule.strength(definition, controls.values(), runtime, controls.frontCoupled(), controls.rearCoupled(), lights);
        }

        private SurfaceLighting surfaceLighting(IrLightingDefinition.Rule rule, float strength) {
            if (strength == 0) return SurfaceLighting.NONE;
            return new SurfaceLighting(rule.emissive() ? strength : 0,
                    strength * (rule.interior() ? definition.lighting().interiorLevel() : 1));
        }

        public SurfaceLighting rigidLighting(IrLightingDefinition.Rule rule) {
            return rule == null ? SurfaceLighting.NONE : surfaceLighting(rule, lightStrength(rule));
        }
    }
    private static final class RenderState {
        final Travel travel = new Travel();
        long generation = -1;
        LoadedModel model;
        Frame frame, distantFrame;
    }

    private IrModelRenderer() {}

    public static void beginFrame() {
        generation++;
        STATES.keySet().removeIf(TrainEntity::isRemoved);
    }

    public static Frame sample(LoadedModel model, TrainEntity entity, VehiclePose vehiclePose, float partialTick) {
        return sample(model, entity, vehiclePose, partialTick, false);
    }

    static Frame sampleDistant(LoadedModel model, TrainEntity entity, VehiclePose vehiclePose, float partialTick) {
        return sample(model, entity, vehiclePose, partialTick, true);
    }

    private static Frame sample(LoadedModel model, TrainEntity entity, VehiclePose vehiclePose, float partialTick, boolean distant) {
        RenderState cached = entity == null ? null : STATES.computeIfAbsent(entity, ignored -> new RenderState());
        if (cached != null && cached.model != null && cached.model != model) {
            cached = new RenderState();
            STATES.put(entity, cached);
        }
        if (cached != null) {
            if (cached.generation != generation) {
                cached.generation = generation;
                cached.frame = cached.distantFrame = null;
            }
            var frame = distant ? cached.distantFrame : cached.frame;
            if (frame != null) return frame;
        }
        var definition = model.ir();
        var controls = entity == null ? IrVehicleSnapshot.EMPTY : entity.irSnapshot();
        var runtime = entity == null ? null : entity.runtimeState();
        double time = entity == null ? 0 : entity.level().getGameTime() - 1d
                + (entity.level().tickRateManager().runsNormally() ? partialTick : 1);
        double distance = 0;
        if (cached != null && !distant) {
            @SuppressWarnings("null") // Only an entity can have a cached render state.
            var railPose = vehiclePose != null ? vehiclePose : entity.renderPose(partialTick);
            if (railPose != null) distance = cached.travel.sample(entity, railPose, partialTick);
        }
        float[] percentages = new float[definition.animations().size()];
        var binding = model.instances().getFirst().irBinding();
        var animations = distant ? binding.distantAnimations() : binding.animations();
        for (var entry : animations.entrySet()) {
            int i = entry.getKey();
            var animation = definition.animations().get(i);
            float value = animation.value(definition, controls.values(), runtime, controls.frontCoupled(), controls.rearCoupled());
            var clock = i < controls.clocks().size() ? controls.clocks().get(i) : null;
            percentages[i] = animation.percentage(value, clock, entry.getValue().frameCount(), time, entity != null);
        }
        var frame = new Frame(distance, definition, controls, runtime, entity == null ? 0 : entity.lights(), percentages, time);
        if (cached != null) {
            cached.model = model;
            if (distant) cached.distantFrame = frame; else cached.frame = frame;
        }
        return frame;
    }

    /** The caller already applied the body/bogie instance transform. */
    public static void submit(ModelDrawSink sink, LoadedModel.Instance instance, Frame frame, PoseStack pose, int light) {
        submit(sink, instance, instance.irBinding().parts().get(instance.definition().role()), frame, pose, light, null);
    }

    static void submitDistant(ModelDrawSink sink, LoadedModel.Instance instance, Frame frame, PoseStack pose, int light,
                              VehicleLod.Result reduced) {
        submit(sink, instance, instance.distantIrParts(), frame, pose, light, reduced);
    }

    static void submitLod1(ModelDrawSink sink, LoadedModel.Instance instance, List<IrModelPart> parts,
                           Frame frame, PoseStack.Pose pose, int light) {
        var stats = sink.statistics();
        for (var part : parts) {
            if (stats != null) stats.irSelection(part.selection(), false, sink.lights());
            sink.submitGeometry(instance.model(), part.selection(), pose, light, true, frame.rigidLighting(part.lighting()));
        }
    }

    private static void submit(ModelDrawSink sink, LoadedModel.Instance instance, List<IrModelPart> parts,
                               Frame frame, PoseStack pose, int light, VehicleLod.Result reduced) {
        var stats = sink.statistics();
        for (var part : parts) {
            pose.pushPose();
            try {
                if (!transform(part, frame, pose)) continue;
                if (stats != null) stats.irSelection(part.selection(), true, sink.lights());
                submitPart(sink, instance, part, frame, pose.last(), light, reduced);
            } finally {
                pose.popPose();
            }
        }
    }

    private static void submitPart(ModelDrawSink sink, LoadedModel.Instance instance, IrModelPart part,
                                   Frame frame, PoseStack.Pose pose, int light, VehicleLod.Result reduced) {
        var rule = part.lighting();
        var lighting = SurfaceLighting.NONE;
        if (rule != null) {
            float amount = frame.lightStrength(rule);
            var flare = rule.flare();
            boolean on = flare == null || flare.on(frame.time());
            @SuppressWarnings("null") // Only an existing flare can be off.
            float surface = !on && flare.blinkFullBright() ? 0 : amount;
            lighting = frame.surfaceLighting(rule, surface);
            if (sink.worldView() && flare != null && part.flareTexture() != null && on && amount > 0) {
                int color = flare.reverseColor() != null && frame.runtime() != null && frame.runtime().reverser() < 0
                        ? flare.reverseColor() : flare.color();
                sink.submitFlare(flare.placement(), part.flareTexture(), pose, color, amount);
            }
        }
        if (reduced == null) sink.submitGeometry(instance.model(), part.selection(), pose, light, true, lighting);
        else reduced.submitOriginal(sink, instance.model(), part.selection(), pose, light, lighting);
    }

    /** Rendering and picking share the complete ordered transform and visibility rule. */
    public static boolean transform(IrModelPart part, Frame frame, PoseStack pose) {
        var component = part.definition();
        float value = 0;
        if (component != null) {
            float raw = component.kind() == IrModelComponent.Kind.GAUGE
                    ? component.readout().sample(frame.runtime(), frame.definition().maxSpeedKmh(), frame.controls().frontCoupled(), frame.controls().rearCoupled())
                    : frame.definition().value(component.controlGroup(), frame.controls().values(), frame.runtime(), frame.controls().frontCoupled(), frame.controls().rearCoupled());
            value = component.value(raw);
            if (component.hide() && value == 1) return false;
            if (component.kind() == IrModelComponent.Kind.WHEEL) {
                double circumference = Math.PI * component.diameter();
                rotate(pose, component, (float)(360 * (frame.distance() % circumference) / circumference));
            }
        }
        for (var animation : part.animations()) {
            boolean looping = frame.definition().animations().get(animation.animation()).mode() == IrAnimationDefinition.Mode.LOOP;
            var transform = animation.frames().sample(animation.track(), frame.percentages()[animation.animation()], looping);
            pose.translate(transform.x(), transform.y(), transform.z());
            pose.mulPose(transform.rotation());
            pose.scale(transform.sx(), transform.sy(), transform.sz());
        }
        if (component != null && component.kind() != IrModelComponent.Kind.WHEEL) {
            var translation = component.translation();
            pose.translate(translation.x() * value, translation.y() * value, translation.z() * value);
            rotate(pose, component, component.degrees() * value);
        }
        return true;
    }

    private static void rotate(PoseStack pose, IrModelComponent component, float degrees) {
        if (degrees == 0) return;
        var pivot = component.pivot();
        var axis = component.axis();
        pose.translate(pivot.x(), pivot.y(), pivot.z());
        pose.mulPose(new Quaternionf().rotationAxis((float)Math.toRadians(degrees), (float)axis.x(), (float)axis.y(), (float)axis.z()));
        pose.translate(-pivot.x(), -pivot.y(), -pivot.z());
    }

    public static void clear() { STATES.clear(); }

    private static final class Travel {
        private long tick = Long.MIN_VALUE, revision = Long.MIN_VALUE;
        private float partial = -1;
        private boolean positioned;
        private double x, y, z, distance;

        double sample(TrainEntity entity, VehiclePose pose, float partialTick) {
            long now = entity.level().getGameTime();
            long generation = entity.poseRevision();
            if (revision == generation && tick == now && partial == partialTick) return distance;
            if (revision != generation) positioned = false;
            var p = pose.body().position();
            if (positioned) {
                double dx = p.x() - x, dy = p.y() - y, dz = p.z() - z;
                if (dx * dx + dy * dy + dz * dz < 32 * 32) {
                    var forward = new Vector3f(0, 0, 1).rotate(pose.body().rotation());
                    double movement = dx * forward.x + dy * forward.y + dz * forward.z;
                    if (Math.abs(movement) > 1e-7) distance += movement;
                }
            }
            x = p.x(); y = p.y(); z = p.z();
            positioned = true;
            revision = generation; tick = now; partial = partialTick;
            return distance;
        }
    }
}
