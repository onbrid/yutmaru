package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.ArgumentMatchers.isNull;

import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Team;
import com.onbrid.yutmaru.api.GameCommandConflictException;
import com.onbrid.yutmaru.game.BoardEngine;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.NoSuchElementException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class MariaDbGameRepositoryTest {
    private JdbcTemplate jdbc;
    private MariaDbGameRepository repository;
    private ObjectMapper objectMapper;
    private PlatformTransactionManager transactionManager;
    private TransactionStatus transactionStatus;
    private AtomicInteger transactionCalls;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        objectMapper = JsonMapper.builder()
                .findAndAddModules()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        transactionManager = mock(PlatformTransactionManager.class);
        transactionStatus = mock(TransactionStatus.class);
        transactionCalls = new AtomicInteger();
        when(transactionStatus.isNewTransaction()).thenReturn(true);
        when(jdbc.queryForObject(contains("COALESCE(MAX(member_no)"), eq(Integer.class), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.queryForObject(contains("COALESCE(MAX(player_no)"), eq(Integer.class), any(Object[].class)))
                .thenReturn(1);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.initSynchronization();
            }
            if (transactionCalls.getAndIncrement() == 0) return transactionStatus;
            TransactionStatus participatingStatus = mock(TransactionStatus.class);
            when(participatingStatus.isNewTransaction()).thenReturn(false);
            return participatingStatus;
        });
        doAnswer(invocation -> {
            if (invocation.getArgument(0) == transactionStatus) {
                completeSynchronizations(TransactionSynchronization.STATUS_COMMITTED);
            }
            return null;
        }).when(transactionManager).commit(any(TransactionStatus.class));
        doAnswer(invocation -> {
            if (invocation.getArgument(0) == transactionStatus) {
                completeSynchronizations(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            return null;
        }).when(transactionManager).rollback(any(TransactionStatus.class));
        repository = new MariaDbGameRepository(jdbc, objectMapper, transactionManager);
    }

    @Test
    void loadsWholeGameStateFromTheDatabaseSnapshot() throws Exception {
        GameState expected = new GameState();
        expected.id = "15efde2f-f369-49ee-b7dd-7951d147bf43";
        expected.createdAt = Instant.parse("2026-11-27T01:00:00Z");
        expected.activeParticipant = "Min";
        String json = objectMapper.writeValueAsString(expected);
        when(jdbc.queryForObject(anyString(), eq(String.class), any(Object[].class))).thenReturn(json);

        GameState actual = repository.findById(expected.id);

        assertEquals(expected.id, actual.id);
        assertEquals(expected.createdAt, actual.createdAt);
        assertEquals(expected.status, actual.status);
        assertEquals(expected.getTurnStage(), actual.getTurnStage());
    }

    @Test
    void reportsMissingGameUsingTheExistingRepositoryContract() {
        when(jdbc.queryForObject(anyString(), eq(String.class), any(Object[].class)))
                .thenThrow(new EmptyResultDataAccessException(1));

        assertThrows(NoSuchElementException.class, () -> repository.findById("missing"));
    }

    @Test
    void createsGameAndItsInitialRelationalSnapshotInOneTransaction() {
        GameState game = newGame();
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> invocation.<String>getArgument(0).contains("FROM app_user")
                        ? List.of() : List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(eq("SELECT LAST_INSERT_ID()"), eq(Long.class)))
                .thenReturn(101L, 202L, 303L);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        assertEquals(game, repository.save(game));

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO app_user"), any(Object[].class));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO room "), any(Object[].class));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO game_match"), any(Object[].class));
        verify(jdbc, times(2)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO room_team"), any(Object[].class));
        verify(jdbc, times(2)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO room_member"), any(Object[].class));
        verify(jdbc, times(2)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_team"), any(Object[].class));
        verify(jdbc, times(2)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_player"), any(Object[].class));
        verify(jdbc, times(4)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_piece"), any(Object[].class));
        var order = inOrder(transactionManager, jdbc);
        order.verify(transactionManager).commit(transactionStatus);
        order.verify(jdbc).queryForObject(org.mockito.ArgumentMatchers.contains("RELEASE_LOCK"),
                eq(Integer.class), any(Object[].class));
    }

    @Test
    void rollsBackGameCreationWhenARelationalInsertFails() {
        GameState game = newGame();
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(eq("SELECT LAST_INSERT_ID()"), eq(Long.class))).thenReturn(101L);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO app_user"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO room "), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("simulated insert failure"));

        assertThrows(DataAccessResourceFailureException.class, () -> repository.save(game));

        verify(transactionManager).rollback(transactionStatus);
    }

    @Test
    void refusesToCreateTournamentGameForActiveChallengeWithoutMapping() {
        var challengeId = java.util.UUID.fromString("18cbdb89-56f2-4661-bdcb-b5f90dc7c5eb");
        GameState game = newGame();
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            RowMapper<?> mapper = invocation.getArgument(1);
            if (sql.contains("SELECT tournament_id FROM tournament_challenge")) return List.of(challengeId.toString());
            if (sql.contains("FROM tournament WHERE id = ? FOR UPDATE")) return List.of(challengeId.toString());
            if (!sql.contains("FROM tournament_challenge") || !sql.contains("FOR UPDATE")) return List.of();
            ResultSet row = mock(ResultSet.class);
            when(row.getObject("game_id", Long.class)).thenReturn(null);
            when(row.getString("status")).thenReturn("ACTIVE");
            return List.of(mapper.mapRow(row, 0));
        });

        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentGame(challengeId, game));

        verify(jdbc, never()).update(anyString(), any(Object[].class));
        verify(transactionManager).rollback(transactionStatus);
        verify(transactionManager, never()).commit(transactionStatus);
    }

    @Test
    void rollsBackGameCreationWhenInitialPieceSnapshotInsertFails() {
        GameState game = newGame();
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(eq("SELECT LAST_INSERT_ID()"), eq(Long.class)))
                .thenReturn(101L, 202L, 303L);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_piece"), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("simulated piece insert failure"));

        assertThrows(DataAccessResourceFailureException.class, () -> repository.save(game));

        verify(transactionManager).rollback(transactionStatus);
        verify(jdbc).queryForObject(org.mockito.ArgumentMatchers.contains("RELEASE_LOCK"),
                eq(Integer.class), any(Object[].class));
    }

    @Test
    void replaysStoredReplyBeforeCheckingStaleVersion() throws Exception {
        GameState current = newGame();
        current.version = 8;
        String currentJson = objectMapper.writeValueAsString(current);
        byte[] commandId = "retry-key".getBytes(StandardCharsets.US_ASCII);
        byte[] requestHash = new byte[32];
        requestHash[0] = 7;
        AtomicBoolean actionCalled = new AtomicBoolean();
        stubCommandLookup(currentJson, requestHash, "{\"reply\":\"original\"}");

        Object reply = repository.executeCommand(current.id, commandId, requestHash, 2, "MOVE", "piece:2", () -> {
            actionCalled.set(true);
            return Map.of("reply", "new");
        });

        assertEquals("original", ((tools.jackson.databind.JsonNode) reply).get("reply").stringValue());
        assertFalse(actionCalled.get(), "duplicate reply must bypass stale version validation and command execution");
        var order = inOrder(jdbc);
        order.verify(jdbc).query(org.mockito.ArgumentMatchers.contains("WHERE public_id = ?"),
                any(RowMapper.class), any(Object[].class));
        order.verify(jdbc).query(org.mockito.ArgumentMatchers.contains("WHERE id = ? FOR UPDATE"),
                any(RowMapper.class), any(Object[].class));
        order.verify(jdbc).query(org.mockito.ArgumentMatchers.contains("FROM match_command"),
                any(RowMapper.class), any(Object[].class));
        verify(transactionManager).commit(transactionStatus);
    }

    @Test
    void savesStateAndCommandReplyInOneTransaction() throws Exception {
        GameState current = newGame();
        current.version = 8;
        String currentJson = objectMapper.writeValueAsString(current);
        GameState changed = newGame();
        changed.version = 9;
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT state_json"), eq(String.class),
                any(Object[].class))).thenReturn(currentJson, objectMapper.writeValueAsString(changed));
        stubCommandLookup(currentJson, null, null);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        Object reply = repository.executeCommand(current.id, "success-key".getBytes(StandardCharsets.US_ASCII),
                new byte[32], 8, "MOVE", "piece:2", () -> {
                    GameState updated = repository.findById(current.id);
                    updated.version++;
                    repository.save(updated);
                    return Map.of("version", updated.version);
                });

        assertEquals(9, ((tools.jackson.databind.JsonNode) reply).get("version").intValue());
        var order = inOrder(transactionManager, jdbc);
        order.verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class));
        order.verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_event"), any(Object[].class));
        order.verify(transactionManager).commit(any(TransactionStatus.class));
        verify(transactionManager, never()).rollback(any(TransactionStatus.class));
    }

    @Test
    void persistsNormalThrowAsVersionedEvent() throws Exception {
        assertStateCommandEvent("THROW", "", (before, after) -> after.pendingResults.add(
                new com.onbrid.yutmaru.api.GameModels.ThrowView(com.onbrid.yutmaru.game.ThrowResult.DO, "FFFF")));
    }

    @Test
    void persistsNormalResultSelectionAsVersionedEvent() throws Exception {
        GameState before = newGame();
        before.version = 8;
        before.pendingResults.add(new com.onbrid.yutmaru.api.GameModels.ThrowView(com.onbrid.yutmaru.game.ThrowResult.DO, "FFFF"));
        GameState after = objectMapper.readValue(objectMapper.writeValueAsString(before), GameState.class);
        after.version = 9;
        after.selectedResult = com.onbrid.yutmaru.game.ThrowResult.DO;
        assertStateCommandEvent("SELECT", "DO", before, after);
    }

    @Test
    void persistsMoveEventAndTeamStatisticsProjection() throws Exception {
        GameState before = newGame();
        before.version = 8;
        before.turnNo = 4;
        before.teams.get(0).pieces.get(0).position = 0;
        before.teams.get(0).pieces.get(1).position = 0;
        before.teams.get(1).pieces.get(0).position = 2;
        GameState after = objectMapper.readValue(objectMapper.writeValueAsString(before), GameState.class);
        after.version = 9;
        after.teams.get(0).pieces.get(0).position = 2;
        after.teams.get(0).pieces.get(0).trail.addAll(List.of(1, 2));
        after.teams.get(0).pieces.get(1).position = 2;
        after.teams.get(0).pieces.get(1).trail.addAll(List.of(1, 2));
        after.teams.get(1).pieces.get(0).position = -1;
        after.teams.get(1).pieces.get(0).trail.clear();
        after.teams.get(0).captureCount = 1;
        after.teams.get(0).capturedPieces = 1;
        after.teams.get(0).stackCount = 1;
        List<Object[]> events = assertStateCommandEvent("MOVE", "T1-P1:2", before, after);
        assertEquals(List.of("MOVE", "CAPTURE", "STACK"),
                events.stream().map(values -> values[6]).toList(),
                "a stacked move that captures must preserve both auxiliary events");
        assertEquals(List.of(1L, 2L, 3L), events.stream().map(values -> values[1]).toList());
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("capture_count = ?"),
                isNull(), eq(1), eq(1), eq(1), eq(77L), eq(1));
    }

    private List<Object[]> assertStateCommandEvent(String type, String input, java.util.function.BiConsumer<GameState, GameState> mutate)
            throws Exception {
        GameState before = newGame();
        before.version = 8;
        GameState after = objectMapper.readValue(objectMapper.writeValueAsString(before), GameState.class);
        after.version = 9;
        mutate.accept(before, after);
        return assertStateCommandEvent(type, input, before, after);
    }

    private List<Object[]> assertStateCommandEvent(String type, String input, GameState before, GameState after) throws Exception {
        String beforeJson = objectMapper.writeValueAsString(before);
        String afterJson = objectMapper.writeValueAsString(after);
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT state_json"), eq(String.class),
                any(Object[].class))).thenReturn(beforeJson, afterJson);
        stubCommandLookup(beforeJson, null, null);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        byte[] commandId = ("test-" + type).getBytes(StandardCharsets.US_ASCII);

        repository.executeCommand(before.id, commandId, new byte[32], 8, type, input, () -> {
            repository.findById(before.id);
            repository.save(after);
            return Map.of("version", after.version);
        });

        org.mockito.ArgumentCaptor<Object[]> eventValues = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, atLeastOnce()).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_event"), eventValues.capture());
        List<Object[]> savedEvents = eventValues.getAllValues();
        Object[] values = savedEvents.get(0);
        assertEquals(1L, values[1]);
        assertEquals(new String(commandId, StandardCharsets.US_ASCII), new String((byte[]) values[2], StandardCharsets.US_ASCII));
        assertEquals(before.turnNo, values[3]);
        assertEquals(type, values[6]);
        tools.jackson.databind.JsonNode body = objectMapper.readTree((String) values[7]);
        assertEquals(1, body.get("schemaVersion").intValue());
        assertEquals(8, body.get("versionBefore").intValue());
        assertEquals(9, body.get("versionAfter").intValue());
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("SET last_event_seq = ?"), eq((long) savedEvents.size()), eq(77L), eq(0L));
        return savedEvents;
    }

    @Test
    void rollsBackStateProjectionWhenCommandReplyInsertFails() throws Exception {
        GameState current = newGame();
        current.version = 8;
        String currentJson = objectMapper.writeValueAsString(current);
        GameState changed = newGame();
        changed.version = 9;
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT state_json"), eq(String.class),
                any(Object[].class))).thenReturn(currentJson, objectMapper.writeValueAsString(changed));
        stubCommandLookup(currentJson, null, null);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE room SET"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE match_team"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE match_piece"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("simulated reply insert failure"));

        assertThrows(DataAccessResourceFailureException.class, () -> repository.executeCommand(current.id,
                "rollback-key".getBytes(StandardCharsets.US_ASCII), new byte[32], 8, "MOVE", "piece:2", () -> {
                    GameState updated = repository.findById(current.id);
                    updated.version++;
                    repository.save(updated);
                    return Map.of("version", updated.version);
                }));

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class));
        verify(transactionManager).rollback(eq(transactionStatus));
        verify(transactionManager, never()).commit(eq(transactionStatus));
    }

    @Test
    void mockInteraction_rollsBackTransactionWhenLaterEventInsertFails() throws Exception {
        GameState current = newGame();
        current.version = 8;
        current.turnNo = 4;
        current.teams.get(0).pieces.get(0).position = 0;
        current.teams.get(0).pieces.get(1).position = 0;
        current.teams.get(1).pieces.get(0).position = 2;
        String currentJson = objectMapper.writeValueAsString(current);

        GameState changed = objectMapper.readValue(currentJson, GameState.class);
        changed.version = 9;
        changed.teams.get(0).pieces.get(0).position = 2;
        changed.teams.get(0).pieces.get(0).trail.addAll(List.of(1, 2));
        changed.teams.get(0).pieces.get(1).position = 2;
        changed.teams.get(0).pieces.get(1).trail.addAll(List.of(1, 2));
        changed.teams.get(1).pieces.get(0).position = -1;
        changed.teams.get(1).pieces.get(0).trail.clear();
        changed.teams.get(0).captureCount = 1;
        changed.teams.get(0).capturedPieces = 1;
        changed.teams.get(0).stackCount = 1;

        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT state_json"), eq(String.class),
                any(Object[].class))).thenReturn(currentJson, objectMapper.writeValueAsString(changed));
        stubCommandLookup(currentJson, null, null);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE room SET"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE match_team"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE match_piece"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class)))
                .thenReturn(1);
        AtomicInteger eventInsertAttempts = new AtomicInteger();
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_event"), any(Object[].class)))
                .thenAnswer(invocation -> {
                    if (eventInsertAttempts.incrementAndGet() == 3) {
                        throw new DataAccessResourceFailureException("simulated third event insert failure");
                    }
                    return 1;
                });

        assertThrows(DataAccessResourceFailureException.class, () -> repository.executeCommand(current.id,
                "event-failure".getBytes(StandardCharsets.US_ASCII), new byte[32], 8, "MOVE", "T1-P1:2", () -> {
                    GameState updated = repository.findById(current.id);
                    updated.version++;
                    updated.teams.get(0).pieces.get(0).position = 2;
                    updated.teams.get(0).pieces.get(0).trail.addAll(List.of(1, 2));
                    updated.teams.get(0).pieces.get(1).position = 2;
                    updated.teams.get(0).pieces.get(1).trail.addAll(List.of(1, 2));
                    updated.teams.get(1).pieces.get(0).position = -1;
                    updated.teams.get(1).pieces.get(0).trail.clear();
                    updated.teams.get(0).captureCount = 1;
                    updated.teams.get(0).capturedPieces = 1;
                    updated.teams.get(0).stackCount = 1;
                    repository.save(updated);
                    return Map.of("version", updated.version);
                }));

        assertEquals(3, eventInsertAttempts.get(), "two mocked event inserts precede the failing third insert");
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("UPDATE room SET"), any(Object[].class));
        verify(jdbc, times(2)).update(org.mockito.ArgumentMatchers.contains("UPDATE match_team"), any(Object[].class));
        verify(jdbc, times(4)).update(org.mockito.ArgumentMatchers.contains("UPDATE match_piece"), any(Object[].class));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("capture_count = ?"),
                isNull(), eq(1), eq(1), eq(1), eq(77L), eq(1));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class));
        verify(jdbc, times(3)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_event"), any(Object[].class));
        verify(jdbc, never()).update(org.mockito.ArgumentMatchers.contains("SET last_event_seq = ?"),
                any(Object[].class));

        var order = inOrder(jdbc, transactionManager);
        order.verify(jdbc).update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class));
        order.verify(jdbc, times(4)).update(org.mockito.ArgumentMatchers.contains("UPDATE match_piece"), any(Object[].class));
        order.verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class));
        order.verify(jdbc, times(3)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_event"), any(Object[].class));
        order.verify(transactionManager).rollback(eq(transactionStatus));
        verify(transactionManager, never()).commit(eq(transactionStatus));
    }

    @Test
    void rollsBackWhenTheGameProjectionUpdateAffectsNoRows() throws Exception {
        GameState current = newGame();
        current.version = 8;
        String currentJson = objectMapper.writeValueAsString(current);
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT state_json"), eq(String.class),
                any(Object[].class))).thenReturn(currentJson);
        stubCommandLookup(currentJson, null, null);
        when(jdbc.update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class)))
                .thenReturn(0);

        assertThrows(IllegalStateException.class, () -> repository.executeCommand(current.id,
                "missing-game-row".getBytes(StandardCharsets.US_ASCII), new byte[32], 8, "MOVE", "piece:2", () -> {
                    GameState updated = repository.findById(current.id);
                    updated.version++;
                    repository.save(updated);
                    return Map.of("version", updated.version);
                }));

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("UPDATE game_match SET"), any(Object[].class));
        verify(jdbc, never()).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"), any(Object[].class));
        verify(transactionManager).rollback(eq(transactionStatus));
        verify(transactionManager, never()).commit(eq(transactionStatus));
    }

    @Test
    void rejectsStaleVersionWithTheLockedCurrentGame() throws Exception {
        GameState current = newGame();
        current.version = 8;
        stubCommandLookup(objectMapper.writeValueAsString(current), null, null);
        AtomicBoolean actionCalled = new AtomicBoolean();

        GameCommandConflictException error = assertThrows(GameCommandConflictException.class,
                () -> repository.executeCommand(current.id, "new-key".getBytes(StandardCharsets.US_ASCII),
                        new byte[32], 7, "MOVE", "piece:2", () -> { actionCalled.set(true); return Map.of(); }));

        assertEquals(8, error.currentVersion());
        assertEquals(current.id, error.game().id);
        assertFalse(actionCalled.get());
        verify(transactionManager).rollback(transactionStatus);
        verify(jdbc, times(0)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO match_command"),
                any(Object[].class));
    }

    private void stubCommandLookup(String stateJson, byte[] storedHash, String storedReply) throws Exception {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            RowMapper<?> mapper = invocation.getArgument(1);
            ResultSet row = mock(ResultSet.class);
            when(row.getLong("id")).thenReturn(77L);
            when(row.getLong("room_id")).thenReturn(9L);
            when(row.getLong("state_version")).thenReturn(8L);
            when(row.getString("state_json")).thenReturn(stateJson);
            when(row.getInt("player_no")).thenReturn(1);
            when(row.getBytes("request_hash")).thenReturn(storedHash);
            when(row.getString("reply_json")).thenReturn(storedReply);
            if (sql.contains("FROM match_command") && storedHash == null) return List.of();
            return List.of(mapper.mapRow(row, 0));
        });
    }

    private void completeSynchronizations(int completionStatus) {
        for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(completionStatus);
        }
        TransactionSynchronizationManager.clearSynchronization();
    }

    private GameState newGame() {
        GameState game = new GameState();
        game.id = "15efde2f-f369-49ee-b7dd-7951d147bf43";
        game.createdAt = Instant.parse("2026-11-27T01:00:00Z");
        game.piecesPerTeam = 2;
        game.noPiecesPolicy = BoardEngine.NoPiecesPolicy.SPEND_ONLY;
        game.startBackDoPolicy = BoardEngine.StartBackDoPolicy.LAST_BEFORE_START;
        game.teams = new ArrayList<>(List.of(team("T1", 0, "Blue", "Min"), team("T2", 1, "Red", "Hong")));
        return game;
    }

    private Team team(String id, int inputIndex, String name, String participant) {
        Team team = new Team();
        team.id = id;
        team.inputIndex = inputIndex;
        team.name = name;
        team.participants = List.of(participant);
        team.pieces.add(new Piece(id + "-P1"));
        team.pieces.add(new Piece(id + "-P2"));
        return team;
    }
}
