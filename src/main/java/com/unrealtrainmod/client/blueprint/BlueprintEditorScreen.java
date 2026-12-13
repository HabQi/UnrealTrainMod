/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.blueprint;

import com.unrealtrainmod.blueprint.BlueprintDefinition;
import com.unrealtrainmod.blueprint.BlueprintPayloads;
import com.unrealtrainmod.client.ClientButtonTextureManager;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.screen.RailModelScreen;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import com.unrealtrainmod.client.gui.widget.TrainEditBox;
import com.unrealtrainmod.client.gui.widget.TrainListWidget;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.track.model.RailCatalog;
import com.unrealtrainmod.wiring.WiringCatalog;
import com.unrealtrainmod.wiring.WiringDefinition;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleConsumer;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.client.gui.navigation.ScreenDirection;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

/** A/B front-elevation recipe editor. The item is changed only by an acknowledged save. */
final class BlueprintEditorScreen extends Screen implements BlueprintClient.ResponseScreen {
    final BlueprintDefinition original;
    BlueprintDefinition draft;
    final int slot;
    final ResourceKey<Level> dimension;
    private static final int LEFT = 8, PANEL = 206, ROW = 22;
    private static final int PARTS = 0, TRACKS = 1, LINKS = 2;
    private static final int RAIL_PICKER_ROW = 4;
    private boolean requireRails;
    int variant, track;
    private int property, highlight;
    boolean wireTool, cross, snap = true, threeD;
    UUID selected, firstEndpoint;
    WiringDefinition resource;
    private int nodeCursor = -1, edgeCursor, targetCursor;
    private UUID pending;
    private int top, bottom;
    private boolean managing, compactHeight;
    private TrainListWidget<WiringDefinition> resources;
    private EditBox search;
    private BlueprintCanvas canvas;
    private Button undo, redo;
    private record EndpointChoices(Set<UUID> candidates, boolean next) {}
    private EndpointChoices endpointChoices;
    private BlueprintPartList endpointList, objects;
    private int listTab;
    private final double[] listScroll = new double[3];
    private final int[] inspectorScroll = new int[3];
    private boolean revealSelection;
    private Component feedback = Component.empty();
    private final Set<EditBox> invalidFields = new java.util.HashSet<>();

    private record State(BlueprintDefinition draft, int variant, int track, UUID selected, int edge, int highlight) {}
    private final ArrayDeque<State> past = new ArrayDeque<>(), future = new ArrayDeque<>();
    private GuiEventListener editGroup;

    BlueprintEditorScreen(int slot, ResourceKey<Level> dimension, BlueprintDefinition saved) {
        super(Component.translatable("blueprint.editor"));
        original = draft = saved;
        this.slot = slot;
        this.dimension = dimension;
    }

    BlueprintEditorScreen(int slot, ResourceKey<Level> dimension, boolean requireRails, boolean alternating) {
        this(slot, dimension, BlueprintDefinition.empty());
        // The server still expects the untouched item's default definition as Original.
        draft = new BlueprintDefinition(original.name(), alternating, original.tracks(), original.a(), original.b());
        this.requireRails = requireRails;
        if (requireRails) showRailPicker(0);
    }

    private void showRailPicker(int index) {
        managing = true;
        property = highlight = TRACKS;
        track = index;
        revealSelection = true;
        inspectorScroll[TRACKS] = RAIL_PICKER_ROW;
    }

    BlueprintDefinition.Section section() { return variant == 1 && draft.alternating() ? draft.b() : draft.a(); }
    BlueprintDefinition.Section next() { return draft.alternating() ? (variant == 0 ? draft.b() : draft.a()) : draft.a(); }
    BlueprintDefinition.Node node() { return section().nodes().stream().filter(n -> n.id().equals(selected)).findFirst().orElse(null); }
    private State state() { return new State(draft, variant, track, selected, edgeCursor, highlight); }

    // A focused field or the canvas owns one continuous edit until focus changes or the drag ends.
    private void edit(BlueprintDefinition value) {
        if (draft.equals(value)) return;
        var focus = getFocused();
        var group = focus instanceof EditBox || focus == canvas ? focus : null;
        if (group == null || group != editGroup) {
            if (past.size() == 64) past.removeFirst();
            past.addLast(state());
            editGroup = group;
        }
        future.clear();
        draft = value;
        feedback = Component.empty();
        updateHistory();
    }

    private void updateHistory() {
        undo.active = pending == null && !past.isEmpty();
        redo.active = pending == null && !future.isEmpty();
    }

    private void restore(boolean forward) {
        var from = forward ? future : past;
        if (from.isEmpty()) return;
        (forward ? past : future).addLast(state());
        var saved = from.removeLast();
        draft = saved.draft();
        variant = saved.variant();
        track = saved.track();
        selected = saved.selected();
        edgeCursor = saved.edge();
        highlight = saved.highlight();
        firstEndpoint = null;
        feedback = Component.empty();
        revealSelection = true;
        canvas.stopDrag();
        rebuild();
    }

