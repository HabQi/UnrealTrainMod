/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.screen;

import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.ClientThumbnailManager;
import com.unrealtrainmod.client.VehicleInteriorBrightness;
import com.unrealtrainmod.client.gui.base.BaseTrainScreen;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.gui.widget.InteriorBrightnessSlider;
import com.unrealtrainmod.client.gui.widget.TrainIconButton;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import com.unrealtrainmod.compat.ir.IrTextureVariant;
import com.unrealtrainmod.client.gui.widget.TrainListWidget;
import com.unrealtrainmod.client.gui.widget.TrainPreviewWidget;
import com.unrealtrainmod.client.renderer.preview.PreviewCamera;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.registry.ModDataComponents;
import com.unrealtrainmod.network.payload.ChangeTrainModelPayload;
import com.unrealtrainmod.network.payload.ModelSelectionResultPayload;
import com.unrealtrainmod.network.payload.SelectTrainModelPayload;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.PacketDistributor;

public final class TrainModelScreen extends BaseTrainScreen {
    private final InteractionHand hand;
    private final int hotbarSlot;
    private final ItemStack originalStack;
    private final Item item;
    private final boolean trackPlacement;
    private final TrainEntity target;
    private final ResourceLocation originalModel;
    private final String originalLivery;
    private final PreviewCamera camera = new PreviewCamera();
    private VehicleDefinition selected;
    private EditBox search;
    private TrainListWidget<VehicleDefinition> list;
    private TrainPreviewWidget preview;
    private InteriorBrightnessSlider brightness;
    private TrainIconButton resetBrightness;
    private Button previousLivery, liveryButton, nextLivery;
    private List<IrTextureVariant> variants = List.of();
    private int liveryIndex;
    private TrainIconButton apply;
    private TrainIconButton reset;
    private TrainIconButton close;
    private UUID pendingRequest;
    private Component status;
    private boolean statusError;
    private boolean expanded;
    private final ResourceKey<Level> dimension;

    public TrainModelScreen(InteractionHand hand, int hotbarSlot, ItemStack stack, ResourceKey<Level> dimension) {
        this(hand, hotbarSlot, stack, dimension, null);
    }

    public TrainModelScreen(int hotbarSlot, ItemStack stack, TrainEntity target) {
        this(InteractionHand.MAIN_HAND, hotbarSlot, stack, target.level().dimension(), target);
    }

    private TrainModelScreen(InteractionHand hand, int hotbarSlot, ItemStack stack, ResourceKey<Level> dimension,
                             TrainEntity target) {
        super(Component.translatable(target != null ? "gui.unrealtrainmod.models.change_title" : stack.is(UnrealTrainMod.VEHICLE.get())
                ? "gui.unrealtrainmod.models.vehicle_title" : "gui.unrealtrainmod.models.title"));
        this.hand = hand;
        this.hotbarSlot = hotbarSlot;
        this.dimension = dimension;
        originalStack = stack;
        item = stack.getItem();
        this.target = target;
        trackPlacement = stack.is(UnrealTrainMod.VEHICLE.get());
        originalModel = target == null ? stack.get(ModDataComponents.SELECTED_MODEL.get()) : target.getModelId();
        originalLivery = target == null ? stack.getOrDefault(ModDataComponents.VEHICLE_LIVERY.get(), "") : target.getLivery();
        selected = VehicleCatalog.find(originalModel);
        if (selected == null && !VehicleCatalog.all().isEmpty()) selected = VehicleCatalog.all().getFirst();
    }

    @Override
    protected void buildWidgets() {
        if (search == null) createWidgets();
        expanded = panelHeight >= 250;
        int gap = GuiTheme.PADDING;
        int listWidth = TrainListWidget.modelPickerWidth(panelWidth);
        int rightX = left + gap * 2 + listWidth;
        int rightWidth = panelWidth - listWidth - gap * 3;
        search.setRectangle(listWidth, 18, left + gap, top + 32);
        list.setRectangle(listWidth, Math.max(35, panelHeight - 112), left + gap, top + 56);
        preview.setRectangle(rightWidth, Math.max(30, panelHeight - (expanded ? 144 : 112)), rightX, top + 32);
        reset.setRectangle(24, 20, preview.getRight() - 28, preview.getY() + 4);
        brightness.setRectangle(Math.min(InteriorBrightnessSlider.WIDTH, rightWidth - 58), 20, rightX + 4, preview.getY() + 4);
        resetBrightness.setRectangle(20, 20, brightness.getRight() + 2, brightness.getY());
        int barWidth = Math.min(230, rightWidth - 8);
        int barX = rightX + (rightWidth - barWidth) / 2, barY = preview.getBottom() - 24;
        previousLivery.setRectangle(24, 20, barX, barY);
        liveryButton.setRectangle(barWidth - 54, 20, barX + 27, barY);
        nextLivery.setRectangle(24, 20, barX + barWidth - 24, barY);
        apply.setRectangle(120, 20, left + panelWidth - gap - 120, top + panelHeight - 30);
        close.setRectangle(24, 20, left + panelWidth - gap - 24, top + 5);
        addRenderableWidget(search);
        addRenderableWidget(list);
        // Handle the overlay button before the preview, but draw it above the preview.
        addWidget(reset);
        addWidget(brightness);
        addWidget(resetBrightness);
        addWidget(previousLivery);
        addWidget(liveryButton);
        addWidget(nextLivery);
        addRenderableWidget(preview);
        addRenderableOnly(reset);
        addRenderableOnly(brightness);
        addRenderableOnly(resetBrightness);
        addRenderableOnly(previousLivery);
        addRenderableOnly(liveryButton);
        addRenderableOnly(nextLivery);
        addRenderableWidget(apply);
        addRenderableWidget(close);
        updateApplyButton();
    }

