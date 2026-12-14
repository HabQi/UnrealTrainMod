/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.resource;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.slf4j.LoggerFactory;

/** One read-only ZIP session. Streams must be closed before their archive. */
public final class PackageArchive implements AutoCloseable {
    // Synchronous preparation owns the handles. Deferred pixel recipes run outside this scope.
    private static final ThreadLocal<Session> ACTIVE = new ThreadLocal<>();

    public static final class Session implements AutoCloseable {
        private final Map<Path, PackageArchive> archives = new HashMap<>();

        public Session() {
            if (ACTIVE.get() != null) throw new IllegalStateException("Nested package session");
            ACTIVE.set(this);
        }

        public PackageArchive get(Path path) throws IOException {
            Path key = path.toAbsolutePath().normalize();
            var archive = archives.get(key);
            if (archive == null) {
                archive = new PackageArchive(path);
                archives.put(key, archive);
            }
            return archive;
        }

        public int size() { return archives.size(); }

        @Override public void close() {
            ACTIVE.remove();
            for (var archive : archives.values()) {
                try { archive.close(); }
                catch (IOException e) {
                    LoggerFactory.getLogger(PackageArchive.class).warn("Cannot close package {}", archive.path, e);
                }
            }
            archives.clear();
        }
    }

    static Session active() { return ACTIVE.get(); }

    private final Path path;
    private final ZipFile zip;
    private List<String> entries;

    private PackageArchive(Path path) throws IOException {
        this.path = path;
        zip = new ZipFile(path.toFile());
    }

    public Path path() { return path; }
    public List<String> entries() {
        if (entries == null) entries = zip.stream().filter(entry -> !entry.isDirectory())
                .map(java.util.zip.ZipEntry::getName).sorted().toList();
        return entries;
    }

    public String directoryDigest(MessageDigest hash) {
        zip.stream().forEach(entry -> {
            var name = entry.getName();
            hash.update((name.length() + ":" + name + ":" + entry.getSize() + ":" + entry.getCrc() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        });
        return HexFormat.of().formatHex(hash.digest());
    }

    public boolean contains(String entry) {
        var file = zip.getEntry(entry);
        return file != null && !file.isDirectory();
    }

    public InputStream open(String entry) throws IOException {
        var file = zip.getEntry(entry);
        if (file == null || file.isDirectory()) throw new IOException("Missing ZIP resource: " + path + "!" + entry);
        return zip.getInputStream(file);
    }

    public PackageAsset resolve(String prefix, String reference) throws IOException {
        String entry = resourceEntry(prefix, reference);
        if (!contains(entry)) throw new FileNotFoundException("Missing resource: " + entry);
        return new PackageAsset(path, entry);
    }

    public static String resourceEntry(String prefix, String reference) throws IOException {
        return resourceEntry(prefix, reference, "[a-z0-9_.-]+");
    }

    /** Legacy RTM sound domains are ZIP names and may contain capitals. */
    public static String soundEntry(String prefix, String reference) throws IOException {
        return resourceEntry(prefix, reference, "[a-zA-Z0-9_.-]+");
    }

    private static String resourceEntry(String prefix, String reference, String namespacePattern) throws IOException {
        String normalized = reference.replace('\\', '/');
        int colon = normalized.indexOf(':');
        String namespace = colon < 0 ? "minecraft" : normalized.substring(0, colon);
        String resourcePath = colon < 0 ? normalized : normalized.substring(colon + 1);
        if (!namespace.matches(namespacePattern) || resourcePath.isEmpty() || resourcePath.startsWith("/")
                || resourcePath.indexOf(':') >= 0 || List.of(resourcePath.split("/", -1)).stream()
                        .anyMatch(segment -> segment.isEmpty() || segment.equals("..") || segment.equals("."))) {
            throw new IOException("Invalid package resource path: " + reference);
        }
        return prefix + "assets/" + namespace + "/" + resourcePath;
    }

    @Override
    public void close() throws IOException { zip.close(); }
}
