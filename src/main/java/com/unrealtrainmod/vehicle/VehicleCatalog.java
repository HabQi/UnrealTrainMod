/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.vehicle;

import com.unrealtrainmod.resource.PackageRegistration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.resources.ResourceLocation;

/** Startup catalog shared by both logical sides; contains no loading or rendering logic. */
public final class VehicleCatalog {
    private static List<VehicleDefinition> models = List.of();
    private record Entry(VehicleDefinition model, VehiclePicking picking) {}
    private static Map<ResourceLocation, Entry> byId = Map.of();

    private VehicleCatalog() {}

    public static void register(List<VehicleDefinition> definitions) {
        var snapshot = definitions.stream().filter(model -> PackageRegistration.allows(model.id(), model.config())).toList();
        if (snapshot.isEmpty() && !definitions.isEmpty()) return;
        var index = snapshot.stream().collect(Collectors.toUnmodifiableMap(VehicleDefinition::id,
                model -> new Entry(model, VehiclePicking.prepare(model))));
        models = snapshot;
        byId = index;
    }

    public static List<VehicleDefinition> all() { return models; }
    public static VehicleDefinition find(ResourceLocation id) {
        var entry = id == null ? null : byId.get(id);
        return entry == null ? null : entry.model();
    }

    public static VehiclePicking picking(ResourceLocation id) {
        var entry = id == null ? null : byId.get(id);
        return entry == null ? VehiclePicking.MISSING : entry.picking();
    }
}