    private void createWidgets() {
        list = new TrainListWidget<>(Minecraft.getInstance(), 100, 100, VehicleCatalog.all(),
                model -> model.config().archive(), model -> Component.literal(model.name()),
                model -> model.id().toString(), ClientThumbnailManager.INSTANCE::vehicleImage, this::selectModel,
                Component.translatable("gui.unrealtrainmod.models.empty"), TrainListWidget.Layout.VEHICLE);
        list.filter("");
        list.select(selected);
        search = new EditBox(font, 0, 0, 100, 18, Component.translatable("gui.unrealtrainmod.models.search"));
        search.setMaxLength(256);
        search.setHint(Component.translatable("gui.unrealtrainmod.models.search"));
        search.setResponder(query -> { list.filter(query); updateApplyButton(); });
        preview = new TrainPreviewWidget(camera);
        brightness = new InteriorBrightnessSlider();
        resetBrightness = new TrainIconButton(0, 0, 20, Component.translatable("gui.unrealtrainmod.models.brightness_reset"),
                TrainIconButton.Icon.RESET, brightness::reset);
        previousLivery = Button.builder(Component.literal("<"), button -> cycleLivery(-1))
                .tooltip(Tooltip.create(Component.translatable("gui.unrealtrainmod.models.livery_previous"))).build(TrainButton::new);
        nextLivery = Button.builder(Component.literal(">"), button -> cycleLivery(1))
                .tooltip(Tooltip.create(Component.translatable("gui.unrealtrainmod.models.livery_next"))).build(TrainButton::new);
        liveryButton = Button.builder(Component.empty(), button -> cycleLivery(hasShiftDown() ? -1 : 1)).build(TrainButton::new);
        selectLivery(originalLivery);
        reset = new TrainIconButton(0, 0, 24, Component.translatable("gui.unrealtrainmod.preview.reset"),
                TrainIconButton.Icon.RESET, camera::reset);
        apply = new TrainIconButton(0, 0, 120, Component.translatable("gui.unrealtrainmod.models.apply"),
                TrainIconButton.Icon.CONFIRM, this::submit);
        close = new TrainIconButton(0, 0, 24, Component.translatable("gui.unrealtrainmod.close"),
                TrainIconButton.Icon.CLOSE, this::onClose);
    }

    public boolean previewPreparing() { return preview != null && preview.preparing(); }

    public ResourceLocation defaultPreviewId() {
        return selected != null && liveryIndex == 0 ? selected.id() : null;
    }

    private void selectModel(VehicleDefinition model) {
        if (model == selected) return;
        selected = model;
        selectLivery(model.id().equals(originalModel) ? originalLivery : "");
        camera.reset();
        status = null;
        statusError = false;
        updateApplyButton();
    }

    private void selectLivery(String key) {
        var available = selected == null ? java.util.Set.<String>of() : ClientModelManager.INSTANCE.liveries(selected.id());
        variants = selected == null ? List.of() : selected.variants().stream().filter(v -> available.contains(v.key())).toList();
        liveryIndex = 0;
        for (int i = 0; i < variants.size(); i++) {
            if (variants.get(i).key().equals(key)) liveryIndex = i + 1;
        }
        previousLivery.visible = liveryButton.visible = nextLivery.visible = !variants.isEmpty();
        refreshLivery();
    }

    private String liveryKey() {
        return liveryIndex == 0 ? "" : variants.get(liveryIndex - 1).key();
    }

    private void cycleLivery(int step) {
        liveryIndex = Math.floorMod(liveryIndex + step, variants.size() + 1);
        status = null;
        refreshLivery();
    }

    private void refreshLivery() {
        var name = liveryIndex == 0 ? Component.translatable("gui.unrealtrainmod.models.livery_default")
                : Component.literal(variants.get(liveryIndex - 1).name());
        var label = Component.translatable("gui.unrealtrainmod.models.livery", name)
                .append("   " + (liveryIndex + 1) + " / " + (variants.size() + 1));
        liveryButton.setMessage(label);
        liveryButton.setTooltip(Tooltip.create(label));
        var model = preview.setModel(selected == null ? null : selected.id(), liveryKey(), !variants.isEmpty());
        brightness.visible = resetBrightness.visible = model != null;
        if (model != null) {
            boolean supported = model.instances().stream().flatMap(part -> part.model().batches().stream())
                    .anyMatch(batch -> batch.lightLayer().emissive() && batch.opaqueLightCount() > 0);
            brightness.select(selected.id(), supported);
            resetBrightness.active = supported;
        }
    }

