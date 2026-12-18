/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.compat.rtm.RtmPantograph;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleProfile;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.script.ScriptException;

/** Source-local draws captured from the configured static poses of legacy vehicle scripts. */
public final class VehicleScriptSnapshot {
    /** Stands in for the current vehicle light, including when the script saves and restores it. */
    public static final int AMBIENT_LIGHT = -1;

    private VehicleScriptSnapshot() {}

    public record Draw(PartSelection selection, PoseStack.Pose pose, int light, boolean directionalLighting, int lightMask) {
        public Draw(PartSelection selection, PoseStack.Pose pose, int light, boolean directionalLighting) {
            this(selection, pose, light, directionalLighting, -1);
        }
    }
    public record Captured(List<Draw> rigid, List<List<Draw>> pantograph) {}

    public static boolean lightPassEnabled(int mask, int lights) {
        return mask < 0 || (mask == 0 ? lights == 0 : (lights & mask) != 0);
    }

    /** One resource generation. Only the serial geometry worker uses this script cache. */
    public static final class Capture {
        private final RtmScriptCache programs = new RtmScriptCache();

        public Captured capture(ModelSource asset, LoadedModel.Source source, String modelName, VehiclePartRole role) throws IOException {
            PackageAsset script = asset.rendererPath();
            var program = programs.program(script);
            var options = asset.scriptOptions();
            var profile = options.profile();
            RtmVehicleView view = null;
            if (profile == VehicleProfile.STATIC_BODY || profile.hasPantograph()
                    || profile == VehicleProfile.PER_MATERIAL || profile == VehicleProfile.WHOLE_MODEL) {
                view = new RtmVehicleView(options);
                view.update(0, 0, AMBIENT_LIGHT, 0, 0, 0, 0, 0,
                        false, 0, 0, 0, 0, 0, 0, 1);
            }
            try (var runtime = VehicleScriptRuntime.create(program, script, asset, source, role, modelName,
                    "LOD1 " + asset.model().entry())) {
                return profile.hasPantograph() ? capturePantograph(runtime, view, profile == VehicleProfile.PANTOGRAPHS)
                        : new Captured(runtime.capture(view), List.of());
            } catch (ScriptException | NoSuchMethodException exception) {
                throw program.failure("LOD1 capture", exception);
            }
        }

        private static Captured capturePantograph(VehicleScriptRuntime runtime, RtmVehicleView view, boolean rear)
                throws IOException, ScriptException, NoSuchMethodException {
            var frames = new ArrayList<List<Draw>>(RtmPantograph.STEPS + 1);
            for (int step = 0; step <= RtmPantograph.STEPS; step++) {
                view.setPantographMovement((float)step / RtmPantograph.STEPS);
                var draws = new ArrayList<>(runtime.capture("renderPantoF", view));
                if (rear) draws.addAll(runtime.capture("renderPantoB", view));
                frames.add(List.copyOf(draws));
            }
            var down = frames.getFirst().stream().map(Draw::selection).toList();
            if (down.isEmpty() || frames.stream().anyMatch(frame -> !frame.stream().map(Draw::selection).toList().equals(down))) {
                throw new IOException("E353 pantograph poses do not reference a stable set of parts");
            }
            view.setPantographMovement(0);
            var parts = Set.copyOf(down);
            var full = runtime.capture(view);
            var rigid = full.stream().filter(draw -> !parts.contains(draw.selection())).toList();
            if (full.size() - rigid.size() != down.size()) throw new IOException("Cannot separate E353 pantographs from the rigid pose");
            return new Captured(rigid, List.copyOf(frames));
        }
    }
}
