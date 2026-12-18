/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.resource;

import com.unrealtrainmod.UnrealTrainMod;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Package catalogs are loaded before a world exists and shared across world changes. */
public final class PackageRegistration {
    private static final Logger LOGGER = LoggerFactory.getLogger(PackageRegistration.class);
    private static volatile ResourceLocation rejectedId;

    private PackageRegistration() {}

    public static boolean allows(ResourceLocation id, PackageAsset config) {
        String path = id.getPath();
        if (UnrealTrainMod.MODID.equals(id.getNamespace())
                && (path.equals("rtm") || path.startsWith("rtm/") || path.equals("ir") || path.startsWith("ir/"))) {
            return true;
        }
        if (rejectedId == null) rejectedId = id;
        LOGGER.error("Blocked package registration {} from {}. Only RTM and IR are supported.", id, config);
        return false;
    }

    public static ResourceLocation rejectedId() { return rejectedId; }
}
