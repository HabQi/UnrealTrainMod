/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.widget;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.ListEntryImage;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.track.RailSelection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.client.gui.navigation.ScreenDirection;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

/** Package-grouped model entries, with a retained selection independent of filtering. */
public final class TrainListWidget<T> extends ObjectSelectionList<TrainListWidget.Row<T>> {
    public enum Layout {
        SPACED, COMPACT, VEHICLE;

        private boolean compact() { return this != SPACED; }
    }

    private static final int ARTWORK_HEIGHT = 36;
    private static final int TOGGLE_SIZE = 14;
    // Left frame edge, scrollbar separator, scrollbar, right frame edge.
    private static final int COMPACT_FRAME_WIDTH = 1 + 1 + SCROLLBAR_WIDTH + 1;
    private static final ResourceLocation VEHICLE_BUTTON_BACKGROUND = ResourceLocation.fromNamespaceAndPath(
            UnrealTrainMod.MODID, "textures/gui/button_none.png");

    public static int modelPickerWidth(int panelWidth) {
        // Preserve the artwork width that the picker used before removing its list padding.
        int artworkWidth = Math.clamp((panelWidth - 3 * GuiTheme.PADDING) * 2 / 5 - 16, 74, 184);
        return artworkWidth + COMPACT_FRAME_WIDTH;
    }

    private final Map<String, List<T>> groups = new LinkedHashMap<>();
    private final List<Row<T>> matches = new ArrayList<>();
    private final Set<String> collapsed = new HashSet<>();
    private Set<String> activeCollapsed = collapsed;
    // One slot per heading, two per model. Keep a single selectable entry for each model.
    private final List<Row<T>> slots = new ArrayList<>();
    private final Function<T, Component> groupLabel;
    private final Function<T, Component> label;
    private final Function<T, String> detail;
    private final Function<T, ListEntryImage> image;
    private final Consumer<T> onSelect;
    private final Component emptyMessage;
    private final Layout layout;
    private T selectedValue;
    private boolean selectionMatches;
    private Row<T> hoveredRow;
    private Runnable onGroupToggle;

    public TrainListWidget(Minecraft minecraft, int width, int height, List<T> items,
                           Function<T, Path> archive, Function<T, Component> label,
                           Function<T, String> detail, Function<T, ListEntryImage> image,
                           Consumer<T> onSelect, Component emptyMessage, Layout layout) {
        this(minecraft, width, height, items, item -> archive.apply(item).toString(),
                item -> Component.literal(archive.apply(item).getFileName().toString()),
                label, detail, image, onSelect, emptyMessage, layout);
    }

    public TrainListWidget(Minecraft minecraft, int width, int height, List<T> items,
                           Function<T, String> groupKey, Function<T, Component> groupLabel, Function<T, Component> label,
                           Function<T, String> detail, Function<T, ListEntryImage> image, Consumer<T> onSelect,
                           Component emptyMessage, Layout layout) {
        super(minecraft, layout.compact() ? width - COMPACT_FRAME_WIDTH : width, height, 0,
                layout.compact() ? ARTWORK_HEIGHT : ARTWORK_HEIGHT + 4);
        this.emptyMessage = emptyMessage;
        for (var item : items) groups.computeIfAbsent(groupKey.apply(item), key -> new ArrayList<>()).add(item);
        for (var group : groups.values()) {
            if (group.getFirst() instanceof RailSelection rail && rail.rail() == null) continue;
            group.sort((first, second) -> compareNames(label.apply(first).getString(), label.apply(second).getString()));
        }
        this.groupLabel = groupLabel;
        this.label = label;
        this.detail = detail;
        this.image = image;
        this.onSelect = onSelect;
        this.layout = layout;
    }

