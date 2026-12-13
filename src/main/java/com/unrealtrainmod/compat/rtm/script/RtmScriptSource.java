/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.resource.PackageAsset;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Expands RTM includes, giving the owning ZIP priority over bundled script libraries. */
public final class RtmScriptSource {
    private static final Pattern INCLUDE = Pattern.compile(
            "^\\s*//\\s*include\\s*(?:<([^>]+)>|\"([^\"]+)\"|'([^']+)'|(\\S+))\\s*(?://.*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final int MAX_DEPTH = 16;
    private static final String SCRIPT_ROOT = "assets/minecraft/scripts/";
    private static final String BUNDLED_ROOT = "/assets/unrealtrainmod/compat/rtm/scripts/";

    /**
     * One contiguous run of output lines copied from a source file. {@code fileLine} is the 1-based line in
     * that file which produced {@code firstLine}, so expanded includes keep their original positions.
     */
    public record Segment(int firstLine, int lastLine, String file, int fileLine) {}

    /** 1-based location inside the original script source. */
    public record Location(String file, int line) {
        @Override public String toString() { return file + ":" + line; }
    }

    public record Prepared(String primaryFile, String source, List<Segment> segments) {
        public Prepared {
            segments = List.copyOf(segments);
        }

        /** Map a 1-based Nashorn line number back to the included file and its original line. */
        public Location locationOf(int line) {
            for (var segment : segments) {
                if (line >= segment.firstLine() && line <= segment.lastLine()) {
                    return new Location(segment.file(), segment.fileLine() + line - segment.firstLine());
                }
            }
            return new Location(primaryFile, line);
        }
    }

    private RtmScriptSource() {}

    static Prepared load(PackageAsset asset) throws IOException {
        try (var zip = new ZipFile(asset.archive().toFile())) {
            var read = new ReadState(zip);
            if (!read.archiveFile(asset.entry())) throw new IOException("Missing script entry: " + asset);
            read.finishSegment();
            if (read.output.isEmpty()) throw new IOException("Script is empty: " + asset);
            return new Prepared(asset.entry(), String.join("\n", read.output), read.segments);
        }
    }

    private static final class ReadState {
        private final List<String> output = new ArrayList<>();
        private final List<Segment> segments = new ArrayList<>();
        private final Set<String> stack = new HashSet<>();
        private final ZipFile zip;
        private String segmentFile;
        private int segmentStart;
        private int segmentFileLine;

        private ReadState(ZipFile zip) { this.zip = zip; }

        private boolean archiveFile(String path) throws IOException {
            var entry = zip.getEntry(path);
            if (entry == null || entry.isDirectory()) return false;
            file(path, path, zip.getInputStream(entry));
            return true;
        }

        // Resolve nested includes against the logical ZIP path, but report the actual source.
        private void file(String path, String origin, InputStream input) throws IOException {
            byte[] bytes;
            try (input) {
                if (stack.size() > MAX_DEPTH) throw new IOException("Script include nesting is too deep at " + origin);
                if (!stack.add(origin)) throw new IOException("Script include cycle at " + origin);
                bytes = input.readAllBytes();
            }
            String source = decode(bytes, origin);
            int lineNumber = 1;
            for (String raw : source.split("\n", -1)) {
                String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                var matcher = INCLUDE.matcher(line);
                if (matcher.matches()) {
                    String reference = null;
                    for (int group = 1; group <= matcher.groupCount(); group++) {
                        if (matcher.group(group) != null) {
                            reference = matcher.group(group).trim();
                            break;
                        }
                    }
                    // Preserve the directive's line position before splicing the included file in.
                    append(origin, lineNumber, "");
                    include(path, reference);
                } else {
                    append(origin, lineNumber, line);
                }
                lineNumber++;
            }
            stack.remove(origin);
        }

        private void append(String file, int lineNumber, String line) {
            if (segmentFile != null && !segmentFile.equals(file)) finishSegment();
            if (segmentFile == null) {
                segmentFile = file;
                segmentStart = output.size() + 1;
                segmentFileLine = lineNumber;
            }
            output.add(line);
        }

        private void finishSegment() {
            if (segmentFile == null) return;
            segments.add(new Segment(segmentStart, output.size(), segmentFile, segmentFileLine));
            segmentFile = null;
        }

        private void include(String from, String reference) throws IOException {
            String value = reference;
            if ((value.startsWith("<") && value.endsWith(">"))
                    || (value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            if (value.isEmpty()) throw new IOException("Empty script include in " + from);
            value = value.replace('\\', '/');
            int slash = from.lastIndexOf('/');
            var candidates = new LinkedHashSet<String>();
            candidates.add(normalize(from.substring(0, slash + 1) + value));
            int assetsStart = from.startsWith("assets/") ? 0 : from.indexOf("/assets/") + 1;
            String prefix = from.substring(0, assetsStart);
            if (assetsStart > 0 || from.startsWith("assets/")) {
                int namespaceStart = assetsStart + "assets/".length();
                int namespaceEnd = from.indexOf('/', namespaceStart);
                if (namespaceEnd > namespaceStart) {
                    candidates.add(normalize(from.substring(0, namespaceEnd + 1) + value));
                }
                candidates.add(normalize(prefix + value));
            }
            candidates.add(normalize(value));
            candidates.remove(null);
            for (String candidate : candidates) {
                if (archiveFile(candidate)) return;
            }
            for (String candidate : candidates) {
                String path = candidate.startsWith(prefix) ? candidate.substring(prefix.length()) : candidate;
                if (!path.startsWith(SCRIPT_ROOT) || !path.endsWith(".js")) continue;
                String resource = BUNDLED_ROOT + path.substring(SCRIPT_ROOT.length());
                var input = RtmScriptSource.class.getResourceAsStream(resource);
                if (input == null) continue;
                file(candidate, "builtin:" + resource, input);
                return;
            }
            throw new IOException("Included script not found from " + from + ": " + reference);
        }
    }

    private static String normalize(String value) {
        var parts = new ArrayList<String>();
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return null;
                parts.removeLast();
            } else {
                parts.add(part);
            }
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    private static String decode(byte[] bytes, String entry) throws IOException {
        if (bytes.length >= 3 && (bytes[0] & 255) == 0xEF && (bytes[1] & 255) == 0xBB && (bytes[2] & 255) == 0xBF) {
            return decode(bytes, 3, StandardCharsets.UTF_8, entry);
        }
        if (bytes.length >= 2 && (bytes[0] & 255) == 0xFF && (bytes[1] & 255) == 0xFE) {
            return decode(bytes, 2, StandardCharsets.UTF_16LE, entry);
        }
        if (bytes.length >= 2 && (bytes[0] & 255) == 0xFE && (bytes[1] & 255) == 0xFF) {
            return decode(bytes, 2, StandardCharsets.UTF_16BE, entry);
        }
        try {
            return decode(bytes, 0, StandardCharsets.UTF_8, entry);
        } catch (CharacterCodingException utf8) {
            try {
                return decode(bytes, 0, Charset.forName("windows-31j"), entry);
            } catch (CharacterCodingException legacy) {
                throw new IOException("Script is neither UTF-8 nor Shift_JIS: " + entry, legacy);
            }
        }
    }

    private static String decode(byte[] bytes, int offset, Charset charset, String entry) throws CharacterCodingException {
        return charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                .toString();
    }
}
