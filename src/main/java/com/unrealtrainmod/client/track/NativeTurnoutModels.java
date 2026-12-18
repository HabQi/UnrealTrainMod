/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.track.mesh.NativeLayoutProfile;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelMesh;
import com.unrealtrainmod.model.ObjParser;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import com.unrealtrainmod.track.model.RailDefinition;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.GsonHelper;
import org.slf4j.LoggerFactory;

/** Native resources and layout-owned derived geometry share the existing rail manager. */
public final class NativeTurnoutModels {
    private static final String TEXTURES = "textures/native_turnout/r11_simplified/";
    public static final ResourceLocation TEXTURE = id(TEXTURES + "r11.png");
    static final ResourceLocation LOD_TEXTURE = id(TEXTURES + "lod1/r11.png");
    static final ResourceLocation DISTANT_TEXTURE = id(TEXTURES + "lod2/r11.png");
    private static final String ROOT = "models/native_turnout/r11_simplified/";
    private static final List<String> PARAMETER_PARTS = List.of("L1", "R1", "railL", "railR");
    private static final Set<String> UNUSED_WORLD_PARTS = Set.of("L0", "R0", "redpoint");
    private record PartResource(String file, String parameters, int duplicateTrianglesRemoved) {}
    private record DerivedKey(Source source, double length, NativeTurnoutLayout.BladeContact contact,
                              NativeTurnoutLayout.RailBend bend, boolean fixed, NativeTurnoutCurves.SlipShape slip) {}
    private static final Map<DerivedKey, DerivedSource> DERIVED = new LinkedHashMap<>();
    private static final Map<Source, DerivedSource> OWNED = new IdentityHashMap<>();
    private static final class DerivedSource {
        final DerivedKey key;
        final Source source;
        int references;
        DerivedSource(DerivedKey key, Source source) { this.key = key; this.source = source; }
    }
    private NativeTurnoutModels() {}
    static ResourceLocation id(String path) { return ResourceLocation.fromNamespaceAndPath("unrealtrainmod", path); }

    private static List<PartResource> files(ResourceManager resources) throws IOException {
        try (var input = resources.getResourceOrThrow(id(ROOT + "parts.json")).openAsReader()) {
            var list = GsonHelper.parse(input).getAsJsonArray("parts");
            var result = new ArrayList<PartResource>();
            for (var part : list) {
                var entry = part.getAsJsonObject();
                result.add(new PartResource(GsonHelper.getAsString(entry, "file"), GsonHelper.getAsString(entry, "parameters", null),
                        GsonHelper.getAsInt(entry,"sourceDuplicateTrianglesRemoved",0)));
            }
            return List.copyOf(result);
        }
    }

