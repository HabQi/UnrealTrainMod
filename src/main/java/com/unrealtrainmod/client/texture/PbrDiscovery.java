/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.texture;

import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.PackageArchive;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;

/** Resolve auxiliary entries through the preparation's existing ZIP directory, without decoding pixels. */
public final class PbrDiscovery {
    private final PackageArchive.Session packages;
    private final Set<Path> archives = new HashSet<>();
    private final Map<PbrSource.FileKey, PbrSource.Files> sources = new HashMap<>();
    private final Set<PackageAsset> found = new HashSet<>();

    public PbrDiscovery(PackageArchive.Session packages) { this.packages = packages; }

    public PbrSource.Files find(PackageAsset base, int width, int height) throws IOException {
        var archive = packages.get(base.archive());
        archives.add(base.archive());
        String path = base.entry();
        int dot = path.lastIndexOf('.');
        String stem = dot > path.lastIndexOf('/') ? path.substring(0, dot) : path;
        var normal = sibling(base, archive, stem + PbrSource.Channel.NORMAL.suffix);
        var specular = sibling(base, archive, stem + PbrSource.Channel.SPECULAR.suffix);
        if (normal == null && specular == null) return null;
        var key = new PbrSource.FileKey(normal, specular, width, height);
        return sources.computeIfAbsent(key, PbrSource.Files::new);
    }

    private PackageAsset sibling(PackageAsset base, PackageArchive archive, String path) {
        if (!archive.contains(path)) return null;
        var asset = new PackageAsset(base.archive(), path);
        found.add(asset);
        return asset;
    }

    public void log(String scene) {
        LoggerFactory.getLogger("UnrealTrainMod/PBR").info(
                "PBR discovery [{}]: archives={} auxiliaryFiles={} (metadata only; pixels load on demand)",
                scene, archives.size(), found.size());
    }
}