    private void section(BlueprintDefinition.Section s) {
        edit(variant == 0 ? new BlueprintDefinition(draft.name(), draft.alternating(), draft.tracks(), s, draft.b())
                : new BlueprintDefinition(draft.name(), true, draft.tracks(), draft.a(), s));
        canvas.rebuild();
    }

    @Override protected void init() {
        if (objects != null) listScroll[listTab] = objects.getScrollAmount();
        objects = endpointList = null;
        editGroup = null;
        invalidFields.clear();
        propertyLabels.clear();
        controls.clear();
        // Use the same GUI coordinates as the model picker, including text, tooltips and hit tests.
        compactHeight = height < 260;
        boolean wrap = width < (draft.alternating() ? 600 : 440);
        top = (wrap ? 82 : 58) - (compactHeight ? 4 : 0);
        bottom = height - (compactHeight ? 18 : 22);
        if (canvas == null) canvas = new BlueprintCanvas(this);
        canvas.active = true;
        toolbar(wrap);
        int canvasX = LEFT + PANEL + 8;
        canvas.setRectangle(Math.max(1, width - canvasX - LEFT), Math.max(1, bottom - top), canvasX, top);
        addRenderableWidget(canvas);
        canvas.rebuild();
        if (endpointChoices != null) {
            showEndpointChoices();
        } else {
            button(LEFT + 98, top, 108, managing ? "show_library" : "show_manager", () -> {
                managing = !managing;
                rebuild();
            });
            if (managing) manager(); else library();
        }
        if (pending != null) lock();
    }

    private void toolbar(boolean wrap) {
        int x = width >= 440 ? 88 : LEFT;
        int w = Math.min(70, (width - x - 84) / 4);
        int actions = width - LEFT - 4 * (w + 4);
        var name = new TrainEditBox(font, x, 6, Math.min(280, actions - x - 6), 18, text("name"));
        name.setHint(text("name"));
        name.setMaxLength(80);
        name.setValue(draft.name());
        name.setResponder(value -> edit(new BlueprintDefinition(value, draft.alternating(), draft.tracks(), draft.a(), draft.b())));
        addRenderableWidget(name);
        undo = button(actions, 5, w, "undo", () -> restore(false));
        redo = button(actions + w + 4, 5, w, "redo", () -> restore(true));
        updateHistory();
        button(actions + 2 * (w + 4), 5, w, "save", this::save);
        button(actions + 3 * (w + 4), 5, w, "close", this::onClose);

        if (draft.alternating()) {
            activeTab(button(98, 30, 24, "a", () -> switchVariant(0)), variant == 0);
            activeTab(button(126, 30, 24, "b", () -> switchVariant(1)), variant == 1);
            button(154, 30, 106, "copy_a", this::copyAToB);
        }

        int y = wrap ? 54 : 30;
        int start = wrap ? LEFT : draft.alternating() ? 270 : 98;
        int unit = Math.min(104, (width - start - LEFT - 18) / 4);
        var scope = button(start, y, unit + 12, cross ? "cross_connections" : "section", () -> {
            cross = !cross;
            threeD = false;
            edgeCursor = 0;
            selectTool(true);
        });
        if (wireTool) scope.setFGColor(GuiTheme.ACCENT);
        int views = start + unit + 22;
        button(views, y, unit - 12, "reset_view", canvas::reset);
        var snapping = button(views + unit - 8, y, unit, snap ? "snap_on" : "snap_off", () -> {
            snap = !snap;
            rebuild();
        });
        if (snap) snapping.setFGColor(GuiTheme.ACCENT);
        String view = threeD ? (cross ? "cross_view" : "front_view") : "three_d";
        var camera = button(views + 2 * unit - 4, y, unit, view, () -> { threeD = !threeD; rebuild(); });
        if (threeD) camera.setFGColor(GuiTheme.ACCENT);
    }

    private void copyAToB() {
        var a = new BlueprintDefinition.Section(draft.a().nodes(), draft.a().edges(), List.of());
        edit(new BlueprintDefinition(draft.name(), draft.alternating(), draft.tracks(), a, a));
        feedback = text("copy_clears_connections");
        switchVariant(variant);
    }

    private void switchVariant(int index) {
        variant = index;
        selected = firstEndpoint = null;
        nodeCursor = -1;
        targetCursor = edgeCursor = 0;
        revealSelection = true;
        rebuild();
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("blueprint." + key, args);
    }

    private void rebuild() { rebuildWidgets(); }

