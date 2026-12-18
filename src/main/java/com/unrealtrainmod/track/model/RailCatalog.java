/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.model;

import com.unrealtrainmod.resource.PackageRegistration;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

/** Startup catalog shared by both logical sides; contains no loading or rendering logic. */
public final class RailCatalog {
    private static final ResourceLocation R3 = ResourceLocation.fromNamespaceAndPath("unrealtrainmod", "native_track/r3");
    private static final ResourceLocation R4 = ResourceLocation.fromNamespaceAndPath("unrealtrainmod", "native_track/r4");
    public static final List<ResourceLocation> NATIVE_TRACKS = List.of(R3, R4);
    private static List<RailDefinition> models = List.of();
    private static Map<ResourceLocation, RailDefinition> byId = Map.of();

    private RailCatalog() {}

    public static void register(List<RailDefinition> definitions) {
        var snapshot = definitions.stream().filter(model -> PackageRegistration.allows(model.id(), model.config())).toList();
        if (snapshot.isEmpty() && !definitions.isEmpty()) return;
        var index = snapshot.stream().collect(Collectors.toUnmodifiableMap(RailDefinition::id, model -> model));
        models = snapshot;
        byId = index;
    }

    public static boolean nativeTrack(ResourceLocation id) { return id != null && NATIVE_TRACKS.contains(id); }
    public static boolean ordinary(ResourceLocation id) { return nativeTrack(id) || find(id) != null; }

    /** No marker allows preselection. Package rails work with every marker type. */
    public static boolean selectable(ResourceLocation id, boolean ordinaryOnly, TrackConstructionType turnout) {
        if (ordinaryOnly) return ordinary(id);
        if (turnout == null) return contains(id);
        return NativeTurnoutCatalog.constructionType(id) == turnout || find(id) != null;
    }

    public static Component name(ResourceLocation id) {
        if (R3.equals(id)) return Component.translatable("gui.unrealtrainmod.rail_models.native_r3");
        if (R4.equals(id)) return Component.translatable("gui.unrealtrainmod.rail_models.native_r4");
        if (NativeTurnoutCatalog.contains(id)) return Component.translatable(NativeTurnoutCatalog.nameKey(id));
        var definition = find(id);
        return Component.literal(definition == null ? id.toString() : definition.railName());
    }

    public static List<RailDefinition> all() { return models; }
    public static boolean contains(ResourceLocation id) { return NativeTurnoutCatalog.contains(id) || ordinary(id); }
    public static RailDefinition find(ResourceLocation id) { return id == null ? null : byId.get(id); }
}
