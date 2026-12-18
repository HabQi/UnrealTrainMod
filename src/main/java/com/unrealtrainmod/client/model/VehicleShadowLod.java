/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.model.VehicleLod.Draw;
import com.unrealtrainmod.client.model.VehicleLod.Group;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.slf4j.LoggerFactory;

/** One untextured shell per independently visible set of rigid body or bogie geometry. */
final class VehicleShadowLod implements ModelCache.Codec<List<VehicleShadowLod.Shell>> {
    private static final String RECIPE = "shadow-proxy-1";
    record Shell(int input, IndexedMesh mesh) {}
    private final LinkedHashMap<Integer, List<Draw>> passes = new LinkedHashMap<>();
    private boolean generated;

    static VehicleLod.Result prepare(PackageAsset asset, String digest, String slot, String reductionKey,
                                     List<Draw> baseline, VehicleLod.Result reduced, boolean body) throws IOException {
        long start = System.nanoTime();
        var proxy = new VehicleShadowLod();
        var key = new StringBuilder(RECIPE).append(':').append(reductionKey)
                .append(reduced == null ? ":rigid" : ":lod2").append(body ? ":body" : ":bogie");
        // The reduction key already fingerprints each source mesh and fixed local pose.
        // Keep skipped passes in sequence so different visible subsets do not share a shell.
        for (var draw : baseline) {
            var surface = draw.selection().surface();
            key.append('/').append(surface.ordinal());
            if (!surface.opaque()) continue;
            var group = draw.group();
            key.append(':').append(group.lightMask()).append(group.interior() ? 'i' : 'e');
            proxy.passes.computeIfAbsent(group.lightMask(), ignored -> new ArrayList<>()).add(draw);
        }
        List<Shell> shells;
        try (var cache = new ModelCache("vehicle shadow proxy")) {
            shells = cache.load(asset, digest, "vehicle-shadow-lod", key.toString(), proxy, () -> proxy.build(body));
        }

        var draws = new ArrayList<Draw>();
        long[] savings = new long[4], remaining = new long[4];
        long before = 0, after = 0, bytes = 0;
        int i = 0;
        for (var pass : proxy.passes.entrySet()) {
            int mask = pass.getKey();
            var shell = shells.get(i++);
            var mesh = shell.mesh;
            int triangles = mesh == null ? 0 : mesh.indices().length / 3;
            before += shell.input;
            after += triangles;
            for (int lights = 0; lights < 4; lights++) {
                if (!VehicleScriptSnapshot.lightPassEnabled(mask, lights)) continue;
                savings[lights] += shell.input - triangles;
                remaining[lights] += triangles;
            }
            if (triangles == 0) continue;
            bytes += VehicleLod.bytes(mesh);
            var batch = new RenderBatch(mesh, TextureLoader.WHITE, RenderCategory.CUTOUT, MaterialRenderMode.CUTOUT, false);
            var selection = new PartSelection(List.of(), List.of(batch), PartSelection.Surface.OPAQUE);
            var source = pass.getValue().getFirst().group().source();
            // The local poses have already been baked into the shell. Result.submit applies the instance pose.
            var group = new Group(source, selection, null, VehicleScriptSnapshot.AMBIENT_LIGHT, true, null, mask);
            draws.add(new Draw(group, selection, false));
        }
        boolean use = after > 0 && after < before;
        for (int lights = 0; lights < 4; lights++)
            if (savings[lights] < 0 || savings[lights] > 0 && remaining[lights] == 0) use = false;
        LoggerFactory.getLogger(VehicleShadowLod.class).info(
                "Vehicle shadow LOD {} {} cache={} base={} proxyTriangles={}->{} batches={} bytes={} used={} prepareMs={}",
                asset.entry(), slot, proxy.generated ? "miss" : "hit", reduced == null ? "rigid" : "lod2",
                before, after, draws.size(), bytes, use, VehicleLod.ms(System.nanoTime() - start));
        return use ? new VehicleLod.Result(draws, reduced, savings, bytes) : null;
    }

    private List<Shell> build(boolean body) {
        generated = true;
        var shells = new ArrayList<Shell>();
        for (var draws : passes.values()) {
            var builder = new VehicleShadowMesh();
            var mesh = builder.build(draws, body);
            shells.add(new Shell(builder.inputTriangles(), mesh));
        }
        return shells;
    }

    @Override public List<Shell> read(ModelCache.Reader input, PackageAsset asset) throws IOException {
        ModelCache.Reader.require(input.readInt() == passes.size(), "Invalid shadow proxy pass count");
        var shells = new ArrayList<Shell>();
        for (int mask : passes.keySet()) {
            ModelCache.Reader.require(input.readInt() == mask, "Invalid shadow proxy visibility");
            int before = input.readInt();
            ModelCache.Reader.require(before >= 0, "Invalid shadow proxy input");
            shells.add(new Shell(before, input.readBoolean() ? VehicleLod.readMesh(input) : null));
        }
        return shells;
    }

    @Override public void write(DataOutputStream output, List<Shell> shells) throws IOException {
        output.writeInt(shells.size());
        int i = 0;
        for (int mask : passes.keySet()) {
            var shell = shells.get(i++);
            output.writeInt(mask);
            output.writeInt(shell.input);
            output.writeBoolean(shell.mesh != null);
            if (shell.mesh != null) VehicleLod.writeMesh(output, shell.mesh);
        }
    }
}
