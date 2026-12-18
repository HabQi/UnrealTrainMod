/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network;

import com.unrealtrainmod.network.handler.ServerPayloadHandlers;
import com.unrealtrainmod.network.payload.CancelTrackConstructionPayload;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.ModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.SelectTrainModelPayload;
import com.unrealtrainmod.network.payload.ChangeTrainModelPayload;
import com.unrealtrainmod.network.payload.SelectRailModelPayload;
import com.unrealtrainmod.network.payload.RailModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.TrackChunkPayload;
import com.unrealtrainmod.network.payload.TrackChunkUnloadPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.network.payload.TrackCurveResultPayload;
import com.unrealtrainmod.network.payload.TrackSegmentRemovePayload;
import com.unrealtrainmod.network.payload.TrackAssemblyPayload;
import com.unrealtrainmod.network.payload.TrackAssemblyStatePayload;
import com.unrealtrainmod.network.payload.TrackAssemblyRemovePayload;
import com.unrealtrainmod.network.payload.TrainDebugPayload;
import com.unrealtrainmod.network.payload.TurnoutConstructionPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload;
import com.unrealtrainmod.network.payload.TrainMapSessionPayload;
import com.unrealtrainmod.network.payload.TrainMapUpdatePayload;
import com.unrealtrainmod.train.map.TrainMapService;
import com.unrealtrainmod.train.TrainDriverManager;
import com.unrealtrainmod.train.TrainPassengerManager;
import com.unrealtrainmod.network.payload.TrainControlInputPayload;
import com.unrealtrainmod.network.payload.TrainIrControlInputPayload;
import com.unrealtrainmod.network.payload.TrainIrInteractionPayload;
import com.unrealtrainmod.network.payload.TrainIrInteractionResultPayload;
import com.unrealtrainmod.train.IrControlManager;
import com.unrealtrainmod.network.payload.TrainControlSyncPayload;
import com.unrealtrainmod.network.payload.TrainWalkInputPayload;
import com.unrealtrainmod.network.payload.TrainPassengerPosePayload;
import com.unrealtrainmod.network.payload.TrainPassengerStatePayload;
import net.minecraft.network.protocol.PacketFlow;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

public final class ModPayloads {
    private ModPayloads() {}

    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("80");
        com.unrealtrainmod.wiring.WiringPayloads.register(registrar);
        com.unrealtrainmod.blueprint.BlueprintPayloads.register(registrar);
        registrar.playToServer(TrainControlInputPayload.TYPE, TrainControlInputPayload.STREAM_CODEC,
                TrainDriverManager::handleInput);
        registrar.playToServer(TrainIrControlInputPayload.TYPE, TrainIrControlInputPayload.STREAM_CODEC,
                TrainDriverManager::handleIrInput);
        registrar.playToServer(TrainIrInteractionPayload.TYPE, TrainIrInteractionPayload.STREAM_CODEC, IrControlManager::handle);
        registrar.playToClient(TrainIrInteractionResultPayload.TYPE, TrainIrInteractionResultPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(TrainWalkInputPayload.TYPE, TrainWalkInputPayload.STREAM_CODEC,
                TrainPassengerManager::handleInput);
        registrar.playToServer(TrainPassengerPosePayload.TYPE, TrainPassengerPosePayload.STREAM_CODEC,
                TrainPassengerManager::handlePose);
        registrar.playToClient(TrainControlSyncPayload.TYPE, TrainControlSyncPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrainPassengerStatePayload.TYPE, TrainPassengerStatePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playBidirectional(TrainMapSessionPayload.TYPE, TrainMapSessionPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.flow() == PacketFlow.CLIENTBOUND) NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload));
                    else TrainMapService.handleSession(payload, context);
                });
        registrar.playToClient(TrainMapUpdatePayload.TYPE, TrainMapUpdatePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrainDebugPayload.TYPE, TrainDebugPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(com.unrealtrainmod.network.payload.ConfirmTurnoutPayload.TYPE,
                com.unrealtrainmod.network.payload.ConfirmTurnoutPayload.STREAM_CODEC, (payload, context) -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer player)
                        com.unrealtrainmod.track.construction.TurnoutConstructionManager.confirm(player, payload);
                });
        registrar.playToClient(TurnoutConstructionPayload.TYPE, TurnoutConstructionPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(TurnoutSettingsPayload.TYPE, TurnoutSettingsPayload.STREAM_CODEC,
                ServerPayloadHandlers::changeTurnoutSettings);
        registrar.playToClient(TurnoutSettingsResultPayload.TYPE, TurnoutSettingsResultPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackAssemblyPayload.TYPE, TrackAssemblyPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackAssemblyStatePayload.TYPE, TrackAssemblyStatePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackAssemblyRemovePayload.TYPE, TrackAssemblyRemovePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(SetTrackCurvePayload.TYPE, SetTrackCurvePayload.STREAM_CODEC,
                ServerPayloadHandlers::setTrackCurve);
        registrar.playToServer(CancelTrackConstructionPayload.TYPE, CancelTrackConstructionPayload.STREAM_CODEC,
                ServerPayloadHandlers::cancelTrackConstruction);
        registrar.playToServer(ConfirmQuickTrackPayload.TYPE, ConfirmQuickTrackPayload.STREAM_CODEC,
                ServerPayloadHandlers::confirmQuickTrack);
        registrar.playToServer(EditQuickTrackPayload.TYPE, EditQuickTrackPayload.STREAM_CODEC,
                ServerPayloadHandlers::editQuickTrack);
        registrar.playToClient(QuickTrackDraftPayload.TYPE, QuickTrackDraftPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(OpenTrackCurvePayload.TYPE, OpenTrackCurvePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackCurveResultPayload.TYPE, TrackCurveResultPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(SelectRailModelPayload.TYPE, SelectRailModelPayload.STREAM_CODEC,
                ServerPayloadHandlers::selectRailModel);
        registrar.playToClient(RailModelSelectionResultPayload.TYPE, RailModelSelectionResultPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToServer(SelectTrainModelPayload.TYPE, SelectTrainModelPayload.STREAM_CODEC,
                ServerPayloadHandlers::selectTrainModel);
        registrar.playToServer(ChangeTrainModelPayload.TYPE, ChangeTrainModelPayload.STREAM_CODEC,
                ServerPayloadHandlers::changeTrainModel);
        registrar.playToClient(ModelSelectionResultPayload.TYPE, ModelSelectionResultPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new ModelSelectionResultEvent(payload)));
        registrar.playToClient(TrackChunkPayload.TYPE, TrackChunkPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackChunkUnloadPayload.TYPE, TrackChunkUnloadPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackSegmentRemovePayload.TYPE, TrackSegmentRemovePayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackEndpointHintsPayload.TYPE, TrackEndpointHintsPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
        registrar.playToClient(TrackConstructionPayload.TYPE, TrackConstructionPayload.STREAM_CODEC,
                (payload, context) -> NeoForge.EVENT_BUS.post(new TrackSyncEvent(payload)));
    }
}
