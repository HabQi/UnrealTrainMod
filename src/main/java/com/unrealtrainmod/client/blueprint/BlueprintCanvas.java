/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.blueprint;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.unrealtrainmod.blueprint.BlueprintDefinition;
import com.unrealtrainmod.blueprint.BlueprintPlacementPlan;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.renderer.preview.PreviewCamera;
import com.unrealtrainmod.client.renderer.preview.PreviewRenderer;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.TrackMeshBuilder;
import com.unrealtrainmod.wiring.ConnectorData;
import com.unrealtrainmod.wiring.WireData;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

/** The orthographic views share their model, marker and pointer projection. */
final class BlueprintCanvas extends AbstractWidget implements AutoCloseable {
    private static final double PICK_RADIUS_SQUARED = 100;
    private static final double PREVIEW_SPACING = 32;
    private static final Quaternionf FRONT_ROTATION = new Quaternionf();
    // Keep the sections close to front-facing, with +Z running toward the upper right.
    private static final Quaternionf CROSS_ROTATION = new Quaternionf()
            .rotationX((float)Math.toRadians(-8)).rotateY((float)Math.toRadians(12));
    private static final Matrix4f CROSS_MATRIX = new Matrix4f().rotation(CROSS_ROTATION);
    private record Pick(UUID local, boolean next, int number, ConnectorData node) {}
    private record Preview(BlueprintDefinition draft, int variant, boolean cross, boolean threeD, int width, int height) {}
    private Preview displayed;
    private final BlueprintEditorScreen editor;
    private final PreviewRenderer renderer = new PreviewRenderer();
    private final PreviewCamera camera = new PreviewCamera();
    private final BlueprintScene scene = new BlueprintScene();
    private final UUID identity = UUID.randomUUID();
    private final List<Pick> picks = new ArrayList<>();
    private double centerX, centerY = 4, pixels = 22;
    private double crossCenterX, crossCenterY, crossFitScale;
    private double crossPanX, crossPanY, crossZoom = 1;
    private boolean dragging;
    private double dragX, dragY;
    private ModelBounds bounds = ModelBounds.MISSING;
    private Component diagnostic = Component.empty();
    BlueprintCanvas(BlueprintEditorScreen editor) {
        super(0, 0, 200, 200, Component.translatable("blueprint.canvas")); this.editor = editor;
    }
    void stopDrag() { dragging = false; }
    void reset() {
        centerX = editor.draft.tracks().stream().mapToDouble(BlueprintDefinition.Reference::x).average().orElse(0);
        centerY = 4; pixels = Math.max(8, Math.min(28, width / Math.max(16, editor.draft.tracks().size() * 6d))); camera.reset();
        crossPanX = crossPanY = 0;
        crossZoom = 1;
    }
    private UUID id(String value) { return UUID.nameUUIDFromBytes((identity + ":" + value).getBytes(StandardCharsets.UTF_8)); }
    static double trackY(BlueprintDefinition.Reference ref) {
        return ref.y() + TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET;
    }
    void rebuild() {
        // Panel switches and selection changes leave the retained geometry and camera intact.
        var preview = new Preview(editor.draft, editor.variant, editor.cross, editor.threeD, width, height);
        if (preview.equals(displayed)) return;
        picks.clear(); diagnostic = Component.empty();
        var definition = editor.draft; var ns = new ArrayList<ConnectorData>(); var ws = new ArrayList<WireData>();
        boolean both = editor.cross || editor.threeD;
        try {
            var plan = BlueprintPlacementPlan.generateAlong(definition, PREVIEW_SPACING, PREVIEW_SPACING,
                    editor.variant == 1, identity, distance -> definition.tracks().stream()
                            .map(ref -> new TrackPose(new TrackVector(ref.x(), trackY(ref), distance), new TrackVector(0, 0, 1),
                                    new TrackVector(1, 0, 0), new TrackVector(0, 1, 0), 0, ref.gauge()))
                            .toList());
            for (var station : plan.stations()) {
                if (!both && station.index() > 0) break;
                ns.addAll(station.nodes()); ws.addAll(station.wires());
                var section = definition.section(editor.variant + station.index());
                for (int i = 0; i < section.nodes().size(); i++) {
                    picks.add(new Pick(section.nodes().get(i).id(), station.index() > 0, i + 1, station.nodes().get(i)));
                }
            }
        } catch (IllegalArgumentException e) {
            // Incomplete editing drafts still show their existing nodes and resolvable connections.
            diagnostic = BlueprintClient.feedback(e.getMessage() == null ? "definition" : e.getMessage());
            var maps = new ArrayList<HashMap<UUID, ConnectorData>>();
            for (int station = 0; station < (both ? 2 : 1); station++) {
                var section = definition.section(editor.variant + station); var map = new HashMap<UUID, ConnectorData>();
                int number = 1;
                for (var n : section.nodes()) {
                    var ref = definition.tracks().get(n.track());
                    var position = n.position().add(ref.x(), trackY(ref), station * PREVIEW_SPACING);
                    var node = new ConnectorData(id(station + ":" + n.id()), n.model(), position, n.face(), Vec3.ZERO, n.angles(), 0);
                    ns.add(node); map.put(n.id(), node); picks.add(new Pick(n.id(), station > 0, number++, node));
                }
                maps.add(map);
            }
            for (int station = 0; station < maps.size(); station++) {
                var section = definition.section(editor.variant + station);
                for (var edge : section.edges()) addWire(ws, maps.get(station), maps.get(station), edge, station + ":in:");
                if (station + 1 < maps.size()) for (var edge : section.outgoing()) addWire(ws, maps.get(station), maps.get(station + 1), edge, station + ":out:");
            }
        }
        scene.set(ns, ws);
        double minX = -2, maxX = 2, minY = -1, maxY = 8, minZ = -2, maxZ = both ? PREVIEW_SPACING + 2 : 2;
        var boxes = new ArrayList<AABB>();
        for (var node : ns) {
            boxes.add(node.bounds());
            if (editor.cross) {
                var point = node.wirePoint();
                boxes.add(new AABB(point.x, point.y, point.z, point.x, point.y, point.z));
            }
        }
        for (var ref : definition.tracks()) boxes.add(new AABB(ref.x() - ref.gauge(), trackY(ref) - TrackMeshBuilder.RAIL_HEIGHT, -1,
                ref.x() + ref.gauge(), trackY(ref), both ? PREVIEW_SPACING + 1 : 1));
        for (var wire : ws) boxes.add(wire.bounds(scene.nodes.get(wire.first()), scene.nodes.get(wire.second())));
        for (var b : boxes) {
            minX = Math.min(minX, b.minX); maxX = Math.max(maxX, b.maxX); minY = Math.min(minY, b.minY); maxY = Math.max(maxY, b.maxY);
            minZ = Math.min(minZ, b.minZ); maxZ = Math.max(maxZ, b.maxZ);
        }
        bounds = new ModelBounds((float)minX, (float)minY, (float)minZ, (float)maxX, (float)maxY, (float)maxZ);
        if (editor.cross) {
            var center = new Vec3(bounds.centerX(), bounds.centerY(), bounds.centerZ());
            crossCenterX = projectX(center);
            crossCenterY = projectY(center);
            double projectedWidth = Math.abs(CROSS_MATRIX.m00()) * bounds.width() + Math.abs(CROSS_MATRIX.m20()) * bounds.length();
            double projectedHeight = Math.abs(CROSS_MATRIX.m01()) * bounds.width() + Math.abs(CROSS_MATRIX.m11()) * bounds.height()
                    + Math.abs(CROSS_MATRIX.m21()) * bounds.length();
            crossFitScale = Math.min(Math.max(1, width - 64) / projectedWidth, Math.max(1, height - 60) / projectedHeight);
        }
        displayed = preview;
    }
    private void addWire(List<WireData> output, HashMap<UUID, ConnectorData> from, HashMap<UUID, ConnectorData> to,
                         BlueprintDefinition.Edge edge, String suffix) {
        var a = from.get(edge.first()); var b = to.get(edge.second());
        if (a != null && b != null) output.add(new WireData(id(suffix + edge), a.id(), b.id(), edge.model()));
    }
    private double projectX(Vec3 point) {
        return editor.cross ? CROSS_MATRIX.m00() * point.x + CROSS_MATRIX.m20() * point.z : point.x;
    }
    private double projectY(Vec3 point) {
        return editor.cross ? CROSS_MATRIX.m01() * point.x + CROSS_MATRIX.m11() * point.y + CROSS_MATRIX.m21() * point.z : point.y;
    }
    private double viewCenterX() { return editor.cross ? crossCenterX + crossPanX : centerX; }
    private double viewCenterY() { return editor.cross ? crossCenterY + crossPanY : centerY; }
    private double viewScale() { return editor.cross ? crossFitScale * crossZoom : pixels; }
    private double screenX(double x) { return getX() + width / 2d + (x - viewCenterX()) * viewScale(); }
    private double screenY(double y) { return getY() + height / 2d - (y - viewCenterY()) * viewScale(); }
    private double viewX(double x) { return viewCenterX() + (x - getX() - width / 2d) / viewScale(); }
    private double viewY(double y) { return viewCenterY() - (y - getY() - height / 2d) / viewScale(); }

