package com.onbrid.yutmaru.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.tournament.ApprovalMode;
import com.onbrid.yutmaru.tournament.TournamentService;
import com.onbrid.yutmaru.tournament.TournamentRepository;
import com.onbrid.yutmaru.tournament.TournamentRound;
import com.onbrid.yutmaru.tournament.TournamentRoundParticipant;
import com.onbrid.yutmaru.tournament.TournamentBracketMatch;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockCookie;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(classes = YutmaruApplication.class)
@AutoConfigureMockMvc
class TournamentControllerTest {
    private static final String MANAGER = "X-Tournament-Manager-Capability";
    private static final String PARTICIPANT = "X-Tournament-Participant-Capability";
    private static final String IDEMPOTENCY = "Idempotency-Key";
    private static final String RULES = "\"rules\":{\"piecesPerTeam\":4,\"backDoEnabled\":true,"
            + "\"noPiecesPolicy\":\"PLACE_FIRST\",\"startBackDoPolicy\":\"FIRST_SQUARE\","
            + "\"determineTeamOrder\":false}";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private TournamentService tournamentService;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private GameRepository games;

    @Test
    void tournamentMutationsRequireCsrfCookieAndHeader() throws Exception {
        MvcResult csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isNoContent()).andReturn();
        var cookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        assertNotNull(cookie);

        mvc.perform(post("/api/tournaments").contentType(MediaType.APPLICATION_JSON)
                .content(createBody("Missing CSRF", 4)))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/tournaments").cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON).content(createBody("Valid CSRF", 4)))
                .andExpect(status().isForbidden());

