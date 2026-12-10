/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.sound;

import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleSnapshot;
import com.unrealtrainmod.compat.ir.IrVehicleSounds;
import com.unrealtrainmod.compat.ir.IrControlSoundState;
import com.unrealtrainmod.compat.ir.IrAnimationDefinition;
import com.unrealtrainmod.compat.rtm.script.RtmScriptCache;
import com.unrealtrainmod.compat.rtm.script.RtmSoundScriptRuntime;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundSource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** World voices are driven by tracked entities, independent of render visibility and model loading. */
public final class VehicleSoundManager implements ResourceManagerReloadListener {
    public static final VehicleSoundManager INSTANCE = new VehicleSoundManager();
    private final Map<Integer, Controller> vehicles = new HashMap<>();
    private final Map<Integer, RtmVehicleSoundPlayer> rtmVehicles = new HashMap<>();
    private final RtmScriptCache rtmScripts = RtmSoundScriptRuntime.cache();
    private Level level;
    private long generation = PackageSoundLibrary.generation();

    private VehicleSoundManager() {}

    public void onTick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var world = mc.level;
        if (level != world || generation != PackageSoundLibrary.generation()) {
            clear();
            level = world;
            generation = PackageSoundLibrary.generation();
        }
        if (world == null || mc.isPaused() || !world.tickRateManager().runsNormally()) return;
        var iterator = vehicles.values().iterator();
        while (iterator.hasNext()) {
            var controller = iterator.next();
            var entity = controller.entity;
            var model = VehicleCatalog.find(entity.getModelId());
            if (entity.isRemoved() || world.getEntity(entity.getId()) != entity
                    || model == null || model.ir() != controller.definition) {
                controller.close();
                iterator.remove();
            }
        }
        rtmVehicles.values().removeIf(controller -> {
            var entity = controller.entity;
            var model = VehicleCatalog.find(entity.getModelId());
            if (!entity.isRemoved() && world.getEntity(entity.getId()) == entity
                    && model != null && model.rtmSounds() == controller.definition) return false;
            controller.close();
            return true;
        });
        boolean enabled = mc.options.getSoundSourceVolume(SoundSource.MASTER) > 0
                && mc.options.getSoundSourceVolume(SoundSource.NEUTRAL) > 0;
        Vec3 listener = mc.gameRenderer.getMainCamera().getPosition();
        for (var tracked : world.entitiesForRendering()) {
            if (!(tracked instanceof TrainEntity entity) || entity.isRemoved()) continue;
            var model = VehicleCatalog.find(entity.getModelId());
            if (model == null) continue;
            if (model.rtmSounds() != null) {
                rtmVehicles.computeIfAbsent(entity.getId(), id -> new RtmVehicleSoundPlayer(entity, model.rtmSounds()))
                        .tick(listener, enabled, rtmScripts);
                continue;
            }
            // Establish the initial edge baseline from tracked state, not the pre-spawn placeholder.
            if (entity.irSnapshot() == IrVehicleSnapshot.EMPTY) continue;
            var controller = vehicles.get(entity.getId());
            if (controller == null) {
                if (!hasSounds(model.ir())) continue;
                controller = new Controller(entity, model);
                vehicles.put(entity.getId(), controller);
            }
            controller.tick(listener, enabled);
        }
    }

    private static boolean hasSounds(IrVehicleDefinition definition) {
        var sounds = definition.sounds();
        return sounds.wheels() != null || sounds.idle() != null || sounds.running() != null || sounds.horn() != null
                || sounds.bell() != null || sounds.couple() != null
                || !sounds.controls().isEmpty() || definition.animations().stream().anyMatch(animation -> animation.sound() != null);
    }

    public void onUnload(LevelEvent.Unload event) {
        if (event.getLevel() == level) clear();
    }

    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) { clear(); }

    @Override public void onResourceManagerReload(ResourceManager manager) { clear(); }

    public void clear() {
        vehicles.values().forEach(Controller::close);
        vehicles.clear();
        rtmVehicles.values().forEach(RtmVehicleSoundPlayer::close);
        rtmVehicles.clear();
        rtmScripts.clear();
        AnimationSoundTimings.clear();
        level = null;
    }

    private static final class Controller {
        private final TrainEntity entity;
        private final IrVehicleDefinition definition;
        private final IrVehicleSounds sounds;
        private final SoundSequencePlayer wheels, idle, running, horn, bell, frontCouple, rearCouple;
        private final IrAnimationSoundPlayer[] animations;
        private final Map<String, ControlSoundPlayer> controls = new HashMap<>();
        private float working;

        Controller(TrainEntity entity, VehicleDefinition model) {
            this.entity = entity;
            definition = model.ir();
            sounds = definition.sounds();
            sounds.controls().forEach((key, sound) -> controls.put(key, new ControlSoundPlayer(sound)));
            wheels = new SoundSequencePlayer(sounds.wheels());
            idle = new SoundSequencePlayer(sounds.idle());
            running = new SoundSequencePlayer(sounds.running());
            horn = new SoundSequencePlayer(sounds.horn());
            bell = new SoundSequencePlayer(sounds.bell());
            var motion = model.motionSpec();
            frontCouple = new SoundSequencePlayer(sounds.couple(), new TrackVector(0, -motion.trackDatum(), motion.frontCouplerOffset()));
            rearCouple = new SoundSequencePlayer(sounds.couple(), new TrackVector(0, -motion.trackDatum(), motion.rearCouplerOffset()));
            var distinct = new LinkedHashMap<IrAnimationDefinition, IrAnimationSoundPlayer>();
            for (int i = 0; i < definition.animations().size(); i++) {
                var animation = definition.animations().get(i);
                if (animation.sound() != null && !distinct.containsKey(animation)) {
                    distinct.put(animation, new IrAnimationSoundPlayer(animation, i));
                }
            }
            animations = distinct.values().toArray(IrAnimationSoundPlayer[]::new);
        }

        void tick(Vec3 listener, boolean enabled) {
            var pose = entity.renderPose(1);
            double distanceSquared = pose == null ? entity.position().distanceToSqr(listener)
                    : listener.distanceToSqr(pose.body().position().x(), pose.body().position().y(), pose.body().position().z());
            var state = entity.runtimeState();
            var snapshot = entity.irSnapshot();
            double speed = Math.abs(state.speed());
            boolean engine = active(sounds.engineGroups());
            float throttle = (float)state.throttle();
            working += Math.clamp((engine ? throttle : 0) - working, -0.05f, 0.05f);
            float pitch = Math.clamp(1 - sounds.enginePitchRange() + working * sounds.enginePitchRange(), 0.5f, 2);
            wheels.update(entity, speed >= 0.05, (float)Math.clamp(speed / (30 / 3.6), 0, 1),
                    (float)(0.8 + 0.4 * Math.clamp(speed / (120 / 3.6), 0, 1)), distanceSquared, enabled);
            idle.update(entity, engine, sounds.running() == null ? 1 : 1 - working,
                    sounds.running() == null ? pitch : 1, distanceSquared, enabled);
            running.update(entity, engine, working, pitch, distanceSquared, enabled);
            horn.updateTriggered(entity, active(sounds.hornGroups()), snapshot.hornActivations(),
                    snapshot.hornPulse() || !sounds.hornSustained(), 1, 1, distanceSquared, enabled);
            bell.updateTriggered(entity, active(sounds.bellGroups()), snapshot.bellActivations(), snapshot.bellPulse(),
                    1, 1, distanceSquared, enabled);
            if (sounds.couple() != null) {
                frontCouple.updateEvent(entity, snapshot.frontCouplings(), listener, enabled);
                rearCouple.updateEvent(entity, snapshot.rearCouplings(), listener, enabled);
            }
            for (var animation : animations) animation.update(entity, distanceSquared, enabled);
            controls.forEach((key, player) -> player.update(entity,
                    snapshot.controlSounds().getOrDefault(key, IrControlSoundState.IDLE), listener, enabled));
        }

        private boolean active(Set<String> groups) {
            var snapshot = entity.irSnapshot();
            for (String group : groups) {
                if (definition.value(group, snapshot.values(), entity.runtimeState(),
                        snapshot.frontCoupled(), snapshot.rearCoupled()) >= 0.5f) return true;
            }
            return false;
        }

        void close() {
            wheels.close(); idle.close(); running.close(); horn.close();
            bell.close(); frontCouple.close(); rearCouple.close();
            for (var animation : animations) animation.close();
            controls.values().forEach(ControlSoundPlayer::close);
        }
    }
}
