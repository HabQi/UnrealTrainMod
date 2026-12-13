/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.mojang.serialization.MapCodec;
import com.unrealtrainmod.client.model.TextureLoader;
import com.unrealtrainmod.compat.ir.IrExhaust;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import java.io.IOException;
import java.util.HashSet;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.atlas.SpriteSource;
import net.minecraft.client.renderer.texture.atlas.SpriteSourceType;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceMetadata;
import org.slf4j.LoggerFactory;

/** The particle atlas owns the decoded images and replaces them on resource reload. */
public enum IrSmokeSprites implements SpriteSource {
    INSTANCE;

    public static final SpriteSourceType TYPE = new SpriteSourceType(MapCodec.unit(INSTANCE));

    @Override public SpriteSourceType type() { return TYPE; }

    @Override
    public void run(ResourceManager manager, Output output) {
        var added = new HashSet<ResourceLocation>();
        for (var vehicle : VehicleCatalog.all()) {
            var texture = vehicle.ir().exhaust().texture();
            if (texture != null && added.add(texture.sprite())) {
                output.add(texture.sprite(), loader -> load(texture));
            }
        }
    }

    private static SpriteContents load(IrExhaust.Texture texture) {
        try {
            // Limit the space a single package sprite occupies in the shared particle atlas.
            var image = TextureLoader.readBase(texture.asset(), 512);
            try {
                var frame = new FrameSize(image.getWidth(), image.getHeight());
                return new SpriteContents(texture.sprite(), frame, image, ResourceMetadata.EMPTY);
            } catch (RuntimeException | Error e) {
                image.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger(IrSmokeSprites.class).warn("Cannot load IR smoke texture {}; using vanilla smoke",
                    texture.asset(), e);
            return null;
        }
    }
}