        String csrfValue = cookie.getValue();
        mvc.perform(post("/api/tournaments").cookie(cookie).header("X-XSRF-TOKEN", csrfValue)
                .contentType(MediaType.APPLICATION_JSON).content(createBody("Valid CSRF", 4)))
                .andExpect(status().isCreated());
    }

    @Test
    void createApplyApproveMeWithdrawAndReapplyKeepCapabilitiesPrivate() throws Exception {
        JsonNode created = create("Registration lifecycle", 2, "ORGANIZER");
        String id = created.get("id").asText();
        String manager = created.get("managerCapability").asText();
        assertTrue(created.hasNonNull("managerCapability"));

        String firstKey = key();
        JsonNode first = apply(id, "Min-su", firstKey, firstKey, 201);
        String firstRegistration = first.get("registrationId").asText();
        assertEquals(firstKey, first.get("participantToken").asText());

        MvcResult publicResult = mvc.perform(get("/api/tournaments/{id}/public", id))
                .andExpect(status().isOk()).andReturn();
        String publicBody = publicResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(publicResult.getResponse().getHeader("Cache-Control").contains("no-store"));
        assertFalse(publicBody.contains(manager));
        assertFalse(publicBody.contains(firstKey));
        JsonNode publicTournament = json.readTree(publicBody);
        assertEquals(json.readTree("{\"piecesPerTeam\":4,\"backDoEnabled\":true,\"noPiecesPolicy\":\"PLACE_FIRST\",\"startBackDoPolicy\":\"FIRST_SQUARE\",\"determineTeamOrder\":false}"),
                publicTournament.get("rules"));
        assertFalse(publicTournament.has("managerCapability"));
        assertFalse(publicTournament.has("participantToken"));
        assertFalse(publicTournament.has("organizerTokenHash"));
        assertFalse(publicTournament.has("participantTokenHash"));

        MvcResult list = authorized(get("/api/tournaments/{id}/registrations", id), manager)
                .andExpect(status().isOk()).andReturn();
        assertFalse(list.getResponse().getContentAsString().contains(firstKey));
        assertFalse(list.getResponse().getContentAsString().contains(manager));
        assertTrue(list.getResponse().getHeader("Cache-Control").contains("no-store"));

        MvcResult approved = authorized(post("/api/tournaments/{id}/registrations/{registrationId}/approve",
                id, firstRegistration), manager).andExpect(status().isOk()).andReturn();
        assertTrue(approved.getResponse().getHeader("Cache-Control").contains("no-store"));
        MvcResult me = participant(get("/api/tournaments/{id}/registrations/me", id), firstKey)
                .andExpect(status().isOk()).andReturn();
        assertTrue(me.getResponse().getContentAsString().contains("CONFIRMED"));
        assertNoStore(me);

        MvcResult withdrawn = participant(post("/api/tournaments/{id}/registrations/withdraw", id), firstKey)
                .andExpect(status().isOk()).andReturn();
        assertTrue(withdrawn.getResponse().getContentAsString().contains("WITHDRAWN"));
        assertNoStore(withdrawn);

        String replacementKey = key();
        assertFalse(firstKey.equals(replacementKey));
        JsonNode replacement = reapply(id, firstKey, replacementKey, "Min-su", 201);
        assertEquals(replacementKey, replacement.get("participantToken").asText());
        MvcResult supersededMe = participant(get("/api/tournaments/{id}/registrations/me", id), firstKey)
                .andExpect(status().isOk()).andReturn();
        assertTrue(supersededMe.getResponse().getContentAsString().contains("SUPERSEDED"));
        assertNoStore(supersededMe);

        MvcResult badCapability = csrfPost(post("/api/tournaments/{id}/registrations", id)
                .header(IDEMPOTENCY, replacementKey).header(PARTICIPANT, key())
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"Mismatch\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertTrue(badCapability.getResponse().getContentAsString().contains("INVALID_REQUEST"));
        assertNoStore(badCapability);
    }

    @Test
    void capacityAndManualCloseReopenAndCancelHaveStableErrorCodes() throws Exception {
        JsonNode full = create("Capacity", 2, "IMMEDIATE");
        String fullId = full.get("id").asText();
        for (String name : new String[] {"One", "Two"}) {
            String participantKey = key();
            apply(fullId, name, participantKey, participantKey, 201);
        }
        String thirdKey = key();
        MvcResult fullError = applyRaw(fullId, "Three", thirdKey, thirdKey);
        assertEquals(409, fullError.getResponse().getStatus());
        assertTrue(fullError.getResponse().getContentAsString().contains("TOURNAMENT_FULL"));
        assertNoStore(fullError);

        JsonNode managed = create("Manual close", 3, "ORGANIZER");
        String id = managed.get("id").asText();
        String manager = managed.get("managerCapability").asText();
        MvcResult closed = authorized(post("/api/tournaments/{id}/close-registration", id), manager)
                .andExpect(status().isOk()).andReturn();
        assertTrue(closed.getResponse().getHeader("Cache-Control").contains("no-store"));
        JsonNode publicClosed = json.readTree(mvc.perform(get("/api/tournaments/{id}/public", id))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertTrue(publicClosed.get("manuallyClosed").asBoolean());
        String blockedKey = key();
        MvcResult closedError = applyRaw(id, "Blocked", blockedKey, blockedKey);
        assertEquals(409, closedError.getResponse().getStatus());
        assertTrue(closedError.getResponse().getContentAsString().contains("REGISTRATION_CLOSED"));

        authorized(post("/api/tournaments/{id}/reopen-registration", id), manager)
                .andExpect(status().isOk());
        String acceptedKey = key();
        apply(id, "Accepted", acceptedKey, acceptedKey, 201);
        MvcResult canceled = authorized(post("/api/tournaments/{id}/cancel", id)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Organizer canceled\"}"), manager)
                .andExpect(status().isOk()).andReturn();
        assertTrue(canceled.getResponse().getHeader("Cache-Control").contains("no-store"));
        String canceledKey = key();
        MvcResult canceledError = applyRaw(id, "After cancel", canceledKey, canceledKey);
        assertEquals(410, canceledError.getResponse().getStatus());
        assertTrue(canceledError.getResponse().getContentAsString().contains("TOURNAMENT_CANCELLED"));
        assertNoStore(canceledError);
    }

    @Test
    void malformedJsonMissingHeadersAndUnauthorizedManagerUseContractErrors() throws Exception {
        MvcResult malformedCreate = csrfPost(post("/api/tournaments").contentType(MediaType.APPLICATION_JSON)
                .content("{" )).andExpect(status().isBadRequest()).andReturn();
        assertTrue(malformedCreate.getResponse().getContentAsString().contains("INVALID_REQUEST"));
        assertNoStore(malformedCreate);

        JsonNode created = create("Invalid requests", 3, "ORGANIZER");
        String id = created.get("id").asText();
        MvcResult unauthorized = csrfPost(get("/api/tournaments/{id}/registrations", id)
                .header(MANAGER, "wrong-capability")).andExpect(status().isForbidden()).andReturn();
        assertTrue(unauthorized.getResponse().getContentAsString().contains("FORBIDDEN"));
        assertNoStore(unauthorized);

        MvcResult missingHeader = csrfPost(post("/api/tournaments/{id}/registrations", id)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"Name\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertTrue(missingHeader.getResponse().getContentAsString().contains("INVALID_REQUEST"));
        assertNoStore(missingHeader);

        String cap = created.get("managerCapability").asText();
        MvcResult malformedBody = authorized(post("/api/tournaments/{id}/cancel", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"\"}"), cap).andExpect(status().isBadRequest()).andReturn();
        assertTrue(malformedBody.getResponse().getContentAsString().contains("INVALID_REQUEST"));
    }

    @Test
    void roundOneLifecycleRequiresCapabilitiesCsrfAndReturnsNoStoreDtos() throws Exception {
        JsonNode created = create("Round one API", 4, "IMMEDIATE");
        String id = created.get("id").asText();
        String manager = created.get("managerCapability").asText();
        String firstCapability = key();
        String secondCapability = key();
        JsonNode first = apply(id, "First", firstCapability, firstCapability, 201);
        JsonNode second = apply(id, "Second", secondCapability, secondCapability, 201);
        String thirdCapability = key();
        apply(id, "Third", thirdCapability, thirdCapability, 201);

        MvcResult missingManager = csrfPost(post("/api/tournaments/{id}/rounds/1/start", id)
                .contentType(MediaType.APPLICATION_JSON).content("{\"targetQualifiers\":1,\"deadlineAt\":\"2026-12-05T00:00:00Z\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingManager);
        MvcResult close = authorized(post("/api/tournaments/{id}/close-registration", id), manager)
                .andExpect(status().isOk()).andReturn();
        assertNoStore(close);
        String futureDeadline = java.time.Instant.now().plusSeconds(3600).toString();
        MvcResult started = authorized(post("/api/tournaments/{id}/rounds/1/start", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetQualifiers\":1,\"deadlineAt\":\"" + futureDeadline + "\"}"), manager)
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(started);
        assertTrue(started.getResponse().getContentAsString().contains("RANDOM_LEAGUE"));

        MvcResult pool = participant(get("/api/tournaments/{id}/rounds/1/waiting-pool", id), firstCapability)
                .andExpect(status().isOk()).andReturn();
        assertNoStore(pool);
        String poolBody = pool.getResponse().getContentAsString();
        assertTrue(poolBody.contains(first.get("registrationId").asText()));
        assertTrue(poolBody.contains(second.get("registrationId").asText()));
        assertFalse(poolBody.contains(firstCapability));

        MvcResult self = csrfPost(post("/api/tournaments/{id}/rounds/1/challenges", id)
                .header(PARTICIPANT, firstCapability).contentType(MediaType.APPLICATION_JSON)
                .content("{\"opponentRegistrationId\":\"" + first.get("registrationId").asText() + "\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(self);

        MvcResult challenge = participant(post("/api/tournaments/{id}/rounds/1/challenges", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"opponentRegistrationId\":\"" + second.get("registrationId").asText() + "\"}"), firstCapability)
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(challenge);
        JsonNode challengeJson = json.readTree(challenge.getResponse().getContentAsString());
        String challengeId = challengeJson.get("challengeId").asText();
        assertFalse(challenge.getResponse().getContentAsString().contains(secondCapability));

        MvcResult recipientPool = participant(get("/api/tournaments/{id}/rounds/1/waiting-pool", id), secondCapability)
                .andExpect(status().isOk()).andReturn();
        assertNoStore(recipientPool);
        JsonNode incoming = json.readTree(recipientPool.getResponse().getContentAsString())
                .get("incomingChallenges").get(0);
        assertEquals(challengeId, incoming.get("challengeId").asText());
        assertEquals(first.get("registrationId").asText(), incoming.get("otherParticipantRegistrationId").asText());
        assertEquals("First", incoming.get("otherParticipantName").asText());
        assertFalse(recipientPool.getResponse().getContentAsString().contains(secondCapability));

        MvcResult forbidden = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/accept", id, challengeId), firstCapability)
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(forbidden);
        MvcResult accepted = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/accept", id, challengeId), secondCapability)
                .andExpect(status().isOk()).andReturn();
        assertNoStore(accepted);
        assertTrue(accepted.getResponse().getContentAsString().contains("\"status\":\"ACTIVE\""));
        String publicGameId = json.readTree(accepted.getResponse().getContentAsString()).get("publicGameId").asText();
        String firstDevice = java.util.UUID.randomUUID().toString();
        String secondDevice = java.util.UUID.randomUUID().toString();

        MvcResult firstSeat = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", firstDevice), firstCapability).andExpect(status().isOk()).andReturn();
        assertNoStore(firstSeat);
        JsonNode firstGame = json.readTree(firstSeat.getResponse().getContentAsString());
        assertEquals("First", firstGame.get("teams").get(0).get("participants").get(0).asText());
        assertEquals("T1", firstGame.get("deviceRoster").get(0).get("teamId").asText());
        participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", firstDevice), firstCapability).andExpect(status().isOk());
        participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString()), firstCapability)
                .andExpect(status().isConflict());
        participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString()), thirdCapability)
                .andExpect(status().isForbidden());
        participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString()), key())
                .andExpect(status().isForbidden());
        MvcResult secondSeat = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/join", id, challengeId)
                .header("X-Yutmaru-Device-Id", secondDevice), secondCapability).andExpect(status().isOk()).andReturn();
        JsonNode secondGame = json.readTree(secondSeat.getResponse().getContentAsString());
        assertEquals("Second", secondGame.get("teams").get(1).get("participants").get(0).asText());
        assertEquals("T2", secondGame.get("deviceRoster").get(1).get("teamId").asText());

        MvcResult ordinaryJoin = csrfPost(post("/api/games/{id}/join", publicGameId)
                .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Attacker\",\"teamId\":\"T1\"}"))
                .andExpect(status().isConflict()).andReturn();
        assertNoStore(ordinaryJoin);

        MvcResult outgoingAccepted = participant(get("/api/tournaments/{id}/rounds/1/waiting-pool", id), firstCapability)
                .andExpect(status().isOk()).andReturn();
        JsonNode activeChallenge = json.readTree(outgoingAccepted.getResponse().getContentAsString())
                .get("activeChallenges").get(0);
        assertEquals(challengeId, activeChallenge.get("challengeId").asText());
        assertEquals("ACTIVE", activeChallenge.get("status").asText());
        assertTrue(json.readTree(outgoingAccepted.getResponse().getContentAsString())
                .get("outgoingChallenges").isEmpty());

        MvcResult standings = authorized(get("/api/tournaments/{id}/rounds/1/standings", id), manager)
                .andExpect(status().isOk()).andReturn();
        assertNoStore(standings);
        assertTrue(standings.getResponse().getContentAsString().contains("activeChallengeCount\":1"));
        assertFalse(standings.getResponse().getContentAsString().contains(manager));
    }

    @Test
    void roundOneResultEndpointIsBodylessAuthorizedIdempotentAndHidesDatabaseGameId() throws Exception {
        var created = tournamentService.create("Result endpoint", 3, ApprovalMode.IMMEDIATE);
        String firstCapability = key(), secondCapability = key(), thirdCapability = key();
        String firstId = tournamentService.apply(created.id(), "First", firstCapability).registrationId();
        String secondId = tournamentService.apply(created.id(), "Second", secondCapability).registrationId();
        tournamentService.apply(created.id(), "Third", thirdCapability);
        tournamentService.startRoundOne(created.id(), 2,
                java.time.Instant.now().plusSeconds(3600), created.organizerToken());
        var challenge = tournamentService.createChallenge(created.id(), firstCapability, secondId);
        var active = tournamentService.acceptChallenge(created.id(), challenge.challengeId(), secondCapability);

        var game = games.findById(active.publicGameId());
        game.status = "FINISHED";
        game.teams.get(0).rank = 1;
        game.teams.get(1).rank = 2;
        games.save(game);

        var endpoint = post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId());
        MvcResult noCsrf = mvc.perform(endpoint.header(PARTICIPANT, firstCapability))
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(noCsrf);

        MvcResult thirdParty = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId()), thirdCapability).andExpect(status().isForbidden()).andReturn();
        assertNoStore(thirdParty);

        MvcResult missingCapability = csrfPost(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId())).andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingCapability);

        MvcResult winnerPayload = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"winnerRegistrationId\":\"" + secondId + "\"}"), firstCapability)
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(winnerPayload);
        MvcResult malformedPayload = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId()).contentType(MediaType.APPLICATION_JSON).content("{"), firstCapability)
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(malformedPayload);

        MvcResult firstResult = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId()), firstCapability).andExpect(status().isOk()).andReturn();
        assertNoStore(firstResult);
        JsonNode resultJson = json.readTree(firstResult.getResponse().getContentAsString());
        assertEquals(firstId, resultJson.get("winnerRegistrationId").asText());
        assertEquals(active.publicGameId(), resultJson.get("publicGameId").asText());
        assertFalse(resultJson.has("gameId"));

        MvcResult replay = participant(post("/api/tournaments/{id}/rounds/1/challenges/{challengeId}/result",
                created.id(), challenge.challengeId()), secondCapability).andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertEquals(firstResult.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
    }

    @Test
    void roundOneManagerCloseRequiresCapabilityCsrfAndExpiredDeadline() throws Exception {
        var created = tournamentService.create("Round close endpoint", 3, ApprovalMode.IMMEDIATE);
        String firstCapability = key(), secondCapability = key();
        tournamentService.apply(created.id(), "First", firstCapability);
        tournamentService.apply(created.id(), "Second", secondCapability);
        tournamentService.closeRegistration(created.id(), created.organizerToken());
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(3600);
        tournamentService.startRoundOne(created.id(), 1, deadline, created.organizerToken());

        var closeRequest = post("/api/tournaments/{id}/rounds/1/close", created.id());
        MvcResult beforeDeadline = authorized(post("/api/tournaments/{id}/rounds/1/close", created.id()),
                created.organizerToken()).andExpect(status().isConflict()).andReturn();
        assertNoStore(beforeDeadline);
        MvcResult noCsrf = mvc.perform(closeRequest.header(MANAGER, created.organizerToken()))
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(noCsrf);
        MvcResult nonManager = authorized(post("/api/tournaments/{id}/rounds/1/close", created.id()), "wrong-manager")
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(nonManager);
        tournamentRepository.transact(created.id(), tx -> {
            TournamentRound round = tx.round(1).orElseThrow();
            java.time.Instant startedAt = java.time.Instant.now().minusSeconds(10);
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(), round.status(),
                    round.targetQualifiers(), java.time.Instant.now().minusSeconds(1), startedAt,
                    round.endedAt(), round.version() + 1));
            return null;
        });
        MvcResult closed = authorized(post("/api/tournaments/{id}/rounds/1/close", created.id()),
                created.organizerToken()).andExpect(status().isOk()).andReturn();
        assertNoStore(closed);
        assertTrue(closed.getResponse().getContentAsString().contains("\"status\":\"CLOSED\""));
        MvcResult replay = authorized(post("/api/tournaments/{id}/rounds/1/close", created.id()),
                created.organizerToken()).andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertEquals(closed.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
    }

    @Test
    void roundTwoBracketEndpointRequiresManagerAndReturnsSafeCreatedAndReplayResponses() throws Exception {
        var created = tournamentService.create("Round two endpoint", 2, ApprovalMode.IMMEDIATE);
        String firstToken = key(), secondToken = key();
        var first = tournamentService.apply(created.id(), "Alpha", firstToken);
        var second = tournamentService.apply(created.id(), "Beta", secondToken);
        tournamentService.startRoundOne(created.id(), 1, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());

        String route = "/api/tournaments/{id}/rounds/2/bracket";
        MvcResult missingCapability = csrfPost(post(route, created.id()))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingCapability);
        MvcResult unauthorized = authorized(post(route, created.id()), "wrong-manager")
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(unauthorized);
        MvcResult openRound = authorized(post(route, created.id()), created.organizerToken())
                .andExpect(status().isConflict()).andReturn();
        assertNoStore(openRound);

        java.time.Instant startedAt = java.time.Instant.now().minusSeconds(30);
        java.time.Instant endedAt = java.time.Instant.now().minusSeconds(1);
        tournamentRepository.transact(created.id(), tx -> {
            for (var participant : tx.roundParticipants(1)) {
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), 3, TournamentRoundParticipant.Status.QUALIFIED,
                        participant.createdAt(), participant.version() + 1));
            }
            TournamentRound round = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), startedAt, endedAt, round.version() + 1));
            return null;
        });

        MvcResult firstResponse = authorized(post(route, created.id()), created.organizerToken())
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(firstResponse);
        String body = firstResponse.getResponse().getContentAsString();
        JsonNode bracket = json.readTree(body);
        assertEquals(2, bracket.get("roundNo").asInt());
        assertEquals("FINAL", bracket.get("type").asText());
        assertFalse(bracket.get("replayed").asBoolean());
        assertEquals(2, bracket.get("participants").size());
        assertEquals(1, bracket.get("matches").size());
        assertEquals(first.registrationId(), bracket.get("participants").get(0).get("registrationId").asText());
        assertEquals("Alpha", bracket.get("participants").get(0).get("displayName").asText());
        assertEquals(second.registrationId(), bracket.get("participants").get(1).get("registrationId").asText());
        assertEquals("Beta", bracket.get("participants").get(1).get("displayName").asText());
        assertEquals("SCHEDULED", bracket.get("matches").get(0).get("status").asText());
        assertFalse(body.contains("gameId"));
        assertFalse(body.contains(created.organizerToken()));
        assertFalse(body.contains(firstToken));
        assertFalse(body.contains(secondToken));

        MvcResult replay = authorized(post(route, created.id()), created.organizerToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        JsonNode replayJson = json.readTree(replay.getResponse().getContentAsString());
        assertTrue(replayJson.get("replayed").asBoolean());
        assertEquals(bracket.get("roundNo"), replayJson.get("roundNo"));
        assertEquals(bracket.get("participants"), replayJson.get("participants"));
        assertEquals(bracket.get("matches"), replayJson.get("matches"));
        assertFalse(replay.getResponse().getContentAsString().contains("gameId"));
    }

    @Test
    void participantAndManagerBracketSnapshotEndpointsAreAuthorizedNoStoreAndShareSavedRounds() throws Exception {
        var created = tournamentService.create("Bracket snapshot", 4, ApprovalMode.IMMEDIATE);
        List<String> capabilities = new java.util.ArrayList<>();
        List<String> registrationIds = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String capability = key();
            capabilities.add(capability);
            registrationIds.add(tournamentService.apply(created.id(), "Snapshot " + i, capability).registrationId());
        }
        JsonNode emptySnapshot = json.readTree(mvc.perform(get("/api/tournaments/{id}/bracket", created.id())
                        .header("X-Tournament-Participant-Capability", capabilities.get(0)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(0, emptySnapshot.get("rounds").size());
        java.time.Instant now = java.time.Instant.now();
        tournamentRepository.transact(created.id(), tx -> {
            for (int roundNo = 2; roundNo <= 4; roundNo++) {
                var type = roundNo == 2 ? TournamentRound.Type.SEMIFINAL
                        : roundNo == 3 ? TournamentRound.Type.FINAL : TournamentRound.Type.THIRD_PLACE;
                tx.saveRound(new TournamentRound(created.id(), roundNo, type,
                        roundNo == 2 ? TournamentRound.Status.ACTIVE : TournamentRound.Status.PLANNED,
                        2, null, now, null, 0));
                for (String registrationId : registrationIds) {
                    tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), roundNo,
                            registrationId, 0, roundNo == 2 ? TournamentRoundParticipant.Status.ACTIVE
                                    : TournamentRoundParticipant.Status.WAITING, now, 0));
                }
            }
            tx.saveBracketMatch(new TournamentBracketMatch("snapshot-semi-a", created.id(), 2, 1,
                    registrationIds.get(0), registrationIds.get(1), TournamentBracketMatch.Status.ACTIVE,
                    null, null, "public-snapshot-game", 900L, null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("snapshot-semi-b", created.id(), 2, 2,
                    registrationIds.get(2), registrationIds.get(3), TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("snapshot-final", created.id(), 3, 1,
                    registrationIds.get(0), registrationIds.get(2), TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("snapshot-third", created.id(), 4, 1,
                    registrationIds.get(1), registrationIds.get(3), TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, now, 0));
            return null;
        });

        String participantRoute = "/api/tournaments/{id}/bracket";
        String managerRoute = "/api/tournaments/{id}/manager/bracket";
        MvcResult participant = mvc.perform(get(participantRoute, created.id())
                        .header("X-Tournament-Participant-Capability", capabilities.get(0)))
                .andExpect(status().isOk()).andReturn();
        assertNoStore(participant);
        MvcResult manager = mvc.perform(get(managerRoute, created.id())
                        .header("X-Tournament-Manager-Capability", created.organizerToken()))
                .andExpect(status().isOk()).andReturn();
        assertNoStore(manager);
        JsonNode snapshot = json.readTree(participant.getResponse().getContentAsString());
        assertEquals(snapshot, json.readTree(manager.getResponse().getContentAsString()));
        assertEquals(3, snapshot.get("rounds").size());
        assertEquals("SEMIFINAL", snapshot.get("rounds").get(0).get("type").asText());
        assertEquals("FINAL", snapshot.get("rounds").get(1).get("type").asText());
        assertEquals("THIRD_PLACE", snapshot.get("rounds").get(2).get("type").asText());
        assertEquals("public-snapshot-game", snapshot.get("rounds").get(0).get("matches").get(0)
                .get("publicGameId").asText());
        String body = participant.getResponse().getContentAsString();
        assertFalse(body.contains("gameId"));
        assertFalse(snapshot.get("rounds").get(0).get("matches").get(0).has("gameId"));
        assertFalse(body.contains(capabilities.get(0)));
        assertFalse(body.contains(created.organizerToken()));

        String withdrawnCapability = capabilities.get(3);
        tournamentService.withdraw(created.id(), withdrawnCapability);
        mvc.perform(get(participantRoute, created.id()).header("X-Tournament-Participant-Capability",
                        withdrawnCapability)).andExpect(status().isForbidden());
        mvc.perform(get(participantRoute, created.id()).header("X-Tournament-Participant-Capability", key()))
                .andExpect(status().isForbidden());
        mvc.perform(get(participantRoute, "missing-tournament").header("X-Tournament-Participant-Capability",
                        capabilities.get(0))).andExpect(status().isNotFound());
        mvc.perform(get(managerRoute, created.id()).header("X-Tournament-Manager-Capability", "wrong-manager"))
                .andExpect(status().isForbidden());
        mvc.perform(get(managerRoute, "missing-tournament").header("X-Tournament-Manager-Capability",
                        created.organizerToken())).andExpect(status().isNotFound());

        var pendingTournament = tournamentService.create("Pending bracket access", 2, ApprovalMode.ORGANIZER);
        String pendingCapability = key();
        tournamentService.apply(pendingTournament.id(), "Pending", pendingCapability);
        mvc.perform(get(participantRoute, pendingTournament.id())
                        .header("X-Tournament-Participant-Capability", pendingCapability))
                .andExpect(status().isForbidden());
    }

    @Test
    void nextBracketEndpointRequiresOrganizerAndReturnsNoStoreRound() throws Exception {
        var created = tournamentService.create("Next round endpoint", 4, ApprovalMode.IMMEDIATE);
        for (int i = 0; i < 4; i++) tournamentService.apply(created.id(), "Player " + i, key());
        tournamentService.startRoundOne(created.id(), 4, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            for (var participant : tx.roundParticipants(1))
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), 3, TournamentRoundParticipant.Status.QUALIFIED,
                        participant.createdAt(), participant.version() + 1));
            var round = tx.round(1).orElseThrow();
            var now = java.time.Instant.now();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(30), now, round.version() + 1));
            return null;
        });
        var initial = tournamentService.createRoundTwoBracket(created.id(), created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            var now = java.time.Instant.now();
            for (var match : initial.matches()) {
                String winner = match.participantARegistrationId();
                String loser = match.participantBRegistrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(match.id(), created.id(), 2, match.matchOrder(),
                        winner, loser, TournamentBracketMatch.Status.COMPLETED, winner, loser,
                        java.util.UUID.randomUUID().toString(), (long) match.matchOrder(), 1L, now, now,
                        match.createdAt(), match.version() + 1));
                for (String participantId : List.of(winner, loser)) {
                    var standing = tx.roundParticipant(2, participantId).orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 2, participantId, 0,
                            participantId.equals(winner) ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            standing.createdAt(), standing.version() + 1));
                }
            }
            return null;
        });

        tournamentRepository.transact(created.id(), tx -> {
            var round = tx.round(2).orElseThrow();
            tx.saveRound(new TournamentRound(created.id(), 2, TournamentRound.Type.KNOCKOUT, round.status(),
                    round.targetQualifiers(), round.deadlineAt(), round.startedAt(), round.endedAt(), round.version() + 1));
            return null;
        });
        String route = "/api/tournaments/{id}/rounds/{roundNo}/next-bracket";
        MvcResult unauthorized = authorized(post(route, created.id(), 2), "wrong-manager")
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(unauthorized);
        MvcResult response = authorized(post(route, created.id(), 2), created.organizerToken())
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(response);
        JsonNode body = json.readTree(response.getResponse().getContentAsString());
        assertEquals(3, body.get("roundNo").asInt());
        assertEquals("FINAL", body.get("type").asText());
        MvcResult replay = authorized(post(route, created.id(), 2), created.organizerToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertTrue(json.readTree(replay.getResponse().getContentAsString()).get("replayed").asBoolean());
    }

    @Test
    void semifinalFollowUpsEndpointRequiresManagerCsrfAndReturnsBothNoStoreRounds() throws Exception {
        var created = tournamentService.create("Semifinal follow-ups", 4, ApprovalMode.IMMEDIATE);
        for (int i = 0; i < 4; i++) tournamentService.apply(created.id(), "Player " + i, key());
        tournamentService.startRoundOne(created.id(), 4, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            for (var participant : tx.roundParticipants(1))
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), 3, TournamentRoundParticipant.Status.QUALIFIED,
                        participant.createdAt(), participant.version() + 1));
            var round = tx.round(1).orElseThrow();
            var now = java.time.Instant.now();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(30), now, round.version() + 1));
            return null;
        });
        var semifinal = tournamentService.createRoundTwoBracket(created.id(), created.organizerToken());
        java.time.Instant now = java.time.Instant.now();
        tournamentRepository.transact(created.id(), tx -> {
            for (var match : semifinal.matches()) {
                String winner = match.participantARegistrationId();
                String loser = match.participantBRegistrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(match.id(), created.id(), 2, match.matchOrder(),
                        winner, loser, TournamentBracketMatch.Status.COMPLETED, winner, loser,
                        java.util.UUID.randomUUID().toString(), (long) match.matchOrder(), 1L, now, now,
                        match.createdAt(), match.version() + 1));
                for (String registrationId : List.of(winner, loser)) {
                    var standing = tx.roundParticipant(2, registrationId).orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 2, registrationId, 0,
                            registrationId.equals(winner) ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            standing.createdAt(), standing.version() + 1));
                }
            }
            return null;
        });
        String route = "/api/tournaments/{id}/rounds/{roundNo}/semifinal-follow-ups";
        MvcResult missingManager = csrfPost(post(route, created.id(), 2))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingManager);
        MvcResult wrongManager = authorized(post(route, created.id(), 2), "wrong-manager")
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(wrongManager);
        MvcResult response = authorized(post(route, created.id(), 2), created.organizerToken())
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(response);
        JsonNode body = json.readTree(response.getResponse().getContentAsString());
        assertEquals("FINAL", body.get("finalRound").get("type").asText());
        assertEquals(3, body.get("finalRound").get("roundNo").asInt());
        assertEquals("THIRD_PLACE", body.get("thirdPlaceRound").get("type").asText());
        assertEquals(4, body.get("thirdPlaceRound").get("roundNo").asInt());
        assertFalse(body.get("replayed").asBoolean());
        MvcResult replay = authorized(post(route, created.id(), 2), created.organizerToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertTrue(json.readTree(replay.getResponse().getContentAsString()).get("replayed").asBoolean());
    }

    @Test
    void bracketGameEndpointRequiresManagerCsrfAndReturnsOnlyPublicGameIdentity() throws Exception {
        var created = tournamentService.create("Bracket game endpoint", 2, ApprovalMode.IMMEDIATE);
        tournamentService.apply(created.id(), "Alpha", key());
        tournamentService.apply(created.id(), "Beta", key());
        tournamentService.startRoundOne(created.id(), 1, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            for (var participant : tx.roundParticipants(1))
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), 3, TournamentRoundParticipant.Status.QUALIFIED,
                        participant.createdAt(), participant.version() + 1));
            TournamentRound round = tx.round(1).orElseThrow();
            java.time.Instant now = java.time.Instant.now();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(10), now, round.version() + 1));
            return null;
        });
        var bracket = tournamentService.createRoundTwoBracket(created.id(), created.organizerToken());
        String matchId = bracket.matches().get(0).id();
        String route = "/api/tournaments/{id}/rounds/2/matches/{matchId}/game";

        MvcResult noCsrf = mvc.perform(post(route, created.id(), matchId)
                        .header(MANAGER, created.organizerToken()))
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(noCsrf);
        MvcResult missingManager = csrfPost(post(route, created.id(), matchId))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingManager);
        MvcResult unauthorized = authorized(post(route, created.id(), matchId), "wrong-manager")
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(unauthorized);

        MvcResult first = authorized(post(route, created.id(), matchId), created.organizerToken())
                .andExpect(status().isCreated()).andReturn();
        assertNoStore(first);
        String body = first.getResponse().getContentAsString();
        JsonNode response = json.readTree(body);
        assertEquals(matchId, response.get("matchId").asText());
        assertEquals("ACTIVE", response.get("status").asText());
        assertFalse(response.get("replayed").asBoolean());
        assertTrue(response.get("publicGameId").asText().matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        assertFalse(body.contains("gameId"));
        assertFalse(body.contains(created.organizerToken()));

        MvcResult replay = authorized(post(route, created.id(), matchId), created.organizerToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertEquals(response.get("publicGameId"), json.readTree(replay.getResponse().getContentAsString())
                .get("publicGameId"));
        assertTrue(json.readTree(replay.getResponse().getContentAsString()).get("replayed").asBoolean());
    }

    @Test
    void bracketJoinBindsCapabilityToMatchSlotAndCommandsToTheActiveSeat() throws Exception {
        var created = tournamentService.create("Bracket seat admission", 3, ApprovalMode.IMMEDIATE);
        var alpha = tournamentService.apply(created.id(), "Alpha", key());
        var beta = tournamentService.apply(created.id(), "Beta", key());
        var outsider = tournamentService.apply(created.id(), "Gamma", key());
        tournamentService.startRoundOne(created.id(), 2, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            var participants = tx.roundParticipants(1);
            for (var participant : participants) {
                boolean advances = participant.registrationId().equals(alpha.registrationId())
                        || participant.registrationId().equals(beta.registrationId());
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), advances ? 3 : 0,
                        advances ? TournamentRoundParticipant.Status.QUALIFIED
                                : TournamentRoundParticipant.Status.ELIMINATED,
                        participant.createdAt(), participant.version() + 1));
            }
            TournamentRound round = tx.round(1).orElseThrow();
            java.time.Instant now = java.time.Instant.now();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(10), now, round.version() + 1));
            return null;
        });
        var bracket = tournamentService.createRoundTwoBracket(created.id(), created.organizerToken());
        String matchId = bracket.matches().get(0).id();
        TournamentBracketMatch match = tournamentRepository.transact(created.id(), tx ->
                tx.bracketMatch(2, matchId).orElseThrow());
        String alphaTeamId = alpha.registrationId().equals(match.participantARegistrationId()) ? "T1" : "T2";
        String betaTeamId = "T1".equals(alphaTeamId) ? "T2" : "T1";
        var started = tournamentService.createOrRecoverBracketGame(created.id(), 2, matchId,
                created.organizerToken());
        String joinRoute = "/api/tournaments/{id}/rounds/2/matches/{matchId}/join";
        String firstDevice = java.util.UUID.randomUUID().toString();
        String secondDevice = java.util.UUID.randomUUID().toString();

        MvcResult wrongMatch = participant(post(joinRoute, created.id(), java.util.UUID.randomUUID())
                        .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString()),
                alpha.participantToken()).andExpect(status().isNotFound()).andReturn();
        assertNoStore(wrongMatch);

        MvcResult first = participant(post(joinRoute, created.id(), matchId)
                        .header("X-Yutmaru-Device-Id", firstDevice), alpha.participantToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(first);
        String firstBody = first.getResponse().getContentAsString();
        JsonNode firstState = json.readTree(firstBody);
        assertEquals(started.publicGameId(), firstState.get("id").asText());
        assertEquals(alphaTeamId, firstState.get("deviceRoster").get(0).get("teamId").asText());
        assertFalse(firstBody.contains(alpha.participantToken()));
        assertFalse(firstBody.contains("persistedGameId"));

        MvcResult retry = participant(post(joinRoute, created.id(), matchId)
                        .header("X-Yutmaru-Device-Id", firstDevice), alpha.participantToken())
                .andExpect(status().isOk()).andReturn();
        assertEquals(firstState.get("version"), json.readTree(retry.getResponse().getContentAsString()).get("version"));
        participant(post(joinRoute, created.id(), matchId)
                        .header("X-Yutmaru-Device-Id", secondDevice), alpha.participantToken())
                .andExpect(status().isConflict());
        participant(post(joinRoute, created.id(), matchId)
                        .header("X-Yutmaru-Device-Id", java.util.UUID.randomUUID().toString()), outsider.participantToken())
                .andExpect(status().isForbidden());

        MvcResult ordinaryJoin = csrfPost(post("/api/games/{id}/join", started.publicGameId())
                        .header("X-Yutmaru-Device-Id", secondDevice)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Beta\",\"teamId\":\"T2\"}"))
                .andExpect(status().isConflict()).andReturn();
        assertNoStore(ordinaryJoin);

        MvcResult second = participant(post(joinRoute, created.id(), matchId)
                        .header("X-Yutmaru-Device-Id", secondDevice), beta.participantToken())
                .andExpect(status().isOk()).andReturn();
        JsonNode secondState = json.readTree(second.getResponse().getContentAsString());
        assertEquals(betaTeamId, secondState.get("deviceRoster").get(1).get("teamId").asText());
        String activeTeamId = secondState.get("teams").get(secondState.get("activeTeam").asInt())
                .get("id").asText();
        String activeDeviceId = alphaTeamId.equals(activeTeamId) ? firstDevice : secondDevice;
        String waitingDeviceId = alphaTeamId.equals(activeTeamId) ? secondDevice : firstDevice;
        csrfPost(post("/api/games/{id}/throws", started.publicGameId())
                        .header("X-Yutmaru-Device-Id", waitingDeviceId))
                .andExpect(status().isForbidden());
        csrfPost(post("/api/games/{id}/throws", started.publicGameId())
                        .header("X-Yutmaru-Device-Id", activeDeviceId))
                .andExpect(status().isOk());
    }

    @Test
    void bracketResultEndpointRequiresParticipantCsrfAndRejectsRequestBody() throws Exception {
        var created = tournamentService.create("Bracket result endpoint", 3, ApprovalMode.IMMEDIATE);
        var alpha = tournamentService.apply(created.id(), "Alpha", key());
        var beta = tournamentService.apply(created.id(), "Beta", key());
        var outsider = tournamentService.apply(created.id(), "Gamma", key());
        tournamentService.startRoundOne(created.id(), 2, java.time.Instant.now().plusSeconds(3600),
                created.organizerToken());
        tournamentRepository.transact(created.id(), tx -> {
            for (var participant : tx.roundParticipants(1)) {
                boolean qualified = participant.registrationId().equals(alpha.registrationId())
                        || participant.registrationId().equals(beta.registrationId());
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                        participant.registrationId(), qualified ? 3 : 0,
                        qualified ? TournamentRoundParticipant.Status.QUALIFIED
                                : TournamentRoundParticipant.Status.ELIMINATED,
                        participant.createdAt(), participant.version() + 1));
            }
            TournamentRound round = tx.round(1).orElseThrow();
            java.time.Instant now = java.time.Instant.now();
            tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(10), now, round.version() + 1));
            return null;
        });
        var bracket = tournamentService.createRoundTwoBracket(created.id(), created.organizerToken());
        String matchId = bracket.matches().get(0).id();
        var started = tournamentService.createOrRecoverBracketGame(created.id(), 2, matchId,
                created.organizerToken());
        var match = tournamentRepository.transact(created.id(), tx -> tx.bracketMatch(2, matchId).orElseThrow());
        var game = games.findById(started.publicGameId());
        game.status = "FINISHED";
        for (var team : game.teams) team.rank = team.id.equals("T1") ? 1 : 2;
        game.version++;
        games.save(game);
        String route = "/api/tournaments/{id}/rounds/2/matches/{matchId}/result";

        MvcResult noCsrf = mvc.perform(post(route, created.id(), matchId)
                        .header(PARTICIPANT, alpha.participantToken()))
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(noCsrf);
        MvcResult missingCapability = csrfPost(post(route, created.id(), matchId))
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(missingCapability);
        MvcResult outsiderResult = participant(post(route, created.id(), matchId), outsider.participantToken())
                .andExpect(status().isForbidden()).andReturn();
        assertNoStore(outsiderResult);
        MvcResult winnerPayload = participant(post(route, created.id(), matchId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"winnerRegistrationId\":\""
                                + match.participantARegistrationId() + "\"}"), alpha.participantToken())
                .andExpect(status().isBadRequest()).andReturn();
        assertNoStore(winnerPayload);

        MvcResult first = participant(post(route, created.id(), matchId), alpha.participantToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(first);
        JsonNode result = json.readTree(first.getResponse().getContentAsString());
        assertEquals(matchId, result.get("matchId").asText());
        assertEquals(match.publicGameId(), result.get("publicGameId").asText());
        assertEquals(match.participantARegistrationId(), result.get("winnerRegistrationId").asText());
        assertEquals(match.participantBRegistrationId(), result.get("loserRegistrationId").asText());
        assertTrue(result.hasNonNull("gameVersion"));
        assertTrue(result.hasNonNull("gameEndedAt"));
        assertTrue(result.hasNonNull("consumedAt"));
        assertFalse(first.getResponse().getContentAsString().contains("gameId\""));
        MvcResult replay = participant(post(route, created.id(), matchId), beta.participantToken())
                .andExpect(status().isOk()).andReturn();
        assertNoStore(replay);
        assertEquals(result, json.readTree(replay.getResponse().getContentAsString()));
    }

    @Test
    void roundOneFinalizeEndpointReturnsStableZeroAndOneQualifierResults() throws Exception {
        for (int qualifiedCount : new int[] {0, 1}) {
            var created = tournamentService.create("Finalize endpoint " + qualifiedCount, 2,
                    ApprovalMode.IMMEDIATE);
            tournamentService.apply(created.id(), "Alpha", key());
            tournamentService.apply(created.id(), "Beta", key());
            tournamentService.startRoundOne(created.id(), 1, java.time.Instant.now().plusSeconds(3600),
                    created.organizerToken());
            java.time.Instant now = java.time.Instant.now();
            String[] expectedChampion = {null};
            tournamentRepository.transact(created.id(), tx -> {
                var rows = tx.roundParticipants(1);
                for (int i = 0; i < rows.size(); i++) {
                    var participant = rows.get(i);
                    var status = qualifiedCount == 1 && i == 0
                            ? TournamentRoundParticipant.Status.QUALIFIED
                            : TournamentRoundParticipant.Status.ELIMINATED;
                    if (status == TournamentRoundParticipant.Status.QUALIFIED)
                        expectedChampion[0] = participant.registrationId();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                            participant.registrationId(), status == TournamentRoundParticipant.Status.QUALIFIED
                                    ? 3 : 0, status, participant.createdAt(), participant.version() + 1));
                }
                var round = tx.round(1).orElseThrow();
                tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                        round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(60), now,
                        round.version() + 1));
                return null;
            });

            String route = "/api/tournaments/{id}/rounds/1/finalize";
            MvcResult missingCsrf = mvc.perform(post(route, created.id()).header(MANAGER, created.organizerToken()))
                    .andExpect(status().isForbidden()).andReturn();
            assertNoStore(missingCsrf);
            MvcResult missingManager = csrfPost(post(route, created.id()))
                    .andExpect(status().isBadRequest()).andReturn();
            assertNoStore(missingManager);
            MvcResult firstResponse = authorized(post(route, created.id()), created.organizerToken())
                    .andExpect(status().isCreated()).andReturn();
            assertNoStore(firstResponse);
            JsonNode firstJson = json.readTree(firstResponse.getResponse().getContentAsString());
            assertEquals("COMPLETED", firstJson.get("status").asText());
            assertFalse(firstJson.get("replayed").asBoolean());
            if (qualifiedCount == 0) assertTrue(firstJson.get("championRegistrationId").isNull());
            else assertEquals(expectedChampion[0], firstJson.get("championRegistrationId").asText());
            assertFalse(firstResponse.getResponse().getContentAsString().contains(created.organizerToken()));

            MvcResult replay = authorized(post(route, created.id()), created.organizerToken())
                    .andExpect(status().isOk()).andReturn();
            assertNoStore(replay);
            JsonNode replayJson = json.readTree(replay.getResponse().getContentAsString());
            assertTrue(replayJson.get("replayed").asBoolean());
            assertEquals(firstJson.get("championRegistrationId"), replayJson.get("championRegistrationId"));
            long completionEvents = tournamentRepository.transact(created.id(), tx -> tx.tournamentEvents().stream()
                    .filter(e -> e.action().equals("TOURNAMENT_COMPLETED")).count());
            assertEquals(1L, completionEvents);
        }
    }

    private JsonNode create(String title, int capacity, String approval) throws Exception {
        MvcResult result = csrfPost(post("/api/tournaments").contentType(MediaType.APPLICATION_JSON)
                .content(createBody(title, capacity, approval))).andExpect(status().isCreated()).andReturn();
        assertNoStore(result);
        return json.readTree(result.getResponse().getContentAsString());
    }

    private String createBody(String title, int capacity) {
        return createBody(title, capacity, "ORGANIZER");
    }

    private String createBody(String title, int capacity, String approval) {
        return "{\"title\":\"" + title + "\",\"capacity\":" + capacity + ",\"approvalMode\":\""
                + approval + "\"," + RULES + "}";
    }

    private JsonNode apply(String id, String name, String key, String capability, int expectedStatus) throws Exception {
        MvcResult result = applyRaw(id, name, key, capability);
        assertEquals(expectedStatus, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertNoStore(result);
        return json.readTree(result.getResponse().getContentAsString());
    }

    private MvcResult applyRaw(String id, String name, String key, String capability) throws Exception {
        return csrfPost(post("/api/tournaments/{id}/registrations", id).header(IDEMPOTENCY, key)
                .header(PARTICIPANT, capability).contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"" + name + "\"}")).andReturn();
    }

    private JsonNode reapply(String id, String oldCapability, String newKey, String name, int expectedStatus)
            throws Exception {
        MvcResult result = csrfPost(post("/api/tournaments/{id}/registrations/reapply", id)
                .header(PARTICIPANT, oldCapability).header(IDEMPOTENCY, newKey)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"" + name + "\"}"))
                .andExpect(status().is(expectedStatus)).andReturn();
        assertNoStore(result);
        return json.readTree(result.getResponse().getContentAsString());
    }

    private ResultActions participant(MockHttpServletRequestBuilder request, String capability) throws Exception {
        return csrfPost(request.header(PARTICIPANT, capability));
    }

    private ResultActions authorized(MockHttpServletRequestBuilder request, String capability) throws Exception {
        return csrfPost(request.header(MANAGER, capability));
    }

    private ResultActions csrfPost(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isNoContent()).andReturn();
        var cookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        assertNotNull(cookie, "CSRF endpoint must issue the XSRF-TOKEN cookie");
        return mvc.perform(request.cookie(new MockCookie(cookie.getName(), cookie.getValue()))
                .header("X-XSRF-TOKEN", cookie.getValue()));
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static void assertNoStore(MvcResult result) {
        assertTrue(result.getResponse().getHeader("Cache-Control").contains("no-store"));
    }

}
