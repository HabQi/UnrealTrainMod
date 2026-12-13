/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import java.util.Optional;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.TextureSheetParticle;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.particles.ParticleGroup;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3f;

/** Use the existing translucent particle batch. No texture or train references survive a reload. */
final class IrSmokeParticle extends TextureSheetParticle {
    private static final Optional<ParticleGroup> GROUP = Optional.of(new ParticleGroup(2048));
    private static final ResourceLocation[] SPRITES = new ResourceLocation[12];
    static {
        for (int i = 0; i < SPRITES.length; i++) SPRITES[i] = ResourceLocation.withDefaultNamespace("big_smoke_" + i);
    }

    private final float radius;
    private final float opacity;
    private final float driftX, driftZ;

    IrSmokeParticle(ClientLevel world, TextureAtlas atlas, TextureAtlasSprite smoke, double x, double y, double z,
                    Vector3f velocity, int ticks, float diameter, float thickness, float shade) {
        super(world, x, y, z);
        setSprite(smoke != null ? smoke : atlas.getSprite(SPRITES[random.nextInt(SPRITES.length)]));
        setColor(shade, shade, shade);
        lifetime = Math.clamp(ticks, 1, 400);
        radius = diameter * 0.5f;
        opacity = thickness + 0.25f;
        quadSize = radius;
        alpha = Math.min(1, opacity);
        oRoll = roll = random.nextFloat() * (float)(2 * Math.PI);
        driftX = (float)Math.cos(roll) * 0.5f;
        driftZ = (float)Math.sin(roll) * 0.5f;
        xd = velocity.x;
        yd = velocity.y;
        zd = velocity.z;
    }

    @Override
    public void tick() {
        if (++age >= lifetime) {
            remove();
            return;
        }
        float progress = (float)Math.sqrt((double)age / lifetime);
        float nextSize = radius * (1 + 16 * progress);
        float growth = nextSize - quadSize;
        // Spread the plume as it expands without collision queries or camera-dependent motion.
        xo = x;
        yo = y;
        zo = z;
        setPos(x + xd + driftX * growth, y + yd, z + zd + driftZ * growth);
        xd *= friction;
        yd *= friction;
        zd *= friction;
        quadSize = nextSize;
        alpha = Math.min(1, opacity * (1 - progress));
        oRoll = roll;
        roll += (float)(Math.PI / 180);
    }

    @Override public Optional<ParticleGroup> getParticleGroup() { return GROUP; }
    @Override public ParticleRenderType getRenderType() { return ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT; }
}
