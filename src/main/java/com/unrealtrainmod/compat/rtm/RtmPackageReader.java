/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.resource.LoadReport;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.cache.ModelCache;
import com.unrealtrainmod.track.model.RailDefinition;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.resources.ResourceLocation;

/** Discovers supported RTM configuration entries inside one shared ZIP session. */
public final class RtmPackageReader {
    private static final Pattern TRAIN = Pattern.compile(
            "^([^/]+/)?(?:mods/RTM/train/|assets/minecraft/models/(?:json/)?)ModelTrain[^/]*\\.json$");
    private static final Pattern RAIL = Pattern.compile(
            "^([^/]+/)?(?:mods/RTM/rail/|assets/minecraft/models/json/)ModelRail[^/]*\\.json$");
    private final RtmVehicleAdapter vehicles;
    private final RtmRailAdapter rails;
    private final LoadReport report;
    private final RtmSoundResources sounds = new RtmSoundResources();
    private final RtmVehicleResources vehicleResources = new RtmVehicleResources();
    private static final Pattern WIRING = Pattern.compile(
            "^([^/]+/)?(?:mods/RTM/(?:stuff|wire)/|assets/minecraft/models/json/)(ModelConnector|ModelWire)[^/]*\\.json$");
    private final RtmWiringAdapter wiring;

    public RtmPackageReader(Map<ResourceLocation, VehicleDefinition> vehicles,
                            Map<ResourceLocation, RailDefinition> rails,
                            Map<ResourceLocation, com.unrealtrainmod.wiring.WiringDefinition> wiring,
                            LoadReport report, ModelCache cache) {
        this.report = report;
        this.vehicles = new RtmVehicleAdapter(vehicles, report, cache, sounds, vehicleResources);
        this.rails = new RtmRailAdapter(rails, report, cache);
        this.wiring = new RtmWiringAdapter(wiring, report, cache);
    }

    public void read(List<Path> paths, PackageArchive.Session packages) {
        var modelPackages = new ArrayList<PackageArchive>();
        for (var path : paths) {
            try {
                var archive = packages.get(path);
                sounds.index(archive);
                if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    vehicleResources.index(archive);
                    modelPackages.add(archive);
                }
            } catch (IOException | RuntimeException exception) {
                report.archiveFailed(true, path, exception);
            }
        }
        for (var archive : modelPackages) {
            try {
                readModels(archive);
            } catch (RuntimeException exception) {
                report.archiveFailed(true, archive.path(), exception);
            }
        }
    }

    private void readModels(PackageArchive archive) {
        for (String entry : archive.entries()) {
            var matcher = WIRING.matcher(entry);
            if (matcher.matches()) wiring.read(archive, entry, matcher.group(1) == null ? "" : matcher.group(1),
                    matcher.group(2).equals("ModelWire"));
        }
        for (String entry : archive.entries()) {
            var matcher = TRAIN.matcher(entry);
            if (matcher.matches()) {
                vehicles.read(archive, entry, matcher.group(1) == null ? "" : matcher.group(1));
            }
        }
        for (String entry : archive.entries()) {
            var matcher = RAIL.matcher(entry);
            if (matcher.matches()) {
                rails.read(archive, entry, matcher.group(1) == null ? "" : matcher.group(1));
            }
        }
    }
}
