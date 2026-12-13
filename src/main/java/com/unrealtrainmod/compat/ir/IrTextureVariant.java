/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.ir;

import com.google.gson.JsonObject;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.LoggerFactory;

/** A named overlay of the model's texture directory. The empty key always selects the original. */
public record IrTextureVariant(String name, String key, Map<PackageAsset, PackageAsset> replacements) {
    static List<IrTextureVariant> read(JsonObject json, PackageArchive archive, PackageAsset model) {
        var variants = json.get("tex_variants");
        if (variants == null || !variants.isJsonObject()) return List.of();
        String root = model.entry().substring(0, model.entry().lastIndexOf('/') + 1);
        var result = new ArrayList<IrTextureVariant>();
        var seen = new HashSet<String>();
        for (var field : variants.getAsJsonObject().entrySet()) {
            var value = field.getValue();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) continue;
            String key = value.getAsString().replace('\\', '/');
            if (key.isBlank() || key.length() > 256 || !seen.add(key)
                    || List.of(key.split("/", -1)).stream().anyMatch(s -> s.isEmpty() || s.equals(".") || s.equals(".."))) continue;
            String directory = "/" + key + "/";
            var replacements = new HashMap<PackageAsset, PackageAsset>();
            for (String entry : archive.entries()) {
                if (!entry.startsWith(root) || !entry.toLowerCase(Locale.ROOT).endsWith(".png")) continue;
                // Both <variant>/body.png and textures/<variant>/body.png overlay the adjacent base.
                int offset = entry.indexOf(directory, root.length() - 1);
                if (offset < 0) continue;
                String base = entry.substring(0, offset + 1) + entry.substring(offset + directory.length());
                if (archive.contains(base)) {
                    replacements.put(new PackageAsset(archive.path(), base), new PackageAsset(archive.path(), entry));
                }
            }
            if (replacements.isEmpty()) {
                LoggerFactory.getLogger(IrTextureVariant.class).warn("IR {}: no matching textures for livery {}", model, key);
                continue;
            }
            String name = field.getKey().isBlank() ? key : field.getKey();
            result.add(new IrTextureVariant(name, key, Map.copyOf(replacements)));
        }
        return List.copyOf(result);
    }
}
