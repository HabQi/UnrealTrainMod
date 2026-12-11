/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.client.model.VehicleScriptModel.MaterialPass;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot.Draw;
import com.unrealtrainmod.client.renderer.ModelDrawSink;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Collects transforms and part draws for one model. The caller restores the entry transform between
 * callbacks and submits commands after all callbacks succeed.
 */
final class ScriptDrawContext extends ScriptMatrixContext {
    private final ScriptPartResolver parts;
    private final List<Draw> commands = new ArrayList<>();
    private int light;
    private boolean directionalLighting = true;
    private MaterialPass materialPass;

    ScriptDrawContext(ScriptPartResolver parts, PoseStack pose) {
        super(pose);
        this.parts = parts;
    }

    void begin(MaterialPass pass, int light) {
        materialPass = pass;
        this.light = light;
        directionalLighting = true;
    }

    String phase() {
        return materialPass == null ? "pass 0" : "pass " + materialPass.pass().id + ", material " + materialPass.materialId();
    }

    @Override
    void brightness(int value) { light = value; }

    @Override
    void directionalLighting(boolean value) { directionalLighting = value; }

    void draw(List<String> names) {
        PoseStack.Pose snapshot = null;
        // Aliases within one group may resolve to the same objects; separate calls still draw independently.
        var drawn = new HashSet<PartSelection>();
        for (String name : names) {
            var selection = parts.selection(name);
            if (selection == null || !drawn.add(selection)) continue;
            if (materialPass != null) selection = materialPass.parts().get(selection);
            if (selection == null) continue;
            if (snapshot == null) snapshot = pose.last().copy();
            commands.add(new Draw(selection, snapshot, light, directionalLighting,
                    materialPass == null ? -1 : materialPass.pass().lightMask()));
        }
    }

    void submit(ModelDrawSink queue, LoadedModel.Source source) {
        int lights = queue.lights();
        int active = lights;
        try {
            for (var command : commands) {
                int mask = command.lightMask() < 0 ? lights : command.lightMask();
                if (active != mask) {
                    queue.lights(mask);
                    active = mask;
                }
                queue.submitGeometry(source, command.selection(), command.pose(), command.light(), command.directionalLighting());
            }
        } finally {
            if (active != lights) queue.lights(lights);
        }
    }

    List<Draw> capture() { return List.copyOf(commands); }

    @Override
    void discard() {
        commands.clear();
    }
}
