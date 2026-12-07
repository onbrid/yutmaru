package com.onbrid.yutmaru.game;

import java.util.ArrayList;
import java.util.List;

public final class BoardEngine {
    private BoardEngine() {}
    public record Step(int position, boolean finished) {}

    public static Step move(int start, ThrowResult result) {
        if (start < 0 || start > 28 || result == ThrowResult.BACK_DO) throw new IllegalArgumentException("forward move requires a board position 00..28 and a forward result");
        List<Integer> path = pathFrom(start);
        int target = start == 0 || path.size() < result.steps() ? 0 : path.get(result.steps() - 1);
        boolean finished = start == 0 || path.size() < result.steps();
        return new Step(target, finished);
    }

    /** Every square physically crossed by this single forward result, including the landing square. */
    public static List<Integer> forwardPath(int start, ThrowResult result) {
        if (result == ThrowResult.BACK_DO) throw new IllegalArgumentException("forward path requires a forward result");
        if (start < 0 || start > 28) throw new IllegalArgumentException("position must be 00..28");
        if (start == 0) return List.of();
        List<Integer> route = pathFrom(start);
        return List.copyOf(route.subList(0, Math.min(result.steps(), route.size())));
    }

    /** The initial route for a piece leaving the waiting area follows the outer track. */
    public static List<Integer> entryPath(ThrowResult result) {
        if (result == ThrowResult.BACK_DO) throw new IllegalArgumentException("entry path requires a forward result");
        List<Integer> route = new ArrayList<>();
        for (int p = 1; p <= result.steps(); p++) route.add(p);
        return List.copyOf(route);
    }

    /** Ordered route for a fresh throw: exact stops at 05/10 take the diagonal; an in-flight crossing preserves its route. */
    public static List<Integer> pathFrom(int start) {
        if (start < 0 || start > 28) throw new IllegalArgumentException("position must be 00..28");
        if (start == 0) return List.of();
        List<Integer> path = new ArrayList<>();
        int p = start;
        int track = start == 5 || (start >= 20 && start <= 24 && start != 22) ? 1
            : start == 10 || (start >= 25 && start <= 28) ? 2 : start == 22 ? 3 : 0;
        for (int i = 0; i < 8; i++) {
            if (p == 0) break;
            p = next(p, track);
            path.add(p);
            if (p == 0) break;
            if (track == 3 && p == 27) track = 2;
            if (track == 1 && p == 15) track = 0;
        }
        return List.copyOf(path);
    }

    private static int next(int p, int track) {
        if (track == 1) return switch (p) { case 5 -> 20; case 20 -> 21; case 21 -> 22; case 22 -> 23; case 23 -> 24; case 24 -> 15; default -> outerNext(p); };
        if (track == 2) return switch (p) { case 10 -> 25; case 25 -> 26; case 26 -> 22; case 22 -> 27; case 27 -> 28; case 28 -> 0; default -> outerNext(p); };
        if (track == 3) return p == 22 ? 27 : outerNext(p);
        return outerNext(p);
    }
    private static int outerNext(int p) { return p == 19 ? 0 : p + 1; }

    public static int reverseDestination(int position, Integer previousPosition, BackDoRules rules, boolean noOwnPiecesOnBoard) {
        if (noOwnPiecesOnBoard) return switch (rules.noPiecesPolicy()) { case SPEND_ONLY -> -1; case PLACE_FIRST -> 1; case PLACE_LAST_OUTER -> 19; };
        if (position == 1) return 0;
        if (position == 0) return rules.startBackDoPolicy() == StartBackDoPolicy.FIRST_SQUARE ? 1 : 19;
        if (position == 15 && previousPosition == null) return 14;
        if (position == 22 && previousPosition == null) throw new IllegalArgumentException("reverse from 22 needs incoming-route history");
        if ((position == 15 || position == 22 || position == 0) && previousPosition != null) return previousPosition;
        return position - 1;
    }

    /** Candidate reverse squares are derived from the piece's own chronological path history. */
    public static List<Integer> reverseDestinations(int position, List<Integer> trail, BackDoRules rules, boolean noOwnPiecesOnBoard) {
        if (noOwnPiecesOnBoard) {
            int destination = reverseDestination(position, null, rules, true);
            return destination < 0 ? List.of() : List.of(destination);
        }
        Integer previous = trail.size() >= 2 && trail.get(trail.size() - 1) == position
                ? trail.get(trail.size() - 2) : null;
        if (position == 15) return List.of(previous != null && (previous == 14 || previous == 24) ? previous : 14);
        if (position == 22) return previous != null && (previous == 21 || previous == 26)
                ? List.of(previous) : List.of(21, 26);
        if (position == 0) {
            if (previous != null && (previous == 19 || previous == 28)) return List.of(previous);
            if (previous != null && previous == 1) return List.of(reverseDestination(position, previous, rules, false));
            return List.of(19, 28);
        }
        return List.of(reverseDestination(position, previous, rules, false));
    }
    public record BackDoRules(NoPiecesPolicy noPiecesPolicy, StartBackDoPolicy startBackDoPolicy) {}
    public enum NoPiecesPolicy { SPEND_ONLY, PLACE_FIRST, PLACE_LAST_OUTER }
    public enum StartBackDoPolicy { FIRST_SQUARE, LAST_BEFORE_START }
}
