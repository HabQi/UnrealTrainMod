/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.platform.InputConstants;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.blueprint.BlueprintClient;
import com.unrealtrainmod.client.gui.screen.RailModelScreen;
import com.unrealtrainmod.item.BlueprintItem;
import com.unrealtrainmod.item.BlueprintPlacerItem;
import com.unrealtrainmod.item.QuickTrackBuilderItem;
import com.unrealtrainmod.item.RailPlacerItem;
import com.unrealtrainmod.network.TrackSyncEvent;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload.Action;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload.HandleEdit;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.construction.QuickTrackGeometry;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Controls;
import com.unrealtrainmod.track.construction.QuickTrackGeometry.Side;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.client.settings.KeyModifier;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

public final class ClientQuickTrackConstruction {
    public static final ClientQuickTrackConstruction INSTANCE = new ClientQuickTrackConstruction();
    private static final String KEY_CATEGORY = "key.categories.unrealtrainmod.quick_track";
    private static final KeyMapping CONFIRM = new KeyMapping(QuickTrackBuilderItem.CONFIRM_KEY,
            KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_ENTER, KEY_CATEGORY);
    private static final KeyMapping MODEL = new KeyMapping(QuickTrackBuilderItem.MODEL_KEY,
            KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M, KEY_CATEGORY);
    private static final KeyMapping DELETE = new KeyMapping(QuickTrackBuilderItem.DELETE_KEY,
            KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_DELETE, KEY_CATEGORY);
    private static final KeyMapping UNDO = new KeyMapping(QuickTrackBuilderItem.UNDO_KEY,
            KeyConflictContext.IN_GAME, KeyModifier.CONTROL, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_Z, KEY_CATEGORY);

    private ClientLevel world;
    private QuickTrackDraftPayload draft;
    private Feedback queuedFeedback;
    private ItemContainerContents blueprintContents;
    private Integer blueprintHash;
    private QuickTrackConstructionRenderer.Preview preview = QuickTrackConstructionRenderer.Preview.EMPTY;
    private HandleDrag drag;
    private boolean useHeld;

