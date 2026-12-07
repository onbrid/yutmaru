package com.onbrid.yutmaru.tournament;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.onbrid.yutmaru.game.BoardEngine;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** MariaDB aggregate adapter. The tournament row is the serialization lock for all child mutations. */
@Repository
@Profile("db")
public class MariaDbTournamentRepository implements TournamentRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public MariaDbTournamentRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                      ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
    }

    @Override
    public <T> T transact(String tournamentId, Function<Transaction, T> work) {
        return transactions.execute(status -> {
            // This is deliberately the first SQL operation. Missing IDs are allowed for create().
            jdbc.query("SELECT id FROM tournament WHERE id = ? FOR UPDATE", (row, n) -> row.getString(1), tournamentId);
            JdbcTransaction tx = new JdbcTransaction(tournamentId);
            T result = work.apply(tx);
            tx.flush();
            return result;
        });
    }

    private final class JdbcTransaction implements Transaction {
        private final String tournamentId;
        private Tournament pendingTournament;
        private final Map<String, TournamentRegistration> pendingRegistrations = new LinkedHashMap<>();
        private final Map<String, TournamentIdempotency> pendingIdempotency = new LinkedHashMap<>();
        private final List<TournamentEvent> pendingEvents = new ArrayList<>();
        private final Map<Integer, TournamentRound> pendingRounds = new LinkedHashMap<>();
        private final Map<String, TournamentRoundParticipant> pendingRoundParticipants = new LinkedHashMap<>();
        private final Map<String, TournamentChallenge> pendingChallenges = new LinkedHashMap<>();
        private final Map<String, TournamentMatchGame> pendingMatchGames = new LinkedHashMap<>();
        private final Map<String, TournamentBracketMatch> pendingBracketMatches = new LinkedHashMap<>();
        private final Map<String, TournamentFinalStanding> pendingFinalStandings = new LinkedHashMap<>();

        private JdbcTransaction(String tournamentId) { this.tournamentId = tournamentId; }

        @Override public Optional<Tournament> tournament() {
            if (pendingTournament != null) return Optional.of(pendingTournament);
            return jdbc.query("SELECT id,title,capacity,approval_mode,status,manually_closed,organizer_token_hash,"
                            + "created_at,version_no,game_rules_json FROM tournament WHERE id=?",
                    (row, n) -> new Tournament(row.getString("id"), row.getString("title"),
                            row.getInt("capacity"), ApprovalMode.valueOf(row.getString("approval_mode")),
                            TournamentStatus.valueOf(row.getString("status")), row.getBoolean("manually_closed"),
                            row.getString("organizer_token_hash"), instant(row, "created_at"),
                            row.getLong("version_no"), readRules(row.getString("game_rules_json"))), tournamentId)
                    .stream().findFirst();
        }

        @Override public void saveTournament(Tournament tournament) {
            if (!tournamentId.equals(tournament.id()))
                throw new IllegalArgumentException("tournament belongs to another aggregate transaction");
            pendingTournament = tournament;
        }

        @Override public List<TournamentRegistration> registrations() {
            List<TournamentRegistration> rows = jdbc.query("SELECT id,tournament_id,participant_number,display_name,"
                            + "participant_token_hash,status,applied_at,rejection_reason,superseded_by_registration_id "
                            + "FROM tournament_registration WHERE tournament_id=? ORDER BY participant_number",
                    MariaDbTournamentRepository.this::registrationRow, tournamentId);
            Map<String, TournamentRegistration> merged = new LinkedHashMap<>();
            rows.forEach(row -> merged.put(row.id(), row));
            merged.putAll(pendingRegistrations);
            return List.copyOf(merged.values());
        }

        @Override public Optional<TournamentRegistration> registrationById(String registrationId) {
            TournamentRegistration pending = pendingRegistrations.get(registrationId);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT id,tournament_id,participant_number,display_name,participant_token_hash,status,"
                            + "applied_at,rejection_reason,superseded_by_registration_id "
                            + "FROM tournament_registration WHERE tournament_id=? AND id=?",
                    MariaDbTournamentRepository.this::registrationRow, tournamentId, registrationId)
                    .stream().findFirst();
        }

        @Override public Optional<TournamentIdempotency> idempotencyByKeyHash(String keyHash) {
            TournamentIdempotency pending = pendingIdempotency.get(keyHash);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT capability_hash,request_hash,registration_id,response_type "
                            + "FROM tournament_request_dedup WHERE tournament_id=? AND capability_hash=?",
                    (row, n) -> new TournamentIdempotency(row.getString("capability_hash"),
                            row.getString("request_hash"), row.getString("registration_id"),
                            row.getString("response_type")), tournamentId, keyHash).stream().findFirst();
        }

        @Override public void saveIdempotency(TournamentIdempotency entry) {
            pendingIdempotency.put(entry.keyHash(), entry);
        }

        @Override public void saveRegistration(TournamentRegistration registration) {
            if (!tournamentId.equals(registration.tournamentId()))
                throw new IllegalArgumentException("registration belongs to another tournament");
            pendingRegistrations.put(registration.id(), registration);
        }

        @Override public List<TournamentEvent> tournamentEvents() {
            List<TournamentEvent> rows = jdbc.query("SELECT id,tournament_id,occurred_at,action,actor_type,actor_id,"
                            + "entity_type,entity_id,state_before,state_after,reason FROM tournament_event "
                            + "WHERE tournament_id=? ORDER BY occurred_at,id",
                    (row, n) -> new TournamentEvent(row.getString("id"), row.getString("tournament_id"),
                            instant(row, "occurred_at"), row.getString("action"),
                            row.getString("actor_type"), row.getString("actor_id"), row.getString("entity_type"),
                            row.getString("entity_id"), row.getString("state_before"), row.getString("state_after"),
                            row.getString("reason")), tournamentId);
            List<TournamentEvent> merged = new ArrayList<>(rows);
            merged.addAll(pendingEvents);
            return List.copyOf(merged);
        }

        @Override public void appendEvent(TournamentEvent event) {
            if (!tournamentId.equals(event.tournamentId())) throw new IllegalArgumentException("event belongs to another tournament");
            pendingEvents.add(event);
        }

        @Override public Optional<TournamentRound> round(int roundNo) {
            TournamentRound pending = pendingRounds.get(roundNo);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT tournament_id,round_no,round_type,status,target_qualifiers,deadline_at,"
                            + "started_at,ended_at,version_no FROM tournament_round WHERE tournament_id=? AND round_no=?",
                    MariaDbTournamentRepository.this::roundRow, tournamentId, roundNo).stream().findFirst();
        }

        @Override public List<TournamentRound> rounds() {
            List<TournamentRound> stored = jdbc.query("SELECT tournament_id,round_no,round_type,status,target_qualifiers,deadline_at,"
                            + "started_at,ended_at,version_no FROM tournament_round WHERE tournament_id=? ORDER BY round_no",
                    MariaDbTournamentRepository.this::roundRow, tournamentId);
            Map<Integer, TournamentRound> merged = new LinkedHashMap<>();
            stored.forEach(round -> merged.put(round.roundNo(), round));
            pendingRounds.values().forEach(round -> merged.put(round.roundNo(), round));
            return merged.values().stream().sorted(java.util.Comparator.comparingInt(TournamentRound::roundNo)).toList();
        }

        @Override public void saveRound(TournamentRound round) {
            requireTournament(round.tournamentId());
            pendingRounds.put(round.roundNo(), round);
        }

        @Override public List<TournamentRoundParticipant> roundParticipants(int roundNo) {
            List<TournamentRoundParticipant> result = jdbc.query("SELECT tournament_id,round_no,registration_id,wins,"
                            + "status,created_at,version_no FROM tournament_round_participant "
                            + "WHERE tournament_id=? AND round_no=? ORDER BY created_at,registration_id",
                    MariaDbTournamentRepository.this::roundParticipantRow, tournamentId, roundNo);
            Map<String, TournamentRoundParticipant> merged = new LinkedHashMap<>();
            result.forEach(row -> merged.put(row.registrationId(), row));
            pendingRoundParticipants.values().stream().filter(row -> row.roundNo() == roundNo)
                    .forEach(row -> merged.put(row.registrationId(), row));
            return List.copyOf(merged.values());
        }

        @Override public Optional<TournamentRoundParticipant> roundParticipant(int roundNo, String registrationId) {
            TournamentRoundParticipant pending = pendingRoundParticipants.get(roundParticipantKey(roundNo, registrationId));
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT tournament_id,round_no,registration_id,wins,status,created_at,version_no "
                            + "FROM tournament_round_participant WHERE tournament_id=? AND round_no=? AND registration_id=?",
                    MariaDbTournamentRepository.this::roundParticipantRow, tournamentId, roundNo, registrationId)
                    .stream().findFirst();
        }

        @Override public void saveRoundParticipant(TournamentRoundParticipant participant) {
            requireTournament(participant.tournamentId());
            if (round(participant.roundNo()).isEmpty()) throw new IllegalArgumentException("round does not exist");
            TournamentRegistration registration = pendingRegistrations.get(participant.registrationId());
            if (registration == null) registration = registrationById(participant.registrationId()).orElse(null);
            if (registration == null || registration.status() != RegistrationStatus.CONFIRMED)
                throw new IllegalArgumentException("round participant must be a confirmed registration");
            pendingRoundParticipants.put(roundParticipantKey(participant.roundNo(), participant.registrationId()), participant);
        }

        @Override public Optional<TournamentChallenge> challenge(String challengeId) {
            TournamentChallenge pending = pendingChallenges.get(challengeId);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT id,tournament_id,round_no,challenger_registration_id,opponent_registration_id,"
                            + "status,created_at,expires_at,responded_at,game_id FROM tournament_challenge WHERE tournament_id=? AND id=?",
                    MariaDbTournamentRepository.this::challengeRow, tournamentId, challengeId).stream().findFirst();
        }

        @Override public List<TournamentChallenge> challenges(int roundNo) {
            if (roundNo != 1) return List.of();
            List<TournamentChallenge> result = jdbc.query("SELECT id,tournament_id,round_no,challenger_registration_id,"
                            + "opponent_registration_id,status,created_at,expires_at,responded_at,game_id FROM tournament_challenge "
                            + "WHERE tournament_id=? AND round_no=? ORDER BY created_at,id",
                    MariaDbTournamentRepository.this::challengeRow, tournamentId, roundNo);
            Map<String, TournamentChallenge> merged = new LinkedHashMap<>();
            result.forEach(row -> merged.put(row.challengeId(), row));
            pendingChallenges.values().forEach(row -> merged.put(row.challengeId(), row));
            return List.copyOf(merged.values());
        }

        @Override public void saveChallenge(TournamentChallenge challenge) {
            requireTournament(challenge.tournamentId());
            if (round(1).isEmpty()
                    || roundParticipant(1, challenge.challengerParticipantId()).isEmpty()
                    || roundParticipant(1, challenge.challengedParticipantId()).isEmpty())
                throw new IllegalArgumentException("challenge participants must belong to round 1");
            pendingChallenges.put(challenge.challengeId(), challenge);
        }

        @Override public Optional<TournamentMatchGame> matchGameByChallengeId(String challengeId) {
            TournamentMatchGame pending = pendingMatchGames.get(challengeId);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT challenge_id,public_game_id,game_id,tournament_id,round_no,"
                            + "winner_registration_id,loser_registration_id,game_version,game_ended_at,consumed_at "
                            + "FROM tournament_match_game WHERE challenge_id=? AND tournament_id=?",
                    MariaDbTournamentRepository.this::matchGameRow, challengeId, tournamentId).stream().findFirst();
        }

        @Override public Optional<TournamentMatchGame> matchGameByGameId(long gameId) {
            TournamentMatchGame pending = pendingMatchGames.values().stream()
                    .filter(row -> row.gameId() == gameId).findFirst().orElse(null);
            if (pending != null) return Optional.of(pending);
            return jdbc.query("SELECT challenge_id,public_game_id,game_id,tournament_id,round_no,"
                            + "winner_registration_id,loser_registration_id,game_version,game_ended_at,consumed_at "
                            + "FROM tournament_match_game WHERE game_id=?",
                    MariaDbTournamentRepository.this::matchGameRow, gameId).stream().findFirst();
        }

        @Override public void saveMatchGame(TournamentMatchGame result) {
            requireTournament(result.tournamentId());
            if (result.roundNo() != 1 || challenge(result.challengeId()).isEmpty())
                throw new IllegalArgumentException("result must belong to an existing round-one challenge");
            TournamentMatchGame byChallenge = matchGameByChallengeId(result.challengeId()).orElse(null);
            TournamentMatchGame byGame = matchGameByGameId(result.gameId()).orElse(null);
            if ((byChallenge != null && !byChallenge.equals(result))
                    || (byGame != null && !byGame.equals(result)))
                throw new IllegalStateException("tournament result identity is immutable");
            pendingMatchGames.put(result.challengeId(), result);
        }

        @Override public Optional<TournamentBracketMatch> bracketMatch(int roundNo, String matchId) {
            TournamentBracketMatch pending = pendingBracketMatches.get(matchId);
            if (pending != null) return pending.roundNo() == roundNo ? Optional.of(pending) : Optional.empty();
            return bracketMatches(roundNo).stream().filter(match -> match.id().equals(matchId)).findFirst();
        }

        @Override public List<TournamentBracketMatch> bracketMatches(int roundNo) {
            List<BracketMatchRow> rows = jdbc.query("SELECT id,tournament_id,round_no,match_order,status,"
                            + "winner_registration_id,loser_registration_id,public_game_id,game_id,result_game_version,"
                            + "result_game_ended_at,result_consumed_at,created_at,version_no "
                            + "FROM tournament_bracket_match WHERE tournament_id=? AND round_no=? ORDER BY match_order",
                    (row, n) -> {
                        long storedGameId = row.getLong("game_id");
                        Long gameId = row.wasNull() ? null : storedGameId;
                        long storedResultVersion = row.getLong("result_game_version");
                        Long resultVersion = row.wasNull() ? null : storedResultVersion;
                        return new BracketMatchRow(row.getString("id"), row.getString("tournament_id"),
                                row.getInt("round_no"), row.getInt("match_order"), row.getString("status"),
                                row.getString("winner_registration_id"), row.getString("loser_registration_id"),
                                row.getString("public_game_id"), gameId, resultVersion,
                                nullableInstant(row, "result_game_ended_at"), nullableInstant(row, "result_consumed_at"),
                                instant(row, "created_at"), row.getLong("version_no"));
                    }, tournamentId, roundNo);
            Map<String, String[]> slots = new LinkedHashMap<>();
            if (!rows.isEmpty()) {
                jdbc.query("SELECT match_id,slot_no,registration_id FROM tournament_bracket_match_slot "
                                + "WHERE tournament_id=? AND round_no=? ORDER BY match_id,slot_no",
                        (row, n) -> {
                            String[] pair = slots.computeIfAbsent(row.getString("match_id"), ignored -> new String[2]);
                            pair[row.getInt("slot_no") - 1] = row.getString("registration_id");
                            return null;
                        }, tournamentId, roundNo);
            }
            Map<String, TournamentBracketMatch> merged = new LinkedHashMap<>();
            rows.forEach(row -> merged.put(row.id(), row.toDomain(slots.get(row.id()))));
            pendingBracketMatches.values().stream().filter(match -> match.roundNo() == roundNo)
                    .forEach(match -> merged.put(match.id(), match));
            return merged.values().stream().sorted(java.util.Comparator.comparingInt(TournamentBracketMatch::matchOrder)).toList();
        }

        @Override public void saveBracketMatch(TournamentBracketMatch match) {
            requireTournament(match.tournamentId());
            validateBracketMatchSlots(match);
            if (round(match.roundNo()).isEmpty()) throw new IllegalArgumentException("round does not exist");
            for (String registrationId : new String[] { match.participantARegistrationId(), match.participantBRegistrationId() }) {
                if (registrationId != null && roundParticipant(match.roundNo(), registrationId).isEmpty())
                    throw new IllegalArgumentException("bracket participants must belong to the round");
            }
            TournamentBracketMatch previous = bracketMatch(match.roundNo(), match.id()).orElse(null);
            if (previous != null && (!previous.tournamentId().equals(match.tournamentId())
                    || previous.matchOrder() != match.matchOrder()
                    || !java.util.Objects.equals(previous.participantARegistrationId(), match.participantARegistrationId())
                    || !java.util.Objects.equals(previous.participantBRegistrationId(), match.participantBRegistrationId())))
                throw new IllegalStateException("bracket match identity and slots are immutable");
            if (previous != null && previous.status() == TournamentBracketMatch.Status.COMPLETED
                    && !sameBracketResult(previous, match))
                throw new IllegalStateException("completed bracket result is immutable");
            if (bracketMatches(match.roundNo()).stream().anyMatch(existing -> !existing.id().equals(match.id())
                    && (existing.matchOrder() == match.matchOrder()
                    || (match.participantARegistrationId() != null && existing.containsParticipant(match.participantARegistrationId()))
                    || (match.participantBRegistrationId() != null && existing.containsParticipant(match.participantBRegistrationId())))))
                throw new IllegalStateException("duplicate bracket order or participant slot");
            pendingBracketMatches.put(match.id(), match);
        }

        @Override public List<TournamentFinalStanding> finalStandings() {
            Map<String, TournamentFinalStanding> merged = new LinkedHashMap<>();
            jdbc.query("SELECT tournament_id,registration_id,final_rank,round_one_wins,"
                            + "elimination_round_no,elimination_match_id FROM tournament_final_standing "
                            + "WHERE tournament_id=? ORDER BY registration_id",
                    (row, n) -> {
                        int storedRank = row.getInt("final_rank");
                        Integer rank = row.wasNull() ? null : storedRank;
                        int storedRound = row.getInt("elimination_round_no");
                        Integer roundNo = row.wasNull() ? null : storedRound;
                        return new TournamentFinalStanding(row.getString("tournament_id"),
                                row.getString("registration_id"), rank, row.getInt("round_one_wins"),
                                roundNo, row.getString("elimination_match_id"));
                    }, tournamentId).forEach(row -> merged.put(row.registrationId(), row));
            pendingFinalStandings.values().forEach(row -> merged.put(row.registrationId(), row));
            return List.copyOf(merged.values());
        }

        @Override public Optional<TournamentFinalStanding> finalStanding(String registrationId) {
            TournamentFinalStanding pending = pendingFinalStandings.get(registrationId);
            if (pending != null) return Optional.of(pending);
            return finalStandings().stream().filter(row -> row.registrationId().equals(registrationId)).findFirst();
        }

        @Override public void saveFinalStanding(TournamentFinalStanding standing) {
            requireTournament(standing.tournamentId());
            TournamentRegistration registration = registrationById(standing.registrationId()).orElse(null);
            if (registration == null || registration.status() != RegistrationStatus.CONFIRMED)
                throw new IllegalArgumentException("standing must belong to a confirmed registration");
            TournamentRoundParticipant roundOne = roundParticipant(1, standing.registrationId()).orElse(null);
            if (roundOne == null || roundOne.wins() != standing.roundOneWins())
                throw new IllegalArgumentException("standing round-one wins must match the persisted round-one participant");
            TournamentRoundParticipant.Status expectedRoundOneStatus = standing.finalRank() != null
                    || standing.eliminationRoundNo() != null && standing.eliminationRoundNo() > 1
                    ? TournamentRoundParticipant.Status.QUALIFIED
                    : TournamentRoundParticipant.Status.ELIMINATED;
            if (roundOne.status() != expectedRoundOneStatus)
                throw new IllegalArgumentException("standing must match the round-one participant state");
            if (standing.eliminationRoundNo() != null && standing.eliminationRoundNo() > 1) {
                TournamentBracketMatch match = bracketMatch(standing.eliminationRoundNo(),
                        standing.eliminationMatchId()).orElse(null);
                if (match == null || match.status() != TournamentBracketMatch.Status.COMPLETED
                        || !standing.registrationId().equals(match.loserRegistrationId()))
                    throw new IllegalArgumentException("elimination fact must reference the participant's completed loss");
            }
            if (standing.finalRank() != null && finalStandings().stream()
                    .anyMatch(existing -> !existing.registrationId().equals(standing.registrationId())
                            && standing.finalRank().equals(existing.finalRank())))
                throw new IllegalStateException("final rank already belongs to another participant");
            pendingFinalStandings.put(standing.registrationId(), standing);
        }

        private boolean sameBracketResult(TournamentBracketMatch previous, TournamentBracketMatch candidate) {
            return candidate.status() == TournamentBracketMatch.Status.COMPLETED
                    && java.util.Objects.equals(previous.winnerRegistrationId(), candidate.winnerRegistrationId())
                    && java.util.Objects.equals(previous.loserRegistrationId(), candidate.loserRegistrationId())
                    && java.util.Objects.equals(previous.publicGameId(), candidate.publicGameId())
                    && java.util.Objects.equals(previous.gameId(), candidate.gameId())
                    && java.util.Objects.equals(previous.resultGameVersion(), candidate.resultGameVersion())
                    && java.util.Objects.equals(previous.resultGameEndedAt(), candidate.resultGameEndedAt())
                    && java.util.Objects.equals(previous.resultConsumedAt(), candidate.resultConsumedAt());
        }

        private void validateBracketMatchSlots(TournamentBracketMatch match) {
            int count = (match.participantARegistrationId() == null ? 0 : 1)
                    + (match.participantBRegistrationId() == null ? 0 : 1);
            if ((match.status() == TournamentBracketMatch.Status.BYE && count != 1)
                    || ((match.status() == TournamentBracketMatch.Status.SCHEDULED
                    || match.status() == TournamentBracketMatch.Status.ACTIVE
                    || match.status() == TournamentBracketMatch.Status.COMPLETED) && count != 2))
                throw new IllegalArgumentException("bracket match participant slot count does not match status");
        }

        private void requireTournament(String value) {
            if (!tournamentId.equals(value)) throw new IllegalArgumentException("entity belongs to another tournament");
        }

        private String roundParticipantKey(int roundNo, String registrationId) {
            return roundNo + ":" + registrationId;
        }

        private void flush() {
            if (pendingTournament != null) persistTournament(pendingTournament);
            // Insert new rows first. A staged existing row can point at a replacement not yet in the DB.
            List<TournamentRegistration> inserts = new ArrayList<>();
            List<TournamentRegistration> updates = new ArrayList<>();
            for (TournamentRegistration row : pendingRegistrations.values()) {
                Integer found = jdbc.query("SELECT 1 FROM tournament_registration WHERE tournament_id=? AND id=?",
                        (rs, n) -> rs.getInt(1), row.tournamentId(), row.id()).stream().findFirst().orElse(null);
                (found == null ? inserts : updates).add(row);
            }
            inserts.forEach(MariaDbTournamentRepository.this::insertRegistration);
            updates.forEach(MariaDbTournamentRepository.this::updateRegistration);
            pendingRounds.values().forEach(this::persistRound);
            pendingRoundParticipants.values().forEach(this::persistRoundParticipant);
            pendingChallenges.values().forEach(this::persistChallenge);
            pendingMatchGames.values().forEach(this::persistMatchGame);
            pendingBracketMatches.values().forEach(this::persistBracketMatch);
            pendingFinalStandings.values().forEach(this::persistFinalStanding);
            pendingIdempotency.values().forEach(this::persistIdempotency);
            pendingEvents.forEach(this::persistEvent);
        }

        private void persistIdempotency(TournamentIdempotency entry) {
            jdbc.update("INSERT INTO tournament_request_dedup "
                            + "(tournament_id,capability_hash,request_hash,registration_id,response_type) "
                            + "VALUES (?,?,?,?,?)",
                    tournamentId, entry.keyHash(), entry.requestHash(), entry.registrationId(), entry.responseType());
        }

        private void persistEvent(TournamentEvent event) {
            jdbc.update("INSERT INTO tournament_event (id,tournament_id,occurred_at,action,actor_type,actor_id,"
                            + "entity_type,entity_id,state_before,state_after,reason) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?)", event.id(), event.tournamentId(),
                    timestamp(event.occurredAt()), event.action(), event.actorType(), event.actorId(),
                    event.entityType(), event.entityId(), event.stateBefore(), event.stateAfter(), event.reason());
        }

        private void persistRound(TournamentRound row) {
            int updated = jdbc.update("UPDATE tournament_round SET round_type=?,status=?,target_qualifiers=?,"
                            + "deadline_at=?,started_at=?,ended_at=?,version_no=? WHERE tournament_id=? AND round_no=?",
                    row.type().name(), row.status().name(), row.targetQualifiers(), nullableTimestamp(row.deadlineAt()),
                    nullableTimestamp(row.startedAt()), nullableTimestamp(row.endedAt()), row.version(), tournamentId, row.roundNo());
            if (updated == 0) jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,"
                            + "target_qualifiers,deadline_at,started_at,ended_at,version_no) VALUES (?,?,?,?,?,?,?,?,?)",
                    tournamentId, row.roundNo(), row.type().name(), row.status().name(), row.targetQualifiers(),
                    nullableTimestamp(row.deadlineAt()), nullableTimestamp(row.startedAt()), nullableTimestamp(row.endedAt()), row.version());
        }

        private void persistRoundParticipant(TournamentRoundParticipant row) {
            int updated = jdbc.update("UPDATE tournament_round_participant SET wins=?,status=?,created_at=?,version_no=? "
                            + "WHERE tournament_id=? AND round_no=? AND registration_id=?",
                    row.wins(), row.status().name(), timestamp(row.createdAt()), row.version(), tournamentId,
                    row.roundNo(), row.registrationId());
            if (updated == 0) jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,"
                            + "wins,status,created_at,version_no) VALUES (?,?,?,?,?,?,?)", tournamentId, row.roundNo(),
                    row.registrationId(), row.wins(), row.status().name(), timestamp(row.createdAt()), row.version());
        }

        private void persistChallenge(TournamentChallenge row) {
            int updated = jdbc.update("UPDATE tournament_challenge SET status=?,created_at=?,expires_at=?,responded_at=?,game_id=? "
                            + "WHERE tournament_id=? AND id=?", row.status().name(), timestamp(row.createdAt()),
                    timestamp(row.expiresAt()), nullableTimestamp(row.respondedAt()), row.gameId(), tournamentId, row.challengeId());
            if (updated == 0) jdbc.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,"
                            + "challenger_registration_id,opponent_registration_id,status,created_at,expires_at,responded_at,game_id) "
                            + "VALUES (?,?,1,?,?,?,?,?,?,?)",
                    row.challengeId(), tournamentId, row.challengerParticipantId(), row.challengedParticipantId(),
                    row.status().name(), timestamp(row.createdAt()), timestamp(row.expiresAt()),
                    nullableTimestamp(row.respondedAt()), row.gameId());
        }

        private void persistMatchGame(TournamentMatchGame row) {
            jdbc.update("INSERT INTO tournament_match_game (challenge_id,public_game_id,game_id,tournament_id,round_no,"
                            + "winner_registration_id,loser_registration_id,game_version,game_ended_at,consumed_at) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                    row.challengeId(), row.publicGameId(), row.gameId(), tournamentId, row.roundNo(),
                    row.winnerRegistrationId(), row.loserRegistrationId(), row.gameVersion(),
                    timestamp(row.gameEndedAt()), timestamp(row.consumedAt()));
        }

        private void persistBracketMatch(TournamentBracketMatch row) {
            String existingStatus = jdbc.query("SELECT status FROM tournament_bracket_match WHERE id=? AND tournament_id=? "
                    + "AND round_no=?", (result, n) -> result.getString(1), row.id(), tournamentId, row.roundNo())
                    .stream().findFirst().orElse(null);
            boolean exists = existingStatus != null;
            boolean establishedByeResave = exists && row.status() == TournamentBracketMatch.Status.BYE
                    && TournamentBracketMatch.Status.BYE.name().equals(existingStatus);
            if (establishedByeResave) {
                verifyEstablishedByeIdentity(row);
                jdbc.update("UPDATE tournament_bracket_match SET created_at=?,version_no=? "
                                + "WHERE tournament_id=? AND round_no=? AND id=? AND status='BYE'",
                        timestamp(row.createdAt()), row.version(), tournamentId, row.roundNo(), row.id());
            } else if (exists) {
                jdbc.update("UPDATE tournament_bracket_match SET status=?,winner_registration_id=?,"
                            + "loser_registration_id=?,public_game_id=?,game_id=?,result_game_version=?,"
                            + "result_game_ended_at=?,result_consumed_at=?,created_at=?,version_no=? "
                            + "WHERE tournament_id=? AND round_no=? AND id=?",
                    storageStatus(row).name(), storageWinner(row), storageLoser(row), row.publicGameId(),
                    row.gameId(), row.resultGameVersion(), nullableTimestamp(row.resultGameEndedAt()),
                    nullableTimestamp(row.resultConsumedAt()), timestamp(row.createdAt()), row.version(),
                    tournamentId, row.roundNo(), row.id());
            } else {
                jdbc.update("INSERT INTO tournament_bracket_match (id,tournament_id,round_no,match_order,status,"
                                + "winner_registration_id,loser_registration_id,public_game_id,game_id,result_game_version,"
                                + "result_game_ended_at,result_consumed_at,created_at,version_no) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        row.id(), tournamentId, row.roundNo(), row.matchOrder(), storageStatus(row).name(),
                        storageWinner(row), storageLoser(row), row.publicGameId(), row.gameId(),
                        row.resultGameVersion(), nullableTimestamp(row.resultGameEndedAt()),
                        nullableTimestamp(row.resultConsumedAt()), timestamp(row.createdAt()), row.version());
                insertBracketSlot(row, 1, row.participantARegistrationId());
                insertBracketSlot(row, 2, row.participantBRegistrationId());
            }
            if (row.status() == TournamentBracketMatch.Status.BYE && !establishedByeResave) {
                jdbc.update("UPDATE tournament_bracket_match SET status='BYE',winner_registration_id=?,"
                                + "loser_registration_id=NULL WHERE tournament_id=? AND round_no=? AND id=?",
                        row.winnerRegistrationId(), tournamentId, row.roundNo(), row.id());
            }
        }

        private void persistFinalStanding(TournamentFinalStanding row) {
            int updated = jdbc.update("UPDATE tournament_final_standing SET final_rank=?,round_one_wins=?,"
                            + "elimination_round_no=?,elimination_match_id=? WHERE tournament_id=? AND registration_id=?",
                    row.finalRank(), row.roundOneWins(), row.eliminationRoundNo(), row.eliminationMatchId(),
                    tournamentId, row.registrationId());
            if (updated == 0) jdbc.update("INSERT INTO tournament_final_standing (tournament_id,registration_id,"
                            + "final_rank,round_one_wins,elimination_round_no,elimination_match_id) VALUES (?,?,?,?,?,?)",
                    tournamentId, row.registrationId(), row.finalRank(), row.roundOneWins(),
                    row.eliminationRoundNo(), row.eliminationMatchId());
        }

        private void verifyEstablishedByeIdentity(TournamentBracketMatch candidate) {
            List<PersistedBye> matches = jdbc.query("SELECT tournament_id,round_no,match_order,status,winner_registration_id "
                            + "FROM tournament_bracket_match WHERE id=? FOR UPDATE",
                    (result, n) -> new PersistedBye(result.getString("tournament_id"), result.getInt("round_no"),
                            result.getInt("match_order"), result.getString("status"),
                            result.getString("winner_registration_id")), candidate.id());
            List<PersistedBracketSlot> slots = jdbc.query("SELECT slot_no,registration_id "
                            + "FROM tournament_bracket_match_slot WHERE match_id=? ORDER BY slot_no FOR UPDATE",
                    (result, n) -> new PersistedBracketSlot(result.getInt("slot_no"), result.getString("registration_id")),
                    candidate.id());
            int expectedSlotNo = candidate.participantARegistrationId() == null ? 2 : 1;
            String expectedParticipant = candidate.participantARegistrationId() == null
                    ? candidate.participantBRegistrationId() : candidate.participantARegistrationId();
            if (matches.size() != 1 || slots.size() != 1
                    || !tournamentId.equals(matches.get(0).tournamentId())
                    || candidate.roundNo() != matches.get(0).roundNo()
                    || candidate.matchOrder() != matches.get(0).matchOrder()
                    || !"BYE".equals(matches.get(0).status())
                    || !candidate.winnerRegistrationId().equals(matches.get(0).winnerRegistrationId())
                    || slots.get(0).slotNo() != expectedSlotNo
                    || !expectedParticipant.equals(slots.get(0).registrationId()))
                throw new IllegalStateException("established BYE identity, winner, or participant slot is immutable");
        }

        private TournamentBracketMatch.Status storageStatus(TournamentBracketMatch row) {
            return row.status() == TournamentBracketMatch.Status.BYE
                    ? TournamentBracketMatch.Status.CANCELLED : row.status();
        }

        private String storageWinner(TournamentBracketMatch row) {
            return row.status() == TournamentBracketMatch.Status.BYE ? null : row.winnerRegistrationId();
        }

        private String storageLoser(TournamentBracketMatch row) {
            return row.status() == TournamentBracketMatch.Status.BYE ? null : row.loserRegistrationId();
        }

        private void insertBracketSlot(TournamentBracketMatch match, int slotNo, String registrationId) {
            if (registrationId != null) jdbc.update("INSERT INTO tournament_bracket_match_slot "
                            + "(tournament_id,round_no,match_id,slot_no,registration_id) VALUES (?,?,?,?,?)",
                    tournamentId, match.roundNo(), match.id(), slotNo, registrationId);
        }
    }

    private record BracketMatchRow(String id, String tournamentId, int roundNo, int matchOrder, String status,
            String winnerRegistrationId, String loserRegistrationId, String publicGameId, Long gameId,
            Long resultGameVersion, Instant resultGameEndedAt, Instant resultConsumedAt, Instant createdAt,
            long version) {
        TournamentBracketMatch toDomain(String[] slots) {
            String[] safeSlots = slots == null ? new String[2] : slots;
            return new TournamentBracketMatch(id, tournamentId, roundNo, matchOrder, safeSlots[0], safeSlots[1],
                    TournamentBracketMatch.Status.valueOf(status), winnerRegistrationId, loserRegistrationId,
                    publicGameId, gameId, resultGameVersion, resultGameEndedAt, resultConsumedAt, createdAt, version);
        }
    }

    private record PersistedBye(String tournamentId, int roundNo, int matchOrder, String status,
                                String winnerRegistrationId) { }

    private record PersistedBracketSlot(int slotNo, String registrationId) { }

    private void persistTournament(Tournament row) {
        String rules = writeRules(row.rules());
        boolean exists = !jdbc.query("SELECT 1 FROM tournament WHERE id=?", (rs, n) -> rs.getInt(1), row.id()).isEmpty();
        if (exists) {
            jdbc.update("UPDATE tournament SET title=?,capacity=?,approval_mode=?,status=?,manually_closed=?,"
                            + "organizer_token_hash=?,game_rules_json=?,game_rules_version=1,created_at=?,version_no=? WHERE id=?",
                    row.title(), row.capacity(), row.approvalMode().name(), row.status().name(), row.manuallyClosed(),
                    row.organizerTokenHash(), rules, timestamp(row.createdAt()), row.version(), row.id());
        } else {
            jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,organizer_token_hash,"
                            + "game_rules_json,game_rules_version,created_at,version_no) VALUES (?,?,?,?,?,?,?,?,1,?,?)",
                    row.id(), row.title(), row.capacity(), row.approvalMode().name(), row.status().name(),
                    row.manuallyClosed(), row.organizerTokenHash(), rules, timestamp(row.createdAt()), row.version());
        }
    }

    private void insertRegistration(TournamentRegistration row) {
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at,rejection_reason,superseded_by_registration_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)", row.id(), row.tournamentId(), row.participantNumber(),
                row.displayName(), row.participantTokenHash(), row.status().name(), timestamp(row.appliedAt()),
                row.rejectionReason(), row.supersededByRegistrationId());
    }

    private void updateRegistration(TournamentRegistration row) {
        jdbc.update("UPDATE tournament_registration SET participant_number=?,display_name=?,participant_token_hash=?,"
                        + "status=?,applied_at=?,rejection_reason=?,superseded_by_registration_id=? "
                        + "WHERE tournament_id=? AND id=?", row.participantNumber(), row.displayName(),
                row.participantTokenHash(), row.status().name(), timestamp(row.appliedAt()), row.rejectionReason(),
                row.supersededByRegistrationId(), row.tournamentId(), row.id());
    }

    private TournamentRegistration registrationRow(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new TournamentRegistration(row.getString("id"), row.getString("tournament_id"),
                row.getInt("participant_number"), row.getString("display_name"),
                row.getString("participant_token_hash"), RegistrationStatus.valueOf(row.getString("status")),
                instant(row, "applied_at"), row.getString("rejection_reason"),
                row.getString("superseded_by_registration_id"));
    }

    private TournamentRound roundRow(ResultSet row, int n) throws SQLException {
        return new TournamentRound(row.getString("tournament_id"), row.getInt("round_no"),
                TournamentRound.Type.valueOf(row.getString("round_type")),
                TournamentRound.Status.valueOf(row.getString("status")), row.getInt("target_qualifiers"),
                nullableInstant(row, "deadline_at"), nullableInstant(row, "started_at"),
                nullableInstant(row, "ended_at"), row.getLong("version_no"));
    }

    private TournamentRoundParticipant roundParticipantRow(ResultSet row, int n) throws SQLException {
        return new TournamentRoundParticipant(row.getString("tournament_id"), row.getInt("round_no"),
                row.getString("registration_id"), row.getInt("wins"),
                TournamentRoundParticipant.Status.valueOf(row.getString("status")),
                instant(row, "created_at"), row.getLong("version_no"));
    }

    private TournamentChallenge challengeRow(ResultSet row, int n) throws SQLException {
        long storedGameId = row.getLong("game_id");
        Long gameId = row.wasNull() ? null : storedGameId;
        return new TournamentChallenge(row.getString("id"), row.getString("tournament_id"),
                row.getString("challenger_registration_id"), row.getString("opponent_registration_id"),
                instant(row, "created_at"), instant(row, "expires_at"), nullableInstant(row, "responded_at"), gameId,
                TournamentChallenge.Status.valueOf(row.getString("status")));
    }

    private TournamentMatchGame matchGameRow(ResultSet row, int n) throws SQLException {
        return new TournamentMatchGame(row.getString("challenge_id"), row.getString("public_game_id"),
                row.getLong("game_id"), row.getString("tournament_id"), row.getInt("round_no"),
                row.getString("winner_registration_id"), row.getString("loser_registration_id"),
                row.getLong("game_version"), instant(row, "game_ended_at"), instant(row, "consumed_at"));
    }

    private String writeRules(TournamentRules rules) {
        try { return json.writeValueAsString(rules); }
        catch (JacksonException error) { throw new IllegalStateException("Could not serialize tournament rules", error); }
    }

    private TournamentRules readRules(String value) {
        try { return json.readValue(value, TournamentRules.class); }
        catch (JacksonException error) { throw new IllegalStateException("Stored tournament rules are invalid", error); }
    }

    private static LocalDateTime timestamp(Instant value) { return LocalDateTime.ofInstant(value, ZoneOffset.UTC); }

    private static LocalDateTime nullableTimestamp(Instant value) { return value == null ? null : timestamp(value); }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static Instant nullableInstant(ResultSet row, String column) throws SQLException {
        LocalDateTime value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