    /** Compare digit runs by magnitude without converting them to fixed-width numbers. */
    private static int compareNames(String first, String second) {
        int i = 0, j = 0;
        while (i < first.length() && j < second.length()) {
            char a = first.charAt(i), b = second.charAt(j);
            if (isDigit(a) && isDigit(b)) {
                int firstEnd = i, secondEnd = j;
                while (firstEnd < first.length() && isDigit(first.charAt(firstEnd))) firstEnd++;
                while (secondEnd < second.length() && isDigit(second.charAt(secondEnd))) secondEnd++;
                while (i < firstEnd && first.charAt(i) == '0') i++;
                while (j < secondEnd && second.charAt(j) == '0') j++;
                int lengthOrder = Integer.compare(firstEnd - i, secondEnd - j);
                if (lengthOrder != 0) return lengthOrder;
                while (i < firstEnd) {
                    int digitOrder = Character.compare(first.charAt(i++), second.charAt(j++));
                    if (digitOrder != 0) return digitOrder;
                }
                i = firstEnd;
                j = secondEnd;
            } else {
                int order = Character.compare(a, b);
                if (order != 0) return order;
                i++;
                j++;
            }
        }
        return Integer.compare(first.length() - i, second.length() - j);
    }

    private static boolean isDigit(char value) { return value >= '0' && value <= '9'; }

    public void filter(String query) {
        String filter = query.strip().toLowerCase(Locale.ROOT);
        activeCollapsed = filter.isEmpty() ? collapsed : new HashSet<>();
        matches.clear();
        for (var group : groups.entrySet()) {
            boolean first = true;
            for (var item : group.getValue()) {
                var button = item instanceof RailSelection rail && rail.rail() == null ? NativeRailButton.of(rail.id()) : null;
                if (!filter.isEmpty()) {
                    String search = label.apply(item).getString() + " " + groupLabel.apply(item).getString() + " " + detail.apply(item);
                    if (button != null) search += " " + button.title().getString() + " " + button.code();
                    if (!search.toLowerCase(Locale.ROOT).contains(filter)) continue;
                }
                if (first) {
                    matches.add(new Row<>(this, null, group.getKey(), groupLabel.apply(item), null));
                    first = false;
                }
                matches.add(new Row<>(this, item, group.getKey(), null, button));
            }
        }
        setFocused(null);
        rebuildRows();
        setScrollAmount(0);
        revealSelected();
    }

    private void rebuildRows() {
        clearEntries();
        slots.clear();
        hoveredRow = null;
        for (var row : matches) {
            if (row.heading == null && activeCollapsed.contains(row.groupKey)) continue;
            row.offset = slots.size() * (itemHeight / 2);
            addEntry(row);
            slots.add(row);
            if (row.heading == null) slots.add(row);
        }
        restoreSelection();
        clampScrollAmount();
    }

    public void setOnGroupToggle(Runnable action) { onGroupToggle = action; }

    private void toggleGroup(String key) {
        if (!activeCollapsed.remove(key)) activeCollapsed.add(key);
        rebuildRows();
        if (onGroupToggle != null) onGroupToggle.run();
    }

    public boolean hasMatchingSelection() { return selectionMatches; }

    public void select(T item) {
        selectedValue = item;
        restoreSelection();
        revealSelected();
    }

    private void restoreSelection() {
        selectionMatches = false;
        super.setSelected(null);
        if (selectedValue == null) return;
        for (var row : matches) {
            if (!Objects.equals(row.item, selectedValue)) continue;
            selectionMatches = true;
            if (!activeCollapsed.contains(row.groupKey)) super.setSelected(row);
            return;
        }
    }

    @Override
    public void setRectangle(int width, int height, int x, int y) {
        if (layout.compact()) super.setRectangle(width - COMPACT_FRAME_WIDTH, height, x + 1, y);
        else super.setRectangle(width, height, x, y);
        clampScrollAmount();
        revealSelected();
    }

    private void revealSelected() {
        var row = getSelected();
        if (row != null) ensureVisible(row);
    }

    @Override
    public void setSelected(Row<T> row) {
        if (row != null && (!active || row.heading != null)) return;
        super.setSelected(row);
        if (row != null && !Objects.equals(selectedValue, row.item)) {
            selectedValue = row.item;
            selectionMatches = true;
            onSelect.accept(row.item);
        }
    }

    @Override public int getRowWidth() { return layout.compact() ? getWidth() : getWidth() - 20; }
    @Override public int getRowLeft() { return layout.compact() ? getX() : super.getRowLeft(); }
    @Override protected int getMaxPosition() { return slots.size() * (itemHeight / 2); }
    @Override protected int getRowTop(int index) { return getEntry(index).top(); }
    @Override protected int getRowBottom(int index) { return getEntry(index).top() + getEntry(index).height(); }
    @Override protected int getScrollbarPosition() { return layout.compact() ? getRight() + 1 : getRight() - 7; }
    @Override protected boolean isValidMouseClick(int button) { return active && super.isValidMouseClick(button); }

