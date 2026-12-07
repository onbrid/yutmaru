package com.onbrid.yutmaru.game;

public enum ThrowResult {
    BACK_DO(-1), DO(1), GAE(2), GEOL(3), YUT(4), MO(5);
    private final int steps;
    ThrowResult(int steps) { this.steps = steps; }
    public int steps() { return steps; }
}