    private Button button(int x, int y, int w, String key, Runnable run) {
        var b = addRenderableWidget(Button.builder(text(key), ignored -> {
            editGroup = null;
            feedback = Component.empty();
            run.run();
        }).bounds(x, y, w, 20).build(TrainButton::new));
        b.setTooltip(Tooltip.create(text(key + ".hint")));
        return b;
    }

    private static void activeTab(Button b, boolean current) {
        if (current) {
            b.setFGColor(GuiTheme.ACCENT);
            b.active = false;
        }
    }

    private void selectTool(boolean wires) {
        if (wireTool != wires) {
            resource = null;
            resources = null;
        }
        wireTool = wires;
        if (!wires) cross = false;
        firstEndpoint = null;
        rebuild();
    }

    private void library() {
        // Leave room for a group heading and one complete 36-pixel button at GUI height 240.
        int toolsY = top + (compactHeight ? 22 : 24);
        int searchY = toolsY + (compactHeight ? 22 : 26);
        int listY = searchY + (compactHeight ? 22 : 24);
        activeTab(button(LEFT, toolsY, 101, "insulators", () -> selectTool(false)), !wireTool);
        activeTab(button(LEFT + 105, toolsY, 101, "wires", () -> selectTool(true)), wireTool);
        int listWidth = TrainListWidget.modelPickerWidth(BaseTrainScreen.panelWidthFor(width));
        int x = LEFT + (PANEL - listWidth) / 2;
        if (search == null) {
            search = new TrainEditBox(font, x, searchY, listWidth, 18, Component.translatable("gui.unrealtrainmod.models.search"));
            search.setHint(search.getMessage());
            search.setMaxLength(256);
            search.setResponder(value -> resources.filter(value));
        }
        search.setRectangle(listWidth, 18, x, searchY);
        search.active = true;
        search.setEditable(true);
        addRenderableWidget(search);
        int listHeight = Math.max(1, bottom - listY);
        if (resources == null) {
            resources = new TrainListWidget<>(minecraft, listWidth, listHeight, WiringCatalog.all(wireTool), d -> d.config().archive(),
                    d -> Component.literal(d.name()), d -> d.tags().isBlank() ? d.id().toString() : d.tags() + " · " + d.id(),
                    d -> ClientButtonTextureManager.INSTANCE.texture(d.buttonTexture()), d -> {
                        resource = d;
                        firstEndpoint = null;
                        feedback = Component.empty();
                    }, Component.translatable("wiring.unrealtrainmod.empty"), TrainListWidget.Layout.COMPACT);
            resources.select(resource);
            resources.filter(search.getValue());
        }
        double scroll = resources.getScrollAmount();
        resources.active = true;
        resources.setRectangle(listWidth, listHeight, x, listY);
        resources.setScrollAmount(scroll);
        addRenderableWidget(resources);
    }

    private record PropertyLabel(Component text, int row, int width) {}
    private record Control(AbstractWidget widget, int row) {}
    private final List<PropertyLabel> propertyLabels = new ArrayList<>();
    private final List<Control> controls = new ArrayList<>();
    private int inspectorTop, visibleRows, maxScroll;
    private Button up, down;

    private void tab(int index) {
        property = highlight = index;
        rebuild();
    }

    private void manager() {
        activeTab(button(LEFT, top + 24, 66, "parts", () -> tab(PARTS)), property == PARTS);
        activeTab(button(LEFT + 70, top + 24, 66, "tracks", () -> tab(TRACKS)), property == TRACKS);
        activeTab(button(LEFT + 140, top + 24, 66, "links", () -> tab(LINKS)), property == LINKS);
        int listY = top + 48;
        int rows = switch (property) {
            case PARTS -> node() == null ? 1 : 9;
            case TRACKS -> 8;
            default -> 7;
        };
        int space = bottom - listY - 24;
        int minList = Math.clamp(space / 3, 26, 80);
        visibleRows = Math.clamp((space - minList) / ROW, 1, rows);
        int listHeight = Math.max(24, space - visibleRows * ROW);
        inspectorTop = listY + listHeight + 24;
        objects = addRenderableWidget(new BlueprintPartList(LEFT, listY, PANEL, listHeight));
        listTab = property;
        switch (property) {
            case PARTS -> properties();
            case TRACKS -> tracks();
            case LINKS -> links();
        }
        objects.setScrollAmount(listScroll[property]);
        if (revealSelection && highlight == property) {
            objects.revealSelection();
            revealSelection = false;
        }
        maxScroll = rows - visibleRows;
        if (maxScroll > 0) {
            up = button(LEFT + 154, inspectorTop - 23, 24, "up", () -> scrollInspector(-1));
            down = button(LEFT + 182, inspectorTop - 23, 24, "down", () -> scrollInspector(1));
        }
        scrollInspector(0);
    }

