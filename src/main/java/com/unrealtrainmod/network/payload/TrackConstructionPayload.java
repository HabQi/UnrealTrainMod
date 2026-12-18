/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.network.payload;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.construction.TrackCurveFit;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Private, server-authoritative draft; never inserted into the synchronized track cache. */
public record TrackConstructionPayload(ResourceLocation dimension, Phase phase,
        TrackPlacementEndpoint start, TrackPlacementEndpoint end, double gauge, Feedback feedback,
        UUID revision, TrackCurveParameters startManual, TrackCurveParameters endManual,
        TrackCurveFit.Connection startContact, TrackCurveFit.Connection endContact,
        TrackVerticalCurveParameters startVertical, TrackVerticalCurveParameters endVertical,
        boolean startFlatPort, boolean endFlatPort,
        boolean startVerticalInferred, boolean endVerticalInferred, Feedback validation)
        implements CustomPacketPayload {
    public enum Phase { EMPTY, START, READY }

    public enum Feedback {
        TURNOUT_POINTS, TURNOUT_SOLVING, NON_HORIZONTAL, INVALID_NODE, VEHICLE_PRESENT,
        START, READY, CANCELLED, CLEARED, CREATED, SELECT_POINT, TOP_FACE, INVALID_POINT,
        INVALID_GEOMETRY, TOO_LONG, SAME_NODE, GAUGE_MISMATCH, STALE_START, STALE_END,
        STORAGE, NO_PERMISSION, INVALID_ITEM, SELECT_MODEL, MISSING_MODEL, LINE_NOT_READY,
        VERTICAL_HANDLES, FLAT_PORT, NO_DRAFT, AIM_NODE, STALE_EDIT, INVALID_PARAMETERS, UNLOADED_VOLUME, VOLUME_TOO_LARGE,
        MODEL_UNSUPPORTED, NATIVE_FROG, NATIVE_SPACE,
        NATIVE_DIAMOND_INTERSECTION, NATIVE_DIAMOND_ANGLE, NATIVE_DIAMOND_SPACE,
        NATIVE_SCISSORS_INTERSECTION, NATIVE_SCISSORS_ANGLE, NATIVE_SCISSORS_SPACE,
        NATIVE_CROSSOVER_INVALID,
        NATIVE_DOUBLE_SLIP_INTERSECTION, NATIVE_DOUBLE_SLIP_ANGLE, NATIVE_DOUBLE_SLIP_SPACE,
        QUICK_SELECT_POINT, QUICK_RAY_UNLOADED, QUICK_READY, QUICK_STALE_DRAFT,
        QUICK_ADDED, QUICK_SELECT_ANCHOR, QUICK_SELECTED, QUICK_UNDO_EMPTY, QUICK_ANCHOR_LIMIT,
        QUICK_SPAN_FAILED, QUICK_SPLIT_FAILED, QUICK_ROUTE_TOO_LONG, QUICK_NEED_ANCHORS, QUICK_CREATED,
        QUICK_SELECT_MODEL, QUICK_FOOTPRINT_LIMIT, QUICK_INVALID_NODE, QUICK_HANDLE_INVALID, TURNOUT_MODEL_MISMATCH,
        QUICK_BLUEPRINT_FAILED;

        public String translationKey() {
            return "item.unrealtrainmod.track_builder.feedback." + name().toLowerCase(Locale.ROOT);
        }
    }

    public static final Type<TrackConstructionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "track_construction"));
    public static final StreamCodec<RegistryFriendlyByteBuf, TrackConstructionPayload> STREAM_CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeResourceLocation(payload.dimension());
                buffer.writeEnum(payload.phase());
                writeEndpoint(buffer, payload.start());
                writeEndpoint(buffer, payload.end());
                buffer.writeDouble(payload.gauge());
                buffer.writeEnum(payload.feedback());
                buffer.writeUUID(payload.revision());
                TrackPayloadCodec.writeCurve(buffer, payload.startManual());
                TrackPayloadCodec.writeCurve(buffer, payload.endManual());
                writeContact(buffer, payload.startContact());
                writeContact(buffer, payload.endContact());
                TrackPayloadCodec.writeVertical(buffer, payload.startVertical());
                TrackPayloadCodec.writeVertical(buffer, payload.endVertical());
                buffer.writeBoolean(payload.startFlatPort());
                buffer.writeBoolean(payload.endFlatPort());
                buffer.writeBoolean(payload.startVerticalInferred());
                buffer.writeBoolean(payload.endVerticalInferred());
                buffer.writeEnum(payload.validation());
            }, buffer -> new TrackConstructionPayload(buffer.readResourceLocation(),
                    buffer.readEnum(Phase.class), readEndpoint(buffer), readEndpoint(buffer),
                    buffer.readDouble(), buffer.readEnum(Feedback.class), buffer.readUUID(),
                    TrackPayloadCodec.readCurve(buffer), TrackPayloadCodec.readCurve(buffer),
                    readContact(buffer), readContact(buffer),
                    TrackPayloadCodec.readVertical(buffer), TrackPayloadCodec.readVertical(buffer),
                    buffer.readBoolean(), buffer.readBoolean(), buffer.readBoolean(), buffer.readBoolean(), buffer.readEnum(Feedback.class)));

    public boolean startHorizontalDirected() { return startContact != null; }
    public boolean endHorizontalDirected() { return endContact != null; }
    public boolean flatPort(boolean start) { return start ? startFlatPort : endFlatPort; }
    public boolean gradeLocked(boolean start) {
        return TrackCurveFit.gradeLocked(start ? startContact : endContact, flatPort(start));
    }

    private static void writeContact(RegistryFriendlyByteBuf buffer, TrackCurveFit.Connection contact) {
        buffer.writeBoolean(contact != null);
        if (contact == null) return;
        buffer.writeDouble(contact.yaw());
        buffer.writeDouble(contact.curvature());
        buffer.writeDouble(contact.grade());
    }

    private static TrackCurveFit.Connection readContact(RegistryFriendlyByteBuf buffer) {
        return buffer.readBoolean() ? new TrackCurveFit.Connection(buffer.readDouble(), buffer.readDouble(), buffer.readDouble()) : null;
    }

    public static void writeEndpoint(RegistryFriendlyByteBuf buffer, TrackPlacementEndpoint endpoint) {
        buffer.writeBoolean(endpoint != null);
        if (endpoint == null) return;
        var point = endpoint.position();
        buffer.writeDouble(point.x());
        buffer.writeDouble(point.y());
        buffer.writeDouble(point.z());
        buffer.writeBoolean(endpoint.nodeId() != null);
        if (endpoint.nodeId() != null) buffer.writeUUID(endpoint.nodeId());
    }

    public static TrackPlacementEndpoint readEndpoint(RegistryFriendlyByteBuf buffer) {
        if (!buffer.readBoolean()) return null;
        TrackVector point = new TrackVector(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
        return new TrackPlacementEndpoint(buffer.readBoolean() ? buffer.readUUID() : null, point);
    }

    @Override public Type<TrackConstructionPayload> type() { return TYPE; }
}
