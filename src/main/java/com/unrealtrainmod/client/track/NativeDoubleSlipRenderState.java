/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.assembly.SwitchPosition;
import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout.Blade;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout.Control;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.RailMeshAccumulator;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import static com.unrealtrainmod.track.assembly.TrackAssemblyDefinition.DOUBLE_SLIP_MACHINE_ONE;
import static com.unrealtrainmod.track.assembly.TrackAssemblyDefinition.DOUBLE_SLIP_MACHINE_TWO;
import static com.unrealtrainmod.track.assembly.TrackAssemblyDefinition.DOUBLE_SLIP_MACHINE_THREE;
import static com.unrealtrainmod.track.assembly.TrackAssemblyDefinition.DOUBLE_SLIP_MACHINE_FOUR;
import static com.unrealtrainmod.track.mesh.NativeRailCurve.add;
import static com.unrealtrainmod.track.mesh.NativeRailCurve.dot;

/** Preparation and ownership for slip rails. World submission uses the ordinary native turnout caches. */
public final class NativeDoubleSlipRenderState implements AutoCloseable {
    final NativeDoubleSlipLayout layout;
    final Map<String, NativeTurnoutRenderState> machines = new LinkedHashMap<>();
    final Map<Long, TrackPreparation.Mesh> fixed;
    final Map<Long, TrackPreparation.Mesh> fixedLod, distant;
    NativeTurnoutLoading.Trace loading;

    NativeDoubleSlipRenderState(NativeDoubleSlipLayout base, ClientRailModelManager.Model model) {
        loading = NativeTurnoutLoading.current();
        var originals = NativeTurnoutModels.sources(model.parts());
        var alternatives = model.nativeLod();
        var preparedGeometry = NativeDoubleSlipFittingMeshes.prepare(base,originals,TurnoutParts.ENABLED);
        layout = preparedGeometry.layout();
        var fittings = preparedGeometry.sources();
        fixed = bakeChunks(originals, fittings);
        fixedLod = alternatives.isEmpty() ? fixed : bakeChunks(NativeTurnoutModels.lodSources(originals, alternatives),
                NativeDoubleSlipFittingMeshes.lod(layout, fittings, alternatives));
        var proxy = model.nativeDistant();
        distant = proxy.isEmpty() ? Map.of() : bakeChunks(proxy, NativeDoubleSlipFittingMeshes.lod(layout, fittings, proxy));
        try {
            for (var machine : machineControls(layout)) try (var prepared = new PreparedMachine(layout, machine, originals, alternatives)) {
                machines.put(machine.name(), new NativeTurnoutRenderState(prepared.layout, prepared.sources, prepared.alternatives,
                        TrackStaticBuffers.WORLD));
            }
        } catch (RuntimeException | Error failure) { close(); throw failure; }
    }

    private Map<Long,TrackPreparation.Mesh> bakeChunks(Map<String,List<Source>> originals, List<Source> fittings) {
        var chunks = new LinkedHashMap<Long, RailMeshAccumulator>();
        var position = new Vector3f(); var normal = new Vector3f();
        bakeFixed(layout,originals,fittings,layout.origin(),(sources,matrix) -> {
            String part = sources.getFirst().part();
            double limit = 10*layout.scale();
            boolean split = part.startsWith("guard");
            var owners = split ? NativeTurnoutMeshes.meshChunks(layout.origin(),matrix,sources,limit)
                    : List.of(NativeTurnoutMeshes.meshOwner(layout.origin(),matrix,sources,limit));
            for (long chunk : owners) {
                var origin = chunkOrigin(layout,chunk);
                var output = chunks.computeIfAbsent(chunk,ignored -> new RailMeshAccumulator(origin));
                var transform = translation(layout.origin(),origin).mul(matrix);
                for (var source : sources) {
                    if (split) NativeTurnoutMeshes.appendRailChunk(output,source,source.mesh(),transform,position,normal);
                    else NativeTurnoutMeshes.append(output,source,source.mesh(),transform,position,normal);
                }
            }
        });
        var rigid = new LinkedHashMap<Long, TurnoutParts>();
        if (TurnoutParts.ENABLED) for (var fitting : layout.fittings().parts()) {
            if (fitting.guard() || fitting.bed() != null) continue;
            var matrix = fitting.transform(layout.origin(), layout.scale());
            for (var source : originals.get(fitting.part().name())) {
                if (source.mesh().indices().length == 0) continue;
                long chunk = NativeTurnoutMeshes.meshOwner(layout.origin(), matrix, List.of(source), 10 * layout.scale());
                var origin = chunkOrigin(layout, chunk);
                var output = chunks.computeIfAbsent(chunk, ignored -> new RailMeshAccumulator(origin));
                var transform = translation(layout.origin(), origin).mul(matrix);
                if (!rigid.computeIfAbsent(chunk, ignored -> new TurnoutParts()).capture(source, transform))
                    NativeTurnoutMeshes.append(output, source, source.mesh(), transform, position, normal);
            }
        }
        var data = new LinkedHashMap<Long, TrackPreparation.Mesh>();
        chunks.forEach((chunk, output) -> {
            var parts = rigid.get(chunk);
            data.put(chunk, parts == null ? new TrackPreparation.Mesh(null, null, output.finish()) : parts.finish(output.finish()));
        });
        return Map.copyOf(data);
    }

