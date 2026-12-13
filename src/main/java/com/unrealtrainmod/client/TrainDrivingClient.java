/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.unrealtrainmod.client.gui.TrainDrivingOverlay;
import com.unrealtrainmod.client.gui.TrainMonitorOverlay;
import com.unrealtrainmod.client.gui.TrainControlPanel;
import com.unrealtrainmod.client.gui.TrainControlPanelScreen;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.TrackSyncEvent;
import com.unrealtrainmod.network.payload.TrainControlInputPayload;
import com.unrealtrainmod.network.payload.TrainControlInputPayload.Action;
import com.unrealtrainmod.network.payload.TrainControlSyncPayload;
import com.unrealtrainmod.network.payload.TrainIrControlInputPayload;
import com.unrealtrainmod.train.TrainControlState.Reverser;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import com.unrealtrainmod.vehicle.VehicleDoor;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.client.settings.IKeyConflictContext;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/** Discrete driving requests; shared controls and motion always come from the server. */
public final class TrainDrivingClient {
    private static final String PREFIX = "gui.unrealtrainmod.driving.";
    private static final IKeyConflictContext CONTEXT = new IKeyConflictContext() {
        @Override public boolean isActive() {
            var mc = Minecraft.getInstance();
            return (mc.screen == null || mc.screen instanceof TrainControlPanelScreen) && mc.getOverlay() == null && riding();
        }
        @Override public boolean conflicts(IKeyConflictContext other) { return other == this || other == KeyConflictContext.IN_GAME; }
    };
    private static final KeyMapping POWER = key("power", GLFW.GLFW_KEY_DOWN);
    private static final KeyMapping BRAKE = key("brake", GLFW.GLFW_KEY_UP);
    private static final KeyMapping REVERSER = key("reverser", GLFW.GLFW_KEY_R);
    private static final KeyMapping EMERGENCY = key("emergency", GLFW.GLFW_KEY_F);
    private static final KeyMapping DOOR_LEFT = key("door_left", GLFW.GLFW_KEY_J);
    private static final KeyMapping DOOR_RIGHT = key("door_right", GLFW.GLFW_KEY_K);
    private static final KeyMapping HORN = key("horn", GLFW.GLFW_KEY_V);
    private static TrainControlSyncPayload snapshot;
    private static long sequence;
    private static int silence, heartbeat;
    /** Client-side target used only while the authoritative entity data is in flight. */
    private static UUID pendingLightVehicle;
    private static int pendingLightMask = -1, pendingLightTicks;

    private TrainDrivingClient() {}

