/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.compat.ir.IrVehicleSnapshot;
import com.unrealtrainmod.compat.rtm.RtmPantograph;
import com.unrealtrainmod.vehicle.VehicleDoor;
import java.util.Map;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Persistent equipment of one vehicle, independent of its current consist and entity lifetime. */
public final class TrainVehicleData {
    private static final Logger LOGGER = LoggerFactory.getLogger(TrainVehicleData.class);
    private static final int DOOR_TICKS = 60;

    /** The start of a transition is sufficient to sample it even after a chunk unload. */
    public record Movement(boolean target, long tick, float progress) {
        public static final Movement CLOSED = new Movement(false, 0, 0);

        private float sample(double now, int duration) {
            double elapsed = Math.max(0.0, now - tick) / duration;
            return Mth.clamp((float) (progress + (target ? elapsed : -elapsed)), 0.0f, 1.0f);
        }

        public float doorProgress(double now) { return sample(now, DOOR_TICKS); }
        public float pantographProgress(double now) { return sample(now, RtmPantograph.STEPS); }

        public void save(CompoundTag tag, String prefix) {
            tag.putBoolean(prefix + "Open", target);
            tag.putLong(prefix + "Tick", tick);
            tag.putFloat(prefix + "Progress", progress);
        }

        public static Movement load(CompoundTag tag, String prefix, long now) {
            boolean target = tag.getBoolean(prefix + "Open");
            long tick = tag.contains(prefix + "Tick", Tag.TAG_LONG) ? tag.getLong(prefix + "Tick") : now;
            float progress = tag.contains(prefix + "Progress", Tag.TAG_FLOAT)
                    ? tag.getFloat(prefix + "Progress") : (target ? 1.0f : 0.0f);
            if (!Float.isFinite(progress)) progress = target ? 1.0f : 0.0f;
            return new Movement(target, tick, Mth.clamp(progress, 0.0f, 1.0f));
        }
    }

    private Runnable changed = () -> {};
    private long generation;
    private String livery = "";
    private byte lights;
    private int rollsign, announcement;
    private boolean frontCoupling, rearCoupling;
    private Movement left = Movement.CLOSED, right = Movement.CLOSED, pantograph = Movement.CLOSED;
    private CompoundTag rtmControls = new CompoundTag();
    private Map<String, Float> irControls = Map.of();

    void onChange(Runnable callback) { changed = callback; }

    long generation() { return generation; }

    void writeNextGeneration(CompoundTag tag) {
        tag.putLong("TrainEntityGeneration", generation + 1);
    }

    void retireEntity() {
        generation++;
        changed.run();
    }

    public String livery() { return livery; }
    public byte lights() { return lights; }
    public int rollsign() { return rollsign; }
    public int announcement() { return announcement; }
    public boolean couplingEnabled(TrainCarEnd end) { return end == TrainCarEnd.FRONT ? frontCoupling : rearCoupling; }
    public Movement door(VehicleDoor side) { return side == VehicleDoor.LEFT ? left : right; }
    public Movement pantograph() { return pantograph; }
    public int rtmControl(String key) { return rtmControls.getInt(key); }
    public CompoundTag rtmControls() { return rtmControls.copy(); }
    public Map<String, Float> irControls() { return irControls; }

    public void setLivery(String value) {
        if (livery.equals(value)) return;
        livery = value;
        changed.run();
    }

    public void setLight(boolean head, boolean enabled) {
        int bit = head ? 1 : 2;
        byte next = (byte) (enabled ? lights | bit : lights & ~bit);
        if (next == lights) return;
        lights = next;
        changed.run();
    }

    public void setRollsign(int index) {
        if (rollsign == index) return;
        rollsign = index;
        changed.run();
    }

    public void setAnnouncement(int index) {
        if (announcement == index) return;
        announcement = index;
        changed.run();
    }

    public void setCouplingEnabled(TrainCarEnd end, boolean enabled) {
        if (couplingEnabled(end) == enabled) return;
        if (end == TrainCarEnd.FRONT) frontCoupling = enabled;
        else rearCoupling = enabled;
        changed.run();
    }

