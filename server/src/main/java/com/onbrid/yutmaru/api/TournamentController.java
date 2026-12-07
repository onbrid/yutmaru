package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.tournament.ApprovalMode;
import com.onbrid.yutmaru.tournament.TournamentException;
import com.onbrid.yutmaru.tournament.TournamentRules;
import com.onbrid.yutmaru.tournament.TournamentService;
import com.onbrid.yutmaru.tournament.TournamentViews;
import jakarta.validation.Valid;
import java.io.IOException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/tournaments")
@Validated
public class TournamentController {
    private static final String MANAGER_HEADER = "X-Tournament-Manager-Capability";
    private static final String PARTICIPANT_HEADER = "X-Tournament-Participant-Capability";

    private final TournamentService service;

    public TournamentController(TournamentService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<CreatedTournament> create(@Valid @RequestBody CreateTournamentRequest request) {
        TournamentViews.Created created = service.create(request.title(), request.capacity(),
                request.approvalMode(), request.rules().toRules());
        return noStore(HttpStatus.CREATED, new CreatedTournament(created.id(), created.title(), created.capacity(),
                created.status(), created.approvalMode(), created.organizerToken()));
    }

    @GetMapping("/{id}/public")
    public ResponseEntity<TournamentViews.PublicTournament> publicTournament(@PathVariable String id) {
        return noStore(HttpStatus.OK, service.publicTournament(id));
    }

    @GetMapping("/{id}/bracket")
    public ResponseEntity<TournamentViews.BracketSnapshot> participantBracket(@PathVariable String id,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.participantBracket(id, participantCapability));
    }

