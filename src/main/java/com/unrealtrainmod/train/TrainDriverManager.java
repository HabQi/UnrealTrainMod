/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.compat.ir.IrReadout;
import com.unrealtrainmod.compat.rtm.RtmVehicleControls;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.payload.TrainControlInputPayload;
import com.unrealtrainmod.network.payload.TrainIrControlInputPayload;
import com.unrealtrainmod.network.payload.TrainControlSyncPayload;
import com.unrealtrainmod.network.payload.TrainRouteProfile;
import com.unrealtrainmod.network.payload.TrainControlSyncPayload.Feedback;
import com.unrealtrainmod.track.TrackSegment;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.vehicle.VehicleDoor;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** Up to three independent driver sessions share each consist's authoritative controls. */
public final class TrainDriverManager {
    public static final int MAX_DRIVERS = 3;
    private final ServerLevel level;
    private final TrainManager manager;
    // Player keys provide direct input lookup; insertion order records boarding priority within each train.
    private final Map<UUID, TrainDriverSession> sessions = new LinkedHashMap<>();

    TrainDriverManager(ServerLevel level, TrainManager manager) { this.level = level; this.manager = manager; }

    private List<TrainDriverSession> sessionsFor(TrainConsist train) {
        return sessions.values().stream().filter(session -> session.train == train).toList();
    }

    public boolean hasDriver(TrainConsist train) {
        return sessions.values().stream().anyMatch(session -> session.train == train);
    }

    public boolean isDriver(ServerPlayer player, TrainEntity entity) {
        var session = sessions.get(player.getUUID());
        return session != null && session.player == player && session.vehicle.equals(entity.getUUID());
    }

    boolean authorized(ServerPlayer player, TrainEntity entity) {
        var session = sessions.get(player.getUUID());
        return session != null && session.player == player && session.vehicle.equals(entity.getUUID()) && valid(session);
    }

    public boolean board(ServerPlayer player, TrainEntity entity) {
        if (!player.isAlive() || player.isSpectator() || player.isShiftKeyDown() || player.isPassenger()
                || entity.isRemoved() || sessions.containsKey(player.getUUID())) return false;
        if (!player.getMainHandItem().is(UnrealTrainMod.KEY.get())) {
            player.displayClientMessage(Component.translatable("item.unrealtrainmod.key.required"), true);
            return false;
        }
        try {
            var train = manager.prepareDriving(entity);
            var aboard = sessionsFor(train);
            if (aboard.size() >= MAX_DRIVERS) {
                player.displayClientMessage(Component.translatable("item.unrealtrainmod.key.driver_limit", MAX_DRIVERS), true);
                return false;
            }
            var local = TrainPassengerManager.boardingPoint(player, entity);
            var bounds = VehicleCatalog.find(entity.getModelId()).bounds();
            var front = local.z() >= bounds.centerZ() ? TrainCarEnd.FRONT : TrainCarEnd.REAR;
            if (!manager.passengers().board(player, entity, local, TrainWalkRole.DRIVER)) return false;
            if (aboard.isEmpty()) {
                var old = train.control();
                boolean emergency = old.emergencyBrake();
                var reverser = TrainControlState.Reverser.FORWARD.inFrame(
                        train.member(entity.getUUID()).direction() * front.sign());
                var control = train.commandControlled() ? TrainControlProfile.control(
                        0, train.running() || emergency ? 0 : TrainControlProfile.BRAKE_NOTCHES,
                        reverser, emergency) : new TrainControlState(reverser, old.throttle(), old.trainBrake(), emergency);
                train.startManual(control);
            }
            var session = new TrainDriverSession(player, train, entity.getUUID(), front);
            sessions.put(player.getUUID(), session);
            send(session, true, Feedback.NONE);
            return true;
        } catch (TrainManager.StateException exception) {
            player.displayClientMessage(Component.translatable("commands.unrealtrainmod.train.state."
                    + exception.reason().name().toLowerCase(Locale.ROOT)), true);
            return false;
        }
    }

