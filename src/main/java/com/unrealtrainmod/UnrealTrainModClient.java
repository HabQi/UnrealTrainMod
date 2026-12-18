/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 * Original NeoForge MDK template material: see TEMPLATE_LICENSE.txt.
 */
package com.unrealtrainmod;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.IrSmokeSprites;
import com.unrealtrainmod.client.TrainDrivingClient;
import com.unrealtrainmod.client.TrainPassengerPoseClient;
import com.unrealtrainmod.client.TrainWalkingClient;
import com.unrealtrainmod.client.TrainPoseClient;
import com.unrealtrainmod.client.VehicleSmoke;
import com.unrealtrainmod.client.ClientButtonTextureManager;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.VehicleInteriorBrightness;
import com.unrealtrainmod.client.ClientThumbnailManager;
import com.unrealtrainmod.client.PlacedModelRenderer;
import com.unrealtrainmod.client.TrainEntityRenderer;
import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.item.CachedItemRenderer;
import com.unrealtrainmod.client.item.CachedObjLoader;
import com.unrealtrainmod.client.sound.VehicleSoundManager;
import com.unrealtrainmod.client.gui.ActivationWarningOverlay;
import com.unrealtrainmod.client.gui.TrainDebugOverlay;
import com.unrealtrainmod.client.gui.screen.ModConfigScreen;
import com.unrealtrainmod.client.network.ClientPayloadHandlers;
import com.unrealtrainmod.client.map.TrainMapClient;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import com.unrealtrainmod.client.renderer.instancing.InstancedModelShader;
import com.unrealtrainmod.client.track.ClientTrackCache;
import com.unrealtrainmod.client.track.ClientRailModelManager;
import com.unrealtrainmod.client.track.ClientTrackConstruction;
import com.unrealtrainmod.client.track.ClientQuickTrackConstruction;
import com.unrealtrainmod.client.track.TrackConstructionRenderer;
import com.unrealtrainmod.client.track.ClientTurnoutConstruction;
import com.unrealtrainmod.client.track.WrenchHandles;
import com.unrealtrainmod.client.track.TurnoutConstructionRenderer;
import com.unrealtrainmod.client.track.TrackWorldRenderer;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.resource.PackageRegistration;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.client.event.RegisterSpriteSourceTypesEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;

import java.lang.management.ManagementFactory;

// This class will not load on dedicated servers. Accessing client side code from here is safe.
@Mod(value = UnrealTrainMod.MODID, dist = Dist.CLIENT)
@EventBusSubscriber(modid = UnrealTrainMod.MODID, value = Dist.CLIENT)
public class UnrealTrainModClient {
    private static boolean packageWarningShown;

    @SubscribeEvent
    static void registerSpriteSources(RegisterSpriteSourceTypesEvent event) {
        event.register(ClientModelManager.id("ir_smoke"), IrSmokeSprites.TYPE);
    }

    @SubscribeEvent
    static void registerItemGeometry(ModelEvent.RegisterGeometryLoaders event) {
        event.register(ClientModelManager.id("cached_obj"), new CachedObjLoader());
    }

    @SubscribeEvent
    static void registerConstructionModels(ModelEvent.RegisterAdditional event) {
        com.unrealtrainmod.client.track.TotalStationRenderer.registerModels(event);
    }

    @SubscribeEvent
    static void registerItemExtensions(RegisterClientExtensionsEvent event) {
        event.registerItem(new IClientItemExtensions() {
            @Override
            public net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer getCustomRenderer() {
                return CachedItemRenderer.get();
            }
        }, UnrealTrainMod.TRACK_WRENCH, UnrealTrainMod.HACKSAW, UnrealTrainMod.CROWBAR,
                UnrealTrainMod.VEHICLE_MOVER, UnrealTrainMod.KEY, UnrealTrainMod.BLUEPRINT_PLACER,
                UnrealTrainMod.QUICK_TRACK_BUILDER);
    }

    @SubscribeEvent
    static void onItemModelsBaked(ModelEvent.BakingCompleted event) {
        CachedItemRenderer.invalidate();
        com.unrealtrainmod.client.track.TotalStationRenderer.onModelsBaked(event);
    }

    @SubscribeEvent
    static void registerDrivingKeys(RegisterKeyMappingsEvent event) { TrainDrivingClient.registerKeys(event); }

    @SubscribeEvent
    static void registerPassengerKeys(RegisterKeyMappingsEvent event) { TrainPassengerPoseClient.registerKeys(event); }

    @SubscribeEvent
    static void registerTrackKeys(RegisterKeyMappingsEvent event) { ClientQuickTrackConstruction.registerKeys(event); }

    @SubscribeEvent
    static void registerShaders(RegisterShadersEvent event) {
        StaticModelShader.register(event);
        InstancedModelShader.register(event);
        com.unrealtrainmod.client.track.TrackMorphShader.register(event);
        com.unrealtrainmod.client.track.RailInstanceShader.register(event);
    }