    private void scrollInspector(int delta) {
        int offset = Math.clamp(inspectorScroll[property] + delta, 0, maxScroll);
        inspectorScroll[property] = offset;
        if (maxScroll > 0) {
            up.active = offset > 0;
            down.active = offset < maxScroll;
        }
        for (var control : controls) {
            var widget = control.widget();
            int row = control.row() - offset;
            widget.visible = row >= 0 && row < visibleRows;
            widget.setY(inspectorTop + row * ROW);
            if (!widget.visible && getFocused() == widget) clearFocus();
        }
    }

    private Button action(int row, int x, int w, String key, Runnable run) {
        var b = button(LEFT + x, 0, w, key, run);
        controls.add(new Control(b, row));
        return b;
    }

    private void label(int row, Component text) {
        propertyLabels.add(new PropertyLabel(text, row, PANEL));
    }

    private void field(String title, double value, int row, double step, DoubleConsumer update) {
        propertyLabels.add(new PropertyLabel(Component.literal(title), row, 28));
        var field = new TrainEditBox(font, LEFT + 32, 0, 116, 18, Component.literal(title));
        field.setMaxLength(24);
        field.setValue(format(value));
        field.setTooltip(Tooltip.create(text("field." + (property == TRACKS ? "track_" : "") + title + ".hint")));
        field.setResponder(input -> {
            try {
                double n = Double.parseDouble(input);
                if (!Double.isFinite(n) || Math.abs(n) > 1024) throw new NumberFormatException();
                update.accept(n);
                invalidFields.remove(field);
                field.setTextColor(0xFFFFFF);
            } catch (NumberFormatException e) {
                invalidFields.add(field);
                field.setTextColor(GuiTheme.ERROR);
            }
        });
        controls.add(new Control(addRenderableWidget(field), row));
        action(row, 152, 24, "minus", () -> step(field, -step));
        action(row, 180, 24, "plus", () -> step(field, step));
    }

    private void step(EditBox field, double step) {
        try { field.setValue(format(Double.parseDouble(field.getValue()) + step)); } catch (NumberFormatException ignored) { }
    }

    private static String format(double d) { return String.format(java.util.Locale.ROOT, "%.4f", d).replaceAll("0+$", "").replaceAll("\\.$", ""); }

    private void properties() {
        var nodes = section().nodes();
        for (int i = 0; i < nodes.size(); i++) {
            var part = nodes.get(i);
            objects.addPart(part, (i + 1) + ". ", part.id().equals(selected), () -> select(part.id()));
        }
        var n = node();
        if (n == null) {
            label(0, text("place_hint"));
            return;
        }
        for (int axis = 0; axis < 6; axis++) {
            final int coordinate = axis;
            double value = axis < 3 ? component(n.position(), axis) : component(n.angles(), axis - 3);
            field((axis < 3 ? "" : "R") + "XYZ".charAt(axis % 3), value, axis, axis < 3 ? .01 : 1, v -> {
                var current = node();
                replace(new BlueprintDefinition.Node(current.id(), current.model(), current.track(), coordinate < 3 ? with(current.position(), coordinate, v) : current.position(),
                        current.face(), coordinate >= 3 ? with(current.angles(), coordinate - 3, v) : current.angles()));
            });
        }
        action(6, 0, 100, "bind_track", () -> {
            var current = node();
            int t = (current.track() + 1) % draft.tracks().size();
            var old = draft.tracks().get(current.track());
            var next = draft.tracks().get(t);
            replace(new BlueprintDefinition.Node(current.id(), current.model(), t,
                    current.position().add(old.x() - next.x(), old.y() - next.y(), 0), current.face(), current.angles()));
            rebuild();
        });
        action(6, 106, 100, "install_face", () -> {
            var current = node();
            replace(new BlueprintDefinition.Node(current.id(), current.model(), current.track(), current.position(),
                    Direction.values()[(current.face().ordinal() + 1) % Direction.values().length], current.angles()));
            rebuild();
        });
        label(7, Component.literal("#" + (n.track() + 1) + " / " + n.face().getName()));
        action(8, 0, 64, "duplicate", () -> {
            var current = node();
            addPart(new BlueprintDefinition.Node(UUID.randomUUID(), current.model(), current.track(),
                    current.position().add(.25, 0, 0), current.face(), current.angles()));
        }).active = nodes.size() < BlueprintDefinition.MAX_NODES;
        action(8, 70, 66, "replace", () -> {
            var c = node();
            replace(new BlueprintDefinition.Node(c.id(), resource.id(), c.track(), c.position(), c.face(), c.angles()));
            rebuild();
        }).active = resource != null && !resource.wire();
        action(8, 142, 64, "delete", this::delete);
    }

