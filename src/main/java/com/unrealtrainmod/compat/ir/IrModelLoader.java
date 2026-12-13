/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.ir;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.model.ModelTexture;
import com.unrealtrainmod.model.ObjParser;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Package-local OBJ/MTL lookup and orientation. No files are extracted. */
public final class IrModelLoader {
    public static final String VISIBILITY_RECIPE = ":ir-visibility-2";
    private static final Logger LOGGER = LoggerFactory.getLogger(IrModelLoader.class);
    private static final Charset LEGACY_MTL_CHARSET = Charset.forName("GB18030");
    private static final Pattern HIDDEN = Pattern.compile("(?:^|_)HIDE(?:_|$)");

    public record Imported(ModelData model, Map<String, ModelTexture> textures) {
        public Imported { textures = Map.copyOf(textures); }
    }

    private IrModelLoader() {}

    public static Imported load(PackageAsset asset) throws IOException {
        try (var archive = new PackageArchive(asset.archive())) {
            return load(archive, asset, true);
        }
    }

    /** Retains the track orientation and uses the startup scan's archive without vehicle visibility rules. */
    public static Imported loadRail(PackageArchive archive, PackageAsset asset) throws IOException {
        return load(archive, asset, false);
    }

    private static Imported load(PackageArchive archive, PackageAsset asset, boolean vehicle) throws IOException {
        try (var reader = new InputStreamReader(archive.open(asset.entry()), StandardCharsets.UTF_8.newDecoder())) {
            var raw = ObjParser.parse(reader, asset.entry(), path -> openMaterial(archive, path));
            var textures = new HashMap<String, ModelTexture>();
            var textureEntries = new HashMap<String, String>();
            for (var material : raw.materials()) {
                String path = material.texture();
                if (path == null) continue;
                // Cache failed lookups too, so shared references produce one warning per model load.
                if (!textureEntries.containsKey(path)) textureEntries.put(path, findTexture(archive, asset, path));
                var entry = textureEntries.get(path);
                if (entry != null) {
                    textures.put(material.name(), new ModelTexture(new PackageAsset(asset.archive(), entry), false));
                }
            }
            var parts = new ArrayList<ModelData.Part>();
            // Vehicle front (-X) maps to +Z; rails retain their existing opposite Y rotation.
            float direction = vehicle ? 1 : -1;
            for (var part : raw.parts()) {
                // The bounds scan has already captured outlets. Never mesh them or let them trim contact faces.
                if (vehicle && IrExhaust.marker(part.name())) continue;
                var positions = part.positions().stream()
                        .map(p -> new ModelData.Position(direction * p.z(), p.y(), -direction * p.x())).toList();
                for (var face : part.faces()) {
                    // These arrays are owned by this fresh parse. Rotate normals with positions, without reflection.
                    float[] normals = face.normals();
                    for (int n = 0; n < normals.length; n += 3) {
                        float x = normals[n];
                        normals[n] = direction * normals[n + 2];
                        normals[n + 2] = -direction * x;
                    }
                }
                parts.add(new ModelData.Part(part.name(), !vehicle || drawableGeometry(part.name()), false, 0, positions, part.faces()));
            }
            return new Imported(new ModelData(raw.materials(), parts), textures);
        }
    }

    /** Keep hidden outlet markers and invisible seats for the startup scan only. */
    static boolean includeInScan(String name) {
        return IrExhaust.marker(name) || visible(name);
    }

    private static boolean visible(String name) {
        return !name.contains("CARGO_ITEMS_") && !name.contains("CARGO_FILL_")
                && (!HIDDEN.matcher(name).find() || IrModelComponents.isControl(name) || IrModelComponents.isReadout(name));
    }

    public static boolean isDrawable(String name) {
        return !IrExhaust.marker(name) && drawableGeometry(name);
    }

    private static boolean drawableGeometry(String name) {
        return visible(name) && !IrModelComponents.token(name, "INVISIBLE");
    }

    private static String findTexture(PackageArchive archive, PackageAsset model, String path) {
        if (archive.contains(path)) return path;
        var matches = archive.entries().stream().filter(entry -> entry.equalsIgnoreCase(path))
                .limit(2).toList();
        if (matches.size() == 1) {
            var entry = matches.getFirst();
            LOGGER.warn("IR {}: texture '{}' matched ZIP entry '{}' ignoring case", model, path, entry);
            return entry;
        }
        if (matches.isEmpty()) {
            LOGGER.warn("IR {}: missing texture '{}'; using material color", model, path);
        } else {
            LOGGER.warn("IR {}: ambiguous case-insensitive texture '{}'; using material color", model, path);
        }
        return null;
    }

    private static Reader openMaterial(PackageArchive archive, String path) throws IOException {
        byte[] bytes;
        try (var input = archive.open(path)) {
            bytes = input.readAllBytes();
        }
        try {
            return new StringReader(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException utf8) {
            // Reference YZ25DT MTL has legacy bytes in an otherwise ASCII Blender export.
            try {
                return new StringReader(LEGACY_MTL_CHARSET.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            } catch (CharacterCodingException legacy) {
                throw new IOException("Unsupported MTL text encoding: " + path, legacy);
            }
        }
    }

}
