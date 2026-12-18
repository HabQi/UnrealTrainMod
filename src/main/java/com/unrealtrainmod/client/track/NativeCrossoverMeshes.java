/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.*;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Shared moving meshes and world-local fixed chunk slices, independent of the GPU backend. */
final class NativeCrossoverMeshes implements AutoCloseable {
    private record Key(NativeCrossoverLayout.Kind kind, double scale, List<NativeCrossoverLayout.Path> paths, List<NativeTurnoutLayout.Part> rails, List<NativeCrossoverGeometry.Rail> connections,
                       List<NativeDiamondLayout.Part> fixedParts, List<NativeCrossoverLayout.Sleeper> sleepers, List<Source> resources) {}
    private static final Map<Key,Shared> SHAPES = new HashMap<>();
    private record Placement(String source, long x, long y, long z, long yaw) {}
    record FixedGeometry(Map<String, IndexedMesh> meshes, List<NativeCrossoverLayout.Sleeper> sleepers) {}

    private static final class Shared {
        final Map<String, IndexedMesh> blades;
        int references;
        Shared(NativeCrossoverLayout layout, Map<String,List<Source>> originals) {
            var movingMeshes = new LinkedHashMap<String, IndexedMesh>();
            for (int control = 0; control < layout.kind().controls().size(); control++) {
                var core = layout.switches().get(layout.kind().controls().get(control));
                var moving = NativeTurnoutMeshes.prepare(core, originals);
                try {
                    for (int i = 0; i < core.parts().size(); i++) movingMeshes.put(bladeName(control, i),
                            NativeTurnoutMeshes.join(moving.get(core.parts().get(i)).stream().map(Source::mesh).toList()));
                } finally { NativeTurnoutMeshes.release(moving); }
            }
            blades = Map.copyOf(movingMeshes);
        }
    }

