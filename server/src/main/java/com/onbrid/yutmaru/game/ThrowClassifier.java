package com.onbrid.yutmaru.game;

import java.util.List;

public final class ThrowClassifier {
    private ThrowClassifier() {}
    public record Combination(String faces, ThrowResult normal) {}

    // Stick order is 1..4; B means the marked/rounded face is up.
    public static final List<Combination> ALL_16 = List.of(
        new Combination("FFFF", ThrowResult.MO), new Combination("BFFF", ThrowResult.DO),
        new Combination("FBFF", ThrowResult.DO), new Combination("FFBF", ThrowResult.DO),
        new Combination("FFFB", ThrowResult.DO), new Combination("BBFF", ThrowResult.GAE),
        new Combination("BFBF", ThrowResult.GAE), new Combination("BFFB", ThrowResult.GAE),
        new Combination("FBBF", ThrowResult.GAE), new Combination("FBFB", ThrowResult.GAE),
        new Combination("FFBB", ThrowResult.GAE), new Combination("BBBF", ThrowResult.GEOL),
        new Combination("BBFB", ThrowResult.GEOL), new Combination("BFBB", ThrowResult.GEOL),
        new Combination("FBBB", ThrowResult.GEOL), new Combination("BBBB", ThrowResult.YUT)
    );

    public static ThrowResult classify(String faces, int markedStick, boolean backDoEnabled) {
        if (faces == null || markedStick < 1 || markedStick > 4) throw new IllegalArgumentException("faces and markedStick (1..4) are required");
        String normalized=faces.toUpperCase();
        Combination combination = ALL_16.stream().filter(c -> c.faces().equals(normalized)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("faces must contain exactly four F/B characters"));
        long backs=normalized.chars().filter(c->c=='B').count();
        return backDoEnabled && backs==1 && normalized.charAt(markedStick - 1)=='B' ? ThrowResult.BACK_DO : combination.normal();
    }
}
