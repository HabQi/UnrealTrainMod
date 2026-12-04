/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.script.ScriptException;

/** Source-local draws captured from the reviewed static poses of legacy vehicle scripts. */
public final class VehicleScriptSnapshot {
    /** Stands in for the current vehicle light, including when the script saves and restores it. */
    public static final int AMBIENT_LIGHT = -1;
    private static final String MODELS = "assets/minecraft/models/";
    private static final Set<String> COACH_MODELS = Set.of(MODELS + "yw25b.mqoz", MODELS + "yz25b.mqoz",
            MODELS + "yz25b1.mqoz", MODELS + "yz25b2.mqoz", MODELS + "yz25b3.mqoz",
            MODELS + "yz25b4.mqoz", MODELS + "yz25b5.mqoz");

    private VehicleScriptSnapshot() {}

    public record Draw(PartSelection selection, PoseStack.Pose pose, int light, boolean directionalLighting) {}

    public enum Profile {
        NJ01HD_BOGIE("assets/minecraft/scripts/chelun1.js",
                "554c7820934d382e30912e8d4db65543684e7e3b08c21070e78345d052529393", VehiclePartRole.FRONT_BOGIE),
        COACH_25B("assets/minecraft/scripts/render_25b1.js",
                "ee203d127629e2fe7fe15635b2af269f616f6ee35970cca7db313482540bf216", VehiclePartRole.BODY);

        private final String script;
        private final String digest;
        private final VehiclePartRole captureRole;

        Profile(String script, String digest, VehiclePartRole captureRole) {
            this.script = script;
            this.digest = digest;
            this.captureRole = captureRole;
        }

        public static Profile forSource(ModelSource source) {
            if (source.format() != ModelSource.Format.MQO || source.rendererPath() == null) return null;
            String model = source.model().entry();
            String script = source.rendererPath().entry();
            if (NJ01HD_BOGIE.script.equals(script) && (MODELS + "zhuanxiangjia2.mqo").equals(model)) return NJ01HD_BOGIE;
            if (COACH_25B.script.equals(script) && COACH_MODELS.contains(model)) return COACH_25B;
            return null;
        }

        public boolean appliesTo(VehiclePartRole role) {
            return this == NJ01HD_BOGIE ? role != VehiclePartRole.BODY : role == VehiclePartRole.BODY;
        }
    }

    /** One resource generation. Only the serial geometry worker uses this script cache. */
    public static final class Capture {
        private final RtmScriptCache programs = new RtmScriptCache(asset -> {
            var prepared = RtmScriptSource.load(asset);
            var profile = asset.entry().equals(Profile.NJ01HD_BOGIE.script) ? Profile.NJ01HD_BOGIE : Profile.COACH_25B;
            if (!profile.digest.equals(digest(prepared.source()))) {
                throw new IOException("Script content differs from the reviewed LOD1 profile: " + asset.entry());
            }
            return prepared;
        });

        public List<Draw> capture(ModelSource asset, LoadedModel.Source source, Profile profile) throws IOException {
            PackageAsset script = asset.rendererPath();
            var program = programs.program(script);
            RtmVehicleView view = null;
            if (profile == Profile.COACH_25B) {
                view = new RtmVehicleView(script);
                view.update(0, 0, AMBIENT_LIGHT, 0, 0, 0, 0, 0, 0, 0, 0, 1);
            }
            try (var runtime = VehicleScriptRuntime.create(program, script, asset.model(), source, profile.captureRole,
                    "LOD1 " + asset.model().entry())) {
                return runtime.capture(view);
            } catch (ScriptException | NoSuchMethodException exception) {
                throw program.failure("LOD1 capture", exception);
            }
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
