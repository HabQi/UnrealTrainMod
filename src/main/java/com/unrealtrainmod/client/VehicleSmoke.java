/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.rtm.RtmSmoke;
import com.unrealtrainmod.compat.rtm.script.RtmTrainState;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehiclePose;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Emit once per client simulation tick, independent of frame rate and shadow passes. */
public final class VehicleSmoke {
    private static final int PER_VEHICLE = 24;
    private static final int PER_TICK = 96;
    // Scratch space used only during the synchronous client tick. Particles copy their initial velocity.
    private static final Quaternionf rotation = new Quaternionf();
    private static final Vector3f offset = new Vector3f();
    private static final Vector3f velocity = new Vector3f();

    private VehicleSmoke() {}

    public static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var world = mc.level;
        if (world == null || mc.isPaused() || !world.tickRateManager().runsNormally()) return;
        var density = mc.options.particles().get();
        if (density == ParticleStatus.MINIMAL) return;
        boolean reduced = density == ParticleStatus.DECREASED;
        var camera = mc.gameRenderer.getMainCamera().getPosition();
        int remaining = PER_TICK;
        for (var train : TrainPoseClient.trackedTrains()) {
            if (train.isRemoved() || train.level() != world) continue;
            var model = VehicleCatalog.find(train.getModelId());
            if (model == null || model.rtmSmoke().isEmpty() && model.ir().exhaust().outlets().isEmpty()) continue;
            double distanceSquared = train.position().distanceToSqr(camera);
            if (distanceSquared > 96 * 96) continue;
            int mask = distanceSquared > 64 * 64 ? 3 : distanceSquared > 32 * 32 ? 1 : 0;
            if (((train.tickCount + train.getId()) & mask) != 0) continue;
            int limit = Math.min(PER_VEHICLE, remaining);
            remaining -= model.rtmSmoke().isEmpty()
                    ? emitIr(mc, train, model.ir(), reduced, limit)
                    : emitRtm(mc, train, model.rtmSmoke(), reduced, limit);
            if (remaining == 0) break;
        }
    }

    private static int emitRtm(Minecraft mc, TrainEntity train, List<RtmSmoke> rows, boolean reduced, int limit) {
        var state = train.runtimeState();
        boolean moving = Math.abs(state.speed()) > 1; // 0.05 blocks/tick
        boolean powering = RtmTrainState.notch(state) > 0;
        var random = train.getRandom();
        int attempted = 0;
        for (var row : rows) {
            int count = row.count(moving, powering, limit - attempted);
            if (count == 0) continue;
            if (attempted == 0) VehiclePose.Body.rotation(train.getYRot(), train.getXRot(), rotation);
            // UTM's entity already sits at the model origin, including the rail datum.
            var p = row.center();
            rotation.transform(offset.set((float)p.x(), (float)p.y(), (float)p.z()));
            double x = train.getX() + offset.x, y = train.getY() + offset.y, z = train.getZ() + offset.z;
            for (int i = 0; i < count; i++) {
                if (reduced && random.nextInt(3) == 0) continue;
                mc.particleEngine.createParticle(row.particle(),
                        x + random.nextFloat() * 0.5 - 0.25, y, z + random.nextFloat() * 0.5 - 0.25,
                        (random.nextDouble() * 2 - 1) * row.spread(), 0.25, (random.nextDouble() * 2 - 1) * row.spread());
            }
            attempted += count;
            if (attempted == limit) break;
        }
        return attempted;
    }

    private static int emitIr(Minecraft mc, TrainEntity train, IrVehicleDefinition ir, boolean reduced, int limit) {
        var state = train.runtimeState();
        var exhaust = ir.exhaust();
        boolean steam = exhaust.steam();
        if (!steam) {
            var engines = ir.sounds().engineGroups();
            boolean running = engines.isEmpty() ? state.throttle() > 0 || state.speed() != 0
                    : ir.active(engines, train.irSnapshot(), state);
            if (!running) return 0;
        }
        double speed = state.speed() / 20;
        double speedFactor = Math.clamp(Math.abs(speed) * 2, 0.2, 1);
        float load = (float)state.throttle();
        load = steam ? load * Math.abs(state.reverser()) : load + 0.05f;
        float gauge = exhaust.gaugeScale();
        int lifetime = (int)((1 + load) * (steam ? 200 * speedFactor * gauge : 20 * (1 + speedFactor)));
        float widthScale = steam ? (float)(0.8 + speedFactor) : 1;
        float thickness = steam ? load * 0.5f : load;
        float shade = steam ? 0.9f : Math.max(0, 0.9f * (1 - load));
        VehiclePose.Body.rotation(train.getYRot(), train.getXRot(), rotation);
        rotation.transform(velocity.set(0, 0, (float)speed));
        velocity.y += (steam ? 0.5f : 0.4f) * gauge;
        var atlas = (TextureAtlas)mc.getTextureManager().getTexture(TextureAtlas.LOCATION_PARTICLES);
        var texture = exhaust.texture();
        var sprite = texture == null ? null : atlas.getTextures().get(texture.sprite());
        var outlets = exhaust.outlets();
        int count = Math.min(outlets.size(), limit);
        for (int i = 0; i < count; i++) {
            if (reduced && train.getRandom().nextInt(3) == 0) continue;
            var outlet = outlets.get(i);
            var p = outlet.center();
            rotation.transform(offset.set((float)p.x(), (float)p.y(), (float)p.z()));
            mc.particleEngine.add(new IrSmokeParticle(mc.level, atlas, sprite,
                    train.getX() + offset.x, train.getY() + offset.y, train.getZ() + offset.z,
                    velocity, lifetime, outlet.width() * widthScale, thickness, shade));
        }
        return count;
    }
}
