/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;

/** Optional RTM equipment and indexed model-pack selector buttons. */
public record RtmVehicleControls(boolean interiorLights, List<CustomButton> buttons) {
    public static final int MAX_CHUNK_RADIUS = 8;

    public record CustomButton(int index, String tip, List<String> options) {}

    static RtmVehicleControls read(JsonObject json) {
        var buttons = new ArrayList<CustomButton>();
        var values = json.get("customButtons");
        var tips = json.get("customButtonTips");
        if (values != null && values.isJsonArray()) {
            var entries = values.getAsJsonArray();
            for (int index = 0; index < entries.size(); index++) {
                var options = entries.get(index);
                if (!options.isJsonArray() || options.getAsJsonArray().isEmpty()) continue;
                String label = tips != null && tips.isJsonArray() && index < tips.getAsJsonArray().size()
                        ? string(tips.getAsJsonArray().get(index)) : "";
                var names = new ArrayList<String>();
                options.getAsJsonArray().forEach(option -> names.add(string(option)));
                if (names.stream().anyMatch(name -> !name.isBlank())) {
                    buttons.add(new CustomButton(index, label, List.copyOf(names)));
                }
            }
        }
        boolean interiorLights = false;
        var lights = json.get("interiorLights");
        if (lights != null && lights.isJsonArray()) {
            for (var light : lights.getAsJsonArray()) interiorLights |= lightPosition(light);
        }
        return new RtmVehicleControls(interiorLights, List.copyOf(buttons));
    }

    private static boolean lightPosition(JsonElement entry) {
        if (!entry.isJsonObject()) return false;
        var pos = entry.getAsJsonObject().get("pos");
        if (pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size() != 3) return false;
        for (var coordinate : pos.getAsJsonArray()) {
            if (!coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber()
                    || !Double.isFinite(coordinate.getAsDouble())) return false;
        }
        return true;
    }

    private static String string(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }
}