    private static TrackVector chunkOrigin(NativeDoubleSlipLayout layout, long chunk) {
        return new TrackVector(ChunkPos.getX(chunk)*16.0, Math.floor(layout.origin().y()/16)*16, ChunkPos.getZ(chunk)*16.0);
    }

    private static Matrix4f translation(TrackVector from, TrackVector to) {
        return new Matrix4f().translation((float)(from.x()-to.x()),(float)(from.y()-to.y()),(float)(from.z()-to.z()));
    }

    private static void bakeFixed(NativeDoubleSlipLayout layout, Map<String,List<Source>> originals, List<Source> fittings,
                                  TrackVector origin, BiConsumer<List<Source>,Matrix4f> output) {
        var shapes = new LinkedHashMap<NativeTurnoutCurves.SlipShape,List<Source>>();
        try {
            for (var rail : layout.fixed()) {
                var frame = Frame.of(rail,layout.scale(),0);
                var sources = shapes.computeIfAbsent(frame.shape(), ignored -> frame.sources(originals));
                output.accept(sources,frame.transform(origin,layout.scale()));
            }
        } finally {
            for (var sources : shapes.values()) sources.forEach(NativeTurnoutModels::release);
        }
        var transform = translation(layout.origin(),origin);
        for (var source : fittings) output.accept(List.of(source),transform);
    }

    TrackPreparation.Mesh worldMesh(long chunk, int tier) {
        if (tier == 2 && distant.isEmpty()) return null;
        var data = (tier == 2 ? distant : tier == 1 ? fixedLod : fixed).get(chunk);
        return data != null ? data : new TrackPreparation.Mesh(null, null, new RailMeshAccumulator(chunkOrigin(layout, chunk)).finish());
    }

    void attachLoading(NativeTurnoutLoading.Trace trace) {
        loading = trace;
        machines.values().forEach(state -> state.attachLoading(trace));
    }

    void removeChunk(long chunk) { machines.values().forEach(state -> state.removeChunk(chunk)); }
    void invalidateGpu() { machines.values().forEach(NativeTurnoutRenderState::invalidateGpu); }
    @Override public void close() {
        machines.values().forEach(NativeTurnoutRenderState::close);
        machines.clear();
    }

    private static List<Control> machineControls(NativeDoubleSlipLayout layout) {
        // Each port provides its slip blade, through blade and central short rail in that order.
        var a = layout.controls().get(0).blades();
        var b = layout.controls().get(1).blades();
        var c = layout.controls().get(2).blades();
        var d = layout.controls().get(3).blades();
        return List.of(
                new Control(DOUBLE_SLIP_MACHINE_ONE, List.of(a.getFirst(), a.get(1),
                        oppositeMovement(c.getFirst()), oppositeMovement(c.get(1)))),
                new Control(DOUBLE_SLIP_MACHINE_TWO, List.of(a.getLast(), oppositeMovement(c.getLast()))),
                new Control(DOUBLE_SLIP_MACHINE_THREE, List.of(b.getLast(), oppositeMovement(d.getLast()))),
                new Control(DOUBLE_SLIP_MACHINE_FOUR, List.of(b.getFirst(), b.get(1),
                        oppositeMovement(d.getFirst()), oppositeMovement(d.get(1)))));
    }

    private static Blade oppositeMovement(Blade blade) {
        return new Blade(blade.links(), !blade.opensInNormal());
    }