    private ClientQuickTrackConstruction() {}

    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(CONFIRM);
        event.register(MODEL);
        event.register(DELETE);
        event.register(UNDO);
    }

    public void onUse(InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isUseItem() || event.getHand() != InteractionHand.MAIN_HAND) return;
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        if (player == null || !player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())) return;
        event.setCanceled(true);
        event.setSwingHand(false);
        boolean current = hasCurrentDraft(minecraft.level, player);
        if (!current) drag = null;
        if (useHeld || drag != null) return;
        useHeld = event.getKeyMapping().isDown();
        if (Screen.hasControlDown()) {
            if (draft != null && !current) showPending(player);
            else if (draft == null || draft.anchors().isEmpty()) show(Feedback.QUICK_SELECT_ANCHOR);
            else sendEdit(Action.AIM, player.getXRot(), player.getYRot());
        } else {
            var gameMode = minecraft.gameMode;
            if (gameMode == null) return;
            var result = gameMode.useItem(player, InteractionHand.MAIN_HAND);
            event.setSwingHand(result.shouldSwing());
        }
    }

    public void onHandleMouse(InputEvent.MouseButton.Pre event) {
        if (event.getButton() != GLFW.GLFW_MOUSE_BUTTON_LEFT) return;
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        boolean shifted = (event.getModifiers() & GLFW.GLFW_MOD_SHIFT) != 0;
        if (event.getAction() == GLFW.GLFW_RELEASE && drag != null && !drag.submitted) {
            event.setCanceled(true);
            if (shifted || player == null || !canDrag(minecraft, player)) drag = null;
            else finishDrag(player);
            return;
        }
        if (event.getAction() != GLFW.GLFW_PRESS || shifted || player == null || !canDrag(minecraft, player)
                || draft.selected() == null) return;
        if (drag != null || beginDrag(player)) event.setCanceled(true);
    }

    private boolean canDrag(Minecraft minecraft, LocalPlayer player) {
        return isActive(minecraft.level, player) && minecraft.screen == null && minecraft.getOverlay() == null
                && minecraft.isWindowActive() && minecraft.mouseHandler.isMouseGrabbed()
                && !player.isSpectator() && player.hasPermissions(2);
    }

    private boolean beginDrag(LocalPlayer player) {
        for (int i = 0; i < draft.anchors().size(); i++) {
            var anchor = draft.anchors().get(i);
            if (!anchor.id().equals(draft.selected())) continue;
            var controls = anchor.controls();
            if (controls == null) return false;
            var position = anchor.endpoint().position();
            var cursor = planeHit(player, position.y());
            if (cursor == null) return false;
            var eye = player.getEyePosition();
            var end = eye.add(player.getLookAngle().normalize().scale(QuickTrackGeometry.HANDLE_REACH));
            var obstruction = world.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            double nearest = eye.distanceToSqr(obstruction.getType() == HitResult.Type.MISS ? end : obstruction.getLocation());
            Side side = null;
            TrackVector point = null;
            for (var candidate : QuickTrackConstructionRenderer.HANDLE_SIDES) {
                if (controls.length(candidate) == 0) continue;
                var handle = controls.displayPoint(position, candidate);
                var hit = QuickTrackConstructionRenderer.handleBox(handle).clip(eye, end);
                if (hit.isEmpty()) continue;
                double distance = eye.distanceToSqr(hit.get());
                if (distance <= nearest) {
                    nearest = distance;
                    side = candidate;
                    point = handle;
                }
            }
            if (point == null) return false;
            drag = new HandleDrag(i, side, position, controls, new Vec3(point.x() - cursor.x, 0, point.z() - cursor.z), preview);
            return true;
        }
        return false;
    }

    private void updateDrag(LocalPlayer player) {
        var position = drag.position;
        var cursor = planeHit(player, position.y());
        if (cursor == null) return;
        double x = (cursor.x + drag.offset.x - position.x()) * drag.side.sign();
        double z = (cursor.z + drag.offset.z - position.z()) * drag.side.sign();
        double angle = drag.controls.yaw(), length = Math.hypot(x, z);
        if (drag.controls.locked()) {
            var direction = drag.controls.direction();
            length = x * direction.x() + z * direction.z();
        } else if (length > 1e-6) {
            angle = TrackVerticalCurveParameters.yaw(new TrackVector(x, 0, z));
        }
        length = Math.clamp(length, TrackCurveParameters.MIN_LENGTH, TrackCurveParameters.MAX_LENGTH);
        if (Math.abs(length - drag.controls.length(drag.side)) < .001
                && Math.abs(Mth.wrapDegrees(angle - drag.controls.yaw())) < .05) return;
        var curve = new TrackCurveParameters(angle, length);
        var next = drag.controls.edit(drag.side, curve.angle(), curve.length());
        var endpoint = next.displayPoint(position, drag.side);
        if (player.getEyePosition().distanceToSqr(endpoint.x(), endpoint.y(), endpoint.z())
                > QuickTrackGeometry.HANDLE_REACH * QuickTrackGeometry.HANDLE_REACH) return;
        var edited = new ArrayList<>(draft.anchors().stream().map(QuickTrackDraftPayload.Anchor::controls).toList());
        edited.set(drag.index, next);
        drag.preview = QuickTrackConstructionRenderer.prepareDrag(draft, preview, edited);
        drag.controls = edited.get(drag.index);
    }

    private void finishDrag(LocalPlayer player) {
        updateDrag(player);
        if (drag.controls.equals(draft.anchors().get(drag.index).controls())) {
            drag = null;
            return;
        }
        var edit = new HandleEdit(drag.side, drag.controls.yaw(), drag.controls.length(drag.side));
        drag.submitted = true;
        PacketDistributor.sendToServer(new EditQuickTrackPayload(draft.dimension(), draft.revision(), Action.HANDLE,
                draft.selected(), 0, 0, edit));
    }

    private static Vec3 planeHit(LocalPlayer player, double y) {
        var eye = player.getEyePosition();
        var direction = player.getLookAngle().normalize();
        if (Math.abs(direction.y) < 1e-6) return null;
        double distance = (y - eye.y) / direction.y;
        return distance > 0 && distance <= QuickTrackGeometry.HANDLE_REACH ? eye.add(direction.scale(distance)) : null;
    }

    public void onMouseRelease(InputEvent.MouseButton.Post event) {
        if (event.getAction() == GLFW.GLFW_RELEASE && Minecraft.getInstance().options.keyUse.matchesMouse(event.getButton())) {
            useHeld = false;
        }
    }

    public void onKeyRelease(InputEvent.Key event) {
        if (event.getAction() == GLFW.GLFW_RELEASE
                && Minecraft.getInstance().options.keyUse.matches(event.getKey(), event.getScanCode())) useHeld = false;
    }

    public void onTick(ClientTickEvent.Post event) {
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        var level = minecraft.level;
        if (!minecraft.options.keyUse.isDown()) useHeld = false;
        if (level != world || player == null || !player.isAlive()) clear();
        if (player != null && queuedFeedback != null && hasCurrentDraft(level, player)
                && (queuedFeedback != Feedback.QUICK_READY || BlueprintClient.quickReady(draft))) {
            showFeedback(player, draft, queuedFeedback);
            queuedFeedback = null;
        }
        boolean model = consume(MODEL), confirm = consume(CONFIRM), delete = consume(DELETE), undo = consume(UNDO);
        if (drag != null) {
            if (player == null || !canDrag(minecraft, player)) drag = null;
            else {
                if (!drag.submitted) updateDrag(player);
                return;
            }
        }
        if (level == null || minecraft.screen != null || player == null || !player.isAlive()
                || player.isSpectator() || !player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())) return;
        if (draft != null && !hasCurrentDraft(level, player)) {
            if (model || undo || delete || confirm) showPending(player);
            return;
        }
        if (model && player.hasPermissions(2)) {
            var stack = player.getMainHandItem();
            var loaded = BlueprintPlacerItem.blueprint(stack);
            if (loaded.isEmpty()) {
                minecraft.setScreen(new RailModelScreen(player.getInventory().selected, stack, level.dimension()));
            } else {
                BlueprintClient.openQuickOptions(stack, loaded, draft == null ? null : draft.blueprint());
            }
        } else if (undo) {
            if (draft == null) show(Feedback.QUICK_UNDO_EMPTY);
            else sendEdit(Action.UNDO, 0, 0);
        } else if (delete) {
            if (draft == null || draft.selected() == null) show(Feedback.QUICK_SELECT_ANCHOR);
            else sendEdit(Action.DELETE, 0, 0);
        } else if (confirm) {
            if (draft == null || draft.anchors().size() < 2) {
                show(Feedback.QUICK_NEED_ANCHORS);
                return;
            }
            switch (draft.status()) {
                case QUICK_READY -> {
                    if (BlueprintClient.quickReady(draft)) {
                        PacketDistributor.sendToServer(new ConfirmQuickTrackPayload(draft.dimension(), draft.revision()));
                    } else {
                        showPending(player);
                        sendEdit(Action.REFRESH, 0, 0);
                    }
                }
                case QUICK_SPAN_FAILED, QUICK_BLUEPRINT_FAILED, QUICK_STALE_DRAFT -> sendEdit(Action.REFRESH, 0, 0);
                default -> showFeedback(player, draft, draft.status());
            }
        }
    }

    private static boolean consume(KeyMapping key) {
        boolean pressed = false;
        while (key.consumeClick()) pressed = true;
        return pressed;
    }

    private void sendEdit(Action action, float pitch, float yaw) {
        PacketDistributor.sendToServer(new EditQuickTrackPayload(draft.dimension(), draft.revision(),
                action, draft.selected(), pitch, yaw, null));
    }

    public void onSync(TrackSyncEvent event) {
        if (!(event.payload() instanceof QuickTrackDraftPayload payload)) return;
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        var level = minecraft.level;
        if (level == null || player == null || !player.isAlive()
                || !level.dimension().location().equals(payload.dimension())) return;
        if (payload.revision().equals(QuickTrackDraftPayload.EMPTY_REVISION)) {
            clear();
            if (payload.feedback() != Feedback.CLEARED) showFeedback(player, payload, payload.feedback());
        } else {
            if (drag != null && (drag.submitted || !draft.revision().equals(payload.revision())
                    || !Objects.equals(draft.selected(), payload.selected()))) drag = null;
            if (draft == null || world != level || !draft.revision().equals(payload.revision())) {
                preview = QuickTrackConstructionRenderer.prepare(payload);
            }
            world = level;
            draft = payload;
            BlueprintClient.quickDraft(payload);
            queuedFeedback = payload.feedback();
        }
    }

    private static void showFeedback(LocalPlayer player, QuickTrackDraftPayload payload, Feedback feedback) {
        if (feedback == Feedback.QUICK_BLUEPRINT_FAILED && payload.blueprint() != null) {
            player.displayClientMessage(BlueprintClient.feedback(payload.blueprint().issue()).withStyle(ChatFormatting.RED), true);
            return;
        }
        if (feedback == Feedback.QUICK_SPAN_FAILED) {
            for (int i = 0; i < payload.spans().size(); i++) {
                var status = payload.spans().get(i).status();
                if (status != Feedback.READY) {
                    player.displayClientMessage(Component.translatable(feedback.translationKey(), i + 1,
                            Component.translatable(status.translationKey())).withStyle(ChatFormatting.RED), true);
                    return;
                }
            }
        }
        var message = feedback == Feedback.QUICK_SELECT_MODEL
                ? Component.translatable(feedback.translationKey(), Component.keybind(QuickTrackBuilderItem.MODEL_KEY))
                : Component.translatable(feedback.translationKey());
        if (feedback == Feedback.QUICK_READY || feedback == Feedback.QUICK_ADDED || feedback == Feedback.QUICK_SELECTED) {
            message.append(Component.translatable("item.unrealtrainmod.quick_track_builder.summary",
                    payload.anchors().size(), String.format(Locale.ROOT, "%.1f", payload.length())));
        }
        boolean success = feedback == Feedback.QUICK_ADDED || feedback == Feedback.QUICK_READY
                || feedback == Feedback.QUICK_SELECTED || feedback == Feedback.CANCELLED || feedback == Feedback.QUICK_CREATED;
        player.displayClientMessage(message.withStyle(success ? ChatFormatting.GREEN : ChatFormatting.RED), true);
    }

    private static void show(Feedback feedback) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.translatable(feedback.translationKey())
                .withStyle(ChatFormatting.RED), true);
    }

    private static void showPending(LocalPlayer player) {
        player.displayClientMessage(Component.translatable("item.unrealtrainmod.quick_track_builder.preview_pending")
                .withStyle(ChatFormatting.YELLOW), true);
    }

    boolean isActive() {
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        return player != null && isActive(minecraft.level, player);
    }

    private boolean isActive(ClientLevel level, LocalPlayer player) {
        return hasCurrentDraft(level, player) && !draft.anchors().isEmpty();
    }

    private boolean hasCurrentDraft(ClientLevel level, LocalPlayer player) {
        if (world != level || draft == null || !player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) return false;
        var held = player.getMainHandItem();
        var tool = draft.tool();
        if (!held.is(UnrealTrainMod.QUICK_TRACK_BUILDER.get()) || player.getInventory().selected != tool.slot()) return false;
        var contents = held.get(DataComponents.CONTAINER);
        if (blueprintContents != contents) {
            blueprintContents = contents;
            var loaded = BlueprintPlacerItem.blueprint(held);
            blueprintHash = loaded.isEmpty() ? null : BlueprintItem.definition(loaded).save().hashCode();
        }
        return Objects.equals(tool.blueprintHash(), blueprintHash)
                && (blueprintHash != null || Objects.equals(tool.model(), RailPlacerItem.selectedModel(held)));
    }

    public boolean showsBlueprint(UUID revision) {
        return isActive() && drag == null && draft.blueprint() != null && draft.revision().equals(revision);
    }

    QuickTrackDraftPayload draft() { return draft; }
    QuickTrackConstructionRenderer.Preview preview() { return drag == null ? preview : drag.preview; }
    Controls draggingControls() { return drag == null ? null : drag.controls; }
    Side draggedSide() { return drag == null ? null : drag.side; }

    public void onLevelUnload(LevelEvent.Unload event) { if (event.getLevel() == world) clear(); }
    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) { clear(); }
    public void onClone(ClientPlayerNetworkEvent.Clone event) { clear(); }

    public void clear() {
        if (draft != null && draft.blueprint() != null) BlueprintClient.quickDraft(null);
        world = null;
        draft = null;
        queuedFeedback = null;
        blueprintContents = null;
        blueprintHash = null;
        preview = QuickTrackConstructionRenderer.Preview.EMPTY;
        drag = null;
    }

    private static final class HandleDrag {
        final int index;
        final Side side;
        final TrackVector position;
        final Vec3 offset;
        Controls controls;
        QuickTrackConstructionRenderer.Preview preview;
        boolean submitted;

        HandleDrag(int index, Side side, TrackVector position, Controls controls, Vec3 offset,
                   QuickTrackConstructionRenderer.Preview preview) {
            this.index = index;
            this.side = side;
            this.position = position;
            this.controls = controls;
            this.offset = offset;
            this.preview = preview;
        }
    }
}
