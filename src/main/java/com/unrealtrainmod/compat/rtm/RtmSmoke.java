/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.SimpleParticleType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public record RtmSmoke(TrackVector center, SimpleParticleType particle, int stopped, int moving, double spread) {
    private static final Logger LOGGER = LoggerFactory.getLogger(RtmSmoke.class);

    static List<RtmSmoke> read(JsonObject json, String name) {
        var smoke = json.get("smoke");
        if (smoke == null || smoke.isJsonNull()) return List.of();
        if (!smoke.isJsonArray()) {
            LOGGER.warn("RTM {}: smoke must be an array", name);
            return List.of();
        }
        var rows = smoke.getAsJsonArray();
        var result = new ArrayList<RtmSmoke>();
        for (int i = 0; i < rows.size(); i++) {
            try {
                var row = rows.get(i).getAsJsonArray();
                if (row.size() < 6 || !row.get(3).isJsonPrimitive() || !row.get(3).getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("expected [x, y, z, particle, stopped, moving, optional spread]");
                }
                var position = new TrackVector(number(row, 0), number(row, 1), number(row, 2));
                var type = particle(row.get(3).getAsString());
                result.add(new RtmSmoke(position, type, (int)number(row, 4), (int)number(row, 5),
                        row.size() > 6 ? number(row, 6) : 0.0625));
            } catch (IllegalStateException | IllegalArgumentException exception) {
                LOGGER.warn("RTM {}: skipping smoke[{}]: {}", name, i, exception.getMessage());
            }
        }
        return result;
    }

    private static double number(JsonArray row, int index) {
        var value = row.get(index);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            double number = value.getAsDouble();
            if (Float.isFinite((float)number)) return number;
        }
        throw new IllegalArgumentException("expected a finite number at index " + index);
    }

    private static SimpleParticleType particle(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "explode", "poof" -> ParticleTypes.POOF;
            case "largeexplode", "explosion" -> ParticleTypes.EXPLOSION;
            case "largesmoke", "large_smoke" -> ParticleTypes.LARGE_SMOKE;
            case "cloud" -> ParticleTypes.CLOUD;
            case "flame" -> ParticleTypes.FLAME;
            case "lava" -> ParticleTypes.LAVA;
            case "splash" -> ParticleTypes.SPLASH;
            case "bubble" -> ParticleTypes.BUBBLE;
            case "dripwater" -> ParticleTypes.DRIPPING_WATER;
            case "driplava" -> ParticleTypes.DRIPPING_LAVA;
            default -> ParticleTypes.SMOKE;
        };
    }

    public int count(boolean running, boolean powering, int limit) {
        return Math.clamp(running ? moving : stopped + (powering ? 3L : 0L), 0, limit);
    }
}