    FixedGeometry bakeFixed() {
        return bakeFixed(null);
    }
    private FixedGeometry bakeFixed(Map<Long, TurnoutParts> rigid) {
        var fixed = new LinkedHashMap<String,IndexedMesh>();
        var kept = new ArrayList<NativeCrossoverLayout.Sleeper>();
        var output = new RailMeshAccumulator(layout.origin()); var position = new Vector3f(); var normal = new Vector3f();
        try (var stage = NativeLayoutProfile.stage("geometry/"+layout.kind().label()+"Sleepers")) {
            var seen = new HashSet<Placement>();
            var identities = new HashMap<String,String>(); double unit = 1e-6*layout.scale();
            for (var sleeper : layout.sleepers()) {
                var center = sleeper.center(); double scale = layout.scale();
                var parts = originals.get(sleeper.name());
                if (parts == null) throw new IllegalArgumentException("Missing native r11 part: "+sleeper.name());
                String identity = identities.computeIfAbsent(sleeper.name(),name -> NativeSourceIdentity.group(originals.get(name)));
                double yaw = Math.atan2(Math.sin(sleeper.yaw()),Math.cos(sleeper.yaw()));
                if (!seen.add(new Placement(identity,Math.round(center.x()/unit),Math.round(center.y()/unit),
                        Math.round(center.z()/unit),Math.round(yaw/1e-6)))) continue;
                kept.add(sleeper);
                var transform = new Matrix4f().translation((float)center.x(),(float)center.y(),(float)center.z())
                        .rotateY((float)sleeper.yaw()).translate(0,0,(float)(-.25*scale)).scale((float)scale);
                for (var source : parts) if (!capture(rigid, source, transform))
                    NativeTurnoutMeshes.append(output,source,source.mesh(),transform,position,normal);
            }
            if (stage != null) { stage.value("sourceInstances",layout.sleepers().size()); stage.value("keptInstances",kept.size()); stage.value("removedInstances",layout.sleepers().size()-kept.size()); }
            fixed.put("sleepers",NativeTurnoutMeshes.concatenate(output.finish().batches().stream().map(RailTrackMeshData.Batch::mesh).toList()));
        }
        var groups = new LinkedHashMap<String,RailMeshAccumulator>(); var zero = new TrackVector(0,0,0);
        try (var stage = NativeLayoutProfile.stage("geometry/"+layout.kind().label()+"FixedHardware")) {
            for (var part : layout.fixedParts()) {
                var parts = originals.get(part.name());
                if (parts == null) throw new IllegalArgumentException("Missing native r11 part: "+part.name());
                var target = groups.computeIfAbsent(part.name(),name -> new RailMeshAccumulator(layout.origin()));
                var transform = part.transform(zero,layout.scale());
                for (var source : parts) {
                    var mesh = NativeDiamondRenderState.mesh(part,source);
                    if (mesh == source.mesh() && capture(rigid, source, transform)) continue;
                    NativeTurnoutMeshes.append(target,source,mesh,transform,position,normal);
                }
            }
            groups.forEach((name,group) -> fixed.put(name,NativeTurnoutMeshes.concatenate(group.finish().batches().stream().map(RailTrackMeshData.Batch::mesh).toList())));
        }
        var railLayout = new NativeTurnoutLayout(zero,layout.scale(),layout.fixedRails(),0);
        var prepared = NativeTurnoutMeshes.prepare(railLayout,originals);
        try { fixed.put("turnout_rails",NativeTurnoutMeshes.concatenate(NativeTurnoutMeshes.build(railLayout,prepared,null,false,0)
                .batches().stream().map(RailTrackMeshData.Batch::mesh).toList())); }
        finally { NativeTurnoutMeshes.release(prepared); }
        var connections = new RailMeshAccumulator(zero);
        try (var stage = NativeLayoutProfile.stage("geometry/"+layout.kind().label()+"ConnectionSweep")) {
            for (var rail : layout.connections()) {
                double center = rail.side()*NativeCrossoverLayout.RAIL, start = -rail.length()/2, end = rail.length()/2;
                var transform = new Matrix4f().translation((float)rail.position().x(),(float)rail.position().y(),(float)rail.position().z())
                        .rotateY((float)rail.yaw()).translate((float)(-center*layout.scale()),0,(float)(-start*layout.scale())).scale((float)layout.scale());
                for (var source : originals.get(rail.side() > 0 ? "railL" : "railR")) {
                    var mesh = NativeTurnoutCurves.fixedRail(source.mesh(),start,end,center,rail.curve(),rail.startMiter(),rail.endMiter());
                    NativeTurnoutMeshes.append(connections,source,mesh,transform,position,normal);
                }
            }
            fixed.put("connections",NativeTurnoutMeshes.concatenate(connections.finish().batches().stream().map(RailTrackMeshData.Batch::mesh).toList()));
        }
        return new FixedGeometry(fixed, List.copyOf(kept));
    }
    private final NativeCrossoverLayout layout;
    private final Map<String, List<Source>> originals;
    private final ResourceLocation texture;
    private final Key key;
    private final Shared shared;
    private final Map<String,List<Source>> sources = new LinkedHashMap<>();
    private final Map<Long,TrackPreparation.Mesh> chunks = new LinkedHashMap<>();
    private boolean closed;
    NativeCrossoverMeshes(NativeCrossoverLayout layout, ClientRailModelManager.Model model) {
        this(layout, NativeTurnoutModels.sources(model.parts()));
    }
    NativeCrossoverMeshes(NativeCrossoverLayout layout, Map<String,List<Source>> originals) {
        this(layout, originals, true);
    }

    static Map<Long, TrackPreparation.Mesh> distantChunks(NativeCrossoverLayout layout, Map<String,List<Source>> originals) {
        if (originals.isEmpty()) return Map.of();
        try (var meshes = new NativeCrossoverMeshes(layout, originals, false)) {
            meshes.prepareChunks();
            return meshes.chunkData();
        }
    }