    private void drawRails(PoseStack pose, MultiBufferSource buffers, double fromZ, double toZ) {
        var lines = buffers.getBuffer(RenderType.lines());
        for (int i = 0; i < editor.draft.tracks().size(); i++) {
            var ref = editor.draft.tracks().get(i);
            boolean highlight = editor.highlightTrack() && i == editor.track;
            double halfWidth = TrackMeshBuilder.RAIL_WIDTH / 2, y = trackY(ref);
            for (int side = -1; side <= 1; side += 2) {
                double x = ref.x() + side * ref.gauge() / 2;
                LevelRenderer.renderLineBox(pose, lines, x - halfWidth, y - TrackMeshBuilder.RAIL_HEIGHT, fromZ,
                        x + halfWidth, y, toZ, highlight ? 1 : .5f, highlight ? .85f : .65f, highlight ? .3f : .8f, 1);
            }
        }
    }

    private Pick findPick(UUID id, boolean next) {
        for (var pick : picks) if (pick.next == next && pick.local.equals(id)) return pick;
        return null;
    }

    private void drawSelection3D(PoseStack pose, MultiBufferSource buffers, Pick first, Pick second) {
        if (editor.highlightPart() && editor.selected != null) {
            var pick = findPick(editor.selected, false);
            if (pick != null) LevelRenderer.renderLineBox(pose, buffers.getBuffer(RenderType.lines()),
                    pick.node.bounds().inflate(.015), 1, .85f, .3f, 1);
        }
        if (first == null || second == null) return;
        Vec3 a = first.node.wirePoint(), b = second.node.wirePoint();
        var lines = buffers.getBuffer(RenderType.lines());
        LevelRenderer.renderLineBox(pose, lines, new AABB(a, a).inflate(.14), 1, .85f, .3f, 1);
        LevelRenderer.renderLineBox(pose, lines, new AABB(b, b).inflate(.14), 1, .85f, .3f, 1);
        var direction = b.subtract(a).normalize();
        float nx = (float)direction.x, ny = (float)direction.y, nz = (float)direction.z;
        lines.addVertex(pose.last().pose(), (float)a.x, (float)a.y, (float)a.z)
                .setColor(0xFFFFDD55).setNormal(pose.last(), nx, ny, nz);
        lines.addVertex(pose.last().pose(), (float)b.x, (float)b.y, (float)b.z)
                .setColor(0xFFFFDD55).setNormal(pose.last(), nx, ny, nz);
    }

