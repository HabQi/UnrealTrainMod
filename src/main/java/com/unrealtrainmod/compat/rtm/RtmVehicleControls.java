/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.vehicle.VehicleFlare;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Optional RTM equipment and indexed model-pack selector buttons. */
public record RtmVehicleControls(boolean interiorLights, List<CustomButton> buttons,
                                 List<Lamp> forwardLights, List<Lamp> reverseLights) {
    private static final Logger LOGGER = LoggerFactory.getLogger(RtmVehicleControls.class);
    public record CustomButton(int index, String tip, List<String> options) {}

    public record Lamp(int switchBit, int color, VehicleFlare flare) {
        private Lamp facing(int front) {
            int side = switchBit == 1 ? front : -front;
            if (flare.direction() == side) return this;
            var p = flare.center();
            return new Lamp(switchBit, color, new VehicleFlare(new TrackVector(p.x(), p.y(), -p.z()), flare.radius(), side));
        }
    }

    static RtmVehicleControls read(JsonObject json, String name) {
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
                if (names.stream().anyMatch(option -> !option.isBlank())) {
                    buttons.add(new CustomButton(index, label, List.copyOf(names)));
                }
            }
        }
        boolean interiorLights = false;
        var lights = json.get("interiorLights");
        if (lights != null && lights.isJsonArray()) {
            for (var light : lights.getAsJsonArray()) {
                if (lightPosition(light) != null) {
                    interiorLights = true;
                    break;
                }
            }
        }
        var lamps = new LinkedHashSet<Lamp>();
        readLamps(json, name, "headLights", 1, lamps);
        readLamps(json, name, "tailLights", 2, lamps);
        var single = json.get("isSingleTrain");
        if (!lamps.isEmpty() && single != null && single.isJsonPrimitive() && single.getAsBoolean()) {
            // A single-ended layout is a template. Respect packs that already placed both ends.
            boolean positive = lamps.stream().anyMatch(lamp -> lamp.flare().center().z() > 0);
            boolean negative = lamps.stream().anyMatch(lamp -> lamp.flare().center().z() < 0);
            if (positive != negative) {
                return new RtmVehicleControls(interiorLights, List.copyOf(buttons),
                        lamps.stream().map(lamp -> lamp.facing(1)).toList(),
                        lamps.stream().map(lamp -> lamp.facing(-1)).toList());
            }
        }
        var fixed = List.copyOf(lamps);
        return new RtmVehicleControls(interiorLights, List.copyOf(buttons), fixed, fixed);
    }

    private static void readLamps(JsonObject json, String name, String key, int bit, Set<Lamp> lamps) {
        var data = json.get(key);
        if (data == null || data.isJsonNull()) return;
        if (!data.isJsonArray()) {
            LOGGER.warn("RTM {}: {} must be an array", name, key);
            return;
        }
        var rows = data.getAsJsonArray();
        for (int i = 0; i < rows.size(); i++) {
            var entry = rows.get(i);
            try {
                var center = lightPosition(entry);
                if (center == null) throw new IllegalArgumentException("expected pos [x, y, z]");
                var row = entry.getAsJsonObject();
                if (row.has("type") && number(row, "type") != 0) {
                    throw new IllegalArgumentException("unsupported lamp type " + row.get("type"));
                }
                double color = number(row, "color");
                if (color < 0 || color > 0xffffff || color != (int) color)
                    throw new IllegalArgumentException("expected a 24-bit RGB color");
                float radius = (float) number(row, "r");
                if (!(radius > 0) || !Float.isFinite(radius)) throw new IllegalArgumentException("expected a positive radius");
                lamps.add(new Lamp(bit, (int) color, new VehicleFlare(center, radius, center.z() < 0 ? -1 : 1)));
            } catch (IllegalArgumentException exception) {
                LOGGER.warn("RTM {}: skipping {}[{}]: {}", name, key, i, exception.getMessage());
            }
        }
    }

    private static double number(JsonObject row, String key) {
        var value = row.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("expected numeric " + key);
        return value.getAsDouble();
    }

    private static TrackVector lightPosition(JsonElement entry) {
        if (!entry.isJsonObject()) return null;
        var pos = entry.getAsJsonObject().get("pos");
        if (pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size() != 3) return null;
        var coordinates = pos.getAsJsonArray();
        for (var coordinate : coordinates) {
            if (!coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber()) return null;
        }
        double x = coordinates.get(0).getAsDouble(), y = coordinates.get(1).getAsDouble(), z = coordinates.get(2).getAsDouble();
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z) ? new TrackVector(x, y, z) : null;
    }

    private static String string(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }
}
