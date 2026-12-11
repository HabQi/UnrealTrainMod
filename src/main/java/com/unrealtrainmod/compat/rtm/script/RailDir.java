/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

/** Legacy rail direction enum used by dynamic switch scripts. */
public enum RailDir {
    RIGHT((byte)-1), LEFT((byte)1), NONE((byte)0);

    public final byte id;

    RailDir(byte id) { this.id = id; }

    public RailDir invert() {
        return switch (this) {
            case LEFT -> RIGHT;
            case RIGHT -> LEFT;
            case NONE -> this;
        };
    }
}