    @GetMapping("/{id}/manager/bracket")
    public ResponseEntity<TournamentViews.BracketSnapshot> managerBracket(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.managerBracket(id, managerCapability));
    }

    @PostMapping("/{id}/registrations")
    public ResponseEntity<TournamentViews.ApplicationReceipt> apply(@PathVariable String id,
            @Valid @RequestBody ApplyRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        requireMatchingCapability(idempotencyKey, participantCapability);
        return noStore(HttpStatus.CREATED, service.apply(id, request.displayName(), idempotencyKey));
    }

    @GetMapping("/{id}/registrations/me")
    public ResponseEntity<TournamentViews.PublicRegistration> me(@PathVariable String id,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.myRegistration(id, participantCapability));
    }

    @PostMapping("/{id}/registrations/withdraw")
    public ResponseEntity<TournamentViews.PublicRegistration> withdraw(@PathVariable String id,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.withdraw(id, participantCapability));
    }

    @PostMapping("/{id}/registrations/reapply")
    public ResponseEntity<TournamentViews.ApplicationReceipt> reapply(@PathVariable String id,
            @Valid @RequestBody ReapplyRequest request,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability,
            @RequestHeader("Idempotency-Key") String newIdempotencyKey) {
        requireDifferentCapabilities(participantCapability, newIdempotencyKey);
        return noStore(HttpStatus.CREATED, service.reapply(id, participantCapability,
                request.displayName(), newIdempotencyKey));
    }

    @GetMapping("/{id}/registrations")
    public ResponseEntity<List<TournamentViews.PublicRegistration>> registrations(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.organizerRegistrations(id, managerCapability));
    }

    @PostMapping("/{id}/registrations/{registrationId}/approve")
    public ResponseEntity<TournamentViews.PublicRegistration> approve(@PathVariable String id,
            @PathVariable String registrationId, @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.approve(id, registrationId, managerCapability));
    }

    @PostMapping("/{id}/registrations/{registrationId}/reject")
    public ResponseEntity<TournamentViews.PublicRegistration> reject(@PathVariable String id,
            @PathVariable String registrationId, @RequestHeader(MANAGER_HEADER) String managerCapability,
            @Valid @RequestBody(required = false) ReasonRequest request) {
        return noStore(HttpStatus.OK, service.reject(id, registrationId, managerCapability,
                request == null ? null : request.reason()));
    }

    @PostMapping("/{id}/registrations/{registrationId}/remove")
    public ResponseEntity<TournamentViews.PublicRegistration> remove(@PathVariable String id,
            @PathVariable String registrationId, @RequestHeader(MANAGER_HEADER) String managerCapability,
            @Valid @RequestBody ReasonRequest request) {
        return noStore(HttpStatus.OK, service.removeRegistration(id, registrationId, managerCapability,
                request.reason()));
    }

    @PostMapping("/{id}/close-registration")
    public ResponseEntity<TournamentViews.PublicTournament> close(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.closeRegistration(id, managerCapability));
    }

    @PostMapping("/{id}/reopen-registration")
    public ResponseEntity<TournamentViews.PublicTournament> reopen(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.reopenRegistration(id, managerCapability));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<TournamentViews.PublicTournament> cancel(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability, @Valid @RequestBody ReasonRequest request) {
        return noStore(HttpStatus.OK, service.cancel(id, managerCapability, request.reason()));
    }

    @PostMapping("/{id}/rounds/1/start")
    public ResponseEntity<TournamentViews.RoundStarted> startRoundOne(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability,
            @Valid @RequestBody StartRoundRequest request) {
        return noStore(HttpStatus.CREATED, service.startRoundOne(id, request.targetQualifiers(),
                request.deadlineAt(), managerCapability));
    }

    @PostMapping("/{id}/rounds/1/close")
    public ResponseEntity<com.onbrid.yutmaru.tournament.TournamentRound> closeRoundOne(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.closeRoundOne(id, managerCapability));
    }

    @PostMapping("/{id}/rounds/1/finalize")
    public ResponseEntity<TournamentViews.TournamentFinalized> finalizeRoundOne(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        TournamentViews.TournamentFinalized result = service.finalizeRoundOne(id, managerCapability);
        return noStore(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED, result);
    }

    @PostMapping("/{id}/rounds/2/bracket")
    public ResponseEntity<BracketRoundResponse> createRoundTwoBracket(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        TournamentViews.BracketRoundCreated created = service.createRoundTwoBracket(id, managerCapability);
        Map<String, TournamentViews.PublicRegistration> registrations = service
                .organizerRegistrations(id, managerCapability).stream()
                .collect(java.util.stream.Collectors.toMap(TournamentViews.PublicRegistration::id, r -> r));
        BracketRoundResponse response = BracketRoundResponse.from(created, registrations);
        return noStore(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED, response);
    }

    @PostMapping("/{id}/rounds/{roundNo}/next-bracket")
    public ResponseEntity<BracketRoundResponse> createNextBracketRound(@PathVariable String id,
            @PathVariable @Min(2) int roundNo,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        TournamentViews.BracketRoundCreated created = service.createNextBracketRound(id, roundNo, managerCapability);
        Map<String, TournamentViews.PublicRegistration> registrations = service
                .organizerRegistrations(id, managerCapability).stream()
                .collect(java.util.stream.Collectors.toMap(TournamentViews.PublicRegistration::id, r -> r));
        BracketRoundResponse response = BracketRoundResponse.from(created, registrations);
        return noStore(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED, response);
    }

    @PostMapping("/{id}/rounds/{roundNo}/semifinal-follow-ups")
    public ResponseEntity<SemifinalFollowUpsResponse> createSemifinalFollowUps(@PathVariable String id,
            @PathVariable @Min(2) int roundNo,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        TournamentService.SemifinalFollowUps created = service.createSemifinalFollowUps(
                id, roundNo, managerCapability);
        Map<String, TournamentViews.PublicRegistration> registrations = service
                .organizerRegistrations(id, managerCapability).stream()
                .collect(java.util.stream.Collectors.toMap(TournamentViews.PublicRegistration::id, r -> r));
        SemifinalFollowUpsResponse response = new SemifinalFollowUpsResponse(
                BracketRoundResponse.from(created.finalRound(), registrations),
                BracketRoundResponse.from(created.thirdPlaceRound(), registrations), created.replayed());
        return noStore(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED, response);
    }

    @PostMapping("/{id}/rounds/{roundNo}/matches/{matchId}/game")
    public ResponseEntity<TournamentViews.BracketGameStarted> createOrRecoverBracketGame(
            @PathVariable String id, @PathVariable @Min(2) int roundNo, @PathVariable String matchId,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        TournamentViews.BracketGameStarted result = service.createOrRecoverBracketGame(
                id, roundNo, matchId, managerCapability);
        return noStore(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED, result);
    }

    @GetMapping("/{id}/rounds/1/waiting-pool")
    public ResponseEntity<TournamentViews.WaitingPool> waitingPool(@PathVariable String id,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.waitingPool(id, participantCapability));
    }

    @PostMapping("/{id}/rounds/1/challenges")
    public ResponseEntity<TournamentViews.ChallengeView> createChallenge(@PathVariable String id,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability,
            @Valid @RequestBody ChallengeRequest request) {
        return noStore(HttpStatus.CREATED, service.createChallenge(id, participantCapability,
                request.opponentRegistrationId()));
    }

    @PostMapping("/{id}/rounds/1/challenges/{challengeId}/accept")
    public ResponseEntity<TournamentViews.ChallengeView> acceptChallenge(@PathVariable String id,
            @PathVariable String challengeId, @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.acceptChallenge(id, challengeId, participantCapability));
    }

    @PostMapping("/{id}/rounds/1/challenges/{challengeId}/join")
    public ResponseEntity<com.onbrid.yutmaru.api.GameModels.GameState> joinChallengeGame(@PathVariable String id,
            @PathVariable String challengeId, @RequestHeader(PARTICIPANT_HEADER) String participantCapability,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId) {
        return noStore(HttpStatus.OK, service.joinChallengeGame(id, challengeId, participantCapability, deviceId));
    }

    @PostMapping("/{id}/rounds/1/challenges/{challengeId}/decline")
    public ResponseEntity<TournamentViews.ChallengeView> declineChallenge(@PathVariable String id,
            @PathVariable String challengeId, @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.declineChallenge(id, challengeId, participantCapability));
    }

    @PostMapping("/{id}/rounds/1/challenges/{challengeId}/cancel")
    public ResponseEntity<TournamentViews.ChallengeView> cancelChallenge(@PathVariable String id,
            @PathVariable String challengeId, @RequestHeader(PARTICIPANT_HEADER) String participantCapability) {
        return noStore(HttpStatus.OK, service.cancelChallenge(id, challengeId, participantCapability));
    }

    @PostMapping("/{id}/rounds/1/challenges/{challengeId}/result")
    public ResponseEntity<TournamentViews.ChallengeResult> consumeChallengeResult(@PathVariable String id,
            @PathVariable String challengeId,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability,
            HttpServletRequest request) {
        if (hasRequestBody(request))
            throw new TournamentException(TournamentException.Code.INVALID_REQUEST);
        return noStore(HttpStatus.OK, TournamentViews.ChallengeResult.from(
                service.consumeChallengeResult(id, challengeId, participantCapability)));
    }

    @PostMapping("/{id}/rounds/{roundNo}/matches/{matchId}/join")
    public ResponseEntity<com.onbrid.yutmaru.api.GameModels.GameState> joinBracketMatch(@PathVariable String id,
            @PathVariable @Min(2) int roundNo, @PathVariable String matchId,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId) {
        return noStore(HttpStatus.OK, service.joinBracketMatch(id, roundNo, matchId,
                participantCapability, deviceId));
    }

    @PostMapping("/{id}/rounds/{roundNo}/matches/{matchId}/result")
    public ResponseEntity<BracketMatchResultResponse> consumeBracketMatchResult(@PathVariable String id,
            @PathVariable @Min(2) int roundNo, @PathVariable String matchId,
            @RequestHeader(PARTICIPANT_HEADER) String participantCapability, HttpServletRequest request) {
        if (hasRequestBody(request)) throw new TournamentException(TournamentException.Code.INVALID_REQUEST);
        var result = service.consumeBracketMatchResult(id, roundNo, matchId, participantCapability);
        return noStore(HttpStatus.OK, new BracketMatchResultResponse(result.id(), result.publicGameId(),
                result.tournamentId(), result.roundNo(), result.winnerRegistrationId(), result.loserRegistrationId(),
                result.resultGameVersion(), result.resultGameEndedAt(), result.resultConsumedAt()));
    }

    @GetMapping("/{id}/rounds/1/standings")
    public ResponseEntity<TournamentViews.Standings> roundOneStandings(@PathVariable String id,
            @RequestHeader(MANAGER_HEADER) String managerCapability) {
        return noStore(HttpStatus.OK, service.roundOneStandings(id, managerCapability));
    }

    @ExceptionHandler(TournamentException.class)
    public ResponseEntity<Map<String, String>> tournamentError(TournamentException exception) {
        String code = exception.code().name();
        HttpStatus status = switch (exception.code()) {
            case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case TOURNAMENT_CANCELLED -> HttpStatus.GONE;
            case TOURNAMENT_FULL -> HttpStatus.CONFLICT;
            case REGISTRATION_CLOSED -> HttpStatus.CONFLICT;
            case IDEMPOTENCY_KEY_REUSED -> HttpStatus.CONFLICT;
            case INVALID_TRANSITION -> HttpStatus.CONFLICT;
            case CHALLENGE_EXPIRED -> HttpStatus.CONFLICT;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("error", code));
    }

    @ExceptionHandler(LobbyJoinConflictException.class)
    public ResponseEntity<Map<String, String>> tournamentJoinConflict(LobbyJoinConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
                .body(Map.of("error", "GAME_SEAT_CONFLICT"));
    }

    @ExceptionHandler(DeviceAuthorizationException.class)
    public ResponseEntity<Map<String, String>> tournamentDeviceForbidden(DeviceAuthorizationException exception) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
                .body(Map.of("error", "FORBIDDEN"));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            MissingRequestHeaderException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> invalidRequest(Exception ignored) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(Map.of("error", "INVALID_REQUEST"));
    }

    private static void requireMatchingCapability(String idempotencyKey, String participantCapability) {
        if (idempotencyKey == null || !idempotencyKey.equals(participantCapability))
            throw new TournamentException(TournamentException.Code.INVALID_REQUEST);
    }

    private static void requireDifferentCapabilities(String previousCapability, String newCapability) {
        if (newCapability == null || newCapability.equals(previousCapability))
            throw new TournamentException(TournamentException.Code.INVALID_REQUEST);
    }

    private static <T> ResponseEntity<T> noStore(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private static boolean hasRequestBody(HttpServletRequest request) {
        if (request.getContentLengthLong() > 0) return true;
        try {
            return request.getInputStream().read() != -1;
        } catch (IOException error) {
            throw new IllegalArgumentException("Could not read request body", error);
        }
    }

    public record CreatedTournament(String id, String title, int capacity,
                                    com.onbrid.yutmaru.tournament.TournamentStatus status,
                                    ApprovalMode approvalMode, String managerCapability) { }

    /** Public result response without the database-internal numeric game ID. */
    public record BracketMatchResultResponse(String matchId, String publicGameId, String tournamentId, int roundNo,
            String winnerRegistrationId, String loserRegistrationId, long gameVersion,
            java.time.Instant gameEndedAt, java.time.Instant consumedAt) { }

    public record CreateTournamentRequest(@NotBlank @Size(max = 80) String title,
                                          @Min(2) @Max(128) int capacity,
                                          @NotNull ApprovalMode approvalMode,
                                          @NotNull @Valid TournamentRulesRequest rules) { }

    public record TournamentRulesRequest(@Min(2) @Max(4) int piecesPerTeam,
                                         boolean backDoEnabled,
                                         @NotNull BoardEngine.NoPiecesPolicy noPiecesPolicy,
                                         @NotNull BoardEngine.StartBackDoPolicy startBackDoPolicy,
                                         boolean determineTeamOrder) {
        TournamentRules toRules() {
            try {
                return new TournamentRules(piecesPerTeam, backDoEnabled, noPiecesPolicy,
                        startBackDoPolicy, determineTeamOrder);
            } catch (IllegalArgumentException invalid) {
                throw new TournamentException(TournamentException.Code.INVALID_REQUEST);
            }
        }
    }

    public record ApplyRequest(@NotBlank @Size(max = 80) String displayName) { }
    public record ReapplyRequest(@NotBlank @Size(max = 80) String displayName) { }
    public record ReasonRequest(@NotBlank @Size(max = 200) String reason) { }
    public record StartRoundRequest(@Min(1) int targetQualifiers, @NotNull java.time.Instant deadlineAt) { }
    public record ChallengeRequest(@NotBlank String opponentRegistrationId) { }

    public record BracketRoundResponse(int roundNo, com.onbrid.yutmaru.tournament.TournamentRound.Type type,
                                       com.onbrid.yutmaru.tournament.TournamentRound.Status status,
                                       int targetQualifiers, java.time.Instant deadlineAt,
                                       java.time.Instant startedAt, java.time.Instant endedAt, long version,
                                       List<BracketParticipantResponse> participants,
                                       List<BracketMatchResponse> matches, boolean replayed) {
        static BracketRoundResponse from(TournamentViews.BracketRoundCreated created,
                                         Map<String, TournamentViews.PublicRegistration> registrations) {
            var round = created.round();
            List<BracketParticipantResponse> participants = created.participants().stream().map(p -> {
                TournamentViews.PublicRegistration registration = registrations.get(p.registrationId());
                if (registration == null) throw new TournamentException(TournamentException.Code.INVALID_TRANSITION);
                return new BracketParticipantResponse(p.registrationId(), registration.participantNumber(),
                        registration.displayName(), p.status());
            }).toList();
            List<BracketMatchResponse> matches = created.matches().stream()
                    .map(m -> new BracketMatchResponse(m.id(), m.matchOrder(),
                            m.participantARegistrationId(), m.participantBRegistrationId(), m.status(),
                            m.winnerRegistrationId(), m.loserRegistrationId(), m.publicGameId()))
                    .toList();
            return new BracketRoundResponse(round.roundNo(), round.type(), round.status(), round.targetQualifiers(),
                    round.deadlineAt(), round.startedAt(), round.endedAt(), round.version(),
                    participants, matches, created.replayed());
        }
    }

    public record SemifinalFollowUpsResponse(BracketRoundResponse finalRound,
                                             BracketRoundResponse thirdPlaceRound, boolean replayed) { }

    public record BracketParticipantResponse(String registrationId, int participantNumber, String displayName,
                                             com.onbrid.yutmaru.tournament.TournamentRoundParticipant.Status state) { }
    public record BracketMatchResponse(String matchId, int matchOrder, String participantARegistrationId,
                                       String participantBRegistrationId,
                                       com.onbrid.yutmaru.tournament.TournamentBracketMatch.Status status,
                                       String winnerRegistrationId, String loserRegistrationId,
                                       String publicGameId) { }
}
