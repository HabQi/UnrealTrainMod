/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.client.wiring.WiringGeometry;
import com.unrealtrainmod.client.wiring.WiringModelManager;
import com.unrealtrainmod.wiring.ConnectorData;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.LoggerFactory;

/** Connector scripts select parts and supply local transforms, never an installation or wire transform. */
public final class ConnectorScriptRuntime implements AutoCloseable {
    private final RtmScriptProgram program;
    private final RtmScriptInstance instance;
    private final WireScriptRenderer renderer;
    private final ConnectorScriptTile.World world;
    private final ConnectorScriptTile tile;
    private final List<Integer> passes;

    public ConnectorScriptRuntime(RtmScriptCache cache, WiringModelManager.Model model, ConnectorData node,
                                  boolean live) throws IOException {
        var definition = model.definition();
        program = cache.program(definition.renderer());
        var state = new WireScriptViews.State(definition);
        world = new ConnectorScriptTile.World(live);
        tile = node == null ? null : new ConnectorScriptTile(node, world, state);
        passes = WireDrawContext.passes(model);
        instance = new RtmScriptInstance(program);
        renderer = new WireScriptRenderer(model, instance);
        try {
            instance.put("renderer", renderer);
            instance.eval();
            String type = instance.renderClass();
            if (!type.equals("jp.ngt.rtm.render.MachinePartsRenderer")
                    && !type.equals("jp.ngt.rtm.render.TileEntityPartsRenderer")
                    && !type.equals("jp.ngt.rtm.render.PartsRenderer")) {
                throw new IOException("Unsupported connector renderClass '" + type + "'");
            }
            if (instance.hasFunction("init")) instance.init(state.getResourceSet(), renderer.getModelObject());
            if (!instance.hasFunction("render")) throw new IOException("Missing render(tileEntity, pass, partialTick)");
            ScriptDiagnostics.scriptScope("connector", definition.renderer(), type + " render(tileEntity, pass, partialTick)");
        } catch (IOException | RuntimeException | LinkageError e) { close(); throw e; }
    }

    /** Null signals a failed callback. An empty list means the script intentionally drew nothing. */
    public List<WiringGeometry.Draw> render(ConnectorData node, long tick, float partialTick) {
        if (tile != null) tile.update(node, tick);
        try {
            if (passes.size() == 1) return renderer.invoke(0, "render", tile, 0, partialTick);
            var draws = new ArrayList<WiringGeometry.Draw>();
            for (int pass : passes) {
                draws.addAll(renderer.invoke(pass, "render", tile, pass, partialTick));
            }
            return List.copyOf(draws);
        } catch (Exception | LinkageError e) {
            LoggerFactory.getLogger(ConnectorScriptRuntime.class).warn("Connector script {} failed at {}: {}",
                    renderer.getModelName(), RtmScript.describe(program.prepared, e), e.getMessage());
            return null;
        }
    }

    @Override public void close() {
        world.close();
        renderer.release();
        instance.close();
    }
}