    static ClientRailModelManager.Model load(ResourceManager resources) throws IOException {
        var parts = new ArrayList<ClientRailModelManager.Part>();
        var lod = new LinkedHashMap<String, List<Source>>();
        var distant = new LinkedHashMap<String, List<Source>>();
        boolean complete = true;
        double padding = 0;
        for (var entry : files(resources)) {
            String file = entry.file();
            var location = id(ROOT + "parts/" + file);
            try (var stage = NativeLayoutProfile.stage("resource/obj/"+file);
                 var reader = resources.getResourceOrThrow(location).openAsReader()) {
                if (stage != null) stage.value("sourceDuplicateTrianglesRemoved",entry.duplicateTrianglesRemoved());
                ModelData data;
                try (var parsing = NativeLayoutProfile.stage("resource/objParse")) {
                    data = ObjParser.parse(reader, location.getPath(), path ->
                            new InputStreamReader(resources.getResourceOrThrow(id(path)).open(), StandardCharsets.UTF_8));
                }
                ModelMesh prepared;
                List<ModelMesh.Part> renderParts;
                try (var preparing = NativeLayoutProfile.stage("resource/meshPrepare")) {
                    prepared = ModelMesh.prepare(data, 0.01f, false, true);
                    renderParts = prepared.parts().stream().filter(part -> !part.batches().isEmpty()).toList();
                    if (preparing != null) preparing.value("parts", renderParts.size());
                }
                if (prepared.fanFallbackCount() > 0) LoggerFactory.getLogger(NativeTurnoutModels.class)
                        .warn("Native r11 {} used source-corner triangulation for {} faces", file, prepared.fanFallbackCount());
                var parameters = readParameters(resources, "parts/", entry, renderParts);
                for (var part : renderParts) {
                    if (parameters == null && PARAMETER_PARTS.contains(part.name()))
                        throw new IOException("Missing native deformation parameters for " + file);
                    var batches = new ArrayList<ClientRailModelManager.Batch>();
                    for (var batch : part.batches()) {
                        var source = batch.mesh();
                        float[] vertices = source.vertices().clone();
                        for (int i = 0; i < vertices.length; i += 8) {
                            vertices[i + 1] -= 0.25f;
                            padding = Math.max(padding, Math.hypot(vertices[i], vertices[i + 1]) + Math.abs(vertices[i + 2]));
                        }
                        var mesh = new IndexedMesh(vertices, source.colors(), source.indices());
                        if (part.name().equals("railL") || part.name().equals("railR")) validateFixedProfile(mesh,part.name());
                        NativeSourceIdentity.register(mesh);
                        if (parameters != null) NativeTurnoutCurves.parameters(mesh, parameters);
                        batches.add(new ClientRailModelManager.Batch(mesh, TEXTURE, batch.material().doubleSided()));
                    }
                    parts.add(new ClientRailModelManager.Part(part.name(), batches));
                    if (!UNUSED_WORLD_PARTS.contains(part.name())) {
                        var alternatives = loadLod(resources, entry, part.name(), batches, false);
                        // LOD1 keeps the original UV layout, so a missing part can reuse LOD0 geometry.
                        if (alternatives.isEmpty()) {
                            alternatives = batches.stream().map(batch -> new Source(part.name(), LOD_TEXTURE,
                                    batch.doubleSided(), batch.mesh())).toList();
                        }
                        lod.put(part.name(), alternatives);
                        // Joined crossover geometry uses a single atlas. Never mix UVs from different tiers.
                        if (complete && !part.name().equals("L1") && !part.name().equals("R1")) {
                            var proxy = loadLod(resources, entry, part.name(), batches, true);
                            complete = !proxy.isEmpty();
                            if (complete) distant.put(part.name(), proxy);
                        }
                    }
                }
            }
        }
        NativeTurnoutLayout layout;
        try (var stage = NativeLayoutProfile.stage("icon/turnoutExample")) {
            layout = NativeTurnoutLayout.example();
        }
        var sources = NativeTurnoutMeshes.prepare(layout, sources(parts));
        RailTrackMeshData example;
        try { example = NativeTurnoutMeshes.build(layout, sources, null, true, 0); }
        finally { NativeTurnoutMeshes.release(sources); }
        if (!complete) LoggerFactory.getLogger(NativeTurnoutModels.class).warn("Incomplete R11 LOD2 set, using LOD1");
        return preview(example, parts, Math.max(padding, 6.5)).withNativeLods(lod, complete ? distant : Map.of());
    }

    /** Frame the complete assembly in the same local coordinates as its vertices. */
    static ClientRailModelManager.Model preview(RailTrackMeshData data, List<ClientRailModelManager.Part> parts,
                                               double padding) {
        var b = data.bounds();
        var origin = data.origin();
        var bounds = new ModelBounds(
                (float)(b.minX() - origin.x()), (float)(b.minY() - origin.y()), (float)(b.minZ() - origin.z()),
                (float)(b.maxX() - origin.x()), (float)(b.maxY() - origin.y()), (float)(b.maxZ() - origin.z()));
        var batches = data.batches().stream().map(batch ->
                new ClientRailModelManager.Batch(batch.mesh(), batch.texture(), batch.doubleSided())).toList();
        return new ClientRailModelManager.Model(batches, parts, padding, bounds,
                RailDefinition.Format.IR_OBJ, 0.5, false, null, null);
    }