    @Override protected void renderWidget(GuiGraphics g, int mx, int my, float partial) {
        var link = editor.highlightedLink();
        var first = link == null ? null : findPick(link.first(), false);
        var second = link == null ? null : findPick(link.second(), editor.cross);
        Consumer<PoseStack> draw = pose -> {
            try (var bytes = new ByteBufferBuilder(65536)) {
                var buffers = MultiBufferSource.immediate(bytes); scene.render(pose, buffers, true, Vec3.ZERO, null, partial);
                if (editor.threeD) {
                    drawRails(pose, buffers, -1, PREVIEW_SPACING + 1);
                    drawSelection3D(pose, buffers, first, second);
                } else if (editor.cross) {
                    drawRails(pose, buffers, -1, 1);
                    drawRails(pose, buffers, PREVIEW_SPACING - 1, PREVIEW_SPACING + 1);
                }
                buffers.endBatch();
            }
        };
        if (editor.threeD) renderer.render(g, getX(), getY(), width, height, bounds, camera, draw);
        else renderer.renderOrthographic(g, getX(), getY(), width, height, viewCenterX(), viewCenterY(), viewScale(),
                editor.cross ? CROSS_ROTATION : FRONT_ROTATION, draw);
        g.enableScissor(getX(), getY(), getRight(), getBottom());
        var font = Minecraft.getInstance().font;
        if (!editor.threeD && !editor.cross) {
            int fromX = (int)Math.floor(viewX(getX())), toX = (int)Math.ceil(viewX(getRight()));
            int fromY = (int)Math.floor(viewY(getBottom())), toY = (int)Math.ceil(viewY(getY()));
            for (int x = fromX; x <= toX; x++) { int px = (int)screenX(x); g.vLine(px, getY(), getBottom(), x == 0 ? 0xAA6C879B : 0x443D5369); }
            for (int y = fromY; y <= toY; y++) { int py = (int)screenY(y); g.hLine(getX(), getRight(), py, y == 0 ? 0xAA6C879B : 0x443D5369); }
            for (int i = 0; i < editor.draft.tracks().size(); i++) {
                var ref = editor.draft.tracks().get(i); int x = (int)screenX(ref.x()), y = (int)screenY(trackY(ref));
                int half = (int)(ref.gauge() * pixels / 2);
                int railHeight = Math.max(2, (int)Math.ceil(TrackMeshBuilder.RAIL_HEIGHT * pixels));
                int color = editor.highlightTrack() && i == editor.track ? 0xFFFFDD55 : 0xFFC5D0DA;
                g.fill(x - half - 3, y, x - half + 3, y + railHeight, color);
                g.fill(x + half - 3, y, x + half + 3, y + railHeight, color);
                g.hLine(x - half - 6, x + half + 6, y + railHeight + 1, 0xFF889DB0);
                g.drawString(font, "#" + (i + 1) + " G=" + ref.gauge(), x - half, y + railHeight + 4, i == editor.track ? 0xFFFFDD88 : 0xFF99BBDD);
            }
        }
        if (!editor.threeD) {
            if (first != null && second != null) {
                var a = first.node.wirePoint();
                var b = second.node.wirePoint();
                drawConnection(g, (int)screenX(projectX(a)), (int)screenY(projectY(a)),
                        (int)screenX(projectX(b)), (int)screenY(projectY(b)), 0xFFFFDD55);
            }
            for (var pick : picks) {
                var point = pick.node.wirePoint();
                int x = (int)screenX(projectX(point)), y = (int)screenY(projectY(point));
                boolean source = !pick.next && pick.local.equals(editor.firstEndpoint);
                if (editor.cross && source && editor.resource != null && isMouseOver(mx, my) && !Screen.hasShiftDown()) {
                    drawConnection(g, x, y, mx, my, 0xCCFFAA55);
                }
                int color = source ? 0xFF88FF66 : pick.next ? 0xFFFFAA55 : 0xFF55DDFF;
                int radius = pick.next ? 5 : 3;
                g.renderOutline(x - radius, y - radius, radius * 2 + 1, radius * 2 + 1, color);
                g.drawString(font, (pick.next ? "+1:" : "0:") + pick.number, x + 7, y + (pick.next ? 3 : -10), color);
                if (pick == first || pick == second) g.renderOutline(x - 7, y - 7, 15, 15, 0xFFFFDD55);
                if (editor.highlightPart() && !pick.next && pick.local.equals(editor.selected)) {
                    var p = pick.node.origin();
                    g.renderOutline((int)screenX(projectX(p)) - 5, (int)screenY(projectY(p)) - 5, 11, 11, 0xFFFFFF66);
                }
            }
        }
        if (!editor.threeD) {
            var hint = editor.cross ? Component.translatable("blueprint.cross_hint",
                    editor.variant == 0 ? "A" : "B", editor.draft.alternating() && editor.variant == 0 ? "B" : "A")
                    : Component.translatable("blueprint.grid_hint", TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET);
            g.drawWordWrap(font, hint, getX() + 5, getY() + 5, width - 10, 0xFF99CCDD);
        }
        if (!diagnostic.getString().isEmpty()) g.drawString(font, font.plainSubstrByWidth(diagnostic.getString(), width - 10), getX() + 5, getBottom() - 14, 0xFFFFBB66);
        g.disableScissor();
        GuiTheme.recessedEdge(g, getX(), getY(), width, height, false);
        g.flush();
    }
    private static void drawConnection(GuiGraphics g, int x, int y, int mouseX, int mouseY, int color) {
        double dx = mouseX - x, dy = mouseY - y;
        var pose = g.pose();
        pose.pushPose();
        pose.translate(x, y, 0);
        pose.mulPose(Axis.ZP.rotation((float)Math.atan2(dy, dx)));
        GuiTheme.fill(g, 0, 0, (int)Math.hypot(dx, dy), 1, color);
        pose.popPose();
    }
    @Override public void onClick(double x, double y) {
        dragging = false; if (editor.threeD || Screen.hasShiftDown()) return;
        if (editor.wireTool) {
            pickEndpoint(x, y);
            return;
        }
        Pick best = null; double distance = PICK_RADIUS_SQUARED;
        for (var pick : picks) {
            if (pick.next) continue;
            double d = pickDistance(pick.node.origin(), x, y);
            if (d < distance) { best = pick; distance = d; }
        }
        if (best == null) {
            // Large models can be selected away from their authored origin.
            double wx = viewX(x), wy = viewY(y);
            for (var pick : picks) if (!pick.next) {
                var b = pick.node.bounds();
                if (wx >= b.minX && wx <= b.maxX && wy >= b.minY && wy <= b.maxY) { best = pick; break; }
            }
        }
        if (best != null) {
            var point = best.node.origin(); dragX = viewX(x) - point.x; dragY = viewY(y) - point.y;
            editor.select(best.local); dragging = true;
        } else editor.place(viewX(x), viewY(y));
    }
    private void pickEndpoint(double x, double y) {
        boolean next = editor.cross && editor.firstEndpoint != null;
        var candidates = new ArrayList<UUID>();
        boolean hitSource = false;
        for (var pick : picks) {
            if (pick.next != next || pickDistance(pick.node.wirePoint(), x, y) >= PICK_RADIUS_SQUARED) continue;
            if (!editor.cross && pick.local.equals(editor.firstEndpoint)) hitSource = true;
            else candidates.add(pick.local);
        }
        if (candidates.size() == 1 && !hitSource) editor.endpoint(candidates.getFirst(), next);
        else if (!candidates.isEmpty()) editor.chooseEndpoint(candidates, next);
    }
    private double pickDistance(Vec3 point, double x, double y) {
        double dx = screenX(projectX(point)) - x, dy = screenY(projectY(point)) - y;
        return dx * dx + dy * dy;
    }
    @Override protected void onDrag(double x, double y, double dx, double dy) {
        if (editor.threeD) { if (Screen.hasShiftDown()) camera.pan((float)(dx / width), (float)(-dy / height)); else camera.rotate(dx * .6, dy * .6); }
        else if (Screen.hasShiftDown()) pan(-dx / viewScale(), dy / viewScale());
        else if (dragging) editor.move(viewX(x) - dragX, viewY(y) - dragY);
    }
    @Override public boolean mouseReleased(double x, double y, int b) {
        boolean moved = dragging; dragging = false; if (moved) editor.refreshProperties(); return super.mouseReleased(x, y, b);
    }
    @Override public boolean mouseScrolled(double x, double y, double sx, double sy) {
        if (!isMouseOver(x, y)) return false;
        if (editor.threeD) camera.setZoom(camera.zoom() * Math.pow(1.1, sy));
        else {
            double wx = viewX(x), wy = viewY(y);
            double factor = Math.pow(1.1, sy);
            if (editor.cross) crossZoom = Math.clamp(crossZoom * factor, .25, 16);
            else pixels = Math.clamp(pixels * factor, 4, 160);
            pan(wx - viewX(x), wy - viewY(y));
        }
        return true;
    }
    private void pan(double x, double y) {
        if (editor.cross) {
            crossPanX += x;
            crossPanY += y;
        } else {
            centerX += x;
            centerY += y;
        }
    }
    @Override protected void updateWidgetNarration(NarrationElementOutput output) { output.add(NarratedElementType.TITLE, getMessage()); }
    public void close() { displayed = null; scene.close(); renderer.close(); }
}
