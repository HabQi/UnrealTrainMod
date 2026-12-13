/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonObject;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.unrealtrainmod.wiring.WiringScriptPolicy;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import net.minecraft.util.GsonHelper;

/** Built-in declarations for legacy RTM models. The owning package supplies the actual script. */
public final class RtmScriptProfiles {
    public enum VehicleProfile {
        PER_MATERIAL, WHOLE_MODEL, STATIC_BODY, STATIC_BOGIE, E353_BOGIE, PANTOGRAPH_FRONT, PANTOGRAPHS;

        public boolean wholeModel() { return this != PER_MATERIAL; }
        public boolean capturesLod(VehiclePartRole role) {
            return switch (this) {
                case PER_MATERIAL, WHOLE_MODEL -> true;
                case STATIC_BODY, PANTOGRAPH_FRONT, PANTOGRAPHS -> role == VehiclePartRole.BODY;
                case STATIC_BOGIE, E353_BOGIE -> role != VehiclePartRole.BODY;
            };
        }
        public boolean hasPantograph() { return this == PANTOGRAPH_FRONT || this == PANTOGRAPHS; }
        public boolean usesE353Ranges() { return hasPantograph() || this == E353_BOGIE; }
    }

    public enum State9Mode { ANNOUNCEMENT, FAN_RUNNING }
    public enum State10Mode { ROLE, REVERSER }

    public record VehicleOptions(VehicleProfile profile, State9Mode state9, State10Mode state10) {
        public static final VehicleOptions DEFAULT = new VehicleOptions(VehicleProfile.PER_MATERIAL,
                State9Mode.ANNOUNCEMENT, State10Mode.ROLE);
    }

    private record Source(String model, String script) {}
    private record Profiles(Map<Source, VehicleOptions> vehicles, Map<Source, WiringScriptPolicy> wires) {}

    private static final Profiles BUILTIN = load();

    private RtmScriptProfiles() {}

    static VehicleOptions vehicle(String prefix, String modelFile, PackageAsset script, JsonObject config) {
        if (script == null) return VehicleOptions.DEFAULT;
        var source = new Source("assets/minecraft/models/" + modelFile.replace('\\', '/'),
                script.entry().substring(prefix.length()));
        var defaults = BUILTIN.vehicles().getOrDefault(source, VehicleOptions.DEFAULT);
        return new VehicleOptions(
                VehicleProfile.valueOf(GsonHelper.getAsString(config, "utmScriptProfile", defaults.profile().name())),
                State9Mode.valueOf(GsonHelper.getAsString(config, "utmScriptState9", defaults.state9().name())),
                State10Mode.valueOf(GsonHelper.getAsString(config, "utmScriptState10", defaults.state10().name())));
    }

    static WiringScriptPolicy wire(String prefix, PackageAsset model, PackageAsset script) {
        return script == null ? WiringScriptPolicy.NATIVE
                : BUILTIN.wires().getOrDefault(source(prefix, model, script), WiringScriptPolicy.DYNAMIC);
    }

    private static Source source(String prefix, PackageAsset model, PackageAsset script) {
        return new Source(model.entry().substring(prefix.length()), script.entry().substring(prefix.length()));
    }

    private static Source minecraftSource(String model, String script) {
        return new Source("assets/minecraft/models/" + model, "assets/minecraft/scripts/" + script);
    }

    private static Profiles load() {
        var resource = "/assets/unrealtrainmod/compat/rtm/script_profiles.json";
        try (var input = Objects.requireNonNull(RtmScriptProfiles.class.getResourceAsStream(resource), resource);
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            var rules = GsonHelper.parse(reader);
            var vehicles = new HashMap<Source, VehicleOptions>();
            for (var entry : GsonHelper.getAsJsonArray(rules, "vehicles")) {
                var rule = entry.getAsJsonObject();
                var profile = VehicleProfile.valueOf(GsonHelper.getAsString(rule, "profile"));
                var state9 = State9Mode.valueOf(GsonHelper.getAsString(rule, "state9", State9Mode.ANNOUNCEMENT.name()));
                var state10 = State10Mode.valueOf(GsonHelper.getAsString(rule, "state10", State10Mode.ROLE.name()));
                var options = new VehicleOptions(profile, state9, state10);
                var scripts = GsonHelper.getAsJsonArray(rule, "scripts");
                for (var model : GsonHelper.getAsJsonArray(rule, "models")) for (var script : scripts) {
                    var source = minecraftSource(model.getAsString(), script.getAsString());
                    if (vehicles.putIfAbsent(source, options) != null) {
                        throw new IllegalStateException("Duplicate RTM vehicle script profile " + source);
                    }
                }
            }
            var wires = new HashMap<Source, WiringScriptPolicy>();
            for (var entry : GsonHelper.getAsJsonArray(rules, "wires")) {
                var rule = entry.getAsJsonObject();
                var policy = new WiringScriptPolicy(GsonHelper.getAsBoolean(rule, "endpointOnly"),
                        GsonHelper.getAsDouble(rule, "minimumLegacyBeamSpan", 0));
                String script = GsonHelper.getAsString(rule, "script");
                for (var model : GsonHelper.getAsJsonArray(rule, "models")) {
                    var source = minecraftSource(model.getAsString(), script);
                    if (wires.putIfAbsent(source, policy) != null) {
                        throw new IllegalStateException("Duplicate RTM wire script profile " + source);
                    }
                }
            }
            return new Profiles(Map.copyOf(vehicles), Map.copyOf(wires));
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot read built-in RTM script profiles", exception);
        }
    }
}