    private void tracks() {
        for (int i = 0; i < draft.tracks().size(); i++) {
            int index = i;
            var ref = draft.tracks().get(i);
            var rail = RailCatalog.find(ref.railModel());
            String model = ref.railModel() == null ? text("rail_unset").getString()
                    : rail == null ? ref.railModel().toString() : rail.railName();
            objects.addObject(() -> "#" + (index + 1) + "  G=" + draft.tracks().get(index).gauge() + "  " + model,
                    (requireRails || ref.railModel() != null) && rail == null, index == track, () -> {
                        track = index;
                        highlight = TRACKS;
                        rebuild();
                    });
        }
        var ref = draft.tracks().get(track);
        label(0, text("reference_number", track + 1, draft.tracks().size()));
        field("X", ref.x(), 1, .01, v -> reference(v, null, null));
        field("Y", ref.y(), 2, .01, v -> reference(null, v, null));
        field("G", ref.gauge(), 3, .01, v -> {
            if (v <= 0 || v > 16) throw new NumberFormatException();
            reference(null, null, v);
        });
        action(RAIL_PICKER_ROW, 0, PANEL, "select_rail", () -> {
            if (!invalidFields.isEmpty()) {
                feedback = text("invalid_fields");
                return;
            }
            var player = minecraft.player;
            if (player == null) return;
            minecraft.setScreen(new RailModelScreen(slot, player.getMainHandItem(), dimension, this, ref.railModel(), id -> {
                var refs = new ArrayList<>(draft.tracks());
                var current = refs.get(track);
                refs.set(track, new BlueprintDefinition.Reference(current.name(), current.x(), current.y(), current.gauge(), id));
                edit(new BlueprintDefinition(draft.name(), draft.alternating(), refs, draft.a(), draft.b()));
            }));
        });
        action(5, 0, 100, "add_track", () -> {
            var refs = new ArrayList<>(draft.tracks());
            refs.add(new BlueprintDefinition.Reference(Integer.toString(refs.size() + 1), refs.getLast().x() + 5, 0, 1.435));
            edit(new BlueprintDefinition(draft.name(), draft.alternating(), refs, draft.a(), draft.b()));
            track = refs.size() - 1;
            revealSelection = true;
            rebuild();
        }).active = draft.tracks().size() < BlueprintDefinition.MAX_TRACKS;
        action(5, 106, 100, "remove_track", () -> {
            if (draft.tracks().size() == 1 || java.util.stream.Stream.concat(draft.a().nodes().stream(), draft.b().nodes().stream()).anyMatch(n -> n.track() == track)) {
                feedback = text("track_in_use");
                return;
            }
            var refs = new ArrayList<>(draft.tracks());
            refs.remove(track);
            edit(new BlueprintDefinition(draft.name(), draft.alternating(), refs, renumber(draft.a(), track), renumber(draft.b(), track)));
            track = Math.min(track, refs.size() - 1);
            revealSelection = true;
            rebuild();
        });
        label(6, text("track_origin"));
        label(7, text("rail_surface", TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET));
    }

    private static BlueprintDefinition.Section renumber(BlueprintDefinition.Section s, int removed) {
        return new BlueprintDefinition.Section(s.nodes().stream().map(n -> new BlueprintDefinition.Node(n.id(), n.model(), n.track() > removed ? n.track() - 1 : n.track(), n.position(), n.face(), n.angles())).toList(), s.edges(), s.outgoing());
    }
    private void reference(Double x, Double y, Double gauge) {
        var refs = new ArrayList<>(draft.tracks()); var old = refs.get(track);
        refs.set(track, new BlueprintDefinition.Reference(old.name(), x == null ? old.x() : x,
                y == null ? old.y() : y, gauge == null ? old.gauge() : gauge, old.railModel()));
        edit(new BlueprintDefinition(draft.name(), draft.alternating(), refs, draft.a(), draft.b())); canvas.rebuild();
    }

    private List<BlueprintDefinition.Edge> edges() {
        return cross ? section().outgoing() : section().edges();
    }

    boolean highlightTrack() { return highlight == TRACKS; }
    boolean highlightPart() { return highlight == PARTS; }
    BlueprintDefinition.Edge highlightedLink() {
        var list = edges();
        return highlight == LINKS && !list.isEmpty() ? list.get(Math.min(edgeCursor, list.size() - 1)) : null;
    }

