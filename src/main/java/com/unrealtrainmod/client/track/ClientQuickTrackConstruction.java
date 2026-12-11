/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.platform.InputConstants;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.screen.RailModelScreen;
import com.unrealtrainmod.item.QuickTrackBuilderItem;
import com.unrealtrainmod.network.TrackSyncEvent;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload.Action;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import java.util.List;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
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
    private List<QuickTrackConstructionRenderer.PreviewSpan> preview = List.of();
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
        if (useHeld) return;
        useHeld = event.getKeyMapping().isDown();
        if (Screen.hasControlDown()) {
            if (draft == null || draft.anchors().isEmpty()) show(Feedback.QUICK_SELECT_ANCHOR);
            else sendEdit(Action.AIM, player.getXRot(), player.getYRot());
        } else {
            var result = minecraft.gameMode.useItem(player, InteractionHand.MAIN_HAND);
            event.setSwingHand(result.shouldSwing());
        }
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
        if (!minecraft.options.keyUse.isDown()) useHeld = false;
        if (minecraft.level != world || player == null || !player.isAlive()) clear();
        boolean model = consume(MODEL), confirm = consume(CONFIRM), delete = consume(DELETE), undo = consume(UNDO);
        if (minecraft.level == null || minecraft.screen != null || player == null || !player.isAlive()
                || player.isSpectator() || !player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())) return;
        if (model && player.hasPermissions(2)) {
            minecraft.setScreen(new RailModelScreen(player.getInventory().selected, player.getMainHandItem(),
                    minecraft.level.dimension()));
        } else if (undo) {
            if (draft == null) show(Feedback.QUICK_UNDO_EMPTY);
            else sendEdit(Action.UNDO, 0, 0);
        } else if (delete) {
            if (draft == null || draft.selected() == null) show(Feedback.QUICK_SELECT_ANCHOR);
            else sendEdit(Action.DELETE, 0, 0);
        } else if (confirm) {
            if (draft == null || draft.anchors().size() < 2) show(Feedback.QUICK_NEED_ANCHORS);
            else PacketDistributor.sendToServer(new ConfirmQuickTrackPayload(draft.dimension(), draft.revision()));
        }
    }

    private static boolean consume(KeyMapping key) {
        boolean pressed = false;
        while (key.consumeClick()) pressed = true;
        return pressed;
    }

    private void sendEdit(Action action, float pitch, float yaw) {
        PacketDistributor.sendToServer(new EditQuickTrackPayload(draft.dimension(), draft.revision(),
                action, draft.selected(), pitch, yaw));
    }

    public void onSync(TrackSyncEvent event) {
        if (!(event.payload() instanceof QuickTrackDraftPayload payload)) return;
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        if (minecraft.level == null || player == null || !player.isAlive()
                || !minecraft.level.dimension().location().equals(payload.dimension())) return;
        if (payload.revision().equals(QuickTrackDraftPayload.EMPTY_REVISION)) {
            clear();
        } else {
            if (draft == null || world != minecraft.level || !draft.revision().equals(payload.revision())) {
                preview = QuickTrackConstructionRenderer.prepare(payload);
            }
            world = minecraft.level;
            draft = payload;
        }
        if (payload.feedback() == Feedback.CLEARED) return;
        var feedback = payload.feedback();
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

    boolean isActive() {
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        return world == minecraft.level && draft != null && !draft.anchors().isEmpty() && player != null && player.isAlive()
                && player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get());
    }

    QuickTrackDraftPayload draft() { return draft; }
    List<QuickTrackConstructionRenderer.PreviewSpan> preview() { return preview; }

    public void onLevelUnload(LevelEvent.Unload event) { if (event.getLevel() == world) clear(); }
    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) { clear(); }
    public void onClone(ClientPlayerNetworkEvent.Clone event) { clear(); }

    public void clear() {
        world = null;
        draft = null;
        preview = List.of();
    }
}
