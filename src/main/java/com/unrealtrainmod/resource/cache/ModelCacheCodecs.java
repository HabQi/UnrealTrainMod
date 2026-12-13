/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.resource.cache;

import com.unrealtrainmod.compat.ir.IrModelLoader;
import com.unrealtrainmod.compat.ir.IrModelComponent;
import com.unrealtrainmod.compat.ir.IrReadout;
import com.unrealtrainmod.compat.ir.IrAnimatrix;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.model.ModelMesh;
import com.unrealtrainmod.model.ModelTexture;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache.Codec;
import com.unrealtrainmod.resource.cache.ModelCache.Reader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static com.unrealtrainmod.resource.cache.ModelCache.Reader.require;

/** Lossless, explicit layouts; references are ZIP entry names rebound to the owning package on read. */
public final class ModelCacheCodecs {
    private static final int MESH_BLOCK_BYTES = 64 * 1024;
    private static final int VERTEX_FLOATS = 8;
    private static final int VERTEX_BYTES = VERTEX_FLOATS * Float.BYTES + Integer.BYTES;

    private ModelCacheCodecs() {}

    /** Material names retain diagnostics for unused authored materials; RTM bindings are never cached. */
    public record VehicleGeometry(ModelMesh mesh, List<String> materialNames, Map<String, ModelTexture> textures,
                                  List<IrModelComponent> irComponents) {
        public VehicleGeometry {
            materialNames = List.copyOf(materialNames);
            textures = Map.copyOf(textures);
            irComponents = List.copyOf(irComponents);
        }
    }