    private NativeCrossoverMeshes(NativeCrossoverLayout layout, Map<String,List<Source>> originals, boolean moving) {
        this.originals = originals;
        this.layout = layout;
        // All R11 parts in a tier share one atlas, including joined blades and clipped fixed chunks.
        texture = originals.get("railL").getFirst().texture();
        if (!moving) { key = null; shared = null; return; }
        var names = new HashSet<String>();
        layout.sleepers().forEach(part -> names.add(part.name())); layout.fixedParts().forEach(part -> names.add(part.name()));
        names.addAll(List.of("railL","railR","L1","R1"));
        var resources = originals.entrySet().stream().filter(entry -> names.contains(entry.getKey()))
                .sorted(Map.Entry.comparingByKey()).flatMap(entry -> entry.getValue().stream()).toList();
        key = new Key(layout.kind(),layout.scale(),layout.paths(),layout.fixedRails(),layout.connections(),layout.fixedParts(),layout.sleepers(),resources);
        Shared cached;
        synchronized (SHAPES) {
            cached = SHAPES.get(key);
            if (cached != null) cached.references++;
        }
        if (cached == null) {
            var built = new Shared(layout, originals);
            synchronized (SHAPES) {
                cached = SHAPES.get(key);
                if (cached == null) { cached = built; SHAPES.put(key, cached); }
                cached.references++;
            }
        }
        shared = cached;
        try {
            shared.blades.forEach((name,mesh) -> sources.put(name,List.of(NativeTurnoutModels.generated(name,texture,mesh))));
        } catch (RuntimeException | Error failure) { close(); throw failure; }
    }
    Map<String,List<Source>> sources() { return sources; }
    Map<Long,TrackPreparation.Mesh> chunkData() { return Map.copyOf(chunks); }
    Map<String, IndexedMesh> blades() { return shared.blades; }
    private static String bladeName(int control, int part) { return "crossover_blade_"+control+"_part_"+part; }
    Map<String,NativeTurnoutLayout> switches() {
        var result = new LinkedHashMap<String,NativeTurnoutLayout>();
        for (int control = 0; control < layout.kind().controls().size(); control++) {
            String name = layout.kind().controls().get(control); var core = layout.switches().get(name);
            var parts = new ArrayList<NativeTurnoutLayout.Part>();
            for (int i = 0; i < core.parts().size(); i++) {
                var part = core.parts().get(i);
                // Mesh deformation is already cached; preserve the ordinary turnout's linked motion and source origin.
                parts.add(new NativeTurnoutLayout.Part(bladeName(control,i),part.position(),part.yaw(),part.pitch(),part.localX(),part.localZ(),
                        0,0,null,null,null,part.motion()));
            }
            result.put(name,new NativeTurnoutLayout(core.origin(),core.scale(),parts,0));
        }
        return result;
    }

    RailTrackMeshData buildWhole() {
        var out = new RailMeshAccumulator(layout.origin());
        for (var mesh : bakeFixed().meshes().values()) out.append(texture,false,mesh,(index,values) -> {
            int offset = index*8; for (int i = 0; i < 8; i++) values.add(mesh.vertices()[offset+i]);
        });
        return out.finish();
    }
    private TrackVector chunkOrigin(long chunk) {
        return new TrackVector(ChunkPos.getX(chunk)*16.0,Math.floor(layout.origin().y()/16)*16,ChunkPos.getZ(chunk)*16.0);
    }
    private static final class ChunkData {
        final TrackVector origin, offset;
        final FloatArrayList vertices = new FloatArrayList(); final IntArrayList colors = new IntArrayList(), indices = new IntArrayList();
        private final Int2IntOpenHashMap sourceVertices = new Int2IntOpenHashMap();
        private int sourceGroup = -1;

        ChunkData(TrackVector origin, TrackVector layoutOrigin) {
            this.origin = origin; offset = NativeRailCurve.add(layoutOrigin,origin,-1);
            sourceVertices.defaultReturnValue(-1);
        }

        void sourceTriangle(int group, float[] data, int a, int b, int c) {
            if (degenerate(data, a, data, b, data, c)) return;
            if (sourceGroup != group) {
                sourceGroup = group;
                sourceVertices.clear();
            }
            indices.add(sourceVertex(data, a));
            indices.add(sourceVertex(data, b));
            indices.add(sourceVertex(data, c));
        }

        private int sourceVertex(float[] data, int start) {
            int original = start / 8;
            int index = sourceVertices.get(original);
            if (index == -1) {
                index = vertex(data, start);
                sourceVertices.put(original, index);
            }
            return index;
        }

        void clippedPolygon(List<float[]> polygon) {
            float[] first = polygon.getFirst();
            int firstIndex = -1, previousIndex = -1;
            for (int i = 2; i < polygon.size(); i++) {
                float[] previous = polygon.get(i - 1), current = polygon.get(i);
                if (degenerate(first, 0, previous, 0, current, 0)) {
                    previousIndex = -1;
                    continue;
                }
                if (firstIndex == -1) firstIndex = vertex(first, 0);
                if (previousIndex == -1) previousIndex = vertex(previous, 0);
                int currentIndex = vertex(current, 0);
                indices.add(firstIndex);
                indices.add(previousIndex);
                indices.add(currentIndex);
                previousIndex = currentIndex;
            }
        }

