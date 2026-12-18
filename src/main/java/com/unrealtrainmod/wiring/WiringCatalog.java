/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.wiring;

import com.unrealtrainmod.resource.PackageRegistration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.resources.ResourceLocation;

public final class WiringCatalog {
    private static Map<ResourceLocation, WiringDefinition> definitions = Map.of();
    private WiringCatalog() {}
    public static void register(Map<ResourceLocation, WiringDefinition> values) {
        var snapshot = values.entrySet().stream().filter(entry -> {
            var model = entry.getValue();
            return PackageRegistration.allows(entry.getKey(), model.config())
                    && (entry.getKey().equals(model.id()) || PackageRegistration.allows(model.id(), model.config()));
        }).collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        if (snapshot.isEmpty() && !values.isEmpty()) return;
        definitions = snapshot;
    }
    public static WiringDefinition find(ResourceLocation id) { return id == null ? null : definitions.get(id); }
    public static List<WiringDefinition> all(boolean wire) {
        return definitions.values().stream().filter(d -> d.wire() == wire)
                .sorted(java.util.Comparator.comparing(d -> d.config().toString())).toList();
    }
}