    public boolean setDoorOpen(VehicleDoor side, boolean open, long now) {
        var old = door(side);
        if (old.target() == open) return false;
        var next = new Movement(open, now, old.doorProgress(now));
        if (side == VehicleDoor.LEFT) left = next;
        else right = next;
        changed.run();
        return true;
    }

    public void setPantographRaised(boolean raised, long now) {
        if (pantograph.target() == raised) return;
        pantograph = new Movement(raised, now, pantograph.pantographProgress(now));
        changed.run();
    }

    public boolean setRtmControl(String key, int value) {
        if (rtmControls.getInt(key) == value) return false;
        if (value == 0) rtmControls.remove(key);
        else rtmControls.putInt(key, value);
        changed.run();
        return true;
    }

    public void setIrControls(Map<String, Float> values) {
        if (irControls.equals(values)) return;
        irControls = Map.copyOf(values);
        changed.run();
    }

    public void resetModelControls() {
        rollsign = announcement = 0;
        rtmControls = new CompoundTag();
        irControls = Map.of();
        pantograph = Movement.CLOSED;
        changed.run();
    }

    public CompoundTag pantographTag() {
        var tag = new CompoundTag();
        if (!pantograph.equals(Movement.CLOSED)) pantograph.save(tag, "");
        return tag;
    }

    public void save(CompoundTag tag) {
        if (generation != 0) tag.putLong("TrainEntityGeneration", generation);
        if (!livery.isEmpty()) tag.putString("Livery", livery);
        tag.putByte("Lights", lights);
        var pantographState = pantographTag();
        if (!pantographState.isEmpty()) tag.put("E353Pantograph", pantographState);
        if (rollsign != 0) tag.putInt("Rollsign", rollsign);
        if (announcement > 0) tag.putInt("RtmAnnouncementIndex", announcement);
        if (!rtmControls.isEmpty()) tag.put("RtmControls", rtmControls.copy());
        tag.put("IrControls", IrVehicleSnapshot.saveValues(irControls));
        tag.putBoolean("FrontCouplingEnabled", frontCoupling);
        tag.putBoolean("RearCouplingEnabled", rearCoupling);
        left.save(tag, "DoorLeft");
        right.save(tag, "DoorRight");
    }

    /** Vanilla may reload NBT on an existing entity. Keep the level's object and dirty callback intact. */
    public void load(CompoundTag tag, UUID id, long now) {
        generation = tag.getLong("TrainEntityGeneration");
        livery = tag.getString("Livery");
        lights = (byte) (tag.getByte("Lights") & 3);
        pantograph = tag.contains("E353Pantograph", Tag.TAG_COMPOUND)
                ? Movement.load(tag.getCompound("E353Pantograph"), "", now) : Movement.CLOSED;
        int sign = tag.getInt("Rollsign");
        rollsign = sign >= 0 && sign <= 127 ? sign : 0;
        announcement = Math.max(0, tag.getInt("RtmAnnouncementIndex"));
        rtmControls = tag.getCompound("RtmControls").copy();
        rtmControls.remove("ChunkRadius");
        try {
            irControls = Map.copyOf(IrVehicleSnapshot.loadValues(tag.getCompound("IrControls")));
        } catch (IllegalArgumentException exception) {
            LOGGER.warn("Vehicle {} has invalid IR controls: {}", id, exception.getMessage());
            irControls = Map.of();
        }
        frontCoupling = tag.contains("FrontCouplingEnabled", Tag.TAG_BYTE)
                ? tag.getBoolean("FrontCouplingEnabled") : tag.getBoolean("CouplingEnabled");
        rearCoupling = tag.contains("RearCouplingEnabled", Tag.TAG_BYTE)
                ? tag.getBoolean("RearCouplingEnabled") : tag.getBoolean("CouplingEnabled");
        left = Movement.load(tag, "DoorLeft", now);
        right = Movement.load(tag, "DoorRight", now);
        changed.run();
    }
}
