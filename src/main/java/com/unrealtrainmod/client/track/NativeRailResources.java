/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.client.texture.PbrSource;
import com.unrealtrainmod.client.texture.PreparedTexture;
import com.unrealtrainmod.client.texture.TextureSizing;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelMesh;
import com.unrealtrainmod.model.ObjParser;
import com.unrealtrainmod.track.mesh.RailModuleLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import com.unrealtrainmod.track.model.RailDefinition;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.PngInfo;

/** Static three-sleeper modules. Local +Y is up and the rail head is the placement datum. */
public final class NativeRailResources {
    static final String TRACK = "track";
    private static final double PERIOD = 1.5;

    private NativeRailResources() {}

    private static ResourceLocation modelId(ResourceLocation id) {
        return id.withPath("models/" + id.getPath() + ".obj");
    }

    static ResourceLocation textureId(ResourceLocation id) {
        return id.withPath("textures/" + id.getPath() + ".png");
    }

    static ResourceLocation lodId(ResourceLocation id, int tier) {
        return id.withPath("native_track/lod" + tier + "/" + id.getPath().substring(id.getPath().lastIndexOf('/') + 1));
    }

    private static IndexedMesh mesh(ResourceManager resources, ResourceLocation id) throws IOException {
        var location = modelId(id);
        ModelMesh model;
        try (var reader = resources.getResourceOrThrow(location).openAsReader()) {
            var data = ObjParser.parse(reader, location.getPath(),
                    path -> resources.getResourceOrThrow(id.withPath(path)).openAsReader());
            model = ModelMesh.prepare(data, 1, false);
        }

        var all = new ArrayList<IndexedMesh>();
        double top = Double.NEGATIVE_INFINITY;
        for (var part : model.parts()) {
            for (var batch : part.batches()) {
                var mesh = batch.mesh();
                all.add(mesh);
                float[] v = mesh.vertices();
                for (int i = 1; i < v.length; i += 8) top = Math.max(top, v[i]);
            }
        }
        return ClientRailModelManager.merge(all, top);
    }

    static ClientRailModelManager.Model load(ResourceManager resources, ResourceLocation id) throws IOException {
        var full = mesh(resources, id);
        var farId = lodId(id, 1);
        var distantId = lodId(id, 2);
        var distant = new Source(TRACK, textureId(distantId), false, mesh(resources, distantId));
        var far = new Source(TRACK, textureId(farId), false, mesh(resources, farId));
        var bounds = new ModelBounds.Builder();
        double padding = 0;
        float[] v = full.vertices();
        for (int i = 0; i < v.length; i += 8) {
            bounds.include(v[i], v[i + 1], v[i + 2]);
            padding = Math.max(padding, Math.hypot(v[i], v[i + 1]) + Math.abs(v[i + 2]));
        }
        var batch = new ClientRailModelManager.Batch(full, textureId(id), false);
        // Common envelope of the concrete and timber sleepers, in reference-gauge metres.
        var module = new RailModuleLayout.Module(3, 0, .222, 1.185, 1.6);
        return new ClientRailModelManager.Model(List.of(batch), List.of(), padding + PERIOD, bounds.build(),
                RailDefinition.Format.NATIVE_OBJ, PERIOD, false, null, new PackRailProxy.Fits(module, null))
                .withNativeLod(Map.of(TRACK, List.of(far, distant)));
    }

    /** Ordinary tracks only need PNG dimensions at reload. Decode on the shared rail pixel cache's first request. */
    static PreparedTexture texture(ResourceManager resources, ResourceLocation texture, int maximum,
                                   boolean preload) throws IOException {
        var resource = resources.getResourceOrThrow(texture);
        PngInfo info;
        try (var input = resource.open()) {
            info = PngInfo.fromStream(input);
        }
        int longest = Math.max(info.width(), info.height());
        int width = TextureSizing.limitedSide(info.width(), longest, maximum);
        int height = TextureSizing.limitedSide(info.height(), longest, maximum);
        String stem = texture.getPath().substring(0, texture.getPath().length() - 4);
        var pbr = new PbrSource.Resources(resources.getResource(texture.withPath(stem + "_n.png")).orElse(null),
                resources.getResource(texture.withPath(stem + "_s.png")).orElse(null), width, height);
        PreparedTexture.Source source = () -> {
            try (var input = resource.open()) {
                var pixels = TextureSizing.limit(NativeImage.read(input), maximum);
                if (pixels.getWidth() == width && pixels.getHeight() == height) return pixels;
                pixels.close();
                throw new IOException("Rail texture dimensions changed during reload: " + texture);
            }
        };
        var image = preload && (long) width * height * Integer.BYTES <= (16L << 20) ? source.read() : null;
        return new PreparedTexture(image, pbr, source);
    }
}