    @SubscribeEvent
    static void registerRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerEntityRenderer(UnrealTrainMod.CONNECTOR.get(), com.unrealtrainmod.client.wiring.ConnectorRenderer::new);
        event.registerEntityRenderer(UnrealTrainMod.PLACED_MODEL.get(), PlacedModelRenderer::new);
        event.registerEntityRenderer(UnrealTrainMod.TRAIN.get(), TrainEntityRenderer::new);
    }

    @SubscribeEvent
    static void loadClientConfig(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == ClientConfig.SPEC) ClientConfig.migrateQualityDefaults();
    }

    @SubscribeEvent
    static void registerReloadListeners(RegisterClientReloadListenersEvent event) {
        com.unrealtrainmod.client.GpuMemory.detect();
        com.unrealtrainmod.client.compat.iris.IrisPbrBridge.initialize();
        event.registerReloadListener(ClientModelManager.INSTANCE);
        event.registerReloadListener(ClientRailModelManager.INSTANCE);
        event.registerReloadListener(ClientButtonTextureManager.INSTANCE);
        event.registerReloadListener(com.unrealtrainmod.client.wiring.WiringModelManager.INSTANCE);
        event.registerReloadListener(ClientThumbnailManager.INSTANCE);
        event.registerReloadListener(ClientTrackCache.INSTANCE);
        event.registerReloadListener(ClientTurnoutConstruction.INSTANCE);
        event.registerReloadListener(VehicleSoundManager.INSTANCE);
    }

    public UnrealTrainModClient(ModContainer container) {
        com.unrealtrainmod.client.wiring.WiringClient.register(NeoForge.EVENT_BUS);
        com.unrealtrainmod.client.blueprint.BlueprintClient.register(NeoForge.EVENT_BUS);
        container.registerConfig(ModConfig.Type.CLIENT, ClientConfig.SPEC);
        VehicleInteriorBrightness.load();
        // Expose the client configuration in the Mods screen.
        container.registerExtensionPoint(IConfigScreenFactory.class, ModConfigScreen::new);
        NeoForge.EVENT_BUS.addListener(UnrealTrainModClient::onGameShuttingDown);
        NeoForge.EVENT_BUS.addListener(UnrealTrainModClient::onLogin);
        NeoForge.EVENT_BUS.addListener(UnrealTrainModClient::showPackageWarning);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.track.NativeScissorsExport::register);
        NeoForge.EVENT_BUS.addListener(ActivationWarningOverlay::render);
        NeoForge.EVENT_BUS.addListener(TrainDebugOverlay::render);
        NeoForge.EVENT_BUS.addListener(TrainDebugOverlay::onSync);
        NeoForge.EVENT_BUS.addListener(TrainDebugOverlay::onUnload);
        NeoForge.EVENT_BUS.addListener(TrainDebugOverlay::onLogout);
        NeoForge.EVENT_BUS.addListener(TrainDebugOverlay::onClone);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::onSync);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::tick);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::keyPressed);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::openingScreen);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::mousePressed);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::mouseScrolled);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::render);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::guiLayer);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::chatOverlay);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::unload);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::logout);
        NeoForge.EVENT_BUS.addListener(TrainDrivingClient::clonePlayer);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::tick);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::openingScreen);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::render);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::unload);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::logout);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.TrainCursorClient::clonePlayer);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.IrControlInteraction::onSync);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::onState);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::movement);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::tick);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::unload);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::logout);
        NeoForge.EVENT_BUS.addListener(TrainWalkingClient::clonePlayer);
        NeoForge.EVENT_BUS.addListener(TrainPassengerPoseClient::tick);
        NeoForge.EVENT_BUS.addListener(TrainPassengerPoseClient::unload);
        NeoForge.EVENT_BUS.addListener(TrainPassengerPoseClient::logout);
        NeoForge.EVENT_BUS.addListener(TrainPassengerPoseClient::clonePlayer);
        NeoForge.EVENT_BUS.addListener(TrainPassengerPoseClient::render);
        NeoForge.EVENT_BUS.addListener(TrainPoseClient::tick);
        NeoForge.EVENT_BUS.addListener(VehicleSmoke::tick);
        NeoForge.EVENT_BUS.addListener(TrainPoseClient::onFramePre);
        NeoForge.EVENT_BUS.addListener(TrainPoseClient::unload);
        NeoForge.EVENT_BUS.addListener(TrainPoseClient::logout);
        NeoForge.EVENT_BUS.addListener(VehicleSoundManager.INSTANCE::onTick);
        NeoForge.EVENT_BUS.addListener(VehicleSoundManager.INSTANCE::onUnload);
        NeoForge.EVENT_BUS.addListener(VehicleSoundManager.INSTANCE::onLogout);
        NeoForge.EVENT_BUS.addListener(TrainMapClient::onSync);
        NeoForge.EVENT_BUS.addListener(TrainMapClient::onUnload);
        NeoForge.EVENT_BUS.addListener(TrainMapClient::onLogout);
        NeoForge.EVENT_BUS.addListener(TrainMapClient::onClone);
        NeoForge.EVENT_BUS.addListener(ClientPayloadHandlers::pickEntityItem);
        NeoForge.EVENT_BUS.addListener(ClientPayloadHandlers::openModelSelector);
        NeoForge.EVENT_BUS.addListener(ClientPayloadHandlers::openTrainModelChange);
        NeoForge.EVENT_BUS.addListener(ClientPayloadHandlers::modelSelectionResult);
        NeoForge.EVENT_BUS.addListener(ClientPayloadHandlers::trackSelectionResult);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.compat.iris.IrisCompat::onFramePre);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.compat.iris.IrisCompat::onFramePost);
        NeoForge.EVENT_BUS.addListener(TrainModelRenderer::onFramePre);
        NeoForge.EVENT_BUS.addListener(TrainModelRenderer::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(TrainModelRenderer::onLogout);
        NeoForge.EVENT_BUS.addListener(VehicleScriptManager::onFramePre);
        NeoForge.EVENT_BUS.addListener(VehicleScriptManager::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(VehicleScriptManager::onLogout);
        NeoForge.EVENT_BUS.addListener(ClientThumbnailManager.INSTANCE::onFramePre);
        NeoForge.EVENT_BUS.addListener(ClientThumbnailManager.INSTANCE::onFramePost);
        NeoForge.EVENT_BUS.addListener(CachedItemRenderer::onFramePost);
        NeoForge.EVENT_BUS.addListener(TrainModelRenderer::onRenderStage);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.IrControlInteraction::pick);
        NeoForge.EVENT_BUS.addListener(ClientTrackCache.INSTANCE::onSync);
        NeoForge.EVENT_BUS.addListener(ClientTrackCache.INSTANCE::onLevelLoad);
        NeoForge.EVENT_BUS.addListener(ClientTrackCache.INSTANCE::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(ClientTrackCache.INSTANCE::onLogout);
        NeoForge.EVENT_BUS.addListener(ClientTrackCache.INSTANCE::onTick);
        NeoForge.EVENT_BUS.addListener(TrackWorldRenderer::render);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onSync);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onCancelInput);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onTick);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onClone);
        NeoForge.EVENT_BUS.addListener(ClientTrackConstruction.INSTANCE::onLogout);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onSync);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onUse);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onHandleMouse);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onMouseRelease);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onKeyRelease);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onTick);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onClone);
        NeoForge.EVENT_BUS.addListener(ClientQuickTrackConstruction.INSTANCE::onLogout);
        NeoForge.EVENT_BUS.addListener(TrackConstructionRenderer::render);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.track.TotalStationRenderer::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(com.unrealtrainmod.client.track.TotalStationRenderer::onFramePost);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::onSync);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::confirmPlacement);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::onTick);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::onUnload);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::onLogout);
        NeoForge.EVENT_BUS.addListener(ClientTurnoutConstruction.INSTANCE::onClone);
        NeoForge.EVENT_BUS.addListener(WrenchHandles::onMouse);
        NeoForge.EVENT_BUS.addListener(WrenchHandles::onTick);
        NeoForge.EVENT_BUS.addListener(TurnoutConstructionRenderer::render);
    }

    private static void showPackageWarning(ClientTickEvent.Post event) {
        if (packageWarningShown) return;
        var id = PackageRegistration.rejectedId();
        if (id == null) return;
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        player.displayClientMessage(Component.translatable("chat.unrealtrainmod.unsupported_package", id.toString())
                .withStyle(ChatFormatting.RED), false);
        packageWarningShown = true;
    }

    private static void onLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        boolean usingG1 = false;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = collector.getName();
            if (name.startsWith("ZGC")) return;
            if (name.startsWith("G1 ")) usingG1 = true;
        }
        String key = usingG1 ? "chat.unrealtrainmod.gc.g1" : "chat.unrealtrainmod.gc.other";
        event.getPlayer().displayClientMessage(Component.translatable(key).withStyle(ChatFormatting.YELLOW), false);
    }

    private static void onGameShuttingDown(GameShuttingDownEvent event) {
        com.unrealtrainmod.client.FrameRenderStats.reset();
        com.unrealtrainmod.client.RenderDiagnostics.stop();
        com.unrealtrainmod.client.wiring.WiringClient.clear();
        com.unrealtrainmod.client.wiring.WiringModelManager.INSTANCE.close();
        VehicleSoundManager.INSTANCE.clear();
        TrainDrivingClient.clear();
        TrainWalkingClient.clear();
        TrainPoseClient.clear();
        VehicleScriptManager.clear();
        ClientThumbnailManager.INSTANCE.close();
        CachedItemRenderer.invalidate();
        com.unrealtrainmod.client.track.TotalStationRenderer.close();
        ClientModelManager.INSTANCE.close();
        TrainModelRenderer.closeWorld();
        ClientTrackCache.INSTANCE.close();
        ClientRailModelManager.INSTANCE.close();
        ClientButtonTextureManager.INSTANCE.close();
        ClientTrackConstruction.INSTANCE.clear();
        ClientQuickTrackConstruction.INSTANCE.clear();
        ClientTurnoutConstruction.INSTANCE.clear();
        com.unrealtrainmod.client.ModelPreparation.shutdown();
    }
}