    private static KeyMapping key(String name, int code) {
        return new KeyMapping("key.unrealtrainmod.driving." + name, CONTEXT,
                InputConstants.Type.KEYSYM, code, "key.categories.unrealtrainmod.driving");
    }

    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(POWER);
        event.register(BRAKE);
        event.register(REVERSER);
        event.register(EMERGENCY);
        event.register(DOOR_LEFT);
        event.register(DOOR_RIGHT);
        event.register(HORN);
        TrainCursorClient.registerKey(event);
    }

    public static TrainEntity riddenVehicle() {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        if (snapshot == null || player == null) return null;
        return player.getVehicle() instanceof TrainEntity entity && entity.getUUID().equals(snapshot.vehicle())
                ? entity : null;
    }

    private static boolean riding() {
        var mc = Minecraft.getInstance();
        return snapshot != null && mc.level != null
                && mc.level.dimension().location().equals(snapshot.dimension()) && riddenVehicle() != null;
    }

    public static TrainControlSyncPayload state() { return riding() ? snapshot : null; }

    public static boolean headLightOn() { return (displayedLightMask() & 1) != 0; }
    public static boolean tailLightOn() { return (displayedLightMask() & 2) != 0; }

    /** Send an explicit target while allowing rapid clicks to build on the last local target. */
    public static void toggleLight(boolean head) {
        var vehicle = riddenVehicle();
        if (vehicle == null) return;
        int actual = vehicle.lights() & 3;
        if (!vehicle.getUUID().equals(pendingLightVehicle)) {
            pendingLightVehicle = vehicle.getUUID();
            pendingLightMask = actual;
        }
        int bit = head ? 1 : 2;
        int next = pendingLightMask ^ bit;
        pendingLightMask = next;
        pendingLightTicks = 0;
        boolean enabled = (next & bit) != 0;
        send(head ? (enabled ? Action.HEAD_LIGHT_ON : Action.HEAD_LIGHT_OFF)
                : (enabled ? Action.TAIL_LIGHT_ON : Action.TAIL_LIGHT_OFF));
    }

    private static int displayedLightMask() {
        var vehicle = riddenVehicle();
        if (vehicle == null) return 0;
        int actual = vehicle.lights() & 3;
        if (!vehicle.getUUID().equals(pendingLightVehicle)) {
            pendingLightVehicle = null;
            pendingLightMask = -1;
            return actual;
        }
        if (pendingLightMask == actual) {
            pendingLightVehicle = null;
            pendingLightMask = -1;
            return actual;
        }
        return pendingLightMask;
    }

    public static boolean consoleVisible() {
        var mc = Minecraft.getInstance();
        return riding() && !mc.options.hideGui && (mc.screen == null || mc.screen instanceof TrainControlPanelScreen)
                && mc.getOverlay() == null;
    }

    public static boolean usingCursor() { return consoleVisible() && TrainCursorClient.usingCursor(); }

    public static Component controlHint() {
        var mc = Minecraft.getInstance();
        return Component.translatable(PREFIX + "help", POWER.getTranslatedKeyMessage(), BRAKE.getTranslatedKeyMessage(),
                REVERSER.getTranslatedKeyMessage(), EMERGENCY.getTranslatedKeyMessage(),
                DOOR_LEFT.getTranslatedKeyMessage(), DOOR_RIGHT.getTranslatedKeyMessage(), HORN.getTranslatedKeyMessage(),
                mc.options.keyShift.getTranslatedKeyMessage());
    }

    public static void onSync(TrackSyncEvent event) {
        if (!(event.payload() instanceof TrainControlSyncPayload incoming)) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().location().equals(incoming.dimension())) return;
        if (!incoming.open()) {
            if (snapshot != null && snapshot.session().equals(incoming.session())) clear();
            return;
        }
        boolean newSession = snapshot == null || !snapshot.session().equals(incoming.session());
        boolean newVehicle = snapshot != null && !snapshot.vehicle().equals(incoming.vehicle());
        if (newSession || newVehicle) {
            sequence = incoming.sequence();
            TrainDrivingOverlay.clear();
            pendingLightVehicle = null;
            pendingLightMask = -1;
        }
        if (newSession || !snapshot.train().equals(incoming.train())) TrainMonitorOverlay.clear();
        snapshot = incoming;
        TrainMonitorOverlay.accept(incoming, silence > 20);
        silence = 0;
        if (incoming.feedback() == TrainControlSyncPayload.Feedback.IR_CONTROL_UNAVAILABLE) TrainControlPanel.rejectPending();
        if (incoming.feedback() != TrainControlSyncPayload.Feedback.NONE && mc.player != null) {
            mc.player.displayClientMessage(Component.translatable(PREFIX
                    + incoming.feedback().name().toLowerCase(Locale.ROOT)), true);
        }
    }

    public static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (snapshot == null || mc.isPaused()) return;
        var level = mc.level;
        var player = mc.player;
        if (level == null || player == null || !player.isAlive()
                || !level.dimension().location().equals(snapshot.dimension()) || ++silence > 60) {
            clear();
            return;
        }
        TrainControlPanel.tick();
        if (pendingLightMask >= 0 && ++pendingLightTicks > 40) {
            pendingLightVehicle = null;
            pendingLightMask = -1;
        }
        for (var key : new KeyMapping[] {POWER, BRAKE, REVERSER, EMERGENCY, DOOR_LEFT, DOOR_RIGHT, HORN}) {
            while (key.consumeClick()) { }
        }
        if (riding() && ++heartbeat >= 10) send(Action.HEARTBEAT);
    }

    public static void keyPressed(InputEvent.Key event) {
        if (TrainCursorClient.keyEvent(event)) return;
        if (Minecraft.getInstance().screen instanceof TrainControlPanelScreen) return;
        if (event.getAction() != GLFW.GLFW_PRESS || !CONTEXT.isActive()) return;
        controlKey(event.getKey(), event.getScanCode());
    }

    public static void openingScreen(ScreenEvent.Opening event) {
        if (event.getCurrentScreen() == null && event.getNewScreen() instanceof PauseScreen
                && consoleVisible() && Minecraft.getInstance().isWindowActive() && TrainControlPanel.expanded()) {
            TrainControlPanel.toggle();
            event.setCanceled(true);
        }
    }

    /** Raw press events distinguish deliberate input from keyboard repeat. */
    public static void controlKey(int key, int scanCode) {
        if (!riding()) return;
        boolean power = POWER.matches(key, scanCode), brake = BRAKE.matches(key, scanCode);
        boolean direction = REVERSER.matches(key, scanCode), stop = EMERGENCY.matches(key, scanCode);
        boolean left = DOOR_LEFT.matches(key, scanCode), right = DOOR_RIGHT.matches(key, scanCode);
        press(power, brake, direction, stop);
        if (left) door(VehicleDoor.LEFT);
        if (right) door(VehicleDoor.RIGHT);
        if (HORN.matches(key, scanCode)) send(Action.HORN);
    }

    public static void mousePressed(InputEvent.MouseButton.Pre event) {
        if (TrainCursorClient.mouseEvent(event)) return;
        if (Minecraft.getInstance().screen instanceof TrainControlPanelScreen || !CONTEXT.isActive()) return;
        boolean power = POWER.matchesMouse(event.getButton()), brake = BRAKE.matchesMouse(event.getButton());
        boolean direction = REVERSER.matchesMouse(event.getButton()), stop = EMERGENCY.matchesMouse(event.getButton());
        boolean left = DOOR_LEFT.matchesMouse(event.getButton()), right = DOOR_RIGHT.matchesMouse(event.getButton());
        boolean horn = HORN.matchesMouse(event.getButton());
        if (power || brake || direction || stop || left || right || horn) event.setCanceled(true);
        if (event.getAction() != GLFW.GLFW_PRESS) return;
        press(power, brake, direction, stop);
        if (left) door(VehicleDoor.LEFT);
        if (right) door(VehicleDoor.RIGHT);
        if (horn) send(Action.HORN);
    }

    public static void mouseScrolled(InputEvent.MouseScrollingEvent event) {
        if (TrainCursorClient.scrollEvent(event)) return;
        if (Minecraft.getInstance().screen instanceof TrainControlPanelScreen) return;
        if (!consoleVisible()) return;
        event.setCanceled(true);
    }

    /** Consume actual press events, so quick taps are retained and keyboard repeat cannot change a notch. */
    private static void press(boolean power, boolean brake, boolean direction, boolean stop) {
        if (power && !brake) send(Action.HANDLE_UP);
        if (brake && !power) send(Action.HANDLE_DOWN);
        if (direction) send(Action.REVERSER_NEXT);
        if (stop) send(snapshot.emergency() ? Action.EMERGENCY_RELEASE : Action.EMERGENCY_APPLY);
    }

    public static void send(Action action) {
        send(action, 0);
    }

    public static void send(Action action, int notch) {
        if (!riding()) return;
        heartbeat = 0;
        sequence++;
        PacketDistributor.sendToServer(new TrainControlInputPayload(snapshot.session(), sequence, action, notch));
    }

    public static long sendIr(String group, float value, boolean pulse, TrainIrControlInputPayload.Operation operation) {
        if (!riding()) return -1;
        heartbeat = 0;
        PacketDistributor.sendToServer(new TrainIrControlInputPayload(snapshot.session(), ++sequence, group, value, pulse, operation));
        return sequence;
    }

    /**
     * Sends an explicit open or close target for the ridden car. Several drivers pressing the key before the
     * synced target arrives repeat the same request instead of toggling it back on the server.
     */
    private static void door(VehicleDoor side) {
        var vehicle = riddenVehicle();
        if (vehicle == null) return;
        boolean open = !vehicle.isDoorOpen(doorSide(side));
        send(side == VehicleDoor.LEFT
                ? (open ? Action.DOOR_LEFT_OPEN : Action.DOOR_LEFT_CLOSE)
                : (open ? Action.DOOR_RIGHT_OPEN : Action.DOOR_RIGHT_CLOSE));
    }

    public static VehicleDoor doorSide(VehicleDoor side) {
        return side.inFrame(snapshot.front().sign());
    }

    public static void render(RenderGuiEvent.Post event) {
        if (!consoleVisible()) return;
        TrainDrivingOverlay.render(event.getGuiGraphics(), snapshot,
                event.getPartialTick().getGameTimeDeltaPartialTick(false),
                usingCursor() ? TrainCursorClient.mouseX() : -1, usingCursor() ? TrainCursorClient.mouseY() : -1);
    }

    public static void guiLayer(RenderGuiLayerEvent.Pre event) {
        if (!consoleVisible()) return;
        var mc = Minecraft.getInstance();
        int clearance = TrainDrivingOverlay.bottomClearance();
        mc.gui.leftHeight = Math.max(mc.gui.leftHeight, clearance);
        mc.gui.rightHeight = Math.max(mc.gui.rightHeight, clearance);
        var name = event.getName();
        if (name.equals(VanillaGuiLayers.HOTBAR) || name.equals(VanillaGuiLayers.EXPERIENCE_BAR)
                || name.equals(VanillaGuiLayers.EXPERIENCE_LEVEL) || name.equals(VanillaGuiLayers.JUMP_METER)
                || name.equals(VanillaGuiLayers.SELECTED_ITEM_NAME)) event.setCanceled(true);
    }

    public static void chatOverlay(CustomizeGuiOverlayEvent.Chat event) {
        if (consoleVisible()) event.setPosY(Math.min(event.getPosY(),
                Minecraft.getInstance().getWindow().getGuiScaledHeight() - TrainDrivingOverlay.bottomClearance()));
    }

    public static Component direction(TrainControlSyncPayload state) {
        return Component.translatable(PREFIX + "direction." + state.reverser().name().toLowerCase(Locale.ROOT));
    }

    public static Component condition(TrainControlSyncPayload state) {
        if (state.stopReason() == StopReason.WAITING_FOR_CHUNKS) {
            return Component.translatable(PREFIX + "state.waiting_for_chunks");
        }
        boolean releasing = state.powerNotch() > 0 && state.brakeForce() > 0 && state.reverser() != Reverser.NEUTRAL;
        return Component.translatable(PREFIX + (state.emergency() ? "state.emergency"
                : state.brakeNotch() > 0 ? "state.brake_applied" : releasing ? "state.brake_releasing"
                : state.speed() != 0 ? "state.running"
                : state.stopReason() == StopReason.END_OF_ROUTE ? "state.end_of_route" : "state.stopped"));
    }

    public static void clear() {
        snapshot = null;
        sequence = 0;
        silence = heartbeat = 0;
        pendingLightVehicle = null;
        pendingLightMask = -1;
        pendingLightTicks = 0;
        TrainDrivingOverlay.clear();
        TrainMonitorOverlay.clear();
        TrainCursorClient.update();
    }

    public static void unload(LevelEvent.Unload event) { if (event.getLevel().isClientSide()) clear(); }
    public static void logout(ClientPlayerNetworkEvent.LoggingOut event) { clear(); }
    public static void clonePlayer(ClientPlayerNetworkEvent.Clone event) { clear(); }
}