    public static void handleInput(TrainControlInputPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) {
            TrainManager.get(player.serverLevel()).drivers().input(player, payload);
        }
    }

    public static void handleIrInput(TrainIrControlInputPayload payload, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) {
            TrainManager.get(player.serverLevel()).drivers().irInput(player, payload);
        }
    }

    private boolean valid(TrainDriverSession session) {
        var player = session.player;
        return player.serverLevel() == level && player.isAlive() && !player.isSpectator() && !player.hasDisconnected()
                && !player.isRemoved() && !player.isChangingDimension()
                && player.getVehicle() instanceof TrainEntity entity && entity.getUUID().equals(session.vehicle)
                && manager.knownTrain(session.vehicle) == session.train && manager.drivingReady(session.train);
    }

    private TrainDriverSession acceptInput(ServerPlayer player, UUID id, long sequence) {
        var session = sessions.get(player.getUUID());
        if (session == null || session.player != player || !session.id.equals(id) || !valid(session)
                || sequence <= session.sequence) return null;
        session.sequence = sequence;
        session.silentTicks = 0;
        manager.irControls().touchDriver(player);
        return session;
    }

    private void irInput(ServerPlayer player, TrainIrControlInputPayload payload) {
        var session = acceptInput(player, payload.session(), payload.sequence());
        if (session == null || !(player.getVehicle() instanceof TrainEntity entity)) return;
        var feedback = manager.irControls().panelInput(player, entity, payload, session.front.sign());
        for (var driver : sessionsFor(session.train)) send(driver, true, driver == session ? feedback : Feedback.NONE);
    }

    /** Model controls use the vehicle's front; keyboard/HUD controls use the driver's chosen front. */
    Feedback irDrivingTarget(ServerPlayer player, TrainEntity entity, IrReadout driver, float value) {
        var session = sessions.get(player.getUUID());
        if (!authorized(player, entity)) return Feedback.IR_CONTROL_UNAVAILABLE;
        var train = session.train;
        var old = train.control();
        int notches = powerNotches(session);
        double power = old.throttle(), brake = old.trainBrake();
        var reverser = old.reverser();
        if (driver == IrReadout.REVERSER) {
            int direction = Math.round(value * 2) - 1;
            var target = (direction > 0 ? TrainControlState.Reverser.FORWARD
                    : direction < 0 ? TrainControlState.Reverser.REVERSE : TrainControlState.Reverser.NEUTRAL)
                    .inFrame(train.member(session.vehicle).direction());
            if (target != reverser && (power != 0 || brake != 0)) return Feedback.REVERSER_LOCKED;
            reverser = target;
        } else {
            if (old.emergencyBrake()) return Feedback.EMERGENCY_LOCKED;
            if (driver == IrReadout.THROTTLE) {
                power = Math.round(value * notches) / (double)notches;
                if (power > 0) brake = 0;
            } else if (driver == IrReadout.TRAIN_BRAKE) {
                brake = Math.round(value * TrainControlProfile.BRAKE_NOTCHES) / (double)TrainControlProfile.BRAKE_NOTCHES;
                if (brake > 0) power = 0;
            } else if (driver == IrReadout.THROTTLE_BRAKE) {
                var target = TrainControlProfile.control(Math.round(Math.max(0, value * 2 - 1) * notches),
                        Math.round(Math.max(0, 1 - value * 2) * TrainControlProfile.BRAKE_NOTCHES),
                        reverser, false, notches);
                power = target.throttle();
                brake = target.trainBrake();
            } else throw new IllegalArgumentException("Unsupported driving control");
        }
        train.setControl(new TrainControlState(reverser, power, brake, old.emergencyBrake()));
        return Feedback.NONE;
    }

    private static int powerNotches(TrainDriverSession session) {
        return VehicleCatalog.find(session.train.member(session.vehicle).modelId()).ir().throttleNotches();
    }

    private void input(ServerPlayer player, TrainControlInputPayload payload) {
        var session = acceptInput(player, payload.session(), payload.sequence());
        if (session == null || !(player.getVehicle() instanceof TrainEntity entity)) return;
        var action = payload.action();
        if (action == TrainControlInputPayload.Action.HEARTBEAT) return;
        int notches = powerNotches(session);
        if (action == TrainControlInputPayload.Action.POWER_SET
                && (payload.notch() < 0 || payload.notch() > notches)) return;
        if (action == TrainControlInputPayload.Action.BRAKE_SET
                && (payload.notch() < 0 || payload.notch() > TrainControlProfile.BRAKE_NOTCHES)) return;
        if (action == TrainControlInputPayload.Action.REVERSER_SET
                && (payload.notch() < -1 || payload.notch() > 1)) return;
        var train = session.train;
        var old = train.control();
        int powerNotch = TrainControlProfile.powerNotch(old, notches), brakeNotch = TrainControlProfile.brakeNotch(old);
        double power = old.throttle(), brake = old.trainBrake();
        var reverser = old.reverser();
        boolean emergency = old.emergencyBrake();
        boolean controlChange = true;
        Feedback feedback = Feedback.NONE;
        switch (action) {
            case HANDLE_UP, HANDLE_DOWN -> {
                if (emergency) feedback = Feedback.EMERGENCY_LOCKED;
                else if (action == TrainControlInputPayload.Action.HANDLE_UP) {
                    if (brake > 0) brake = 0;
                    else power = Math.min(notches, powerNotch + 1) / (double)notches;
                } else {
                    if (power > 0) power = 0;
                    else brake = Math.min(TrainControlProfile.BRAKE_NOTCHES, brakeNotch + 1) / (double)TrainControlProfile.BRAKE_NOTCHES;
                }
            }
            case POWER_SET, BRAKE_SET, POWER_UP, POWER_DOWN, BRAKE_UP, BRAKE_DOWN -> {
                if (emergency) feedback = Feedback.EMERGENCY_LOCKED;
                else if (action == TrainControlInputPayload.Action.POWER_SET) power = payload.notch() / (double)notches;
                else if (action == TrainControlInputPayload.Action.BRAKE_SET) brake = payload.notch() / (double)TrainControlProfile.BRAKE_NOTCHES;
                else if (action == TrainControlInputPayload.Action.POWER_UP) power = Math.min(notches, powerNotch + 1) / (double)notches;
                else if (action == TrainControlInputPayload.Action.POWER_DOWN) power = Math.max(0, powerNotch - 1) / (double)notches;
                else if (action == TrainControlInputPayload.Action.BRAKE_UP) brake = Math.min(TrainControlProfile.BRAKE_NOTCHES, brakeNotch + 1) / (double)TrainControlProfile.BRAKE_NOTCHES;
                else brake = Math.max(0, brakeNotch - 1) / (double)TrainControlProfile.BRAKE_NOTCHES;
                // A positive request selects that handle; releasing to zero never restores the other one.
                if (!emergency) {
                    if ((action == TrainControlInputPayload.Action.POWER_SET && power > 0)
                            || action == TrainControlInputPayload.Action.POWER_UP) brake = 0;
                    if ((action == TrainControlInputPayload.Action.BRAKE_SET && brake > 0)
                            || action == TrainControlInputPayload.Action.BRAKE_UP) power = 0;
                }
            }
            case REVERSER_NEXT, REVERSER_SET -> {
                if (power != 0 || brake != 0) feedback = Feedback.REVERSER_LOCKED;
                else {
                    int direction = session.direction();
                    var target = action == TrainControlInputPayload.Action.REVERSER_NEXT
                            ? reverser.inFrame(direction).next()
                            : payload.notch() > 0 ? TrainControlState.Reverser.FORWARD
                            : payload.notch() < 0 ? TrainControlState.Reverser.REVERSE : TrainControlState.Reverser.NEUTRAL;
                    reverser = target.inFrame(direction);
                }
            }
            case EMERGENCY_APPLY -> { emergency = true; power = brake = 0; }
            case EMERGENCY_RELEASE -> {
                if (emergency && train.running()) feedback = Feedback.EMERGENCY_LOCKED;
                else if (emergency) { emergency = false; power = brake = 0; }
            }
            // Only the car the driver rides; the administrator door command's rules apply unchanged.
            case DOOR_LEFT_OPEN, DOOR_LEFT_CLOSE, DOOR_RIGHT_OPEN, DOOR_RIGHT_CLOSE -> {
                controlChange = false;
                boolean left = action == TrainControlInputPayload.Action.DOOR_LEFT_OPEN
                        || action == TrainControlInputPayload.Action.DOOR_LEFT_CLOSE;
                boolean open = action == TrainControlInputPayload.Action.DOOR_LEFT_OPEN
                        || action == TrainControlInputPayload.Action.DOOR_RIGHT_OPEN;
                var side = left ? VehicleDoor.LEFT : VehicleDoor.RIGHT;
                entity.setDoorOpen(side.inFrame(session.front.sign()), open);
            }
            case HEAD_LIGHT_ON, HEAD_LIGHT_OFF, TAIL_LIGHT_ON, TAIL_LIGHT_OFF -> {
                controlChange = false;
                boolean head = action == TrainControlInputPayload.Action.HEAD_LIGHT_ON
                        || action == TrainControlInputPayload.Action.HEAD_LIGHT_OFF;
                boolean enabled = action == TrainControlInputPayload.Action.HEAD_LIGHT_ON
                        || action == TrainControlInputPayload.Action.TAIL_LIGHT_ON;
                entity.setLight(head, enabled);
            }
            case PANTOGRAPH_TOGGLE -> {
                controlChange = false;
                entity.setPantographRaised(!entity.pantographTargetRaised());
            }
            case HORN -> {
                controlChange = false;
                entity.playRtmHorn();
            }
            case RTM_INTERIOR_LIGHT_NEXT, RTM_ROLLSIGN_STEP, RTM_ANNOUNCEMENT_STEP, RTM_ANNOUNCEMENT_PLAY,
                 RTM_CHUNK_RADIUS_STEP, RTM_CUSTOM_BUTTON_NEXT -> {
                controlChange = false;
                rtmInput(entity, payload);
            }
            case POWER_HANDLE_BEGIN, BRAKE_HANDLE_BEGIN -> {
                controlChange = false;
                var driver = action == TrainControlInputPayload.Action.POWER_HANDLE_BEGIN ? IrReadout.THROTTLE : IrReadout.TRAIN_BRAKE;
                manager.irControls().beginNative(player, entity, driver, session.front.sign());
            }
            case HANDLE_RELEASE -> { controlChange = false; endControlSound(session); }
            case HEARTBEAT -> { }
        }
        if (controlChange && feedback == Feedback.NONE) {
            train.setControl(new TrainControlState(reverser, power, brake, emergency));
            if (!emergency && (old.emergencyBrake() || brake < old.trainBrake())) {
                entity.playRtmBrakeRelease(!old.emergencyBrake() && brakeNotch == 1);
            }
            if (old.throttle() != train.control().throttle() && !manager.irControls().holdingNative(player, IrReadout.THROTTLE)) {
                entity.clickIrControlSound(null, IrReadout.THROTTLE, session.front.sign(),
                        (float)old.throttle(), (float)train.control().throttle());
            }
            if (old.trainBrake() != train.control().trainBrake() && !manager.irControls().holdingNative(player, IrReadout.TRAIN_BRAKE)) {
                entity.clickIrControlSound(null, IrReadout.TRAIN_BRAKE, session.front.sign(),
                        (float)old.trainBrake(), (float)train.control().trainBrake());
            }
        }
        for (var driver : sessionsFor(train)) send(driver, true, driver == session ? feedback : Feedback.NONE);
    }

    private static void rtmInput(TrainEntity entity, TrainControlInputPayload payload) {
        var model = VehicleCatalog.find(entity.getModelId());
        if (model == null || model.rtmControls() == null) return;
        var controls = model.rtmControls();
        var sounds = model.rtmSounds();
        int argument = payload.notch();
        boolean step = argument == -1 || argument == 1;
        switch (payload.action()) {
            case RTM_INTERIOR_LIGHT_NEXT -> {
                if (controls.interiorLights()) entity.setRtmInteriorLight((entity.rtmInteriorLight() + 1) % 3);
            }
            case RTM_ROLLSIGN_STEP -> {
                var sign = model.rollsign();
                if (step && sign != null) {
                    entity.setRollsignIndex(Math.floorMod(sign.frame(entity.rollsignIndex()) + argument, sign.names().size()));
                }
            }
            case RTM_ANNOUNCEMENT_STEP -> {
                if (!step || sounds == null) return;
                int index = sounds.stepAnnouncement(sounds.selectedAnnouncement(entity.announcementIndex()), argument);
                if (index >= 0) entity.selectAnnouncement(index);
            }
            case RTM_ANNOUNCEMENT_PLAY -> {
                if (sounds == null) return;
                int index = sounds.selectedAnnouncement(entity.announcementIndex());
                if (index >= 0) entity.playAnnouncement(index);
            }
            case RTM_CHUNK_RADIUS_STEP -> {
                if (step) entity.setRtmChunkRadius(Math.clamp(entity.rtmChunkRadius() + argument, 0,
                        RtmVehicleControls.MAX_CHUNK_RADIUS));
            }
            case RTM_CUSTOM_BUTTON_NEXT -> {
                for (var button : controls.buttons()) {
                    if (button.index() != argument) continue;
                    int current = entity.rtmCustomButton(argument);
                    int count = button.options().size();
                    entity.setRtmCustomButton(argument, current < 0 || current >= count ? 0 : (current + 1) % count);
                    break;
                }
            }
            default -> throw new IllegalArgumentException("Not an RTM panel action");
        }
    }

    /** Counts only normal simulation ticks, independent of paused/frozen server time. */
    void tick() {
        var failed = new ArrayList<TrainDriverSession>();
        for (var session : sessions.values()) {
            if (!valid(session) || ++session.silentTicks >= 60) failed.add(session);
        }
        removeFailedSessions(failed);
    }

    private void removeFailedSessions(List<TrainDriverSession> failed) {
        var affected = new LinkedHashSet<TrainConsist>();
        // Remove the entire failed batch before dismount callbacks or remaining-driver checks.
        for (var session : failed) {
            sessions.remove(session.player.getUUID());
            affected.add(session.train);
        }
        for (var session : failed) finish(session);
        for (var train : affected) if (!hasDriver(train)) train.safetyBrake();
    }

    void publish() {
        if (level.getGameTime() % 2 == 0) {
            for (var session : sessions.values()) send(session, true, Feedback.NONE);
        }
    }

    public void dismounted(ServerPlayer player, TrainEntity entity) {
        var session = sessions.get(player.getUUID());
        if (session == null || session.player != player || !session.vehicle.equals(entity.getUUID())) return;
        // Player.rideTick clears the sneak flag only after stopRiding has removed the passenger.
        boolean manualExit = player.isShiftKeyDown() && player.isAlive() && !player.isSpectator()
                && !player.hasDisconnected() && !player.isRemoved() && !player.isChangingDimension()
                && player.serverLevel() == level && !entity.isRemoved();
        if (manualExit) close(session);
        else removeFailedSessions(sessionsFor(session.train).stream()
                .filter(value -> value == session || !valid(value) || value.silentTicks >= 60).toList());
    }

    void stoppedAtEnd(TrainConsist train) {
        for (var session : sessionsFor(train)) {
            send(session, true, Feedback.NONE);
            session.player.displayClientMessage(Component.translatable("commands.unrealtrainmod.train.state.end_of_route"), true);
        }
    }

    /** The reference train's drivers take priority; overflow leaves only after the merge commits. */
    void coupled(TrainConsist first, TrainConsist second, TrainConsist combined) {
        var ordered = new ArrayList<>(sessionsFor(first));
        ordered.addAll(sessionsFor(second));
        var source = ordered.isEmpty() ? first : ordered.getFirst().train;
        var vehicle = ordered.isEmpty() ? first.cars().getFirst().entityId() : ordered.getFirst().vehicle;
        var reverser = source.control().reverser().inFrame(source.member(vehicle).direction())
                .inFrame(combined.member(vehicle).direction());
        boolean emergency = first.control().emergencyBrake() || second.control().emergencyBrake();
        var control = TrainControlProfile.control(0, emergency ? 0 : TrainControlProfile.BRAKE_NOTCHES, reverser, emergency);
        if (ordered.isEmpty()) {
            combined.setControl(control);
            return;
        }
        combined.startManual(control);
        for (int i = 0; i < ordered.size(); i++) {
            var session = ordered.get(i);
            if (i >= MAX_DRIVERS) {
                close(session);
                session.player.displayClientMessage(Component.translatable("item.unrealtrainmod.key.coupling_overflow", MAX_DRIVERS), true);
            } else {
                session.setTrain(combined);
                send(session, true, Feedback.NONE);
                session.player.displayClientMessage(Component.translatable("item.unrealtrainmod.crowbar.coupled"), true);
            }
        }
    }

    /** Each new component gets one control state, and every driver stays with their original car. */
    void split(TrainConsist original, List<TrainConsist> parts) {
        var aboard = sessionsFor(original);
        var control = original.control();
        for (var component : parts) {
            var drivers = aboard.stream().filter(session -> component.member(session.vehicle) != null).toList();
            var vehicle = drivers.isEmpty() ? component.cars().getFirst().entityId() : drivers.getFirst().vehicle;
            var reverser = control.reverser().inFrame(original.member(vehicle).direction())
                    .inFrame(component.member(vehicle).direction());
            var parked = TrainControlProfile.control(0, control.emergencyBrake() ? 0 : TrainControlProfile.BRAKE_NOTCHES,
                    reverser, control.emergencyBrake());
            if (drivers.isEmpty()) component.setControl(parked);
            else component.startManual(parked);
            for (var session : drivers) {
                session.setTrain(component);
                send(session, true, Feedback.NONE);
            }
        }
    }

    void close(TrainConsist train) { for (var session : sessionsFor(train)) close(session); }

    private void close(TrainDriverSession session) {
        sessions.remove(session.player.getUUID());
        finish(session);
    }

    private void finish(TrainDriverSession session) {
        endControlSound(session);
        var train = session.train;
        if (!session.player.hasDisconnected()) {
            send(session, false, Feedback.NONE);
            if (train.stopReason() != TrainConsist.StopReason.STOPPED) {
                session.player.displayClientMessage(Component.translatable("commands.unrealtrainmod.train.state."
                        + train.stopReason().name().toLowerCase(Locale.ROOT)), true);
            }
        }
        if (session.player.getVehicle() instanceof TrainEntity entity && entity.getUUID().equals(session.vehicle)) {
            session.player.stopRiding();
        }
    }

    void closeAll() { for (var session : List.copyOf(sessions.values())) close(session); }

    private void endControlSound(TrainDriverSession session) {
        manager.irControls().release(session.player);
    }

    void trackChanged(TrackSegment segment) {
        for (var session : sessions.values()) session.monitorPath.trackChanged(segment);
    }

    void assemblyChanged(TrackAssemblyInstance assembly) {
        for (var session : sessions.values()) session.monitorPath.assemblyChanged(assembly);
    }

    private void send(TrainDriverSession session, boolean open, Feedback feedback) {
        var train = session.train;
        int notches = powerNotches(session);
        int direction = session.direction();
        int monitorDirection = session.updateMonitorDirection();
        var routeProfile = open ? manager.routeProfile(session, monitorDirection) : TrainRouteProfile.EMPTY;
        PacketDistributor.sendToPlayer(session.player, new TrainControlSyncPayload(session.id, level.dimension().location(),
                train.id(), session.vehicle, session.front, open, session.sequence, notches, TrainControlProfile.powerNotch(train.control(), notches),
                TrainControlProfile.brakeNotch(train.control()),
                train.control().reverser().inFrame(direction), train.control().emergencyBrake(),
                direction * train.actualSpeed(), direction * train.dynamics().acceleration(), direction * train.dynamics().grade(),
                train.monitorEpoch(), monitorDirection * train.monitorDistance(), monitorDirection,
                routeProfile,
                direction * train.dynamics().tractionForce(), train.dynamics().brakeForce(),
                train.stopReason(), feedback));
    }
}