    private void links() {
        var edges = edges();
        edgeCursor = Math.min(edgeCursor, Math.max(0, edges.size() - 1));
        for (int i = 0; i < edges.size(); i++) {
            int index = i;
            var edge = edges.get(i);
            var definition = WiringCatalog.find(edge.model());
            String model = definition == null ? edge.model().toString() : definition.name();
            String endpoints = endpointLabel(edge.first(), false) + " → " + endpointLabel(edge.second(), cross);
            String label = endpoints + "  " + model;
            objects.addObject(() -> label, definition == null, index == edgeCursor, () -> {
                edgeCursor = index;
                highlight = LINKS;
                rebuild();
            });
            if (index == edgeCursor) {
                label(0, Component.literal(model));
                label(1, Component.literal(endpoints));
            }
        }
        if (edges.isEmpty()) label(0, text(cross ? "cross_count" : "link_count", 0));
        action(2, 0, PANEL, "delete_link", () -> {
            var list = new ArrayList<>(edges);
            list.remove(edgeCursor);
            changeEdges(list);
            edgeCursor = Math.min(edgeCursor, Math.max(0, list.size() - 1));
            revealSelection = true;
            rebuild();
        }).active = !edges.isEmpty();
        var source = section().nodes();
        var target = cross ? next().nodes() : source;
        action(3, 0, 100, "source_endpoint", () -> {
            nodeCursor = (nodeCursor + 1) % source.size();
            firstEndpoint = source.get(nodeCursor).id();
            rebuild();
        }).active = !source.isEmpty();
        action(3, 106, 100, "target_endpoint", () -> {
            targetCursor = (targetCursor + 1) % target.size();
            rebuild();
        }).active = !target.isEmpty();
        UUID destination = target.isEmpty() ? null : target.get(targetCursor % target.size()).id();
        label(4, Component.literal((firstEndpoint == null ? "—" : endpointLabel(firstEndpoint, false)) + " → "
                + (destination == null ? "—" : endpointLabel(destination, cross))));
        action(5, 0, PANEL, "add_connection", () -> endpoint(destination, cross))
                .active = resource != null && resource.wire() && firstEndpoint != null && destination != null
                && (cross || !destination.equals(firstEndpoint));
        label(6, text(cross ? "connection_hint" : "section_connection_hint"));
    }

    private void changeEdges(List<BlueprintDefinition.Edge> list) {
        section(new BlueprintDefinition.Section(section().nodes(), cross ? section().edges() : list, cross ? list : section().outgoing()));
    }