    private static float[] readParameters(ResourceManager resources, String directory, PartResource entry,
                                          List<ModelMesh.Part> parts) throws IOException {
        if (entry.parameters() == null) return null;
        if (parts.size() != 1 || parts.getFirst().batches().size() != 1)
            throw new IOException("Parameterized native OBJ must contain one part and one material: " + entry.file());
        try (var reader = resources.getResourceOrThrow(id(ROOT + directory + entry.parameters())).openAsReader()) {
            var values = GsonHelper.parse(reader).getAsJsonArray("parameterV");
            var parameters = new float[values.size()];
            for (int i = 0; i < parameters.length; i++) parameters[i] = values.get(i).getAsFloat();
            return parameters;
        }
    }

    private static List<Source> loadLod(ResourceManager resources, PartResource entry, String name,
                                        List<ClientRailModelManager.Batch> originals, boolean distant) {
        String directory = distant ? "lod2/" : "lod1/";
        var texture = distant ? DISTANT_TEXTURE : LOD_TEXTURE;
        var id = id(ROOT + directory + entry.file());
        var resource = resources.getResource(id);
        if (resource.isEmpty()) {
            LoggerFactory.getLogger(NativeTurnoutModels.class).warn("Missing R11 far-detail part {}", id);
            return List.of();
        }
        try (var reader = resource.get().openAsReader()) {
            var data = ObjParser.parse(reader, id.getPath(), path ->
                    new InputStreamReader(resources.getResourceOrThrow(id(path)).open(), StandardCharsets.UTF_8));
            var model = ModelMesh.prepare(data, 0.01f, false, true);
            var renderParts = model.parts().stream().filter(part -> !part.batches().isEmpty()).toList();
            int originalSize = originals.stream().mapToInt(batch -> batch.mesh().indices().length).sum();
            if (model.triangleCount() * 3L >= originalSize || renderParts.size() != 1
                    || !renderParts.getFirst().name().equals(name))
                throw new IOException("R11 far-detail OBJ must contain one same-name part with fewer triangles: " + name);
            // LOD2 only sweeps fixed rail sections. Only tiers fitting blades need the rail profile parameters.
            float[] parameters = null;
            if (!distant) {
                parameters = readParameters(resources, directory, entry, renderParts);
                if (parameters == null && PARAMETER_PARTS.contains(name))
                    throw new IOException("Missing LOD1 rail parameters: " + name);
            }
            var result = new ArrayList<Source>();
            for (var batch : renderParts.getFirst().batches()) {
                var original = batch.mesh();
                var vertices = original.vertices().clone();
                for (int i = 1; i < vertices.length; i += 8) vertices[i] -= 0.25f;
                var mesh = new IndexedMesh(vertices, original.colors(), original.indices());
                if (name.equals("railL") || name.equals("railR")) validateFixedProfile(mesh, name);
                if (parameters != null) NativeTurnoutCurves.parameters(mesh, parameters);
                result.add(new Source(name, texture, batch.material().doubleSided(), mesh));
            }
            return List.copyOf(result);
        } catch (IOException | RuntimeException exception) {
            LoggerFactory.getLogger(NativeTurnoutModels.class).warn("Cannot load R11 far-detail part {}", id, exception);
            return List.of();
        }
    }

    private static void validateFixedProfile(IndexedMesh mesh, String name) throws IOException {
        double center = name.equals("railL") ? .74875 : -.74875;
        float min = Float.POSITIVE_INFINITY, max = Float.NEGATIVE_INFINITY; var data = mesh.vertices();
        for (int i = 0; i < data.length; i += 8) {
            min = Math.min(min,data[i+2]); max = Math.max(max,data[i+2]);
            if (Math.abs(data[i]-center) > .075001 || data[i+1] < -.176001 || data[i+1] > .000001)
                throw new IOException("Native fixed rail profile exceeds the supported 150 mm x 176 mm envelope: "+name);
        }
        if (max-min <= 1e-6f) throw new IOException("Native fixed rail source has no longitudinal extent: "+name);
    }

