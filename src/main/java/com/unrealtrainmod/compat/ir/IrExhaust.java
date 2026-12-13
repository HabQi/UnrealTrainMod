/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.ir;

import com.google.gson.JsonObject;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Emitter positions are in imported body coordinates. Width follows the OBJ's transverse Z axis. */
public record IrExhaust(boolean steam, float gaugeScale, List<Outlet> outlets) {
    public record Outlet(TrackVector center, float width) {}

    static final IrExhaust NONE = new IrExhaust(false, 1, List.of());
    private static final Pattern MARKER = Pattern.compile("(EXHAUST|CHIMI*NEY)_(\\d+)");

    static boolean marker(String name) {
        return (name.contains("EXHAUST_") || name.contains("CHIM")) && MARKER.matcher(name).find();
    }

    static IrExhaust read(JsonObject json, Map<String, ModelBounds> parts, float scale, float gaugeScale) {
        var era = json.get("era");
        String engine = era != null && era.isJsonPrimitive() ? era.getAsString() : "";
        boolean steam = "steam".equalsIgnoreCase(engine);
        if (!steam && !"diesel".equalsIgnoreCase(engine)) return NONE;
        var groups = new TreeMap<String, ModelBounds.Builder>();
        for (var entry : parts.entrySet()) {
            var match = MARKER.matcher(entry.getKey());
            if (!match.find()) continue;
            boolean chimney = !match.group(1).equals("EXHAUST");
            if (steam != chimney) continue;
            groups.computeIfAbsent(match.group(2), key -> new ModelBounds.Builder()).include(entry.getValue());
        }
        if (groups.isEmpty()) return NONE;
        var outlets = groups.values().stream().map(ModelBounds.Builder::build)
                .map(box -> new Outlet(new TrackVector(box.centerZ() * scale, box.centerY() * scale, -box.centerX() * scale),
                        box.length() * scale))
                .filter(outlet -> outlet.width() > 0 && Float.isFinite(outlet.width())).toList();
        return new IrExhaust(steam, gaugeScale, outlets);
    }
}
