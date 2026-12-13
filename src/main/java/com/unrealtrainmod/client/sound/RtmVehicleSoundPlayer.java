/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.sound;

import com.unrealtrainmod.compat.rtm.RtmVehicleSounds;
import com.unrealtrainmod.compat.rtm.script.RtmScriptCache;
import com.unrealtrainmod.compat.rtm.script.RtmSoundScriptRuntime;
import com.unrealtrainmod.compat.rtm.script.RtmTrainState;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.sound.VehicleSoundSequence;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.phys.Vec3;
import org.slf4j.LoggerFactory;

/** Vehicle-local RTM playback, driven by client ticks and server event counters. */
final class RtmVehicleSoundPlayer {
    private static final TrackVector ORIGIN = new TrackVector(0, 0, 0);
    final TrainEntity entity;
    final RtmVehicleSounds definition;
    private final SoundSequencePlayer horn, brakeRelease, brakeRelease2, open, close;
    private final Map<String, Loop> loops = new HashMap<>();
    private SoundSequencePlayer announcement;
    private RtmSoundScriptRuntime script;
    private boolean scriptFailed, announcementAudible;
    private long previousAnnouncement;

    RtmVehicleSoundPlayer(TrainEntity entity, RtmVehicleSounds definition) {
        this.entity = entity;
        this.definition = definition;
        horn = new SoundSequencePlayer(definition.horn());
        brakeRelease = new SoundSequencePlayer(definition.brakeRelease());
        brakeRelease2 = new SoundSequencePlayer(definition.brakeRelease2());
        open = new SoundSequencePlayer(definition.doorOpen());
        close = new SoundSequencePlayer(definition.doorClose());
    }

    void tick(Vec3 listener, boolean enabled, RtmScriptCache scripts) {
        double distanceSquared = PackageSoundInstance.position(entity, ORIGIN).distanceToSqr(listener);
        horn.updateEvent(entity, entity.hornSoundEvents(), distanceSquared, enabled);
        brakeRelease.updateEvent(entity, entity.brakeReleaseSoundEvents(), distanceSquared, enabled);
        brakeRelease2.updateEvent(entity, entity.brakeRelease2SoundEvents(), distanceSquared, enabled);
        open.updateEvent(entity, entity.doorOpenSoundEvents(), distanceSquared, enabled);
        close.updateEvent(entity, entity.doorCloseSoundEvents(), distanceSquared, enabled);
        updateAnnouncement(distanceSquared, enabled);

        boolean canHearMovement = enabled && distanceSquared < RtmVehicleSounds.MOVEMENT_DISTANCE * RtmVehicleSounds.MOVEMENT_DISTANCE;
        if (canHearMovement) updateScript(scripts);
        for (var loop : loops.values()) {
            loop.player.update(entity, loop.volume > 0, loop.volume, loop.pitch, distanceSquared, canHearMovement);
        }
    }

    private void updateAnnouncement(double distanceSquared, boolean enabled) {
        boolean audible = enabled && distanceSquared < RtmVehicleSounds.ANNOUNCEMENT_DISTANCE * RtmVehicleSounds.ANNOUNCEMENT_DISTANCE;
        long count = entity.announcementEvents();
        if (audible && announcementAudible && count > previousAnnouncement) {
            if (announcement != null) announcement.close();
            int index = entity.playedAnnouncementIndex();
            announcement = index >= 0 && index < definition.announcements().size()
                    ? new SoundSequencePlayer(definition.announcements().get(index).sound()) : null;
            if (announcement != null) announcement.startEvent(entity, count, distanceSquared, true);
        } else if (announcement != null) {
            announcement.updateEvent(entity, count, distanceSquared, enabled);
        }
        announcementAudible = audible;
        previousAnnouncement = count;
    }

    private void updateScript(RtmScriptCache scripts) {
        var movement = definition.movement();
        if (scriptFailed || movement == null) return;
        try {
            if (script == null) script = RtmSoundScriptRuntime.request(scripts, movement.script(), this::setLoop);
            if (script == null) return;
            var state = entity.runtimeState();
            script.tick((float)(Math.abs(state.speed()) * 3.6), RtmTrainState.notch(state));
        } catch (IOException | RuntimeException | LinkageError exception) {
            scriptFailed = true;
            closeMovement();
            LoggerFactory.getLogger(RtmVehicleSoundPlayer.class).warn("Cannot play RTM movement sounds for {}: {}",
                    movement.script(), exception.toString());
        }
    }

    private void setLoop(String id, double volume, double pitch) {
        var loop = loops.get(id);
        if (loop == null) {
            // stopSound and silent layers need no lookup or player until they become audible.
            if (volume <= 0) return;
            var track = definition.movement().track(id);
            if (track == null) return;
            loop = new Loop(track);
            loops.put(id, loop);
        }
        loop.volume = (float)Math.clamp(volume, 0, 1);
        loop.pitch = (float)Math.clamp(pitch, 0.5, 2);
    }

    void close() {
        horn.close();
        brakeRelease.close();
        brakeRelease2.close();
        open.close();
        close.close();
        if (announcement != null) announcement.close();
        closeMovement();
    }

    private void closeMovement() {
        if (script != null) script.close();
        script = null;
        for (var loop : loops.values()) loop.player.close();
        loops.clear();
    }

    private static final class Loop {
        private final SoundSequencePlayer player;
        private float volume, pitch = 1;

        private Loop(VehicleSoundSequence sequence) { player = new SoundSequencePlayer(sequence); }
    }
}