    static Source blade(Source source, Source rail, float length, NativeTurnoutLayout.BladeContact contact) {
        return derived(new DerivedKey(source, length, contact, null, false, null), () ->
                new Source(source.part(), source.texture(), source.doubleSided(),
                        NativeTurnoutCurves.blade(source.mesh(), rail.mesh(), length, contact)));
    }
    static Source rail(Source source, float length, NativeTurnoutLayout.RailBend bend) {
        return derived(new DerivedKey(source, length, null, bend, false, null), () ->
                new Source(source.part(), source.texture(), source.doubleSided(),
                        NativeTurnoutCurves.rail(source.mesh(), length, bend, source.part().equals("railL") ? 0.74875 : -0.74875)));
    }
    static Source fixedRail(Source source, double length, NativeTurnoutLayout.RailBend bend) {
        return derived(new DerivedKey(source,length,null,bend,true,null), () ->
                new Source(source.part(),source.texture(),source.doubleSided(),NativeTurnoutCurves.fixedRail(source.mesh(),-length/2,length/2,
                        source.part().equals("railL") ? .74875 : -.74875,bend.curve(),0,0)));
    }
    static Source generated(String name, ResourceLocation texture, IndexedMesh mesh) {
        var source = new Source(name, texture, false, mesh);
        return derived(new DerivedKey(source, 0, null, null, false, null), () -> source);
    }
    static Source slipStrip(Source source, NativeTurnoutCurves.SlipShape shape) {
        return derived(new DerivedKey(source, 0, null, null, false, shape), () ->
                new Source(source.part(), source.texture(), source.doubleSided(), NativeTurnoutCurves.slipStrip(source.mesh(), shape)));
    }
    static Source retain(Source source) {
        synchronized (NativeTurnoutModels.class) {
            var owned = OWNED.get(source);
            if (owned != null) owned.references++;
        }
        return source;
    }
    private static Source derived(DerivedKey key, Supplier<Source> build) {
        synchronized (NativeTurnoutModels.class) {
            var cached = DERIVED.get(key);
            if (cached != null) { cached.references++; return cached.source; }
        }
        // Deformation must never hold the cache monitor needed by a frame-end release.
        Source source;
        try (var stage = NativeLayoutProfile.stage(key.contact() != null
                ? "geometry/bladeDeformation" : "geometry/railOrGeneratedSource")) {
            source = build.get();
        }
        synchronized (NativeTurnoutModels.class) {
            var entry = DERIVED.get(key);
            if (entry == null) {
                entry = new DerivedSource(key, source);
                DERIVED.put(key, entry); OWNED.put(source, entry);
            }
            entry.references++;
            return entry.source;
        }
    }
    static void release(Source source) {
        synchronized (NativeTurnoutModels.class) {
            var entry = OWNED.get(source);
            if (entry == null || --entry.references > 0) return;
            DERIVED.remove(entry.key); OWNED.remove(source);
        }
        Runnable release = () -> {
            ClientRailModelManager.INSTANCE.releaseSharedPart(source.mesh());
            IrisGeometryCache.releaseMesh(source.mesh());
        };
        if (RenderSystem.isOnRenderThread()) release.run(); else RenderSystem.recordRenderCall(release::run);
    }
    static synchronized void clearDerivedSources() {
        DERIVED.clear(); OWNED.clear(); NativeTurnoutCurves.clearProfiles();
    }

    static Map<String, List<Source>> sources(List<ClientRailModelManager.Part> parts) {
        var result = new LinkedHashMap<String, List<Source>>();
        for (var part : parts) result.put(part.name(), part.batches().stream().map(batch ->
                new Source(part.name(), batch.texture(), batch.doubleSided(), batch.mesh())).toList());
        return Map.copyOf(result);
    }

    static Map<String, List<Source>> lodSources(Map<String, List<Source>> originals, Map<String, List<Source>> alternatives) {
        var sources = new LinkedHashMap<>(originals);
        sources.putAll(alternatives);
        return Map.copyOf(sources);
    }
}
