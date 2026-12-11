/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.sound;

import com.unrealtrainmod.resource.PackageAsset;
import net.minecraft.sounds.SoundEvent;

/** Package clips or a registered one-shot event, with authored playback parameters. */
public record VehicleSoundSequence(PackageAsset start, PackageAsset main, PackageAsset stop,
                                   boolean looping, float volume, int distance, SoundEvent event) {
    public VehicleSoundSequence(PackageAsset start, PackageAsset main, PackageAsset stop,
                                boolean looping, float volume, int distance) {
        this(start, main, stop, looping, volume, distance, null);
    }
}