    private int contentTop() { return super.getRowTop(0); }

    @Override
    protected void ensureVisible(Row<T> row) {
        int top = row.top();
        int bottom = top + row.height();
        if (top < getY()) setScrollAmount(getScrollAmount() + top - getY());
        else if (bottom > getBottom()) setScrollAmount(getScrollAmount() + bottom - getBottom());
    }

    @Override
    protected void centerScrollOn(Row<T> row) {
        setScrollAmount(getScrollAmount() + row.top() - getY() + (row.height() - height) / 2.0);
    }

    // Native getEntryAtPosition is final and assumes every entry occupies a full itemHeight.
    private Row<T> rowAt(double mouseX, double mouseY) {
        if (mouseX < getRowLeft() || mouseX >= getRowRight() || mouseY < getY() || mouseY >= getBottom()) return null;
        int y = (int)Math.floor(mouseY) - contentTop();
        return y >= 0 && y < getMaxPosition() ? slots.get(y / (itemHeight / 2)) : null;
    }

    @Override protected Row<T> getHovered() { return hoveredRow; }

    @Override
    public NarrationPriority narrationPriority() {
        if (isFocused()) return NarrationPriority.FOCUSED;
        return hoveredRow != null ? NarrationPriority.HOVERED : NarrationPriority.NONE;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!isValidMouseClick(button) || !isMouseOver(mouseX, mouseY)) return false;
        if (scrollbarVisible() && mouseX >= getScrollbarPosition()) return super.mouseClicked(mouseX, mouseY, button);
        updateScrollingState(mouseX, mouseY, button);
        var row = rowAt(mouseX, mouseY);
        if (row == null || !row.mouseClicked(mouseX, mouseY, button)) return false;
        setFocused(row);
        return true;
    }

    @Override
    public boolean isMouseOver(double mouseX, double mouseY) {
        if (super.isMouseOver(mouseX, mouseY)) return true;
        if (!layout.compact() || !scrollbarVisible()) return false;
        int scrollbarX = getScrollbarPosition();
        return mouseX >= scrollbarX && mouseX < scrollbarX + SCROLLBAR_WIDTH
                && mouseY >= getY() && mouseY <= getBottom();
    }

    @Override
    public ComponentPath nextFocusPath(FocusNavigationEvent event) {
        return active ? super.nextFocusPath(event) : null;
    }

    @Override
    protected Row<T> nextEntry(ScreenDirection direction) {
        return super.nextEntry(direction, row -> row.heading == null);
    }

    @Override
    protected void narrateListElementPosition(NarrationElementOutput output, Row<T> entry) {
        if (entry.heading != null) return;
        int count = 0;
        int position = 0;
        for (var row : children()) {
            if (row.heading != null) continue;
            count++;
            if (row == entry) position = count;
        }
        if (count > 1 && position > 0) {
            output.add(NarratedElementType.POSITION, Component.translatable("narrator.position.list", position, count));
        }
    }

    @Override
    protected void renderListBackground(GuiGraphics graphics) {
        if (layout.compact()) {
            GuiTheme.recessedPanel(graphics, getX() - 1, getY(), width + COMPACT_FRAME_WIDTH, height, GuiTheme.WELL, false);
            GuiTheme.fill(graphics, getRight(), getY() + 1, getRight() + 1, getBottom() - 1, GuiTheme.RECESS);
        } else {
            GuiTheme.recessedPanel(graphics, getX(), getY(), width, height, GuiTheme.WELL, false);
        }
        graphics.flush();
    }

    @Override
    protected void renderItem(GuiGraphics graphics, int mouseX, int mouseY, float partialTick,
                              int index, int left, int top, int width, int height) {
        var row = getEntry(index);
        if (row.heading != null) {
            row.render(graphics, index, top, left, width, row.height(), mouseX, mouseY, row == getHovered(), partialTick);
        } else if (layout.compact()) {
            // Row.render reserves four units from its supplied width. Keep its image area at the original size.
            row.render(graphics, index, top, left, getWidth() + 4, itemHeight,
                    mouseX, mouseY, row == getHovered(), partialTick);
        } else {
            super.renderItem(graphics, mouseX, mouseY, partialTick, index, left, top, width, height);
        }
    }

    @Override
    protected void renderListItems(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        hoveredRow = rowAt(mouseX, mouseY);
        super.renderListItems(graphics, mouseX, mouseY, partialTick);
        var selected = getSelected();
        if (!layout.compact() || selected == null || selected.railButton != null) return;
        int top = selected.top() - 1;
        int height = itemHeight + 2;
        if (top >= getBottom() || top + height <= getY()) return;
        graphics.renderOutline(getRowLeft(), top, getWidth(), height, isFocused() ? 0xFFFFFFFF : GuiTheme.ACCENT);
    }

    @Override
    protected void renderSelection(GuiGraphics graphics, int top, int width, int height, int outerColor, int innerColor) {
        graphics.renderOutline(getRowLeft() - 1, top - 1, width - 2, height + 2,
                isFocused() ? outerColor : GuiTheme.ACCENT);
    }

    @Override protected void renderListSeparators(GuiGraphics graphics) {}

    @Override
    protected void renderDecorations(GuiGraphics graphics, int mouseX, int mouseY) {
        if (children().isEmpty()) {
            graphics.drawWordWrap(minecraft.font, emptyMessage,
                    getX() + 6, getY() + 8, width - 12, GuiTheme.MUTED);
        }
        var hovered = getHovered();
        var screen = minecraft.screen;
        if (hovered != null && screen != null) {
            Component tooltip = hovered.heading != null ? hovered.heading
                    : label.apply(hovered.item).copy().append("\n").append(detail.apply(hovered.item));
            screen.setTooltipForNextRenderPass(tooltip);
        }
    }

    public static final class Row<T> extends ObjectSelectionList.Entry<Row<T>> {
        private final TrainListWidget<T> owner;
        private final T item;
        private final String groupKey;
        private final Component heading;
        private final NativeRailButton railButton;
        private int offset;

        private Row(TrainListWidget<T> owner, T item, String groupKey, Component heading, NativeRailButton railButton) {
            this.owner = owner;
            this.item = item;
            this.groupKey = groupKey;
            this.heading = heading;
            this.railButton = railButton;
        }

        private int top() { return owner.contentTop() + offset; }
        private int height() { return heading != null ? owner.itemHeight / 2 : owner.itemHeight; }
        private int toggleX() { return owner.getRowRight() - TOGGLE_SIZE - 2; }
        private int toggleY() { return top() + (height() - TOGGLE_SIZE) / 2; }

        private boolean overToggle(double x, double y) {
            int left = toggleX(), top = toggleY();
            return x >= left && x < left + TOGGLE_SIZE && y >= top && y < top + TOGGLE_SIZE;
        }

        @Override public boolean isMouseOver(double mouseX, double mouseY) { return owner.rowAt(mouseX, mouseY) == this; }
        @Override public Component getNarration() { return heading != null ? heading : owner.label.apply(item); }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button != 0) return false;
            if (heading != null) {
                if (!overToggle(mouseX, mouseY)) return false;
                owner.toggleGroup(groupKey);
                owner.playDownSound(owner.minecraft.getSoundManager());
            }
            return true;
        }

        @Override
        public void render(GuiGraphics graphics, int index, int top, int left, int width, int height,
                           int mouseX, int mouseY, boolean hovered, float partialTick) {
            var font = owner.minecraft.font;
            if (heading != null) {
                int right = left + width, bottom = top + height;
                int x = toggleX(), y = toggleY();
                graphics.fill(left, top, right, bottom, GuiTheme.GRAPHITE);
                graphics.hLine(left, right - 1, bottom - 1, GuiTheme.BORDER);
                GuiTheme.button(graphics, x, y, TOGGLE_SIZE, TOGGLE_SIZE, owner.active,
                        hovered && overToggle(mouseX, mouseY), 0xFF);
                boolean collapsed = owner.activeCollapsed.contains(groupKey);
                for (int i = 0; i < 4; i++) {
                    int lineY = y + (collapsed ? 8 - i : 5 + i);
                    GuiTheme.fill(graphics, x + 6 - i, lineY, x + 8 + i, lineY + 1,
                            owner.active ? GuiTheme.TEXT : GuiTheme.MUTED);
                }
                graphics.flush();
                AbstractWidget.renderScrollingString(graphics, font, heading, left + 3, left + 3, top,
                        x - 3, bottom, GuiTheme.ACCENT);
                return;
            }
            if (railButton != null) {
                railButton.render(graphics, font, left, top, width - 4, height, hovered && owner.active, owner.getSelected() == this);
                return;
            }
            var texture = owner.image.apply(item);
            // Native RTM artwork is fitted without cropping; screenshots retain their fixed pixel scale.
            if (owner.layout == Layout.VEHICLE && (texture == null || texture.pixelScale() > 0)) {
                renderVehicleButton(graphics, texture, left, top, width - 4, height);
                return;
            }
            if (texture != null) {
                int contentWidth = width - 4;
                float scale = texture.pixelScale() > 0 ? texture.pixelScale()
                        : Math.min((float)contentWidth / texture.width(), (float)height / texture.height());
                int imageWidth = texture.pixelScale() > 0 ? (int)Math.ceil(texture.width() * scale) : Math.round(texture.width() * scale);
                int imageHeight = texture.pixelScale() > 0 ? (int)Math.ceil(texture.height() * scale) : Math.round(texture.height() * scale);
                graphics.enableScissor(left, top, left + contentWidth, top + height);
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                try {
                    graphics.blit(texture.id(), left + (contentWidth - imageWidth) / 2, top + (height - imageHeight) / 2,
                            imageWidth, imageHeight, 0, 0, texture.width(), texture.height(), texture.width(), texture.height());
                } finally {
                    RenderSystem.disableBlend();
                    graphics.disableScissor();
                }
                return;
            }
            graphics.drawString(font, font.plainSubstrByWidth(owner.label.apply(item).getString(), width - 8),
                    left + 3, top + 3, GuiTheme.TEXT, false);
            graphics.drawString(font, font.plainSubstrByWidth(owner.detail.apply(item), width - 8),
                    left + 3, top + 16, GuiTheme.MUTED, false);
        }

        private void renderVehicleButton(GuiGraphics graphics, ListEntryImage texture,
                                         int left, int top, int width, int height) {
            // The 512x512 template contains a 320x64 button with its divider at x=90.
            int divider = width * 90 / 320;
            int right = left + width, bottom = top + height;
            graphics.enableScissor(left, top, right, bottom);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            try {
                graphics.blit(VEHICLE_BUTTON_BACKGROUND, left, top, width, height,
                        0, 0, 320, 64, 512, 512);
                if (texture != null) {
                    int imageLeft = left + divider + 4;
                    int w = (int)Math.floor(texture.width() * texture.pixelScale());
                    int h = (int)Math.floor(texture.height() * texture.pixelScale());
                    graphics.enableScissor(imageLeft, top + 2, right - 4, bottom - 2);
                    try {
                        graphics.blit(texture.id(), imageLeft, top + (height - h) / 2,
                                w, h, 0, 0, texture.width(), texture.height(), texture.width(), texture.height());
                    } finally {
                        graphics.disableScissor();
                    }
                }
                var font = owner.minecraft.font;
                float shadowOffset = (float)(1 / owner.minecraft.getWindow().getGuiScale());
                var label = owner.label.apply(item).copy().withStyle(style -> style.withBold(true));
                var lines = font.split(label, divider - 6);
                int count = Math.min(lines.size(), (height - 4) / font.lineHeight);
                float textX = left + divider / 2.0f;
                float textY = top + (height - count * font.lineHeight) / 2.0f;
                graphics.enableScissor(left + 3, top + 2, left + divider - 3, top + height - 2);
                graphics.pose().pushPose();
                try {
                    graphics.pose().translate(textX, textY, 0);
                    for (int i = 0; i < count; i++) {
                        var line = lines.get(i);
                        float x = -font.width(line) / 2.0f;
                        int y = i * font.lineHeight;
                        graphics.drawString(font, line, x + shadowOffset, y + shadowOffset, 0xFFFFFFFF, false);
                        graphics.drawString(font, line, x, y, 0xFF202020, false);
                    }
                } finally {
                    graphics.pose().popPose();
                    graphics.disableScissor();
                }
            } finally {
                RenderSystem.disableBlend();
                graphics.disableScissor();
            }
        }
    }
}
