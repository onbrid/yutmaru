package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.api.GameModels.GameState;

public final class GameCommandConflictException extends RuntimeException {
    private final long currentVersion;
    private final GameState game;

    public GameCommandConflictException(String message, GameState game) {
        super(message);
        this.currentVersion = game.version;
        this.game = game;
    }

    public long currentVersion() { return currentVersion; }
    public GameState game() { return game; }
}
