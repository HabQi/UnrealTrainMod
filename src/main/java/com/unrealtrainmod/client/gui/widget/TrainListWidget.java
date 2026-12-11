/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.widget;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.ListEntryImage;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.ComponentPath;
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
    private static final int SCROLLBAR_WIDTH = 6;
    // Left frame edge, scrollbar separator, scrollbar, right frame edge.
    private static final int COMPACT_FRAME_WIDTH = 1 + 1 + SCROLLBAR_WIDTH + 1;
    private static final ResourceLocation VEHICLE_BUTTON_BACKGROUND = ResourceLocation.fromNamespaceAndPath(
            UnrealTrainMod.MODID, "textures/gui/button_none.png");

    public static int modelPickerWidth(int panelWidth) {
        // Preserve the artwork width that the picker used before removing its list padding.
        int artworkWidth = Math.clamp((panelWidth - 3 * GuiTheme.PADDING) * 2 / 5 - 16, 74, 184);
        return artworkWidth + COMPACT_FRAME_WIDTH;
    }

    private final List<T> items;
    private final Function<T, String> group;
    private final Function<T, Component> groupLabel;
    private final Function<T, Component> label;
    private final Function<T, String> detail;
    private final Function<T, ListEntryImage> image;
    private final Consumer<T> onSelect;
    private final Component emptyMessage;
    private final Layout layout;
    private T selectedValue;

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
        var groups = new LinkedHashMap<String, List<T>>();
        for (var item : items) groups.computeIfAbsent(groupKey.apply(item), key -> new ArrayList<>()).add(item);
        var ordered = new ArrayList<T>(items.size());
        for (var group : groups.values()) {
            group.sort((first, second) -> compareNames(label.apply(first).getString(), label.apply(second).getString()));
            ordered.addAll(group);
        }
        this.items = List.copyOf(ordered);
        this.group = groupKey;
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
        clearEntries();
        var groups = new LinkedHashMap<String, List<T>>();
        for (var item : items) {
            String pack = group.apply(item);
            String search = label.apply(item).getString() + " " + groupLabel.apply(item).getString() + " " + detail.apply(item);
            if (search.toLowerCase(Locale.ROOT).contains(filter)) {
                groups.computeIfAbsent(pack, key -> new ArrayList<>()).add(item);
            }
        }
        for (var group : groups.entrySet()) {
            addEntry(new Row<>(this, null, groupLabel.apply(group.getValue().getFirst())));
            for (var item : group.getValue()) {
                var row = new Row<>(this, item, null);
                addEntry(row);
                if (Objects.equals(item, selectedValue)) super.setSelected(row);
            }
        }
        setScrollAmount(0);
        revealSelected();
    }

    public void select(T item) {
        selectedValue = item;
        for (var row : children()) if (row.heading == null && Objects.equals(row.item, item)) {
            super.setSelected(row);
            ensureVisible(row);
            break;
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
            onSelect.accept(row.item);
        }
    }

    // The native hit test uses a centered integer half-width. Include the full last column at odd widths.
    @Override public int getRowWidth() { return layout.compact() ? getWidth() + 1 : getWidth() - 20; }
    @Override public int getRowLeft() { return layout.compact() ? getX() : super.getRowLeft(); }
    @Override protected int getScrollbarPosition() { return layout.compact() ? getRight() + 1 : getRight() - 7; }
    @Override protected boolean isValidMouseClick(int button) { return active && super.isValidMouseClick(button); }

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
        if (layout.compact()) {
            // Row.render reserves four units from its supplied width. Keep its image area at the original size.
            var row = getEntry(index);
            row.render(graphics, index, top, left, getWidth() + 4, itemHeight,
                    mouseX, mouseY, row == getHovered(), partialTick);
        } else {
            super.renderItem(graphics, mouseX, mouseY, partialTick, index, left, top, width, height);
        }
    }

    @Override
    protected void renderListItems(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.renderListItems(graphics, mouseX, mouseY, partialTick);
        var selected = getSelected();
        if (!layout.compact() || selected == null) return;
        int index = children().indexOf(selected);
        if (index < 0) return;
        int top = getRowTop(index) - 1;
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
        private final Component heading;

        private Row(TrainListWidget<T> owner, T item, Component heading) {
            this.owner = owner;
            this.item = item;
            this.heading = heading;
        }

        @Override public Component getNarration() { return heading != null ? heading : owner.label.apply(item); }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button != 0 || heading != null) return false;
            owner.setSelected(this);
            return true;
        }

        @Override
        public void render(GuiGraphics graphics, int index, int top, int left, int width, int height,
                           int mouseX, int mouseY, boolean hovered, float partialTick) {
            var font = owner.minecraft.font;
            if (heading != null) {
                boolean compact = owner.layout.compact();
                int inset = compact ? 0 : 2;
                int right = left + width - (compact ? 4 : 0);
                int bottom = top + height - inset;
                graphics.fill(left, top + inset, right, bottom, GuiTheme.GRAPHITE);
                graphics.drawString(font, font.plainSubstrByWidth(heading.getString(), width - 8),
                        left + 3, top + (height - font.lineHeight) / 2, GuiTheme.ACCENT, false);
                graphics.hLine(left, right - 1, bottom - (compact ? 1 : 0), GuiTheme.BORDER);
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
