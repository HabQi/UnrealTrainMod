/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.LoggerFactory;

final class VehicleMeshOptimizer {
    static final String RECIPE = "meshoptimizer-1.3-utm-2";
    private static final String LIBRARY = "utm_vehicle_lod.dll";

    private VehicleMeshOptimizer() {}

    static boolean available() { return Library.LOADED; }

    static native int[] simplify(float[] vertices, int[] colors, int[] indices, float scaleU, float scaleV, float[] error);

    private static final class Library {
        static final boolean LOADED = load();

        private static boolean load() {
            var arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
            if (!System.getProperty("os.name").startsWith("Windows") || !("amd64".equals(arch) || "x86_64".equals(arch))) {
                LoggerFactory.getLogger(VehicleMeshOptimizer.class).info("Vehicle LOD2 unavailable on this platform; using LOD1");
                return false;
            }
            try (var stream = VehicleMeshOptimizer.class.getResourceAsStream(
                    "/assets/unrealtrainmod/natives/windows-x86_64/" + LIBRARY)) {
                if (stream == null) throw new IOException("Missing bundled " + LIBRARY);
                var bytes = stream.readAllBytes();
                var directory = FMLPaths.GAMEDIR.get().resolve("UTM_cache").resolve("native").resolve(RECIPE);
                Files.createDirectories(directory);
                var library = directory.resolve(LIBRARY);
                if (!Files.isRegularFile(library) || !Arrays.equals(bytes, Files.readAllBytes(library))) {
                    var temporary = Files.createTempFile(directory, "utm-lod-", ".dll");
                    try {
                        Files.write(temporary, bytes);
                        Files.move(temporary, library, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temporary);
                    }
                }
                System.load(library.toAbsolutePath().toString());
                return true;
            } catch (IOException | LinkageError | SecurityException exception) {
                LoggerFactory.getLogger(VehicleMeshOptimizer.class).warn("Vehicle LOD2 native backend unavailable; using LOD1", exception);
                return false;
            }
        }
    }
}
