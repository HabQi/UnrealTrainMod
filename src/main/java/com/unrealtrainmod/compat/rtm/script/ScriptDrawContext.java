/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot.Draw;
import com.unrealtrainmod.client.renderer.ModelDrawSink;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Collects transforms and part draws for one script invocation. The caller's entry transform is copied up front
 * and restored on every exit path, so a script cannot leak its own pushes, pops or direct transforms into the
 * static fallback. Commands are only submitted after the script returns successfully.
 */
final class ScriptDrawContext extends ScriptMatrixContext {
    private final ScriptPartResolver parts;
    private final List<Draw> commands = new ArrayList<>();
    private int light;
    private boolean directionalLighting = true;

    ScriptDrawContext(ScriptPartResolver parts, PoseStack pose, int light) {
        super(pose);
        this.parts = parts;
        this.light = light;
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
            if (snapshot == null) snapshot = pose.last().copy();
            commands.add(new Draw(selection, snapshot, light, directionalLighting));
        }
    }

    void submit(ModelDrawSink queue, LoadedModel.Source source) {
        for (var command : commands) {
            queue.submitGeometry(source, command.selection(), command.pose(), command.light(), command.directionalLighting());
        }
    }

    List<Draw> capture() { return List.copyOf(commands); }

    @Override
    void discard() {
        commands.clear();
    }
}