        private static boolean degenerate(float[] a, int ai, float[] b, int bi, float[] c, int ci) {
            double ux = b[bi]-a[ai], uy = b[bi+1]-a[ai+1], uz = b[bi+2]-a[ai+2];
            double vx = c[ci]-a[ai], vy = c[ci+1]-a[ai+1], vz = c[ci+2]-a[ai+2];
            double nx = uy*vz-uz*vy, ny = uz*vx-ux*vz, nz = ux*vy-uy*vx;
            return nx*nx+ny*ny+nz*nz < 1e-22;
        }
        private int vertex(float[] data, int index) {
            int added = colors.size();
            colors.add(0xFFFFFFFF);
            vertices.add((float)(data[index]+offset.x())); vertices.add((float)(data[index+1]+offset.y())); vertices.add((float)(data[index+2]+offset.z()));
            for (int i = 3; i < 8; i++) vertices.add(data[index+i]);
            return added;
        }
        IndexedMesh mesh() { return new IndexedMesh(vertices.toFloatArray(),colors.toIntArray(),indices.toIntArray()); }
    }
    /** World models need chunk ownership; whole-model icons do not. */
    void prepareChunks() {
        var rigid = new LinkedHashMap<Long, TurnoutParts>();
        var residual = partition(bakeFixed(TurnoutParts.ENABLED ? rigid : null).meshes(), "ChunkClipping");
        residual.forEach((key, data) -> chunks.put(key, new TrackPreparation.Mesh(null, null, data)));
        rigid.forEach((key, parts) -> {
            var data = residual.get(key);
            if (data == null) data = new RailMeshAccumulator(chunkOrigin(key)).finish();
            chunks.put(key, parts.finish(data));
        });
    }

    private boolean capture(Map<Long, TurnoutParts> rigid, Source source, Matrix4f local) {
        if (rigid == null || source.doubleSided() || !source.texture().equals(texture)) return false;
        // The clipping path uses a white atlas. Preserve it for coloured or boundary-crossing sources.
        for (int color : source.mesh().colors()) if (color != -1) return false;
        var key = NativeTurnoutMeshes.singleChunk(layout.origin(), local, source);
        if (key == null) return false;
        var base = chunkOrigin(key);
        var origin = layout.origin();
        var matrix = new Matrix4f(local).translateLocal((float)(origin.x()-base.x()),
                (float)(origin.y()-base.y()), (float)(origin.z()-base.z()));
        return rigid.computeIfAbsent(key, ignored -> new TurnoutParts()).capture(source, matrix);
    }

