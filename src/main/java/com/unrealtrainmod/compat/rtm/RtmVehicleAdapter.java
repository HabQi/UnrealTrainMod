/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.model.ModelTexture;
import com.unrealtrainmod.model.MqoModelInput;
import com.unrealtrainmod.model.MqoParser;
import com.unrealtrainmod.resource.LoadReport;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.ResourceIds;
import com.unrealtrainmod.resource.cache.ModelCache;
import com.unrealtrainmod.resource.cache.ModelCacheCodecs;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.vehicle.VehicleActions;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehicleInteriorSpec;
import com.unrealtrainmod.vehicle.VehicleMotionSpec;
import com.unrealtrainmod.vehicle.VehiclePerformanceSpec;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.GsonHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Converts RTM vehicle configurations without publishing catalogs. */
final class RtmVehicleAdapter {
    private static final Logger LOGGER = LoggerFactory.getLogger(RtmVehicleAdapter.class);
    private final Map<ResourceLocation, VehicleDefinition> definitions;
    private final Map<PackageAsset, Optional<ModelBounds>> boundsCache = new HashMap<>();
    private final LoadReport report;
    private final ModelCache cache;
    private final RtmSoundResources sounds;
    private final RtmVehicleResources resources;

    RtmVehicleAdapter(Map<ResourceLocation, VehicleDefinition> definitions, LoadReport report, ModelCache cache,
                      RtmSoundResources sounds, RtmVehicleResources resources) {
        this.definitions = definitions;
        this.report = report;
        this.cache = cache;
        this.sounds = sounds;
        this.resources = resources;
    }

