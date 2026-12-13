/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Vehicle models and images in ZIP scan order. Keep each provider's actual entry, including its wrapper. */
final class RtmVehicleResources {
    private static final Pattern ENTRY = Pattern.compile("^(?:[^/]+/)?(assets/[a-z0-9_.-]+/.+)$");
    private final Map<String, List<PackageAsset>> providers = new HashMap<>();

    void index(PackageArchive archive) {
        for (String entry : archive.entries()) {
            var match = ENTRY.matcher(entry);
            if (match.matches()) {
                providers.computeIfAbsent(match.group(1), ignored -> new ArrayList<>())
                        .add(new PackageAsset(archive.path(), entry));
            }
        }
    }

    PackageAsset resolve(PackageArchive archive, String prefix, String reference, PackageAsset model) throws IOException {
        String path = PackageArchive.resourceEntry("", reference);
        String local = prefix + path;
        if (archive.contains(local)) return new PackageAsset(archive.path(), local);
        var matches = providers.get(path);
        if (matches == null) throw new FileNotFoundException("Missing resource: " + local);
        // A shared model can carry its own textures even when an earlier ZIP has the same names.
        if (model != null) {
            for (var asset : matches) {
                if (asset.archive().equals(model.archive())) return asset;
            }
        }
        return matches.getFirst();
    }
}
