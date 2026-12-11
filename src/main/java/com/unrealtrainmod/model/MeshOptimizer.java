/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.LoggerFactory;

public final class MeshOptimizer {
    public static final String VEHICLE_RECIPE = "meshoptimizer-1.3-utm-5";
    private static final String LIBRARY = "utm_vehicle_lod.dll";
    private static final String LIBRARY_VERSION = "meshoptimizer-1.3-utm-11";

    private MeshOptimizer() {}

    public static boolean available() { return Library.LOADED; }

    public static native int[] simplifyVehicle(float[] vertices, int[] colors, int[] indices, float scaleU, float scaleV,
                                               float errorLimit, float[] error);

    /** A zero period is for geometry already placed along its route. Nonzero entries in vertexLocks pin source vertices. */
    public static native int[] simplifyRail(float[] vertices, int[] colors, int[] indices, double period, boolean curved,
                                            byte[] vertexLocks);

    private static final class Library {
        static final boolean LOADED = load();

        private static boolean load() {
            var arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
            if (!System.getProperty("os.name").startsWith("Windows") || !("amd64".equals(arch) || "x86_64".equals(arch))) {
                LoggerFactory.getLogger(MeshOptimizer.class).info("Native meshoptimizer is unavailable on this platform");
                return false;
            }
            try (var stream = MeshOptimizer.class.getResourceAsStream(
                    "/assets/unrealtrainmod/natives/windows-x86_64/" + LIBRARY)) {
                if (stream == null) throw new IOException("Missing bundled " + LIBRARY);
                var bytes = stream.readAllBytes();
                var directory = FMLPaths.GAMEDIR.get().resolve("UTM_cache").resolve("native").resolve(LIBRARY_VERSION);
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
                LoggerFactory.getLogger(MeshOptimizer.class).warn("Cannot load native meshoptimizer", exception);
                return false;
            }
        }
    }
}