    private Map<Long,RailTrackMeshData> partition(Map<String,IndexedMesh> groups, String label) {
        try (var stage = NativeLayoutProfile.stage("geometry/"+layout.kind().label()+label)) {
            var builders = new Long2ObjectLinkedOpenHashMap<ChunkData>(); var origin = layout.origin();
            var polygon = List.of(new float[8],new float[8],new float[8]);
            long directTriangles = 0, boundaryTriangles = 0, outputTriangles = 0, maxTriangleChunks = 0;
            int sourceGroup = 0;
            for (var group : groups.entrySet()) {
                var mesh = group.getValue();
                validateBounds(group.getKey(),mesh);
                var data = mesh.vertices(); var indices = mesh.indices();
                for (int triangle = 0; triangle < indices.length; triangle += 3) {
                    int a = indices[triangle]*8, b = indices[triangle+1]*8, c = indices[triangle+2]*8;
                    double minX = Math.min(data[a],Math.min(data[b],data[c])), maxX = Math.max(data[a],Math.max(data[b],data[c]));
                    double minZ = Math.min(data[a+2],Math.min(data[b+2],data[c+2])), maxZ = Math.max(data[a+2],Math.max(data[b+2],data[c+2]));
                    int firstX = (int)Math.floor((origin.x()+minX)/16), lastX = (int)Math.floor((origin.x()+maxX)/16);
                    int firstZ = (int)Math.floor((origin.z()+minZ)/16), lastZ = (int)Math.floor((origin.z()+maxZ)/16);
                    maxTriangleChunks = Math.max(maxTriangleChunks,((long)lastX-firstX+1)*((long)lastZ-firstZ+1));
                    if (firstX == lastX && firstZ == lastZ) {
                        chunk(builders,firstX,firstZ).sourceTriangle(sourceGroup,data,a,b,c);
                        directTriangles++;
                        continue;
                    }
                    boundaryTriangles++;
                    System.arraycopy(data,a,polygon.get(0),0,8);
                    System.arraycopy(data,b,polygon.get(1),0,8);
                    System.arraycopy(data,c,polygon.get(2),0,8);
                    for (long x = firstX; x <= lastX; x++) for (long z = firstZ; z <= lastZ; z++) {
                        double left = x*16.0-origin.x(), right = (x+1)*16.0-origin.x();
                        double near = z*16.0-origin.z(), far = (z+1)*16.0-origin.z();
                        List<float[]> clipped = polygon;
                        if (minX < left) clipped = clip(clipped,0,left,true);
                        if (maxX > right) clipped = clip(clipped,0,right,false);
                        if (minZ < near) clipped = clip(clipped,2,near,true);
                        if (maxZ > far) clipped = clip(clipped,2,far,false);
                        if (clipped.size() < 3) continue;
                        chunk(builders,(int)x,(int)z).clippedPolygon(clipped);
                    }
                }
                sourceGroup++;
            }
            var result = new LinkedHashMap<Long,RailTrackMeshData>();
            for (var entry : builders.long2ObjectEntrySet()) {
                var chunk = entry.getValue(); var out = new RailMeshAccumulator(chunk.origin); var mesh = chunk.mesh();
                outputTriangles += mesh.indices().length/3;
                out.append(texture,false,mesh,(index,values) -> { int offset = index*8; for (int i = 0; i < 8; i++) values.add(mesh.vertices()[offset+i]); });
                result.put(entry.getLongKey(),out.finish());
            }
            if (stage != null) {
                stage.value("chunks",result.size()); stage.value("sourceTriangles",directTriangles+boundaryTriangles);
                stage.value("directTriangles",directTriangles); stage.value("boundaryTriangles",boundaryTriangles); stage.value("outputTriangles",outputTriangles);
                stage.value("maxTriangleChunks",maxTriangleChunks);
            }
            return Map.copyOf(result);
        }
    }
    private void validateBounds(String group, IndexedMesh mesh) {
        var origin = layout.origin(); var bounds = layout.bounds(); double margin = .01*layout.scale();
        double minX = bounds.minX-origin.x()-margin, maxX = bounds.maxX-origin.x()+margin;
        double minZ = bounds.minZ-origin.z()-margin, maxZ = bounds.maxZ-origin.z()+margin;
        var data = mesh.vertices();
        for (int i = 0; i < data.length; i += 8) {
            double x = data[i], y = data[i+1], z = data[i+2];
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || x < minX || x > maxX || z < minZ || z > maxZ)
                throw new IllegalArgumentException("Invalid crossover geometry before chunk clipping: group="+group+", vertex="+i/8
                        +", position=["+x+","+y+","+z+"], x=["+minX+","+maxX+"], z=["+minZ+","+maxZ+"]");
        }
    }
    private ChunkData chunk(Long2ObjectLinkedOpenHashMap<ChunkData> builders, int x, int z) {
        long key = ChunkPos.asLong(x,z); var result = builders.get(key);
        if (result == null) {
            result = new ChunkData(chunkOrigin(key),layout.origin()); builders.put(key,result);
        }
        return result;
    }
    private static List<float[]> clip(List<float[]> input, int axis, double boundary, boolean positive) {
        return NativePlanarGeometry.clip(input,axis == 0 ? 1 : 0,axis == 2 ? 1 : 0,boundary,positive);
    }
    static void appendData(RailMeshAccumulator output, TrackVector origin, RailTrackMeshData data) {
        var offset = new Matrix4f().translation((float)(data.origin().x()-origin.x()),(float)(data.origin().y()-origin.y()),(float)(data.origin().z()-origin.z()));
        var position = new Vector3f(); var normal = new Vector3f();
        for (var batch : data.batches()) {
            var source = new Source("scissors_global",batch.texture(),batch.doubleSided(),batch.mesh());
            NativeTurnoutMeshes.append(output,source,source.mesh(),offset,position,normal);
        }
    }
    @Override public void close() {
        if (closed) return; closed = true;
        for (var group : sources.values()) for (var source : group) NativeTurnoutModels.release(source);
        sources.clear(); chunks.clear();
        if (shared != null) synchronized (SHAPES) { if (--shared.references == 0) SHAPES.remove(key); }
    }
}