    public static final Codec<Optional<ModelBounds>> VEHICLE_BOUNDS = codec(
            (input, asset) -> input.readBoolean() ? Optional.of(bounds(input)) : Optional.empty(),
            (output, value) -> {
                output.writeBoolean(value.isPresent());
                if (value.isPresent()) bounds(output, value.get());
            });
    public static final Codec<Map<String, ModelBounds>> PART_BOUNDS = codec((input, asset) -> {
        int count = input.count(28);
        var result = new HashMap<String, ModelBounds>();
        for (int i = 0; i < count; i++) {
            require(result.put(input.text(), bounds(input)) == null, "Duplicate bounds part");
        }
        return Map.copyOf(result);
    }, (output, value) -> {
        output.writeInt(value.size());
        for (var entry : new TreeMap<>(value).entrySet()) {
            text(output, entry.getKey());
            bounds(output, entry.getValue());
        }
    });
    public static final Codec<ModelData> MODEL_DATA = codec((input, asset) -> model(input), ModelCacheCodecs::model);
    public static final Codec<IrModelLoader.Imported> IR_SOURCE = codec((input, asset) ->
            new IrModelLoader.Imported(model(input), textures(input, asset)), (output, value) -> {
        model(output, value.model());
        textures(output, value.textures());
    });
    public static final Codec<ModelMesh> MESH = codec((input, asset) -> mesh(input), ModelCacheCodecs::mesh);
    public record TextureSize(int width, int height) {}
    public static final Codec<Map<String, TextureSize>> RAIL_TEXTURE_SIZES = codec((input, asset) -> {
        var sizes = new HashMap<String, TextureSize>();
        int count = input.count(12);
        for (int i = 0; i < count; i++) {
            var entry = input.text();
            int width = input.readInt(), height = input.readInt();
            require(width > 0 && height > 0 && (long)width * height <= Integer.MAX_VALUE / 4,
                    "Invalid rail texture size");
            require(sizes.put(entry, new TextureSize(width, height)) == null, "Duplicate rail texture");
        }
        return sizes;
    }, (output, sizes) -> {
        output.writeInt(sizes.size());
        for (var item : new TreeMap<>(sizes).entrySet()) {
            text(output, item.getKey());
            output.writeInt(item.getValue().width());
            output.writeInt(item.getValue().height());
        }
    });
    public static final Codec<IrAnimatrix> IR_ANIMATION = codec((input, asset) -> {
        int count = input.count(4);
        var tracks = new ArrayList<IrAnimatrix.Track>(count);
        for (int i = 0; i < count; i++) {
            int frames = input.count(40);
            require(frames > 0, "Empty IR animation track");
            var values = new ArrayList<IrAnimatrix.Frame>(frames);
            for (int f = 0; f < frames; f++) values.add(new IrAnimatrix.Frame(input.number(), input.number(), input.number(),
                    input.number(), input.number(), input.number(), input.number(), input.number(), input.number(), input.number()));
            tracks.add(new IrAnimatrix.Track(values));
        }
        int names = input.count(8);
        require(names > 0, "Empty IR animation");
        var groups = new HashMap<String, Integer>();
        for (int i = 0; i < names; i++) {
            String name = input.text();
            int index = input.readInt();
            require(index >= 0 && index < tracks.size(), "Invalid IR animation track index");
            require(groups.put(name, index) == null, "Duplicate IR animation alias");
        }
        return new IrAnimatrix(tracks, groups);
    }, (output, value) -> {
        output.writeInt(value.tracks().size());
        for (var track : value.tracks()) {
            output.writeInt(track.frames().size());
            for (var frame : track.frames()) {
                output.writeFloat(frame.x()); output.writeFloat(frame.y()); output.writeFloat(frame.z());
                output.writeFloat(frame.qx()); output.writeFloat(frame.qy()); output.writeFloat(frame.qz()); output.writeFloat(frame.qw());
                output.writeFloat(frame.sx()); output.writeFloat(frame.sy()); output.writeFloat(frame.sz());
            }
        }
        output.writeInt(value.groups().size());
        for (var entry : new TreeMap<>(value.groups()).entrySet()) { text(output, entry.getKey()); output.writeInt(entry.getValue()); }
    });
    public static final Codec<VehicleGeometry> VEHICLE_GEOMETRY = codec((input, asset) -> {
        var mesh = mesh(input);
        int count = input.count(4);
        var names = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) names.add(input.text());
        return new VehicleGeometry(mesh, names, textures(input, asset), irComponents(input));
    }, (output, value) -> {
        mesh(output, value.mesh());
        output.writeInt(value.materialNames().size());
        for (var name : value.materialNames()) text(output, name);
        textures(output, value.textures());
        irComponents(output, value.irComponents());
    });

    private static List<IrModelComponent> irComponents(Reader input) throws IOException {
        int count = input.count(96);
        var result = new ArrayList<IrModelComponent>(count);
        var roles = VehiclePartRole.values();
        var kinds = IrModelComponent.Kind.values();
        for (int i = 0; i < count; i++) {
            String key = input.text();
            int role = input.readUnsignedByte(), kind = input.readUnsignedByte();
            require(role < roles.length && kind < kinds.length, "Invalid IR component type");
            int objectCount = input.count(4);
            require(objectCount > 0, "Empty IR component");
            var objects = new ArrayList<String>(objectCount);
            for (int n = 0; n < objectCount; n++) objects.add(input.text());
            String group = input.text();
            var pivot = vector(input);
            var axis = vector(input);
            float degrees = input.number();
            var translation = vector(input);
            float offset = input.number();
            boolean invert = input.readBoolean(), hide = input.readBoolean();
            float diameter = input.number();
            int readout = input.readUnsignedByte();
            require(readout == 255 || readout < IrReadout.values().length, "Invalid IR readout");
            require(kinds[kind] != IrModelComponent.Kind.GAUGE || readout != 255, "Missing IR gauge readout");
            float rangeMin = input.number(), rangeMax = input.number();
            require(rangeMin != rangeMax, "Empty IR gauge range");
            require(kinds[kind] != IrModelComponent.Kind.WHEEL || diameter > 0, "Invalid IR wheel diameter");
            result.add(new IrModelComponent(key, roles[role], kinds[kind], objects, group, pivot, axis,
                    degrees, translation, offset, invert, hide, diameter,
                    readout == 255 ? null : IrReadout.values()[readout], rangeMin, rangeMax));
        }
        return List.copyOf(result);
    }

    private static void irComponents(DataOutputStream output, List<IrModelComponent> components) throws IOException {
        output.writeInt(components.size());
        for (var component : components) {
            text(output, component.key());
            output.writeByte(component.role().ordinal()); output.writeByte(component.kind().ordinal());
            output.writeInt(component.objects().size());
            for (var name : component.objects()) text(output, name);
            text(output, component.controlGroup());
            vector(output, component.pivot()); vector(output, component.axis());
            output.writeFloat(component.degrees()); vector(output, component.translation());
            output.writeFloat(component.offset());
            output.writeBoolean(component.invert()); output.writeBoolean(component.hide());
            output.writeFloat(component.diameter());
            output.writeByte(component.readout() == null ? 255 : component.readout().ordinal());
            output.writeFloat(component.rangeMin()); output.writeFloat(component.rangeMax());
        }
    }

    private static TrackVector vector(Reader input) throws IOException {
        double x = input.readDouble(), y = input.readDouble(), z = input.readDouble();
        require(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z), "Non-finite IR component vector");
        return new TrackVector(x, y, z);
    }

    private static void vector(DataOutputStream output, TrackVector value) throws IOException {
        output.writeDouble(value.x()); output.writeDouble(value.y()); output.writeDouble(value.z());
    }

    @FunctionalInterface
    private interface Decoder<T> { T read(Reader input, PackageAsset asset) throws IOException; }
    @FunctionalInterface
    private interface Encoder<T> { void write(DataOutputStream output, T value) throws IOException; }

    private static <T> Codec<T> codec(Decoder<T> decoder, Encoder<T> encoder) {
        return new Codec<>() {
            @Override public T read(Reader input, PackageAsset asset) throws IOException { return decoder.read(input, asset); }
            @Override public void write(DataOutputStream output, T value) throws IOException { encoder.write(output, value); }
        };
    }

    static void text(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static ModelBounds bounds(Reader input) throws IOException {
        var value = new ModelBounds(input.number(), input.number(), input.number(),
                input.number(), input.number(), input.number());
        require(value.minX() <= value.maxX() && value.minY() <= value.maxY() && value.minZ() <= value.maxZ(),
                "Invalid model bounds");
        return value;
    }

    private static void bounds(DataOutputStream output, ModelBounds value) throws IOException {
        output.writeFloat(value.minX()); output.writeFloat(value.minY()); output.writeFloat(value.minZ());
        output.writeFloat(value.maxX()); output.writeFloat(value.maxY()); output.writeFloat(value.maxZ());
    }

    private static ModelData.Material material(Reader input) throws IOException {
        String name = input.text();
        float red = input.number(), green = input.number(), blue = input.number(), alpha = input.number();
        String texture = input.readBoolean() ? input.text() : null;
        return new ModelData.Material(name, red, green, blue, alpha, texture, input.readBoolean());
    }

    private static void material(DataOutputStream output, ModelData.Material value) throws IOException {
        text(output, value.name());
        output.writeFloat(value.red()); output.writeFloat(value.green()); output.writeFloat(value.blue());
        output.writeFloat(value.alpha());
        output.writeBoolean(value.texture() != null);
        if (value.texture() != null) text(output, value.texture());
        output.writeBoolean(value.doubleSided());
    }

    private static ModelData model(Reader input) throws IOException {
        int materialCount = input.count(22);
        var materials = new ArrayList<ModelData.Material>(materialCount);
        for (int i = 0; i < materialCount; i++) materials.add(material(input));
        int partCount = input.count(18);
        var parts = new ArrayList<ModelData.Part>(partCount);
        for (int i = 0; i < partCount; i++) {
            String name = input.text();
            boolean visible = input.readBoolean(), smooth = input.readBoolean();
            float facet = input.number();
            int vertexCount = input.count(12);
            var positions = new ArrayList<ModelData.Position>(vertexCount);
            for (int v = 0; v < vertexCount; v++) {
                positions.add(new ModelData.Position(input.number(), input.number(), input.number()));
            }
            int faceCount = input.count(9);
            var faces = new ArrayList<ModelData.Face>(faceCount);
            for (int f = 0; f < faceCount; f++) {
                int corners = input.count(16);
                // MQO can retain two-corner edges; ModelMesh skips those when generating triangles.
                require(corners >= 2 && corners <= Integer.MAX_VALUE / 3, "Invalid face corner count");
                int material = input.readInt();
                require(material >= -1 && material < materialCount, "Invalid face material");
                int[] indices = new int[corners], colors = new int[corners];
                float[] uv = new float[corners * 2];
                for (int c = 0; c < corners; c++) indices[c] = checkedIndex(input.readInt(), vertexCount);
                for (int c = 0; c < uv.length; c++) uv[c] = input.number();
                for (int c = 0; c < corners; c++) colors[c] = input.readInt();
                float[] normals = null;
                if (input.readBoolean()) {
                    normals = new float[corners * 3];
                    for (int n = 0; n < normals.length; n++) normals[n] = input.number();
                }
                faces.add(new ModelData.Face(indices, uv, colors, material, normals));
            }
            parts.add(new ModelData.Part(name, visible, smooth, facet, positions, faces));
        }
        return new ModelData(materials, parts);
    }

    private static void model(DataOutputStream output, ModelData value) throws IOException {
        output.writeInt(value.materials().size());
        for (var material : value.materials()) material(output, material);
        output.writeInt(value.parts().size());
        for (var part : value.parts()) {
            text(output, part.name());
            output.writeBoolean(part.visible()); output.writeBoolean(part.smooth()); output.writeFloat(part.facet());
            output.writeInt(part.positions().size());
            for (var position : part.positions()) {
                output.writeFloat(position.x()); output.writeFloat(position.y()); output.writeFloat(position.z());
            }
            output.writeInt(part.faces().size());
            for (var face : part.faces()) {
                output.writeInt(face.indices().length);
                output.writeInt(face.material());
                for (int index : face.indices()) output.writeInt(index);
                for (float uv : face.uv()) output.writeFloat(uv);
                for (int color : face.colors()) output.writeInt(color);
                output.writeBoolean(face.normals() != null);
                if (face.normals() != null) for (float normal : face.normals()) output.writeFloat(normal);
            }
        }
    }

    private static int checkedIndex(int index, int vertices) throws IOException {
        require(index >= 0 && index < vertices, "Index outside vertex array");
        return index;
    }

    private static ModelMesh mesh(Reader input) throws IOException {
        int triangles = input.readInt(), fanFallbacks = input.readInt();
        require(triangles > 0 && fanFallbacks >= 0, "Invalid mesh counts");
        int partCount = input.count(9);
        var parts = new ArrayList<ModelMesh.Part>(partCount);
        var block = ByteBuffer.allocate(MESH_BLOCK_BYTES).order(ByteOrder.BIG_ENDIAN);
        long actualTriangles = 0;
        for (int p = 0; p < partCount; p++) {
            String name = input.text();
            boolean visible = input.readBoolean();
            int batchCount = input.count(34);
            var batches = new ArrayList<ModelMesh.Batch>(batchCount);
            for (int b = 0; b < batchCount; b++) {
                int materialIndex = input.readInt();
                require(materialIndex >= -1, "Invalid mesh material index");
                var material = material(input);
                var mesh = readMeshBatch(input, block);
                actualTriangles += mesh.indices().length / 3;
                batches.add(new ModelMesh.Batch(materialIndex, material, mesh));
            }
            parts.add(new ModelMesh.Part(name, visible, List.copyOf(batches)));
        }
        require(actualTriangles == triangles, "Mesh triangle count mismatch");
        return new ModelMesh(List.copyOf(parts), triangles, fanFallbacks);
    }

    private static IndexedMesh readMeshBatch(Reader input, ByteBuffer block) throws IOException {
        int vertexCount = input.count(VERTEX_BYTES);
        require(vertexCount <= Integer.MAX_VALUE / VERTEX_FLOATS, "Invalid mesh vertex count");
        float[] vertices = new float[vertexCount * VERTEX_FLOATS];
        int[] colors = new int[vertexCount];
        // v5 interleaves eight floats and one ARGB int for each vertex.
        for (int first = 0; first < vertexCount;) {
            int count = Math.min(vertexCount - first, block.capacity() / VERTEX_BYTES);
            readBlock(input, block, count * VERTEX_BYTES);
            int end = first + count;
            for (int vertex = first; vertex < end; vertex++) {
                int offset = vertex * VERTEX_FLOATS;
                for (int axis = 0; axis < VERTEX_FLOATS; axis++) {
                    float number = block.getFloat();
                    require(Float.isFinite(number), "Non-finite number");
                    vertices[offset + axis] = number;
                }
                colors[vertex] = block.getInt();
            }
            first = end;
        }

        int indexCount = input.count(Integer.BYTES);
        require(indexCount % 3 == 0, "Incomplete triangle indices");
        int[] indices = new int[indexCount];
        for (int first = 0; first < indexCount;) {
            int count = Math.min(indexCount - first, block.capacity() / Integer.BYTES);
            readBlock(input, block, count * Integer.BYTES);
            int end = first + count;
            for (int index = first; index < end; index++) {
                indices[index] = checkedIndex(block.getInt(), vertexCount);
            }
            first = end;
        }
        return new IndexedMesh(vertices, colors, indices);
    }

    private static void readBlock(Reader input, ByteBuffer block, int bytes) throws IOException {
        input.readFully(block.array(), 0, bytes);
        block.clear().limit(bytes);
    }

    private static void mesh(DataOutputStream output, ModelMesh value) throws IOException {
        var block = ByteBuffer.allocate(MESH_BLOCK_BYTES).order(ByteOrder.BIG_ENDIAN);
        output.writeInt(value.triangleCount()); output.writeInt(value.fanFallbackCount());
        output.writeInt(value.parts().size());
        for (var part : value.parts()) {
            text(output, part.name()); output.writeBoolean(part.visible());
            output.writeInt(part.batches().size());
            for (var batch : part.batches()) {
                output.writeInt(batch.materialIndex());
                material(output, batch.material());
                writeMeshBatch(output, block, batch.mesh());
            }
        }
    }

    private static void writeMeshBatch(DataOutputStream output, ByteBuffer block, IndexedMesh mesh) throws IOException {
        float[] vertices = mesh.vertices();
        int[] colors = mesh.colors();
        output.writeInt(colors.length);
        for (int vertex = 0; vertex < colors.length; vertex++) {
            if (block.remaining() < VERTEX_BYTES) writeBlock(output, block);
            int offset = vertex * VERTEX_FLOATS;
            for (int axis = 0; axis < VERTEX_FLOATS; axis++) {
                block.putInt(Float.floatToIntBits(vertices[offset + axis]));
            }
            block.putInt(colors[vertex]);
        }
        writeBlock(output, block);
        output.writeInt(mesh.indices().length);
        for (int index : mesh.indices()) {
            if (!block.hasRemaining()) writeBlock(output, block);
            block.putInt(index);
        }
        writeBlock(output, block);
    }

    private static void writeBlock(DataOutputStream output, ByteBuffer block) throws IOException {
        output.write(block.array(), 0, block.position());
        block.clear();
    }

    private static Map<String, ModelTexture> textures(Reader input, PackageAsset asset) throws IOException {
        int count = input.count(9);
        var textures = new HashMap<String, ModelTexture>();
        for (int i = 0; i < count; i++) {
            String name = input.text(), entry = input.text();
            var texture = new ModelTexture(new PackageAsset(asset.archive(), entry), input.readBoolean());
            require(textures.put(name, texture) == null, "Duplicate texture binding");
        }
        return Map.copyOf(textures);
    }

    private static void textures(DataOutputStream output, Map<String, ModelTexture> value) throws IOException {
        output.writeInt(value.size());
        for (var entry : new TreeMap<>(value).entrySet()) {
            text(output, entry.getKey()); text(output, entry.getValue().asset().entry());
            output.writeBoolean(entry.getValue().alphaBlend());
        }
    }
}
