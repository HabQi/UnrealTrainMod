/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.GsonHelper;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Local HDR lamp gain, keyed by vehicle definition rather than shared geometry or texture. */
public final class VehicleInteriorBrightness {
    public static final int DEFAULT = 100;
    public static final int MAX = 400;
    private static final Logger LOGGER = LoggerFactory.getLogger(VehicleInteriorBrightness.class);
    private static final Path FILE = FMLPaths.CONFIGDIR.get().resolve("unrealtrainmod/vehicle-interior-brightness.json");
    private static final Map<ResourceLocation, Integer> VALUES = new HashMap<>();
    private static boolean dirty;

    private VehicleInteriorBrightness() {}

    public static void load() {
        if (Files.notExists(FILE)) return;
        try (var reader = Files.newBufferedReader(FILE)) {
            for (var entry : GsonHelper.parse(reader).entrySet()) {
                var id = ResourceLocation.tryParse(entry.getKey());
                var value = entry.getValue();
                if (id == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) continue;
                double percent = value.getAsDouble();
                if (percent >= 0 && percent <= MAX && percent == (int)percent && percent != DEFAULT)
                    VALUES.put(id, (int)percent);
            }
        } catch (IOException | JsonParseException exception) {
            LOGGER.error("Cannot read vehicle interior brightness {}", FILE, exception);
        }
    }

    public static int percent(ResourceLocation id) { return VALUES.getOrDefault(id, DEFAULT); }

    public static void set(ResourceLocation id, int value) {
        if (value == percent(id)) return;
        if (value == DEFAULT) VALUES.remove(id);
        else VALUES.put(id, value);
        dirty = true;
    }

    public static void save() {
        if (!dirty) return;
        var json = new TreeMap<String, Integer>();
        VALUES.forEach((id, value) -> json.put(id.toString(), value));
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, new GsonBuilder().setPrettyPrinting().create().toJson(json));
            dirty = false;
        } catch (IOException exception) {
            LOGGER.error("Cannot save vehicle interior brightness {}", FILE, exception);
        }
    }
}