    record Frame(TrackVector start, TrackVector end, double yaw, double length, NativeTurnoutCurves.SlipShape shape) {
        static Frame of(NativeDoubleSlipLayout.Strip rail, double scale, float visibleFrom) {
            var start = rail.start().point(); var end = rail.end().point();
            var chord = add(end,start,-1);
            double length = NativeDoubleSlipLayout.length(chord), yaw = NativeDoubleSlipLayout.yaw(chord);
            var forward = new TrackVector(Math.sin(yaw),0,Math.cos(yaw));
            var right = NativeDoubleSlipLayout.lateral(forward);
            var shape = new NativeTurnoutCurves.SlipShape(section(rail.start(), right, forward),
                    section(rail.end(), right, forward), quantized(length/scale), rail.side(), visibleFrom);
            return new Frame(start,end,yaw,length,shape);
        }
        private static NativeTurnoutCurves.SlipSection section(NativeDoubleSlipLayout.Section section, TrackVector right,
                                                               TrackVector forward) {
            var normal = section.across();
            return new NativeTurnoutCurves.SlipSection(quantized(dot(normal,right)), quantized(dot(normal,forward)),
                    quantized(section.width()),quantized(section.footLimit()),quantized(section.bevel()),quantized(section.footRelief()));
        }
        private static float quantized(double value) { return (float)(Math.rint(value*1e6)*1e-6); }
        Matrix4f transform(TrackVector origin, double scale) {
            return new Matrix4f().translation((float)(start.x()-origin.x()),(float)(start.y()-origin.y()),
                    (float)(start.z()-origin.z())).rotateY((float)yaw).scale((float)scale);
        }
        String railName() { return shape.side() > 0 ? "railL" : "railR"; }
        List<Source> sources(Map<String, List<Source>> originals) {
            return originals.get(railName()).stream()
                    .map(source -> NativeTurnoutModels.slipStrip(source,shape)).toList();
        }
        NativeTurnoutLayout.Motion motion(NativeTurnoutLayout.Motion next, double rotation, boolean opensInNormal) {
            return NativeTurnoutLayout.Motion.horizontal(next,end,length,yaw,rotation,opensInNormal,
                    shape.start().width() < shape.end().width() - 0.001, shape.visibleFrom());
        }
    }

    private static final class PreparedMachine implements AutoCloseable {
        final NativeTurnoutLayout layout;
        final Map<String,List<Source>> sources = new LinkedHashMap<>();
        final Map<String,List<Source>> alternatives = new LinkedHashMap<>();
        PreparedMachine(NativeDoubleSlipLayout slip, Control machine, Map<String,List<Source>> originals,
                        Map<String,List<Source>> far) {
            var parts = new ArrayList<NativeTurnoutLayout.Part>();
            try {
                for (var blade : machine.blades()) {
                    NativeTurnoutLayout.Motion next = null;
                    for (var link : blade.links().reversed()) {
                        if (link.visibleFrom() == 1) break;
                        var frame = Frame.of(link.strip(),slip.scale(),link.visibleFrom());
                        next = frame.motion(next,link.rotation(),blade.opensInNormal());
                        String name = Integer.toString(parts.size());
                        sources.put(name,frame.sources(originals));
                        if (far.containsKey(frame.railName())) alternatives.put(name, frame.sources(far));
                        parts.add(new NativeTurnoutLayout.Part(name,frame.start(),frame.yaw(),0,0,0,0,0,null,null,null,next));
                    }
                }
            } catch (RuntimeException | Error failure) { close(); throw failure; }
            layout = new NativeTurnoutLayout(slip.origin(),slip.scale(),parts,parts.size());
        }
        @Override public void close() {
            for (var group : alternatives.values()) group.forEach(NativeTurnoutModels::release);
            for (var group : sources.values()) group.forEach(NativeTurnoutModels::release);
        }
    }

    static ClientRailModelManager.Model model(ClientRailModelManager.Model original) {
        var originals = NativeTurnoutModels.sources(original.parts());
        var preparedGeometry = NativeDoubleSlipFittingMeshes.prepare(
                NativeDoubleSlipLayout.build(NativeDoubleSlipLayout.example(),1.435),originals);
        var layout = preparedGeometry.layout();
        var origin = new TrackVector(0,0,0);
        var output = new RailMeshAccumulator(origin);
        var position = new Vector3f(); var normal = new Vector3f();
        bakeFixed(layout,originals,preparedGeometry.sources(),origin,(sources,transform) -> {
            for (var source : sources) NativeTurnoutMeshes.append(output,source,source.mesh(),transform,position,normal);
        });
        var positions = TrackAssemblyDefinition.DOUBLE_SLIP.initialState().controls();
        for (var machine : machineControls(layout)) try (var prepared = new PreparedMachine(layout,machine,originals,Map.of())) {
            var sources = NativeTurnoutMeshes.prepare(prepared.layout,prepared.sources);
            try {
                float movement = positions.get(machine.name()) == SwitchPosition.REVERSE ? 1 : 0;
                NativeCrossoverMeshes.appendData(output,origin,
                        NativeTurnoutMeshes.build(prepared.layout,sources,null,true,movement));
            } finally { NativeTurnoutMeshes.release(sources); }
        }
        return NativeTurnoutModels.preview(output.finish(), original.parts(), original.padding());
    }
}
