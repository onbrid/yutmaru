package com.onbrid.yutmaru.api;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.api.GameModels.*;
import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.storage.InMemoryGameRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class GameServiceTournamentAdmissionTest {
    @Test
    void tournamentSeatsAreFixedIdempotentAndExclusiveToOneDevice() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        GameService service = new GameService(repository);
        String challengeId = UUID.randomUUID().toString();
        GameState game = tournamentGame("Blue registrant", "Red registrant");
        repository.createOrGetTournamentGame(UUID.fromString(challengeId), game);
        String firstDevice = UUID.randomUUID().toString();
        String secondDevice = UUID.randomUUID().toString();

        GameState first = service.joinTournamentParticipant(game.id, firstDevice, "T1", "Blue registrant");
        assertEquals("T1", first.deviceRoster.get(0).teamId);
        assertEquals(0, first.deviceRoster.get(0).participantIndex);
        assertEquals(1, first.version);
        GameState retry = service.joinTournamentParticipant(game.id, firstDevice, "T1", "Blue registrant");
        assertEquals(1, retry.deviceRoster.size());
        assertEquals(1, retry.version, "same participant/device retry must not create or mutate another seat");

        assertThrows(LobbyJoinConflictException.class,
                () -> service.joinTournamentParticipant(game.id, secondDevice, "T1", "Blue registrant"));
        assertThrows(LobbyJoinConflictException.class,
                () -> service.joinTournamentParticipant(game.id, firstDevice, "T2", "Red registrant"));
        assertThrows(LobbyJoinConflictException.class,
                () -> service.joinTournamentParticipant(game.id, secondDevice, "T2", "Spoofed name"));

        GameState second = service.joinTournamentParticipant(game.id, secondDevice, "T2", "Red registrant");
        assertEquals(2, second.deviceRoster.size());
        assertEquals("T2", second.deviceRoster.get(1).teamId);
        assertEquals(0, second.deviceRoster.get(1).participantIndex);
        assertEquals(List.of("Blue registrant", "Red registrant"),
                second.teams.stream().map(team -> team.participants.get(0)).toList());
    }

    @Test
    void ordinaryLobbyJoinCannotBypassTournamentAdmissionButNormalLobbyStillWorks() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        GameService service = new GameService(repository);
        GameState tournament = tournamentGame("First", "Second");
        repository.createOrGetTournamentGame(UUID.randomUUID(), tournament);
        assertThrows(LobbyJoinConflictException.class, () -> service.join(tournament.id,
                UUID.randomUUID().toString(), new JoinGameRequest("Impostor", "T1")));

        String host = UUID.randomUUID().toString();
        GameState lobby = service.create(new CreateGameRequest(List.of(
                new TeamInput("Blue", List.of(), false), new TeamInput("Red", List.of(), false)),
                2, 1, false, BoardEngine.NoPiecesPolicy.SPEND_ONLY,
                BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, false), host);
        GameState first = service.join(lobby.id, host, new JoinGameRequest("Min", "T1"));
        GameState second = service.join(lobby.id, UUID.randomUUID().toString(), new JoinGameRequest("Jisu", "T2"));
        assertEquals("PLAYING", second.status);
        assertEquals(List.of("Min", "Jisu"), second.teams.stream().map(team -> team.participants.get(0)).toList());
        assertEquals("T1", first.deviceRoster.get(0).teamId);
    }

    @Test
    void bracketSeatClaimIsFixedIdempotentExclusiveAndCommandsRequireTheActiveSeat() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        GameService service = new GameService(repository, () -> false);
        UUID matchId = UUID.randomUUID();
        GameState game = tournamentGame("Alpha", "Beta");
        repository.createOrGetTournamentBracketGame(matchId, game);
        String deviceA = UUID.randomUUID().toString();
        String deviceB = UUID.randomUUID().toString();

        GameState first = service.joinTournamentBracketParticipant(matchId.toString(), game.id,
                deviceA, "T1", "Alpha");
        assertEquals("T1", first.deviceRoster.get(0).teamId);
        assertEquals(0, first.deviceRoster.get(0).participantIndex);
        assertEquals(1, first.version);
        assertEquals(1, service.joinTournamentBracketParticipant(matchId.toString(), game.id,
                deviceA, "T1", "Alpha").deviceRoster.size());

        assertThrows(LobbyJoinConflictException.class, () -> service.joinTournamentBracketParticipant(
                UUID.randomUUID().toString(), game.id, deviceB, "T2", "Beta"));
        assertThrows(LobbyJoinConflictException.class, () -> service.joinTournamentBracketParticipant(
                matchId.toString(), UUID.randomUUID().toString(), deviceB, "T2", "Beta"));
        assertThrows(LobbyJoinConflictException.class, () -> service.joinTournamentBracketParticipant(
                matchId.toString(), game.id, deviceB, "T1", "Alpha"));
        assertThrows(LobbyJoinConflictException.class, () -> service.joinTournamentBracketParticipant(
                matchId.toString(), game.id, deviceA, "T2", "Beta"));
        assertThrows(LobbyJoinConflictException.class, () -> service.join(game.id, deviceB,
                new JoinGameRequest("Beta", "T2")));

        GameState second = service.joinTournamentBracketParticipant(matchId.toString(), game.id,
                deviceB, "T2", "Beta");
        assertEquals("T2", second.deviceRoster.get(1).teamId);
        assertThrows(DeviceAuthorizationException.class,
                () -> service.commandRoll(game.id, deviceB, null));
        assertNotNull(service.commandRoll(game.id, deviceA, null));
    }

    private static GameState tournamentGame(String firstName, String secondName) {
        GameState game = new GameState();
        game.id = UUID.randomUUID().toString();
        game.status = "PLAYING";
        game.piecesPerTeam = 2;
        game.deviceRoster = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            Team team = new Team();
            team.id = "T" + (index + 1);
            team.name = "Team " + (index + 1);
            team.participantCapacity = 1;
            team.participants = new ArrayList<>(List.of(index == 0 ? firstName : secondName));
            team.pieces.add(new Piece(team.id + "-P1"));
            team.pieces.add(new Piece(team.id + "-P2"));
            game.teams.add(team);
        }
        game.activeTeam = 0;
        game.activeParticipant = firstName;
        return game;
    }
}