    private void updateApplyButton() {
        previousLivery.active = liveryButton.active = nextLivery.active = pendingRequest == null;
        apply.active = pendingRequest == null && selected != null && list.hasMatchingSelection()
                && ClientModelManager.INSTANCE.model(selected.id()) != null;
        preview.active = selected != null;
        reset.active = selected != null;
    }

    private void submit() {
        pendingRequest = UUID.randomUUID();
        status = Component.translatable("gui.unrealtrainmod.models.pending");
        statusError = false;
        search.setEditable(false);
        list.active = false;
        updateApplyButton();
        if (target == null) {
            PacketDistributor.sendToServer(new SelectTrainModelPayload(pendingRequest, hand, hotbarSlot,
                    BuiltInRegistries.ITEM.getKey(item), selected.id(), liveryKey()));
        } else {
            PacketDistributor.sendToServer(new ChangeTrainModelPayload(pendingRequest, target.getUUID(), originalModel,
                    selected.id(), liveryKey()));
        }
    }

    public void acceptResult(ModelSelectionResultPayload payload) {
        if (!payload.requestId().equals(pendingRequest)) return;
        pendingRequest = null;
        if (payload.result() == ModelSelectionResultPayload.Result.SUCCESS) {
            onClose();
            return;
        }
        statusError = true;
        status = Component.translatable(switch (payload.result()) {
            case INVALID_ITEM -> "gui.unrealtrainmod.models.invalid_item";
            case UNKNOWN_MODEL, WRONG_TURNOUT_TYPE -> "gui.unrealtrainmod.models.unknown_model";
            case NO_PERMISSION -> "gui.unrealtrainmod.models.no_permission";
            case INVALID_TARGET -> "gui.unrealtrainmod.models.invalid_target";
            case TRAIN_STATE -> "commands.unrealtrainmod.train.state." + payload.trainFailure().name().toLowerCase(Locale.ROOT);
            case SUCCESS -> throw new IllegalStateException("Success was handled above");
        });
        search.setEditable(true);
        list.active = true;
        updateApplyButton();
    }

    @Override
    public void tick() {
        var client = Minecraft.getInstance();
        var player = client.player;
        var level = client.level;
        if (player == null || !player.isAlive() || level == null || !level.dimension().equals(dimension)
                || (hand == InteractionHand.MAIN_HAND && player.getInventory().selected != hotbarSlot)
                || !player.getItemInHand(hand).is(item)
                || (pendingRequest == null && player.getItemInHand(hand) != originalStack)
                || (target != null && target.isRemoved())) {
            onClose();
            return;
        }
        updateApplyButton();
    }

    @Override
    protected void renderFrame(GuiGraphics graphics) {
        GuiTheme.window(graphics, left, top, panelWidth, panelHeight, 27, 0xFF);
        renderFooterSeparator(graphics, top + panelHeight - 51);
        GuiTheme.recessedPanel(graphics, search.getX() - 1, search.getY() - 1,
                search.getWidth() + 2, search.getHeight() + 2, GuiTheme.WELL, false);
    }

    @Override
    protected void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int x = preview.getX(), w = preview.getWidth(), y = preview.getBottom() + 6;
        graphics.drawString(font, font.plainSubstrByWidth(selected == null
                        ? Component.translatable("item.unrealtrainmod.vehicle_placer.none").getString() : selected.name(), w),
                x, y, GuiTheme.TEXT, false);
        if (expanded && selected != null) {
            String dimensions = Component.translatable("gui.unrealtrainmod.models.dimensions",
                    String.format(java.util.Locale.ROOT, "%.2f", selected.length()),
                    String.format(java.util.Locale.ROOT, "%.2f", selected.width()),
                    String.format(java.util.Locale.ROOT, "%.2f", selected.height())).getString();
            y += 14;
            for (String text : new String[]{selected.packName(), dimensions, selected.id().toString()}) {
                graphics.drawString(font, font.plainSubstrByWidth(text, w), x, y, GuiTheme.MUTED, false);
                y += 14;
            }
        }
        var message = status != null ? status : Component.translatable(target != null
                ? "gui.unrealtrainmod.models.change_count" : trackPlacement
                ? "gui.unrealtrainmod.models.vehicle_count" : "gui.unrealtrainmod.models.count", VehicleCatalog.all().size());
        graphics.drawString(font, font.plainSubstrByWidth(message.getString(), panelWidth - 20),
                left + 10, top + panelHeight - 46, statusError ? GuiTheme.ERROR : GuiTheme.MUTED, false);
    }

    @Override
    public void removed() {
        VehicleInteriorBrightness.save();
        if (preview != null) preview.close();
        super.removed();
    }
}