    void read(PackageArchive archive, String entry, String prefix) {
        var config = new PackageAsset(archive.path(), entry);
        try {
            JsonObject json;
            try (var input = archive.open(entry)) {
                json = GsonHelper.parse(normalizeSeparators(new String(input.readAllBytes(), StandardCharsets.UTF_8)));
            }
            String name = GsonHelper.getAsString(json, "trainName");
            if (name.isBlank()) throw new IOException("trainName must not be blank");
            var id = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "rtm/" + ResourceIds.hash(name));
            var retained = definitions.get(id);
            if (retained != null) {
                report.duplicate(LoadReport.Kind.RTM_VEHICLE, id, config, retained.config());
                return;
            }
            boolean smoothing = GsonHelper.getAsBoolean(json, "smoothing", false);
            boolean cullFaces = GsonHelper.getAsBoolean(json, "doCulling", true);
            var actions = readActions(json, name);
            var parts = new ArrayList<VehicleDefinition.Instance>();
            var body = readSource(json.getAsJsonObject("trainModel2"), archive, prefix, smoothing, cullFaces, false);
            addPart(parts, body, new ModelData.Position(0, 0, 0), VehiclePartRole.BODY, archive, actions);
            List<ModelData.Position> bogiePositions;
            try {
                bogiePositions = readBogiePositions(json);
            } catch (IOException | RuntimeException exception) {
                throw new IOException(name + " bogiePos: " + exception.getMessage(), exception);
            }
            int front = 0, rear = 0;
            for (int i = 1; i < bogiePositions.size(); i++) {
                float z = bogiePositions.get(i).z();
                if (z > bogiePositions.get(front).z()) front = i;
                if (z <= bogiePositions.get(rear).z()) rear = i;
            }
            if (json.has("bogieModel3")) {
                var configured = json.get("bogieModel3");
                if (bogiePositions.isEmpty()) throw configError(name, "bogieModel3", "requires bogiePos");
                if (!configured.isJsonArray() || configured.getAsJsonArray().size() != bogiePositions.size()) {
                    throw configError(name, "bogieModel3", "must contain one model object per bogiePos");
                }
                var bogies = configured.getAsJsonArray();
                for (int i = 0; i < bogies.size(); i++) {
                    String field = "bogieModel3[" + i + "]";
                    if (!bogies.get(i).isJsonObject()) throw configError(name, field, "must be a model object");
                    var position = bogiePositions.get(i);
                    try {
                        var bogie = readSource(bogies.get(i).getAsJsonObject(), archive, prefix, smoothing, cullFaces, true);
                        if (bogie == null) continue;
                        addPart(parts, bogie, position, bogieRole(i, front, rear), archive, VehicleActions.NONE);
                    } catch (IOException | RuntimeException exception) {
                        throw new IOException(name + " " + field + ": " + exception.getMessage(), exception);
                    }
                }
            } else if (json.has("bogieModel2")) {
                var bogie = readSource(json.getAsJsonObject("bogieModel2"), archive, prefix, smoothing, cullFaces, true);
                if (bogiePositions.isEmpty()) throw new IOException("bogieModel2 requires bogiePos");
                if (bogie != null) {
                    for (int i = 0; i < bogiePositions.size(); i++) {
                        addPart(parts, bogie, bogiePositions.get(i), bogieRole(i, front, rear), archive, VehicleActions.NONE);
                    }
                }
            }
            var combined = new ModelBounds.Builder();
            for (var part : parts) {
                var partBounds = part.bounds();
                if (part.reversedBogie()) {
                    partBounds = new ModelBounds(-partBounds.maxX(), partBounds.minY(), -partBounds.maxZ(),
                            -partBounds.minX(), partBounds.maxY(), -partBounds.minZ());
                }
                combined.include(partBounds.translated(part.offset()));
            }
            var bounds = combined.build();
            var button = RtmButtonTexture.read(json, config, path -> resources.resolve(archive, prefix, path, null));
            var definition = new VehicleDefinition(id, name, config, button,
                    GsonHelper.getAsString(json, "trainType", ""), parts, bounds,
                    readMotionSpec(json, bounds, bogiePositions, front, rear), VehiclePerformanceSpec.DEFAULT,
                    readInteriorSpec(json, bounds, name), com.unrealtrainmod.compat.ir.IrVehicleDefinition.NONE,
                    RtmRollsign.read(json, archive, prefix, config), RtmVehicleSounds.read(json, archive, prefix, config, sounds),
                    RtmVehicleControls.read(json, name), RtmSmoke.read(json, name));
            definitions.put(id, definition);
            report.registered(LoadReport.Kind.RTM_VEHICLE);
        } catch (IOException | RuntimeException exception) {
            report.failed(LoadReport.Kind.RTM_VEHICLE, config, exception);
        }
    }

    // Keep Gson's strict syntax and source positions, allowing only '=' after a quoted object key.
    private static String normalizeSeparators(String json) {
        if (json.indexOf('=') < 0) return json;
        var text = json.toCharArray();
        var containers = new ArrayDeque<Character>();
        boolean expectKey = false, afterKey = false;
        for (int i = 0; i < text.length; i++) {
            char c = text[i];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') continue;
            if (afterKey && c == '=') text[i] = ':';
            afterKey = false;
            if (c == '{' || c == '[') containers.push(c);
            else if (c == '}' || c == ']') containers.poll();
            else if (c == '"') {
                afterKey = expectKey;
                while (++i < text.length && text[i] != '"') {
                    if (text[i] == '\\') i++;
                }
            }
            expectKey = c == '{' || (c == ',' && !containers.isEmpty() && containers.peek() == '{');
        }
        return new String(text);
    }

    private static VehiclePartRole bogieRole(int index, int front, int rear) {
        if (index == front) return VehiclePartRole.FRONT_BOGIE;
        if (index == rear) return VehiclePartRole.REAR_BOGIE;
        return VehiclePartRole.ADDITIONAL_BOGIE;
    }

    private void addPart(List<VehicleDefinition.Instance> parts, ModelSource source, ModelData.Position offset,
                         VehiclePartRole role, PackageArchive archive, VehicleActions actions) throws IOException {
        if (source.format() == ModelSource.Format.RTM_BOGIE) {
            parts.add(new VehicleDefinition.Instance(source, offset, role, new TrackVector(0, 0, 0), RtmBogieModel.BOUNDS, actions));
            return;
        }
        var asset = source.model();
        var bounds = boundsCache.get(asset);
        if (bounds == null) {
            String options = "rtm-vehicle:" + MqoParser.VEHICLE_IMPORT_VERSION + ":" + source.scale();
            bounds = cache.load(asset, "bounds", options, ModelCacheCodecs.VEHICLE_BOUNDS, () -> {
                var stream = asset.archive().equals(archive.path()) ? archive.open(asset.entry()) : asset.open();
                try (var input = MqoModelInput.open(stream, asset.entry())) {
                    return MqoParser.scanVehicleBounds(input, StandardCharsets.UTF_8, source.scale());
                }
            });
            boundsCache.put(asset, bounds);
        }
        if (bounds.isEmpty()) {
            if (role == VehiclePartRole.BODY) throw new IOException(asset.entry() + ": MQO contains no vertices");
            // bogiePos still supplies the motion offsets even when the body includes the bogie geometry.
            return;
        }
        parts.add(new VehicleDefinition.Instance(source, offset, role, new TrackVector(0, 0, 0), bounds.get(), actions));
    }

    /**
     * RTM stores body actions as {@code VehicleParts[]}: object names, a pivot, transforms and nested child
     * parts. A missing field leaves the model static; a present but malformed node rejects the vehicle config.
     */
    private static VehicleActions readActions(JsonObject json, String trainName) throws IOException {
        var pantographs = new ArrayList<>(readActionList(json, "pantograph_front", trainName));
        pantographs.addAll(readActionList(json, "pantograph_back", trainName));
        return new VehicleActions(readActionList(json, "door_left", trainName),
                readActionList(json, "door_right", trainName), pantographs);
    }

    private static List<VehicleAction> readActionList(JsonObject json, String field, String trainName)
            throws IOException {
        if (!json.has(field) || json.get(field).isJsonNull()) return List.of();
        return readActionArray(json.get(field), field, trainName);
    }

    private static List<VehicleAction> readActionArray(JsonElement element, String path,
                                                       String trainName) throws IOException {
        if (!element.isJsonArray()) throw configError(trainName, path, "must be an array");
        var array = element.getAsJsonArray();
        var result = new ArrayList<VehicleAction>(array.size());
        for (int i = 0; i < array.size(); i++) {
            result.add(readAction(array.get(i), path + "[" + i + "]", trainName));
        }
        return List.copyOf(result);
    }

    private static VehicleAction readAction(JsonElement element, String path, String trainName)
            throws IOException {
        if (!element.isJsonObject()) throw configError(trainName, path, "must be an object");
        var json = element.getAsJsonObject();
        var objectsElement = json.get("objects");
        if (objectsElement == null || !objectsElement.isJsonArray()) {
            throw configError(trainName, path + ".objects", "must be an array of object names");
        }
        var objects = new ArrayList<String>();
        for (var object : objectsElement.getAsJsonArray()) {
            if (!object.isJsonPrimitive() || !object.getAsJsonPrimitive().isString()) {
                throw configError(trainName, path + ".objects", "entries must be strings");
            }
            String name = object.getAsString().trim();
            if (name.isEmpty()) throw configError(trainName, path + ".objects", "names must not be blank");
            objects.add(name);
        }

        var pivot = readPivot(json, path, trainName);
        var transforms = new ArrayList<VehicleAction.Transform>();
        if (json.has("transform") && !json.get("transform").isJsonNull()) {
            var transformElement = json.get("transform");
            if (!transformElement.isJsonArray()) {
                throw configError(trainName, path + ".transform", "must be an array");
            }
            var transformArray = transformElement.getAsJsonArray();
            for (int i = 0; i < transformArray.size(); i++) {
                transforms.add(readTransform(transformArray.get(i), path + ".transform[" + i + "]", trainName));
            }
        }

        var children = List.<VehicleAction>of();
        if (json.has("childParts") && !json.get("childParts").isJsonNull()) {
            children = readActionArray(json.get("childParts"), path + ".childParts", trainName);
        }
        return new VehicleAction(objects, pivot, transforms, children);
    }

    private static TrackVector readPivot(JsonObject json, String path, String trainName) throws IOException {
        if (!json.has("pos") || json.get("pos").isJsonNull()) return new TrackVector(0, 0, 0);
        var element = json.get("pos");
        if (!element.isJsonArray() || element.getAsJsonArray().size() != 3) {
            throw configError(trainName, path + ".pos", "must contain three finite XYZ values");
        }
        var values = element.getAsJsonArray();
        double x = readFinite(values.get(0), trainName, path + ".pos[0]");
        double y = readFinite(values.get(1), trainName, path + ".pos[1]");
        double z = readFinite(values.get(2), trainName, path + ".pos[2]");
        return new TrackVector(x, y, z);
    }

    private static VehicleAction.Transform readTransform(JsonElement element, String path,
                                                         String trainName) throws IOException {
        if (!element.isJsonArray()) throw configError(trainName, path, "must be an array");
        var values = element.getAsJsonArray();
        if (values.size() != 3 && values.size() != 4) {
            throw configError(trainName, path, "must contain XYZ translation or angle/axis rotation");
        }
        if (values.size() == 3) {
            return new VehicleAction.Translate(
                    (float)readFinite(values.get(0), trainName, path + "[0]"),
                    (float)readFinite(values.get(1), trainName, path + "[1]"),
                    (float)readFinite(values.get(2), trainName, path + "[2]"));
        }
        float angle = (float)readFinite(values.get(0), trainName, path + "[0]");
        float x = (float)readFinite(values.get(1), trainName, path + "[1]");
        float y = (float)readFinite(values.get(2), trainName, path + "[2]");
        float z = (float)readFinite(values.get(3), trainName, path + "[3]");
        if ((double)x * x + (double)y * y + (double)z * z < 1e-12) {
            throw configError(trainName, path, "rotation axis must not be zero");
        }
        return new VehicleAction.Rotate(angle, x, y, z);
    }

    private static double readFinite(JsonElement element, String trainName, String path)
            throws IOException {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw configError(trainName, path, "must be a number");
        }
        double value = element.getAsDouble();
        if (!Double.isFinite(value)) throw configError(trainName, path, "must be finite");
        if (!Float.isFinite((float)value)) {
            throw configError(trainName, path, "must be within the finite float range");
        }
        return value;
    }

    private static IOException configError(String trainName, String path, String message) {
        return new IOException(trainName + " " + path + ": " + message);
    }

    private static List<ModelData.Position> readBogiePositions(JsonObject json) throws IOException {
        if (!json.has("bogiePos")) return List.of();
        var positions = GsonHelper.getAsJsonArray(json, "bogiePos");
        if (positions.size() < 2) throw new IOException("bogiePos must contain at least two XYZ positions");
        var result = new ArrayList<ModelData.Position>(positions.size());
        for (var position : positions) {
            var xyz = position.getAsJsonArray();
            if (xyz.size() != 3) throw new IOException("Expected XYZ bogie position");
            float x = xyz.get(0).getAsFloat(), y = xyz.get(1).getAsFloat(), z = xyz.get(2).getAsFloat();
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IOException("Non-finite bogiePos coordinate");
            }
            result.add(new ModelData.Position(x, y, z));
        }
        return result;
    }

    /** Explicit {@code walkable} data takes precedence over the inferred RTM floor and walking area. */
    private static VehicleInteriorSpec readInteriorSpec(JsonObject json, ModelBounds bounds, String trainName)
            throws IOException {
        if (!json.has("walkable") || json.get("walkable").isJsonNull()) {
            return VehicleInteriorSpec.fromBounds(bounds, rtmFloor(json, trainName, bounds.minY()));
        }
        var walkable = json.get("walkable");
        if (!walkable.isJsonObject()) throw configError(trainName, "walkable", "must be an object");
        var object = walkable.getAsJsonObject();
        if (!GsonHelper.getAsBoolean(object, "enabled", true)) return VehicleInteriorSpec.DISABLED;
        var centerElement = object.get("center");
        if (centerElement == null || !centerElement.isJsonArray() || centerElement.getAsJsonArray().size() != 3) {
            throw configError(trainName, "walkable.center", "must contain three finite XYZ values");
        }
        var center = centerElement.getAsJsonArray();
        double x = readFinite(center.get(0), trainName, "walkable.center[0]");
        double y = readFinite(center.get(1), trainName, "walkable.center[1]");
        double z = readFinite(center.get(2), trainName, "walkable.center[2]");
        double length = readFinite(object.get("length"), trainName, "walkable.length");
        double width = readFinite(object.get("width"), trainName, "walkable.width");
        try {
            return new VehicleInteriorSpec(true, x, y, z, length, width);
        } catch (IllegalArgumentException exception) {
            throw new IOException(trainName + " walkable: " + exception.getMessage(), exception);
        }
    }

    private static double rtmFloor(JsonObject json, String trainName, double fallback) throws IOException {
        double floor = lowestY(json, "slotPos", trainName, false);
        if (Double.isFinite(floor)) return floor;
        floor = lowestY(json, "seatPos", trainName, true);
        if (Double.isFinite(floor)) return floor;
        double driverY = lowestY(json, "playerPos", trainName, false);
        if (!Double.isFinite(driverY)) return fallback;
        // Estimate the floor from the lowest cab position, preserving nonpositive heights.
        if (driverY <= 0) return driverY;
        return driverY - (driverY < 0.8 ? 0.2 : 0.6);
    }

    private static double lowestY(JsonObject json, String field, String trainName, boolean sixteenth) throws IOException {
        if (!json.has(field) || !json.get(field).isJsonArray()) return Double.NaN;
        double lowest = Double.POSITIVE_INFINITY;
        for (var element : json.getAsJsonArray(field)) {
            if (!element.isJsonArray() || element.getAsJsonArray().size() < 2) {
                throw configError(trainName, field, "entries must contain at least X and Y");
            }
            double y = readFinite(element.getAsJsonArray().get(1), trainName, field + "[].y");
            if (sixteenth) y /= 16.0;
            lowest = Math.min(lowest, y);
        }
        return lowest == Double.POSITIVE_INFINITY ? Double.NaN : lowest;
    }

    private static VehicleMotionSpec readMotionSpec(JsonObject json, ModelBounds bounds,
                                                    List<ModelData.Position> bogiePositions, int front, int rear) throws IOException {
        var base = VehicleMotionSpec.fromBounds(bounds, 1);
        double halfLength = GsonHelper.getAsDouble(json, "trainDistance", 0);
        if (!Double.isFinite(halfLength)) throw new IOException("trainDistance must be finite");
        double frontBogie = base.frontBogieOffset(), rearBogie = base.rearBogieOffset();
        if (!bogiePositions.isEmpty()) {
            frontBogie = bogiePositions.get(front).z();
            rearBogie = bogiePositions.get(rear).z();
        }
        return new VehicleMotionSpec(halfLength > 0 ? 2 * halfLength : base.length(), base.width(), base.height(),
                base.trackDatum(), halfLength > 0 ? halfLength : base.frontCouplerOffset(),
                halfLength > 0 ? -halfLength : base.rearCouplerOffset(), frontBogie, rearBogie, 0);
    }

    /** Only the transparent built-in bogie has no visual instance. Its bogiePos stays in the motion spec. */
    private ModelSource readSource(JsonObject json, PackageArchive archive, String prefix,
                                   boolean smoothing, boolean cullFaces, boolean bogie) throws IOException {
        if (json == null) throw new IOException("Missing model source");
        String model = GsonHelper.getAsString(json, "modelFile");
        boolean builtin = bogie && RtmBogieModel.KEY.equals(model);
        if (!builtin && !MqoModelInput.isSupported(model)) {
            throw new IOException("Only text MQO or MQOZ models are supported: " + model);
        }
        // A versioned geometry key scoped to the owning package. No class file is opened or executed.
        var asset = builtin ? new PackageAsset(archive.path(), RtmBogieModel.CACHE_KEY)
                : resources.resolve(archive, prefix, "minecraft:models/" + model, null);
        PackageAsset renderer = null;
        if (json.has("rendererPath")) {
            String path = GsonHelper.getAsString(json, "rendererPath");
            if (path.isBlank()) throw new IOException("rendererPath must not be blank");
            renderer = archive.resolve(prefix, "minecraft:" + path);
        }
        var scriptOptions = RtmScriptProfiles.vehicle(prefix, model, renderer, json);
        if (builtin) {
            if (transparentBogie(json, archive, prefix, asset)) return null;
            // The external image controls visibility only. White backing preserves the built-in vertex colours.
            return new ModelSource(asset, Map.of(), Map.of(), smoothing, cullFaces,
                    ModelSource.Format.RTM_BOGIE, 1.0f, renderer, scriptOptions, List.of());
        }
        var textures = new HashMap<String, ModelTexture>();
        for (var element : GsonHelper.getAsJsonArray(json, "textures")) {
            var texture = element.getAsJsonArray();
            if (texture.size() < 2) throw new IOException("Expected material name and texture path");
            String material = texture.get(0).getAsString();
            String path = texture.get(1).getAsString();
            var image = resolveTexture(archive, prefix, path, asset, material, "using the missing texture placeholder");
            var flags = texture.size() > 2 ? Arrays.stream(texture.get(2).getAsString().split(","))
                    .map(String::strip).toList() : List.<String>of();
            ModelTexture.Lights lights = null;
            if (flags.contains("Light")) {
                if (texture.size() > 6) throw new IOException(model + ": at most three light textures are supported");
                boolean explicitLayers = texture.size() > 3;
                if (!explicitLayers && flags.contains("OneTex")) {
                    lights = new ModelTexture.Lights(image, image, image);
                } else {
                    var layers = new PackageAsset[3];
                    int dot = path.lastIndexOf('.');
                    String stem = dot <= path.lastIndexOf('/') ? path : path.substring(0, dot);
                    int layerCount = explicitLayers ? texture.size() - 3 : layers.length;
                    for (int layer = 0; layer < layerCount; layer++) {
                        String lightPath = explicitLayers ? texture.get(layer + 3).getAsString()
                                : stem + "_light" + layer + ".png";
                        layers[layer] = resolveTexture(archive, prefix, lightPath, asset, material,
                                "skipping light layer " + layer);
                    }
                    lights = new ModelTexture.Lights(layers[0], layers[1], layers[2]);
                }
            }
            textures.put(material, new ModelTexture(image, flags.contains("AlphaBlend"), lights));
        }
        return new ModelSource(asset, textures, readMaterialRenderModes(json, model), smoothing, cullFaces,
                ModelSource.Format.MQO, ModelSource.MQO_SCALE, renderer, scriptOptions, List.of());
    }

    private boolean transparentBogie(JsonObject json, PackageArchive archive, String prefix, PackageAsset model)
            throws IOException {
        if (!json.has("textures")) return false;
        for (var element : GsonHelper.getAsJsonArray(json, "textures")) {
            var texture = element.getAsJsonArray();
            if (texture.size() < 2) throw new IOException("Expected material name and texture path");
            if (!"default".equals(texture.get(0).getAsString())) continue;
            String path = texture.get(1).getAsString();
            try {
                return resources.fullyTransparent(resources.resolve(archive, prefix, path, model));
            } catch (FileNotFoundException absent) {
                return resources.transparentDefault(PackageArchive.resourceEntry("", path));
            }
        }
        return false;
    }

    private PackageAsset resolveTexture(PackageArchive archive, String prefix, String path,
                                        PackageAsset model, String material, String fallback) throws IOException {
        try {
            return resources.resolve(archive, prefix, path, model);
        } catch (FileNotFoundException exception) {
            LOGGER.warn("RTM {} material '{}': {}; {}", model, material, exception.getMessage(), fallback);
            return null;
        }
    }

    private static Map<String, MaterialRenderMode> readMaterialRenderModes(JsonObject json, String model) throws IOException {
        if (!json.has("materialRenderModes")) return Map.of();
        var configured = json.get("materialRenderModes");
        if (!configured.isJsonObject()) {
            throw new IOException(model + ": materialRenderModes must be an object keyed by MQO material name");
        }
        var modes = new HashMap<String, MaterialRenderMode>();
        for (var entry : configured.getAsJsonObject().entrySet()) {
            String field = model + ": materialRenderModes['" + entry.getKey() + "']";
            var value = entry.getValue();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IOException(field + " must be a string: OPAQUE, CUTOUT, TRANSLUCENT or AUTO");
            }
            try {
                modes.put(entry.getKey(), MaterialRenderMode.valueOf(value.getAsString()));
            } catch (IllegalArgumentException e) {
                throw new IOException(field + ": invalid mode '" + value.getAsString()
                        + "'; expected OPAQUE, CUTOUT, TRANSLUCENT or AUTO", e);
            }
        }
        return modes;
    }
}
