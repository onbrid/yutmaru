package com.onbrid.yutmaru.account;

public record Account(long userId, String nickname) {
    public Account {
        if (userId <= 0) throw new IllegalArgumentException("userId must be positive");
        if (nickname == null || nickname.isBlank() || nickname.length() > 40) {
            throw new IllegalArgumentException("nickname must contain 1 to 40 characters");
        }
    }
}