    void chooseEndpoint(List<UUID> candidates, boolean next) {
        if (pending != null) return;
        endpointChoices = new EndpointChoices(Set.copyOf(candidates), next);
        rebuild();
    }
    private void showEndpointChoices() {
        var choices = endpointChoices;
        endpointList = new BlueprintPartList(LEFT, top + 32, PANEL, bottom - top - 56);
        var nodes = (choices.next() ? next() : section()).nodes();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            if (choices.candidates().contains(node.id())) {
                String label = endpointLabel(i + 1, choices.next()) + " · Z " + format(node.position().z) + " · ";
                endpointList.addPart(node, label, false, () -> endpoint(node.id(), choices.next()));
            }
        }
        addRenderableWidget(endpointList);
        button(LEFT, bottom - 20, PANEL, "cancel_endpoint_choice", this::dismissEndpointChoices);
        setInitialFocus(endpointList);
    }
    private void dismissEndpointChoices() {
        endpointChoices = null;
        rebuild();
    }
    private String endpointLabel(UUID id, boolean next) {
        var nodes = next ? next().nodes() : section().nodes();
        for (int i = 0; i < nodes.size(); i++) if (nodes.get(i).id().equals(id))
            return endpointLabel(i + 1, next);
        return "?";
    }
    private String endpointLabel(int number, boolean next) {
        String section = (next && draft.alternating() ? variant == 0 : variant == 1) ? "B" : "A";
        return Component.translatable(next ? "blueprint.endpoint_next" : "blueprint.endpoint_current", section, number).getString();
    }

    void select(UUID id) {
        selected = id;
        highlight = PARTS;
        if (managing) property = PARTS;
        revealSelection = true;
        rebuild();
    }

    private void addPart(BlueprintDefinition.Node part) {
        var nodes = new ArrayList<>(section().nodes());
        nodes.add(part);
        section(new BlueprintDefinition.Section(nodes, section().edges(), section().outgoing()));
        select(part.id());
    }

    void place(double x, double y) {
        if (pending != null || resource == null || resource.wire() || cross || section().nodes().size() >= BlueprintDefinition.MAX_NODES) return;
        var ref = draft.tracks().get(track);
        var n = new BlueprintDefinition.Node(UUID.randomUUID(), resource.id(), track, new Vec3(snap(x) - ref.x(), snap(y) - BlueprintCanvas.trackY(ref), 0), Direction.UP, Vec3.ZERO);
        addPart(n);
    }
    void refreshProperties() {
        editGroup = null;
        if (managing) rebuild();
    }
    double snap(double v) { return snap ? Math.round(v * 4) / 4d : v; }
    void move(double x, double y) {
        var n = node(); if (n == null || pending != null) return; var ref = draft.tracks().get(n.track());
        replace(new BlueprintDefinition.Node(n.id(), n.model(), n.track(), new Vec3(snap(x) - ref.x(), snap(y) - BlueprintCanvas.trackY(ref), n.position().z), n.face(), n.angles()));
    }
    private void replace(BlueprintDefinition.Node node) {
        section(new BlueprintDefinition.Section(section().nodes().stream().map(n -> n.id().equals(node.id()) ? node : n).toList(), section().edges(), section().outgoing()));
    }
    void endpoint(UUID id, boolean next) {
        if (pending != null) return;
        endpointChoices = null;
        if (firstEndpoint == null) {
            if (!next) firstEndpoint = id;
        } else connect(id, next);
        rebuild();
    }
    private void connect(UUID target, boolean next) {
        if (resource == null || !resource.wire() || next != cross || !cross && target.equals(firstEndpoint)) return;
        var list = new ArrayList<>(edges());
        var edge = new BlueprintDefinition.Edge(firstEndpoint, target, resource.id());
        if (list.stream().anyMatch(e -> e.model().equals(edge.model()) && (e.first().equals(edge.first()) && e.second().equals(edge.second())
                || !cross && e.first().equals(edge.second()) && e.second().equals(edge.first())))) { feedback = BlueprintClient.feedback("duplicate"); return; }
        if (section().edges().size() + section().outgoing().size() >= BlueprintDefinition.MAX_EDGES) return;
        list.add(edge);
        changeEdges(list);
        firstEndpoint = null;
        highlight = LINKS;
        edgeCursor = list.size() - 1;
        revealSelection = true;
        feedback = text("connection_added");
    }
    private void delete() {
        if (selected == null) return; UUID id = selected;
        var current = section();
        var cleaned = new BlueprintDefinition.Section(current.nodes().stream().filter(n -> !n.id().equals(id)).toList(),
                current.edges().stream().filter(e -> !e.first().equals(id) && !e.second().equals(id)).toList(),
                current.outgoing().stream().filter(e -> !e.first().equals(id) && (draft.alternating() || !e.second().equals(id))).toList());
        if (draft.alternating()) {
            var other = next(); other = new BlueprintDefinition.Section(other.nodes(), other.edges(), other.outgoing().stream().filter(e -> !e.second().equals(id)).toList());
            edit(variant == 0 ? new BlueprintDefinition(draft.name(), true, draft.tracks(), cleaned, other)
                    : new BlueprintDefinition(draft.name(), true, draft.tracks(), other, cleaned));
        } else edit(new BlueprintDefinition(draft.name(), false, draft.tracks(), cleaned, draft.b()));
        selected = null;
        firstEndpoint = null;
        rebuild();
    }

    private void lock() {
        for (var child : children()) if (child instanceof AbstractWidget widget) {
            widget.active = false;
            if (widget instanceof EditBox field) field.setEditable(false);
        }
    }

    private void save() {
        if (!invalidFields.isEmpty()) {
            feedback = text("invalid_fields");
            return;
        }
        if (requireRails) {
            for (int i = 0; i < draft.tracks().size(); i++) {
                var model = draft.tracks().get(i).railModel();
                if (NativeTurnoutCatalog.contains(model) || RailCatalog.find(model) == null) {
                    showRailPicker(i);
                    feedback = text(model == null ? "rail_required" : "rail_unavailable", i + 1);
                    rebuild();
                    return;
                }
            }
        }
        try {
            draft.validate(false); var tag = new CompoundTag(); tag.putInt("Slot", slot); tag.put("Original", original.save()); tag.put("Definition", draft.save());
            pending = BlueprintClient.command(BlueprintPayloads.Action.SAVE, tag); feedback = Component.translatable("blueprint.saving");
            lock();
        } catch (IllegalArgumentException e) { feedback = BlueprintClient.feedback("definition"); }
    }
    public void accept(BlueprintPayloads.Message p) {
        if (!p.request().equals(pending)) return;
        pending = null;
        if (p.key().equals("saved")) onClose();
        else {
            feedback = BlueprintClient.feedback(p.key());
            rebuild();
        }
    }
    static double component(Vec3 v, int i) { return i == 0 ? v.x : i == 1 ? v.y : v.z; }
    private static Vec3 with(Vec3 v, int i, double n) { return new Vec3(i == 0 ? n : v.x, i == 1 ? n : v.y, i == 2 ? n : v.z); }

    @Override public void render(GuiGraphics g, int mx, int my, float partial) {
        GuiTheme.window(g, 0, 0, width, height, top - 4, 0xFF);
        GuiTheme.recessedPanel(g, LEFT - 3, top - 3, PANEL + 6, bottom - top + 6, GuiTheme.RECESS, false);
        GuiTheme.fill(g, 1, bottom + 5, width - 1, bottom + 6, GuiTheme.WELL);
        if (width >= 440) g.drawString(font, text("title"), LEFT, 11, GuiTheme.TEXT, false);
        g.drawString(font, text(draft.alternating() ? "alternating" : "single"), LEFT + 3, 36, GuiTheme.ACCENT, false);
        if (endpointChoices != null) {
            g.drawString(font, text(firstEndpoint == null ? "choose_source" : "choose_target"), LEFT, top + 3, GuiTheme.ACCENT, false);
            if (firstEndpoint != null) g.drawString(font, endpointLabel(firstEndpoint, false), LEFT, top + 17, GuiTheme.TEXT, false);
        } else {
            g.drawString(font, text(managing ? "manager" : "library"), LEFT + 3, top + 6, GuiTheme.ACCENT, false);
            if (managing) {
                g.drawString(font, text("inspector"), LEFT + 3, inspectorTop - 16, GuiTheme.ACCENT, false);
                for (var label : propertyLabels) {
                    int row = label.row() - inspectorScroll[property];
                    if (row < 0 || row >= visibleRows) continue;
                    int y = inspectorTop + row * ROW + 5;
                    String value = label.text().getString();
                    g.drawString(font, font.plainSubstrByWidth(value, label.width()), LEFT, y, GuiTheme.TEXT, false);
                    if (mx >= LEFT && mx < LEFT + label.width() && my >= y && my < y + font.lineHeight && font.width(value) > label.width())
                        setTooltipForNextRenderPass(label.text());
                }
            }
        }
        g.flush();
        super.render(g, mx, my, partial);
        var s = section();
        var counts = text("counts", s.nodes().size(), s.edges().size() + s.outgoing().size(), draft.tracks().size());
        int countsX = width - LEFT - font.width(counts);
        int statusY = height - font.lineHeight - (compactHeight ? 2 : 3);
        g.drawString(font, counts, countsX, statusY, GuiTheme.ACCENT, false);
        String message = feedback.getString();
        if (message.isEmpty()) {
            String key = threeD ? "inspect_hint" : wireTool ? (cross ? "cross_tool_hint" : "wire_tool_hint") : "editor_hint";
            message = (resource == null ? "" : resource.name() + " | ") + text(key).getString();
        }
        int available = countsX - LEFT - 8;
        g.drawString(font, font.plainSubstrByWidth(message, available), LEFT, statusY, 0xFFFFDD88, false);
        if (my > bottom && mx < countsX && font.width(message) > available) setTooltipForNextRenderPass(Component.literal(message));
        g.flush();
    }

    @Override public void setFocused(GuiEventListener listener) {
        if (listener != getFocused()) editGroup = null;
        super.setFocused(listener);
    }

    @Override public boolean mouseClicked(double x, double y, int b) {
        if (pending != null) return true;
        boolean choosing = endpointChoices != null;
        if (choosing && (x < LEFT || x >= LEFT + PANEL || y < top || y >= bottom)) {
            dismissEndpointChoices();
            return true;
        }
        boolean handled = super.mouseClicked(x, y, b);
        // Button and row callbacks can replace the very widget that handled the click.
        if (getFocused() != null && !children().contains(getFocused())) clearFocus();
        if (!choosing && endpointList != null) setInitialFocus(endpointList);
        return handled;
    }

    @Override
    @SuppressWarnings("null") // Wrapping a non-null child path produces a non-null path.
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (pending != null) return true;
        if (endpointList == null) {
            if (hasControlDown() && (key == GLFW.GLFW_KEY_Z || key == GLFW.GLFW_KEY_Y)) {
                restore(key == GLFW.GLFW_KEY_Y);
                return true;
            }
            return super.keyPressed(key, scanCode, modifiers);
        }
        if (key == GLFW.GLFW_KEY_ESCAPE) {
            dismissEndpointChoices();
        } else if (key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_DOWN) {
            var direction = key == GLFW.GLFW_KEY_UP ? ScreenDirection.UP : ScreenDirection.DOWN;
            var path = endpointList.nextFocusPath(new FocusNavigationEvent.ArrowNavigation(direction));
            if (path != null) changeFocus(ComponentPath.path(this, path));
        } else {
            endpointList.keyPressed(key, scanCode, modifiers);
        }
        return true;
    }

    @Override public boolean mouseScrolled(double x, double y, double sx, double sy) {
        if (pending != null) return true;
        if (endpointList != null) return endpointList.mouseScrolled(x, y, sx, sy);
        if (managing && x >= LEFT && x < LEFT + PANEL && y >= inspectorTop - 24 && y < bottom) {
            scrollInspector((int)-Math.signum(sy));
            return true;
        }
        return super.mouseScrolled(x, y, sx, sy);
    }
    @Override public void tick() {
        if (!BlueprintClient.canEdit(slot, dimension)) onClose();
    }
    @Override public boolean isPauseScreen() { return false; }
    @Override public void renderBackground(GuiGraphics g, int mx, int my, float partial) { }
    @Override public void removed() { if (canvas != null) canvas.close(); super.removed(); }
}
