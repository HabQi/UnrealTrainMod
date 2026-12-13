/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.ir;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.ResourceIds;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Emitter positions are in imported body coordinates. Width follows the OBJ's transverse Z axis. */
public record IrExhaust(boolean steam, float gaugeScale, List<Outlet> outlets, Texture texture) {
    public record Outlet(TrackVector center, float width) {}
    public record Texture(PackageAsset asset, ResourceLocation sprite) {}

    static final IrExhaust NONE = new IrExhaust(false, 1, List.of(), null);
    private static final Pattern MARKER = Pattern.compile("(EXHAUST|CHIMI*NEY)_(\\d+)");

    static boolean marker(String name) {
        return (name.contains("EXHAUST_") || name.contains("CHIM")) && MARKER.matcher(name).find();
    }

    static IrExhaust read(JsonObject json, Map<String, ModelBounds> parts, float scale, float gaugeScale,
                          PackageArchive archive, String prefix) {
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
        var outlets = groups.values().stream().map(ModelBounds.Builder::build)
                .map(box -> new Outlet(new TrackVector(box.centerZ() * scale, box.centerY() * scale, -box.centerX() * scale),
                        box.length() * scale))
                .filter(outlet -> outlet.width() > 0 && Float.isFinite(outlet.width())).toList();
        if (outlets.isEmpty()) return NONE;
        return new IrExhaust(steam, gaugeScale, outlets, readTexture(json, archive, prefix));
    }

    private static Texture readTexture(JsonObject json, PackageArchive archive, String prefix) {
        if (!(json.get("particles") instanceof JsonObject particles)
                || !(particles.get("smoke") instanceof JsonObject smoke)
                || !(smoke.get("texture") instanceof JsonPrimitive value) || !value.isString()) return null;
        String path = value.getAsString();
        try {
            var asset = archive.resolve(prefix, path.indexOf(':') < 0 ? "immersiverailroading:" + path : path);
            String key = ResourceIds.hash(asset.archive().getFileName() + "\0" + asset.entry());
            return new Texture(asset, ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "ir/smoke/" + key));
        } catch (IOException e) {
            LoggerFactory.getLogger(IrExhaust.class).warn("IR {} particles.smoke.texture: {}; using vanilla smoke",
                    archive.path(), e.getMessage());
            return null;
        }
    }
}
