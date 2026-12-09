/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.compat.rtm.E353Pantograph;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.script.ScriptException;

/** Source-local draws captured from the reviewed static poses of legacy vehicle scripts. */
public final class VehicleScriptSnapshot {
    /** Stands in for the current vehicle light, including when the script saves and restores it. */
    public static final int AMBIENT_LIGHT = -1;
    private static final String MODELS = "assets/minecraft/models/";
    private static final String E353 = "assets/minecraft/scripts/E353/";
    private static final Set<String> COACH_MODELS = Set.of(MODELS + "yw25b.mqoz", MODELS + "yz25b.mqoz",
            MODELS + "yz25b1.mqoz", MODELS + "yz25b2.mqoz", MODELS + "yz25b3.mqoz",
            MODELS + "yz25b4.mqoz", MODELS + "yz25b5.mqoz");

    private VehicleScriptSnapshot() {}

    public record Draw(PartSelection selection, PoseStack.Pose pose, int light, boolean directionalLighting) {}
    public record Captured(List<Draw> rigid, List<List<Draw>> pantograph) {}

    public enum Profile {
        NJ01HD_BOGIE("assets/minecraft/scripts/chelun1.js",
                "554c7820934d382e30912e8d4db65543684e7e3b08c21070e78345d052529393", VehiclePartRole.FRONT_BOGIE),
        COACH_25B("assets/minecraft/scripts/render_25b1.js",
                "ee203d127629e2fe7fe15635b2af269f616f6ee35970cca7db313482540bf216", VehiclePartRole.BODY),
        E353_2(E353 + "Render_E353_2.js", "ecae5845486e034009573603022ce2df4de6ca455451350b13fbe3dd8f052a28", true),
        E353_2_W51(E353 + "Render_E353_2_w51.js", "f4cf2ca736860be5c2804be112447218d06188bc6c2e30141a4aec2acaf7708a", true),
        E353_5(E353 + "Render_E353_5.js", "639337dcc363b7dcbc540e8f5e0bf36ae774fd2b9516bb805e88b9d010b00352", true),
        E353_5_W51(E353 + "Render_E353_5_w51.js", "dde9879cf8404baf948965678cf5d367fe7fa3aae0a394cbbfd859664d88c2ec", true),
        E353_7(E353 + "Render_E353_7.js", "6f15260a9d919a70213eb5d13b9d88a1ab93d2e0c7b0524073c23cdbf224a54b", false),
        E353_7_W51(E353 + "Render_E353_7_w51.js", "12b4ff9aec9b2fb6248bbf7c5fcd61b31c70873b46f7963d722314ffa19ae8dd", false),
        E353_DT80(E353 + "Render_DT80.js", "f08a38bf694ca53cc4030c70a93d7548e16194809d85a6b6b534d25f78622df8", VehiclePartRole.FRONT_BOGIE);

        private final String script;
        private final String digest;
        private final VehiclePartRole captureRole;
        private final boolean pantograph, rearPantograph;

        Profile(String script, String digest, VehiclePartRole captureRole) {
            this.script = script;
            this.digest = digest;
            this.captureRole = captureRole;
            pantograph = rearPantograph = false;
        }

        Profile(String script, String digest, boolean rearPantograph) {
            this.script = script;
            this.digest = digest;
            captureRole = VehiclePartRole.BODY;
            pantograph = true;
            this.rearPantograph = rearPantograph;
        }

        private static Profile forScript(String script) {
            for (var profile : values()) if (profile.script.equals(script)) return profile;
            return null;
        }

        public static Profile forSource(ModelSource source) {
            if (source.format() != ModelSource.Format.MQO || source.rendererPath() == null) return null;
            String model = source.model().entry();
            String script = source.rendererPath().entry();
            if (NJ01HD_BOGIE.script.equals(script) && (MODELS + "zhuanxiangjia2.mqo").equals(model)) return NJ01HD_BOGIE;
            if (COACH_25B.script.equals(script) && COACH_MODELS.contains(model)) return COACH_25B;
            if (E353Pantograph.equipped(source)) return forScript(script);
            if (E353_DT80.script.equals(script) && ((MODELS + "E353bogie_F.mqo").equals(model)
                    || (MODELS + "E353bogie_M.mqo").equals(model))) return E353_DT80;
            return null;
        }

        public boolean appliesTo(VehiclePartRole role) {
            return (role == VehiclePartRole.BODY) == (captureRole == VehiclePartRole.BODY);
        }

        public boolean hasPantograph() { return pantograph; }
        public boolean usesE353Ranges() { return pantograph || this == E353_DT80; }
    }

    /** One resource generation. Only the serial geometry worker uses this script cache. */
    public static final class Capture {
        private final RtmScriptCache programs = new RtmScriptCache(asset -> {
            var prepared = RtmScriptSource.load(asset);
            var profile = Profile.forScript(asset.entry());
            if (profile == null || !profile.digest.equals(digest(prepared.source()))) {
                throw new IOException("Script content differs from the reviewed LOD1 profile: " + asset.entry());
            }
            return prepared;
        });

        public Captured capture(ModelSource asset, LoadedModel.Source source, Profile profile) throws IOException {
            PackageAsset script = asset.rendererPath();
            var program = programs.program(script);
            RtmVehicleView view = null;
            if (profile == Profile.COACH_25B || profile.hasPantograph()) {
                view = new RtmVehicleView(script);
                view.update(0, 0, AMBIENT_LIGHT, 0, 0, 0, 0, 0, 0, 0, 0, 1);
            }
            try (var runtime = VehicleScriptRuntime.create(program, script, asset.model(), source, profile.captureRole,
                    "LOD1 " + asset.model().entry())) {
                return profile.hasPantograph() ? capturePantograph(runtime, view, profile.rearPantograph)
                        : new Captured(runtime.capture(view), List.of());
            } catch (ScriptException | NoSuchMethodException exception) {
                throw program.failure("LOD1 capture", exception);
            }
        }

        private static Captured capturePantograph(VehicleScriptRuntime runtime, RtmVehicleView view, boolean rear)
                throws IOException, ScriptException, NoSuchMethodException {
            var frames = new ArrayList<List<Draw>>(E353Pantograph.STEPS + 1);
            for (int step = 0; step <= E353Pantograph.STEPS; step++) {
                view.setPantographStep(step);
                var draws = new ArrayList<>(runtime.capture("renderPantoF", view));
                if (rear) draws.addAll(runtime.capture("renderPantoB", view));
                frames.add(List.copyOf(draws));
            }
            var down = frames.getFirst().stream().map(Draw::selection).toList();
            if (down.isEmpty() || frames.stream().anyMatch(frame -> !frame.stream().map(Draw::selection).toList().equals(down))) {
                throw new IOException("E353 pantograph poses do not reference a stable set of parts");
            }
            view.setPantographStep(0);
            var parts = Set.copyOf(down);
            var full = runtime.capture(view);
            var rigid = full.stream().filter(draw -> !parts.contains(draw.selection())).toList();
            if (full.size() - rigid.size() != down.size()) throw new IOException("Cannot separate E353 pantographs from the rigid pose");
            return new Captured(rigid, List.copyOf(frames));
        }
    }

    private static String digest(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
