/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

/** Converts between the active cab's notches and the consist's normalized controls. */
public record TrainControlProfile(int powerNotches, int brakeNotches) {
    public static final TrainControlProfile RTM = new TrainControlProfile(5, 8);

    public int powerNotch(double power) {
        return (int) Math.round(power * powerNotches);
    }

    public int brakeNotch(double brake) {
        return (int) Math.round(brake * brakeNotches);
    }

    public double power(int notch) {
        return Math.clamp(notch, 0, powerNotches) / (double) powerNotches;
    }

    public double brake(int notch) {
        return Math.clamp(notch, 0, brakeNotches) / (double) brakeNotches;
    }

    public double quantizePower(double value) {
        return power(powerNotch(value));
    }

    public double quantizeBrake(double value) {
        return brake(brakeNotch(value));
    }
}
