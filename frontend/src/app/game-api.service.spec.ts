import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { firstValueFrom, Observable } from 'rxjs';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { GameSetup, GameState, ThrowResult } from './game.model';
import { HttpGameApi, MockGameApi, rollSticks, transitionAfterMove } from './game-api.service';
import forwardMoveTable from '../../../shared/forward-move-table.json';

describe('HttpGameApi Spring wire adapter', () => {
  let api: HttpGameApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting(), HttpGameApi]
    });
    api = TestBed.inject(HttpGameApi);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  const setup = (
    startBackDoPolicy: GameSetup['startBackDoPolicy'],
    noPiecesPolicy: GameSetup['noPiecesPolicy'] = 'CONSUME_ONLY'
  ): GameSetup => ({
    teams: [
      { name: '청팀', participants: ['가'], computerControlled: false },
      { name: '홍팀', participants: ['나'], computerControlled: false }
    ],
    piecesPerTeam: 2,
    backDoEnabled: true,
    noPiecesPolicy,
    startBackDoPolicy
  });

  const wireGame = (pieces: Array<{ id: string; position: number; finished: boolean; trail?: number[] }> = []) => ({
    id: 'game/1',
    activeTeam: 0,
    activeParticipant: '가',
    status: 'PLAYING',
    teams: [
      { name: '청팀', participants: ['가'], participantIndex: 0, rank: null as number | null, pieces },
      { name: '홍팀', participants: ['나'], participantIndex: 0, rank: null, pieces: [] }
    ],
    pendingResults: [{ result: 'DO' as ThrowResult, faces: 'FBBB' }],
    selectedResult: null,
    canThrow: false
  });

  it.each([2, 3, 4])('advances only the completed team participant cursor in a %i-team turn', (count) => {
    const state = fixedTurnState(count);
    const first = transitionAfterMove(state, 'team-0', true);
    expect(first.teams[0].participantIndex).toBe(1);
    expect(first.currentTeamId).toBe('team-1');
    expect(first.currentParticipant).toBe('T1-P0');
    expect(first.teams.slice(1).every((team) => team.participantIndex === 0)).toBe(true);

    const second = transitionAfterMove(first, 'team-1', true);
    expect(second.teams[1].participantIndex).toBe(1);
    const nextTeamIndex = count === 2 ? 0 : 2;
    expect(second.currentTeamId).toBe(`team-${nextTeamIndex}`);
    expect(second.currentParticipant).toBe(count === 2 ? 'T0-P1' : 'T2-P0');
    expect(second.teams[0].participantIndex).toBe(1);
  });

  it('preserves the server state version when loading an existing game', () => {
    api.getGame('game/1').subscribe((game) => expect(game.version).toBe(17));
    const request = http.expectOne('/api/games/game%2F1');
    request.flush({ ...wireGame(), version: 17 });
  });

  it('maps a result selected remotely while the server awaits a move', () => {
    api.getGame('game/1').subscribe((game) => expect(game.selectedResult).toBe('DO'));
    http.expectOne('/api/games/game%2F1').flush({
      ...wireGame(), version: 17, turnStage: 'MOVE', selectedResult: 'DO'
    });
  });

  it('does not let a delayed older game read roll back the next command version', () => {
    api.getGame('game/1').subscribe();
    http.expectOne('/api/games/game%2F1').flush({ ...wireGame(), version: 18 });
    api.getGame('game/1').subscribe();
    http.expectOne('/api/games/game%2F1').flush({ ...wireGame(), version: 17 });

    api.throw('game/1').subscribe();
    const request = http.expectOne('/api/games/game%2F1/throws');
    expect(request.request.headers.get('If-Match')).toBe('"v18"');
    request.flush({
      game: { ...wireGame(), version: 19 },
      thrown: { result: 'DO', faces: 'FBBB' },
      extraThrowAvailable: false
    });
  });

  it('sends an idempotency key and the latest version with each shared-game command', () => {
    api.getGame('game/1').subscribe();
    http.expectOne('/api/games/game%2F1').flush({ ...wireGame(), version: 17 });

    api.throw('game/1').subscribe();
    const thrown = http.expectOne('/api/games/game%2F1/throws');
    expect(thrown.request.headers.get('If-Match')).toBe('"v17"');
    const throwKey = thrown.request.headers.get('Idempotency-Key');
    expect(throwKey).toBeTruthy();
    thrown.flush({
      game: { ...wireGame(), version: 18 },
      thrown: { result: 'DO', faces: 'FBBB' },
      extraThrowAvailable: false
    });

    api.selectResult('game/1', 'DO').subscribe();
    const selected = http.expectOne('/api/games/game%2F1/result');
    expect(selected.request.headers.get('If-Match')).toBe('"v18"');
    expect(selected.request.headers.get('Idempotency-Key')).not.toBe(throwKey);
    selected.flush({ ...wireGame(), version: 19 });

    api.move('game/1', { pieceId: 'p1', destination: 1 }).subscribe();
    const moved = http.expectOne('/api/games/game%2F1/moves');
    expect(moved.request.headers.get('If-Match')).toBe('"v19"');
    expect(moved.request.headers.get('Idempotency-Key')).toBeTruthy();
    moved.flush({ ...wireGame(), version: 20 });
  });

  it.each([2, 3, 4])('records finish order and skips ranked teams in a %i-team game', (count) => {
    let state = fixedTurnState(count);
    const order = Array.from({ length: count - 1 }, (_, index) => index);
    for (const teamIndex of order) {
      state = {
        ...state,
        teams: state.teams.map((team, index) => index === teamIndex
          ? { ...team, finishedCount: team.pieces.length, pieces: team.pieces.map((piece) => ({ ...piece, finished: true, position: null })) }
          : team)
      };
      state = transitionAfterMove(state, `team-${teamIndex}`, true);
      expect(state.teams[teamIndex].rank).toBe(teamIndex + 1);
      if (teamIndex < count - 2) {
        expect(state.phase).toBe('PLAYING');
        expect(state.currentTeamId).toBe(`team-${teamIndex + 1}`);
      }
    }
    expect(state.phase).toBe('FINISHED');
    expect(state.winnerTeamId).toBe('team-0');
    expect(state.teams.map((team) => team.rank)).toEqual(Array.from({ length: count }, (_, index) => index + 1));
  });

  it('awards the last unranked team the final rank without requiring its pieces to finish', () => {
    const state = fixedTurnState(4);
    const ranked = {
      ...state,
      teams: state.teams.map((team, index) => index < 2
        ? { ...team, rank: index + 1 }
        : team)
    };
    const lastFinish = {
      ...ranked,
      teams: ranked.teams.map((team, index) => index === 2
        ? { ...team, finishedCount: team.pieces.length, pieces: team.pieces.map((piece) => ({ ...piece, finished: true, position: null })) }
        : team)
    };

    const finished = transitionAfterMove(lastFinish, 'team-2', true);
    expect(finished.phase).toBe('FINISHED');
    expect(finished.winnerTeamId).toBe('team-0');
    expect(finished.teams.map((team) => team.rank)).toEqual([1, 2, 3, 4]);
    expect(finished.teams[3].finishedCount).toBe(0);
    expect(finished.teams[3].pieces.map(({ finished: pieceFinished, position }) => ({ finished: pieceFinished, position })))
      .toEqual(state.teams[3].pieces.map(({ finished: pieceFinished, position }) => ({ finished: pieceFinished, position })));
  });

  it('skips a ranked team between the active team and the next unfinished team', () => {
    const state = fixedTurnState(4);
    const withGap = {
      ...state,
      teams: state.teams.map((team, index) => index === 1 ? { ...team, rank: 1 } : team)
    };
    const moved = {
      ...withGap,
      teams: withGap.teams.map((team, index) => index === 0
        ? { ...team, finishedCount: team.pieces.length, pieces: team.pieces.map((piece) => ({ ...piece, finished: true })) }
        : team)
    };

    const afterMove = transitionAfterMove(moved, 'team-0', true);

    expect(afterMove.teams.map((team) => team.rank)).toEqual([2, 1, null, null]);
    expect(afterMove.currentTeamId).toBe('team-2');
    expect(afterMove.currentParticipant).toBe('T2-P0');
    expect(afterMove.phase).toBe('PLAYING');
  });

  it.each([2, 3, 4])('matches the Spring move wire outcome for a fixed %i-team move', async (teamCount) => {
    vi.useFakeTimers();
    const setup: GameSetup = {
      teams: Array.from({ length: teamCount }, (_, index) => ({
        name: `팀${index}`,
        participants: [`T${index}-P0`, `T${index}-P1`],
        computerControlled: false
      })),
      piecesPerTeam: 2,
      backDoEnabled: false,
      noPiecesPolicy: 'ENTER_FIRST',
      startBackDoPolicy: 'RETURN_TO_START'
    };
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup));
    let fixed = fixedTurnState(teamCount);
    fixed.id = created.id;
    (mock as unknown as { state: GameState }).state = fixed;

    let moved!: GameState;
    for (let finishingIndex = 0; finishingIndex < teamCount - 1; finishingIndex += 1) {
      const active = fixed.teams[finishingIndex];
      fixed.currentTeamId = active.id;
      fixed.currentParticipant = active.participants[active.participantIndex ?? 0];
      active.pieces[0].position = 28;
      active.pieces[1].finished = true;
      active.finishedCount = 1;
      fixed.pendingResults = ['GEOL'];
      fixed.canThrow = false;
      fixed.turnStage = 'SELECT_RESULT';
      await resolveMock(mock.selectResult(created.id, 'GEOL'));
      moved = await resolveMock(mock.move(created.id, { pieceId: active.pieces[0].id, destination: null }));

      // HttpTestingController supplies Spring's expected wire state; this is adapter parity, not a live Spring process test.
      let adapterState!: GameState;
      api.move('multi-team', { pieceId: active.pieces[0].id, destination: null })
        .subscribe((state) => { adapterState = state; });
      http.expectOne('/api/games/multi-team/moves').flush(multiTeamMoveWire(teamCount, finishingIndex));
      expect(normalizeState(moved)).toEqual(normalizeState(adapterState));
    }

    expect(normalizeState(moved)).toMatchObject({
      phase: 'FINISHED',
      winnerTeam: '팀0',
      currentTeam: `팀${teamCount - 2}`,
      currentParticipant: `T${teamCount - 2}-P0`,
      teams: Array.from({ length: teamCount }, (_, index) => ({ rank: index + 1 }))
    });
    const lastUnfinished = moved.teams[teamCount - 1];
    expect(lastUnfinished.finishedCount).toBe(0);
    expect(lastUnfinished.pieces.map(({ finished: pieceFinished, position }) => ({ finished: pieceFinished, position })))
      .toEqual([{ finished: false, position: null }, { finished: false, position: null }]);
  });

  it('maps participant cursors and ranks from the Spring wire state', () => {
    let state!: GameState;
    api.getGame('g').subscribe((game) => { state = game; });
    const wire = wireGame();
    wire.teams[0].participantIndex = 1;
    wire.teams[0].rank = 2;
    http.expectOne('/api/games/g').flush(wire);
    expect(state.teams[0]).toMatchObject({ participantIndex: 1, rank: 2 });
  });

  it('uses all 145 forward cells from the shared fixture', () => {
    expect(forwardMoveTable.results).toEqual(['DO', 'GAE', 'GEOL', 'YUT', 'MO']);
    expect(forwardMoveTable.rows).toHaveLength(29);
    expect(forwardMoveTable.rows.every((row) => row.length === 5)).toBe(true);
    expect(forwardMoveTable.rows.flat()).toHaveLength(145);
    expect(forwardMoveTable.rows.flat().every((cell) => cell === 'FINISH'
      || (typeof cell === 'number' && Number.isInteger(cell) && cell >= 0 && cell <= 28))).toBe(true);
  });

  it('matches Spring BACK_DO branches and backward trail updates for fixed routes', async () => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const gameSetup = setup('MOVE_TO_LAST');
    const created = await resolveMock(mock.createGame(gameSetup));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO'];
    fixed.teams[0].pieces[0].position = 22;
    fixed.teams[0].pieces[0].trail = [];
    fixed.teams[0].pieces[1].position = 15;
    fixed.teams[0].pieces[1].trail = [24, 15];
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));

    const mockCandidates = (mock as unknown as { candidates: Array<{ pieceId: string; from?: number; destination: number | null; result: ThrowResult; finishes?: boolean }> }).candidates;
    let wireCandidates: Array<{ pieceId: string; from?: number; destination: number | null; result: ThrowResult; finishes?: boolean }> = [];
    api.getMoves('g', 'BACK_DO').subscribe((moves) => { wireCandidates = moves; });
    http.expectOne((request) => request.url === '/api/games/g/moves'
      && request.params.get('result') === 'BACK_DO').flush([
      { pieceId: 'T0-M0', from: 22, destination: 21, destinations: [21, 26], finishes: false },
      { pieceId: 'T0-M1', from: 15, destination: 24, destinations: [24], finishes: false }
    ]);
    expect(mockCandidates.map(({ pieceId, from, destination, result, finishes }) => ({ pieceId, from, destination, result, finishes })))
      .toEqual(wireCandidates.map(({ pieceId, from, destination, result, finishes }) => ({ pieceId, from, destination, result, finishes })));

    const moved = await resolveMock(mock.move(created.id, { pieceId: 'T0-M0', destination: 26 }));
    expect(moved.teams[0].pieces[0]).toMatchObject({ position: 26, trail: [26] });
    expect(moved.teams[0].pieces[1]).toMatchObject({ position: 15, trail: [24, 15] });
  });

  it.each([
    { position: 0, trail: [18, 19, 0], policy: 'MOVE_TO_LAST' as const, expected: [19] },
    { position: 0, trail: [27, 28, 0], policy: 'MOVE_TO_LAST' as const, expected: [28] },
    { position: 0, trail: [1, 0], policy: 'MOVE_TO_FIRST' as const, expected: [1] },
    { position: 0, trail: [1, 0], policy: 'MOVE_TO_LAST' as const, expected: [19] },
    { position: 0, trail: [], policy: 'MOVE_TO_LAST' as const, expected: [19, 28] },
    { position: 0, trail: [8, 0], policy: 'MOVE_TO_FIRST' as const, expected: [19, 28] },
    { position: 0, trail: [4, 5, 0], policy: 'MOVE_TO_LAST' as const, expected: [19, 28] },
    { position: 22, trail: [20, 21, 22], policy: 'MOVE_TO_LAST' as const, expected: [21] },
    { position: 22, trail: [25, 26, 22], policy: 'MOVE_TO_LAST' as const, expected: [26] },
    { position: 22, trail: [], policy: 'MOVE_TO_LAST' as const, expected: [21, 26] },
    { position: 15, trail: [], policy: 'MOVE_TO_LAST' as const, expected: [14] }
  ])('derives reverse destinations at $position from route history', async ({ position, trail, policy, expected }) => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup(policy)));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO'];
    fixed.teams[0].pieces[0].position = position;
    fixed.teams[0].pieces[0].trail = [...trail];
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));
    expect((mock as unknown as { candidates: Array<{ pieceId: string; destination: number }> }).candidates
      .filter((candidate) => candidate.pieceId === 'T0-M0').map(({ destination }) => destination)).toEqual(expected);
  });

  it.each([
    { policy: 'MOVE_TO_FIRST' as const, destination: 1, expectedTrail: [1] },
    { policy: 'MOVE_TO_LAST' as const, destination: 19, expectedTrail: [1, 0, 19] }
  ])('executes BACK_DO at 00 with incoming trail [1, 0] under $policy', async ({ policy, destination, expectedTrail }) => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup(policy)));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO'];
    fixed.teams[0].pieces[0].position = 0;
    fixed.teams[0].pieces[0].trail = [1, 0];
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));

    const moved = await resolveMock(mock.move(created.id, { pieceId: 'T0-M0', destination }));
    expect(moved.teams[0].pieces[0]).toMatchObject({ position: destination, trail: expectedTrail, finished: false });
    expect(moved.teams[0].finishedCount).toBe(0);
  });

  it.each([
    { destination: 21, trails: [[20, 21], [25, 26, 22, 21]] },
    { destination: 26, trails: [[20, 21, 22, 26], [25, 26]] }
  ])('moves a stacked 22 group to $destination while preserving each piece BACK_DO route', async ({ destination, trails }) => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup('MOVE_TO_LAST')));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO'];
    fixed.teams[0].pieces[0].position = 22;
    fixed.teams[0].pieces[0].trail = [20, 21, 22];
    fixed.teams[0].pieces[1].position = 22;
    fixed.teams[0].pieces[1].trail = [25, 26, 22];
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));

    const selectedPieceId = destination === 21 ? 'T0-M0' : 'T0-M1';
    const moved = await resolveMock(mock.move(created.id, { pieceId: selectedPieceId, destination }));
    expect(moved.teams[0].pieces.map(({ position }) => position)).toEqual([destination, destination]);
    expect(moved.teams[0].pieces.map(({ trail }) => trail)).toEqual(trails);
    expect(moved.teams[0].finishedCount).toBe(0);
  });

  it.each([
    { policy: 'CONSUME_ONLY' as const, expectedPiece: 'SPEND_BACK_DO', destination: 0 },
    { policy: 'ENTER_FIRST' as const, expectedPiece: 'T0-M0', destination: 1 },
    { policy: 'ENTER_LAST' as const, expectedPiece: 'T0-M0', destination: 19 }
  ])('matches the no-board-piece BACK_DO policy $policy', async ({ policy, expectedPiece, destination }) => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup('MOVE_TO_LAST', policy)));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO'];
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));
    expect((mock as unknown as { candidates: Array<{ pieceId: string; destination: number | null }> }).candidates)
      .toContainEqual(expect.objectContaining({ pieceId: expectedPiece, destination }));
    if (expectedPiece !== 'SPEND_BACK_DO') {
      const moved = await resolveMock(mock.move(created.id, { pieceId: expectedPiece, destination }));
      expect(moved.teams[0].pieces[0]).toMatchObject({ position: destination, finished: false, trail: [destination] });
    }
  });

  it.each([
    { remaining: ['DO'] as ThrowResult[], expectedCanThrow: false, expectedTeam: 'team-0' },
    { remaining: [] as ThrowResult[], expectedCanThrow: true, expectedTeam: 'team-1' }
  ])('transitions SPEND_BACK_DO with $remaining.length pending results like Spring', async ({ remaining, expectedCanThrow, expectedTeam }) => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup('MOVE_TO_LAST', 'CONSUME_ONLY')));
    const fixed = fixedTurnState(2);
    fixed.id = created.id;
    fixed.currentTeamId = 'team-0';
    fixed.pendingResults = ['BACK_DO', ...remaining];
    fixed.canThrow = false;
    (mock as unknown as { state: GameState }).state = fixed;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));

    const moved = await resolveMock(mock.move(created.id, { pieceId: 'SPEND_BACK_DO', destination: 0 }));
    expect(moved.pendingResults).toEqual(remaining);
    expect(moved.canThrow).toBe(expectedCanThrow);
    expect(moved.currentTeamId).toBe(expectedTeam);
  });

  it('previews regular and BACK_DO captures before moving without mutating game state', async () => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const created = await resolveMock(mock.createGame(setup('MOVE_TO_LAST')));
    const state = fixedTurnState(3);
    state.id = created.id;
    state.currentTeamId = 'team-0';
    state.pendingResults = ['DO'];
    state.teams[0].pieces[0].position = 1;
    state.teams[0].pieces[1].position = 2;
    state.teams[1].pieces[0].position = 2;
    state.teams[1].pieces[1].position = 2;
    state.teams[2].pieces[0].position = 2;
    state.teams[2].pieces[1].position = 2;
    state.teams[2].pieces[1].finished = true;
    (mock as unknown as { state: GameState }).state = state;

    await resolveMock(mock.selectResult(created.id, 'DO'));
    const regularBefore = structuredClone(state);
    const regular = await resolveMock(mock.getMoves(created.id, 'DO'));
    expect(regular.find((candidate) => candidate.pieceId === 'T0-M0' && candidate.destination === 2)?.captureCount).toBe(3);
    expect(state).toEqual(regularBefore);

    state.pendingResults = ['BACK_DO'];
    state.turnStage = 'SELECT_RESULT';
    state.canThrow = false;
    state.teams[0].pieces[0].position = 22;
    state.teams[1].pieces[0].position = 21;
    state.teams[1].pieces[1].position = 26;
    state.teams[2].pieces[0].position = 26;
    state.teams[2].pieces[1].position = 26;
    await resolveMock(mock.selectResult(created.id, 'BACK_DO'));
    const backwardBefore = structuredClone(state);
    const backward = await resolveMock(mock.getMoves(created.id, 'BACK_DO'));
    expect(backward.filter((candidate) => candidate.pieceId === 'T0-M0')
      .map(({ destination, captureCount }) => ({ destination, captureCount })))
      .toEqual([{ destination: 21, captureCount: 1 }, { destination: 26, captureCount: 2 }]);
    expect(state).toEqual(backwardBefore);
  });

  it('moves an uplifted group together and captures every opponent piece at the destination', async () => {
    vi.useFakeTimers();
    const mock = new MockGameApi();
    const setup: GameSetup = {
      teams: [0, 1, 2].map((index) => ({ name: `팀${index}`, participants: [`참가자${index}`], computerControlled: false })),
      piecesPerTeam: 2,
      backDoEnabled: false,
      noPiecesPolicy: 'ENTER_FIRST',
      startBackDoPolicy: 'RETURN_TO_START'
    };
    const created = await resolveMock(mock.createGame(setup));
    const state = fixedTurnState(3);
    state.id = created.id;
    state.currentTeamId = 'team-0';
    state.currentParticipant = 'T0-P0';
    state.pendingResults = ['DO'];
    state.canThrow = false;
    state.teams[0].pieces.forEach((piece) => { piece.position = 1; });
    state.teams[1].pieces.forEach((piece, index) => {
      piece.position = 2;
      piece.trail = [index + 1, 2];
    });
    state.teams[2].pieces[0].position = 2;
    state.teams[2].pieces[0].trail = [5, 2];
    (mock as unknown as { state: GameState }).state = state;

    await resolveMock(mock.selectResult(created.id, 'DO'));
    const candidates = (mock as unknown as { candidates: Array<{ captureCount?: number }> }).candidates;
    const chosenCandidate = candidates[0];
    const moved = await resolveMock(mock.move(created.id, { pieceId: 'T0-M0', destination: 2 }));

    expect(moved.teams[0].pieces.map(({ position, finished }) => ({ position, finished })))
      .toEqual([{ position: 2, finished: false }, { position: 2, finished: false }]);
    expect(moved.teams.slice(1).flatMap((team) => team.pieces.map(({ position, finished }) => ({ position, finished }))))
      .toEqual([
        { position: null, finished: false }, { position: null, finished: false },
        { position: null, finished: false }, { position: null, finished: false }
      ]);
    expect([
      moved.teams[1].pieces[0].trail,
      moved.teams[1].pieces[1].trail,
      moved.teams[2].pieces[0].trail
    ]).toEqual([[], [], []]);
    expect(chosenCandidate?.captureCount).toBe(3);
    expect(moved.canThrow).toBe(true);
    expect(moved.currentTeamId).toBe('team-0');
    expect(moved.pendingResults).toEqual([]);
  });

  it('keeps Mock and Spring adapter state in parity for a fixed DO first-piece move', async () => {
    vi.useFakeTimers();
    vi.spyOn(Math, 'random')
      .mockReturnValueOnce(0.1)
      .mockReturnValueOnce(0.9)
      .mockReturnValueOnce(0.9)
      .mockReturnValueOnce(0.9);

    const mock = new MockGameApi();
    const gameSetup: GameSetup = {
      teams: [
        { name: '청팀', participants: ['가'], computerControlled: false },
        { name: '홍팀', participants: ['나'], computerControlled: false }
      ],
      piecesPerTeam: 2,
      backDoEnabled: false,
      noPiecesPolicy: 'ENTER_FIRST',
      startBackDoPolicy: 'RETURN_TO_START'
    };
    const mockCreated = await resolveMock(mock.createGame(gameSetup));
    let httpCreated!: GameState;
    api.createGame(gameSetup).subscribe((game) => { httpCreated = game; });
    http.expectOne('/api/games').flush(parityWireGame());
    expect(normalizeState(mockCreated)).toEqual(normalizeState(httpCreated));

    const mockRolled = await resolveMock(mock.throw(mockCreated.id));
    let httpRolled!: GameState;
    api.throw('parity-game').subscribe((game) => { httpRolled = game; });
    http.expectOne('/api/games/parity-game/throws').flush({
      game: parityWireGame({ pendingResults: ['DO'], canThrow: false }),
      thrown: { result: 'DO', faces: 'BFFF (marked=1)' },
      extraThrowAvailable: false
    });
    expect(mockRolled.lastThrow).toBe('DO');
    expect(normalizeState(mockRolled)).toEqual(normalizeState(httpRolled));

    const mockSelected = await resolveMock(mock.selectResult(mockCreated.id, 'DO'));
    let httpSelected!: GameState;
    api.selectResult('parity-game', 'DO').subscribe((game) => { httpSelected = game; });
    http.expectOne('/api/games/parity-game/result').flush(
      parityWireGame({ pendingResults: ['DO'], selectedResult: 'DO', canThrow: false })
    );
    expect(normalizeState(mockSelected)).toEqual(normalizeState(httpSelected));

    const mockMoves = await resolveMock(mock.getMoves(mockCreated.id, 'DO'));
    let httpMoves: Array<{ pieceId: string; destination: number | null; result: ThrowResult }> = [];
    api.getMoves('parity-game', 'DO').subscribe((moves) => { httpMoves = moves; });
    http.expectOne((request) => request.url === '/api/games/parity-game/moves'
      && request.params.get('result') === 'DO').flush([
      { pieceId: 'T1-P1', from: -1, destination: 1, destinations: [1], finishes: false }
    ]);
    expect(mockMoves[0].destination).toBe(httpMoves[0].destination);

    const mockPieceId = mockCreated.teams[0].pieces[0].id;
    const mockMoved = await resolveMock(mock.move(mockCreated.id, { pieceId: mockPieceId, destination: 1 }));
    let httpMoved!: GameState;
    api.move('parity-game', { pieceId: 'T1-P1', destination: 1 }).subscribe((game) => { httpMoved = game; });
    const movedWire = parityWireGame({ activeTeam: 1, activeParticipant: '나', canThrow: true });
    movedWire.teams[0].pieces[0] = { id: 'T1-P1', position: 1, finished: false, trail: [1] };
    http.expectOne('/api/games/parity-game/moves').flush(movedWire);
    expect(normalizeState(mockMoved)).toEqual(normalizeState(httpMoved));
    expect(normalizeState(mockMoved)).toMatchObject({
      teams: [
        { name: '청팀', participants: ['가'], pieces: [{ position: 1, finished: false }, { position: null, finished: false }] },
        { name: '홍팀', participants: ['나'], pieces: [{ position: null, finished: false }, { position: null, finished: false }] }
      ],
      pendingResults: [],
      currentTeam: '홍팀',
      currentParticipant: '나',
      canThrow: true
    });
  });

  it('compares a board move against the shared fixture after fixed Blue-Red-Blue rolls', async () => {
    vi.useFakeTimers();
    const random = vi.spyOn(Math, 'random');
    [0.1, 0.1, 0.9, 0.9, 0.1, 0.9, 0.9, 0.9, 0.1, 0.1, 0.9, 0.9]
      .forEach((value) => random.mockReturnValueOnce(value));

    const fixtureDestination = forwardMoveTable.rows[2][1];
    expect(fixtureDestination).toBe(4);
    if (typeof fixtureDestination !== 'number') throw new Error('fixture rows[2][1] must be a numeric square');

    const mock = new MockGameApi();
    const gameSetup: GameSetup = {
      teams: [
        { name: '청팀', participants: ['가'], computerControlled: false },
        { name: '홍팀', participants: ['나'], computerControlled: false }
      ],
      piecesPerTeam: 2,
      backDoEnabled: false,
      noPiecesPolicy: 'ENTER_FIRST',
      startBackDoPolicy: 'RETURN_TO_START'
    };
    const mockCreated = await resolveMock(mock.createGame(gameSetup));
    let httpCreated!: GameState;
    api.createGame(gameSetup).subscribe((game) => { httpCreated = game; });
    http.expectOne('/api/games').flush(parityWireGame());
    expect(normalizeState(mockCreated)).toEqual(normalizeState(httpCreated));

    const turns = [
      { team: 0, result: 'GAE' as const, faces: 'BBFF', destination: 2, positions: [[2, -1], [-1, -1]], trails: [[[1, 2], []], [[], []]] },
      { team: 1, result: 'DO' as const, faces: 'BFFF', destination: 1, positions: [[2, -1], [1, -1]], trails: [[[1, 2], []], [[1], []]] },
      { team: 0, result: 'GAE' as const, faces: 'BBFF', destination: fixtureDestination, positions: [[fixtureDestination, -1], [1, -1]], trails: [[[1, 2, 3, fixtureDestination], []], [[1], []]] }
    ];

    let currentTeam = 0;
    let currentPositions = [[-1, -1], [-1, -1]];
    let currentTrails: number[][][] = [[[], []], [[], []]];
    for (const turn of turns) {
      expect(turn.team).toBe(currentTeam);
      const mockRoll = await resolveMock(mock.throw(mockCreated.id));
      let httpRoll!: GameState;
      api.throw('parity-game').subscribe((game) => { httpRoll = game; });
      http.expectOne('/api/games/parity-game/throws').flush({
        game: parityWireGame({
          activeTeam: currentTeam, pendingResults: [turn.result], canThrow: false,
          piecePositions: currentPositions, pieceTrails: currentTrails
        }),
        thrown: { result: turn.result, faces: `${turn.faces} (marked=1)` },
        extraThrowAvailable: false
      });
      expect(mockRoll.lastThrow).toBe(turn.result);
      expect(normalizeState(mockRoll)).toEqual(normalizeState(httpRoll));

      const mockSelected = await resolveMock(mock.selectResult(mockCreated.id, turn.result));
      let httpSelected!: GameState;
      api.selectResult('parity-game', turn.result).subscribe((game) => { httpSelected = game; });
      http.expectOne('/api/games/parity-game/result').flush(parityWireGame({
        activeTeam: currentTeam, pendingResults: [turn.result], selectedResult: turn.result,
        canThrow: false, piecePositions: currentPositions, pieceTrails: currentTrails
      }));
      expect(normalizeState(mockSelected)).toEqual(normalizeState(httpSelected));

      const mockMoves = await resolveMock(mock.getMoves(mockCreated.id, turn.result));
      let httpMoves: Array<{ pieceId: string; from?: number; destination: number | null; result: ThrowResult }> = [];
      api.getMoves('parity-game', turn.result).subscribe((moves) => { httpMoves = moves; });
      http.expectOne((request) => request.url === '/api/games/parity-game/moves'
        && request.params.get('result') === turn.result).flush(mockMoves.map((move, pieceIndex) => ({
        pieceId: `T${currentTeam + 1}-P${pieceIndex + 1}`,
        from: move.from ?? -1,
        destination: move.destination ?? 0,
        destinations: [move.destination ?? 0],
        finishes: move.finishes ?? false
      })));
      expect(mockMoves.map(({ from, destination, result }) => ({ from: from ?? -1, destination, result })))
        .toEqual(httpMoves.map(({ from, destination, result }) => ({ from: from ?? -1, destination, result })));
      if (currentTeam === 0 && turn.destination === fixtureDestination) {
        expect(httpMoves[0].destination).toBe(forwardMoveTable.rows[2][1]);
      }

      const mockPieceId = mockCreated.teams[currentTeam].pieces[0].id;
      const mockMoved = await resolveMock(mock.move(mockCreated.id, { pieceId: mockPieceId, destination: turn.destination }));
      let httpMoved!: GameState;
      api.move('parity-game', {
        pieceId: currentTeam === 0 ? 'T1-P1' : 'T2-P1', destination: turn.destination
      }).subscribe((game) => { httpMoved = game; });
      const nextTeam = (currentTeam + 1) % 2;
      http.expectOne('/api/games/parity-game/moves').flush(parityWireGame({
        activeTeam: nextTeam,
        activeParticipant: nextTeam === 0 ? '가' : '나',
        piecePositions: turn.positions,
        pieceTrails: turn.trails,
        canThrow: true
      }));
      expect(normalizeState(mockMoved)).toEqual(normalizeState(httpMoved));
      currentTeam = nextTeam;
      currentPositions = turn.positions;
      currentTrails = turn.trails;
    }

    expect(turns[2].destination).toBe(forwardMoveTable.rows[2][1]);
    expect(normalizeState(await resolveMock(mock.getGame(mockCreated.id)))).toMatchObject({
      teams: [
        { name: '청팀', pieces: [{ position: fixtureDestination, finished: false }, { position: null, finished: false }] },
        { name: '홍팀', pieces: [{ position: 1, finished: false }, { position: null, finished: false }] }
      ],
      pendingResults: [],
      currentTeam: '홍팀',
      currentParticipant: '나',
      canThrow: true
    });
  });

  it.each([
    ['CONSUME_ONLY', 'SPEND_ONLY'],
    ['ENTER_FIRST', 'PLACE_FIRST'],
    ['ENTER_LAST', 'PLACE_LAST_OUTER']
  ] as const)('maps noPiecesPolicy %s to %s in create request', (clientPolicy, wirePolicy) => {
    const gameSetup = setup('RETURN_TO_START', clientPolicy);
    let createdId = '';
    api.createGame(gameSetup).subscribe((game) => { createdId = game.id; });

    const request = http.expectOne('/api/games');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toMatchObject({
      teams: gameSetup.teams,
      piecesPerTeam: 2,
      backDoEnabled: true,
      noPiecesPolicy: wirePolicy,
      startBackDoPolicy: 'FIRST_SQUARE'
    });
    request.flush(wireGame());
    expect(createdId).toBe('game/1');
  });

  it.each([
    ['RETURN_TO_START', 'FIRST_SQUARE'],
    ['MOVE_TO_FIRST', 'FIRST_SQUARE'],
    ['MOVE_TO_LAST', 'LAST_BEFORE_START']
  ] as const)('maps startBackDoPolicy %s to %s in create request', (clientPolicy, wirePolicy) => {
    const gameSetup = setup(clientPolicy);
    let createdId = '';
    api.createGame(gameSetup).subscribe((game) => { createdId = game.id; });

    const request = http.expectOne('/api/games');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toMatchObject({
      teams: gameSetup.teams,
      piecesPerTeam: 2,
      backDoEnabled: true,
      noPiecesPolicy: 'SPEND_ONLY',
      startBackDoPolicy: wirePolicy
    });
    request.flush(wireGame());
    expect(createdId).toBe('game/1');
  });

  it('keeps the regular throw enabled after the final team-order toss without a bonus throw', () => {
    let game: GameState | undefined;
    api.createGame({ ...setup('MOVE_TO_LAST'), determineTeamOrder: true }).subscribe((value) => { game = value; });
    const request = http.expectOne('/api/games');
    expect(request.request.body.determineTeamOrder).toBe(true);
    request.flush({
      ...wireGame(),
      turnStage: 'TEAM_ORDER',
      determiningTeamOrder: true,
      teamOrderThrows: [{ teamId: 'T2', teamName: '홍팀', teamIndex: 1, inputIndex: 1, result: 'MO', faces: 'FFFF' }]
    });
    expect(game?.phase).toBe('ORDERING');
    expect(game?.turnStage).toBe('TEAM_ORDER');
    expect(game?.teamOrderThrows).toEqual([{ teamId: 'T2', teamName: '홍팀', teamIndex: 1, inputIndex: 1, result: 'MO', faces: 'FFFF' }]);

    let matchStarted: GameState | undefined;
    api.throw('game/1').subscribe((value) => { matchStarted = value; });
    http.expectOne('/api/games/game%2F1/throws').flush({
      game: { ...wireGame(), turnStage: 'THROW', canThrow: true },
      thrown: { result: 'GEOL', faces: 'BBBF' },
      extraThrowAvailable: false
    });
    expect(matchStarted?.phase).toBe('PLAYING');
    expect(matchStarted?.turnStage).toBe('THROW');
    expect(matchStarted?.canThrow).toBe(true);
  });

  it.each([2, 3, 4])('maps every server response through a %i-team order and match transition', (count) => {
    const results: ThrowResult[][] = [
      ['DO', 'MO'],
      ['DO', 'GEOL', 'MO'],
      ['DO', 'GAE', 'GEOL', 'MO']
    ];
    const round = results[count - 2];
    const requestSetup = orderingSetup(count);
    let game: GameState | undefined;
    api.createGame(requestSetup).subscribe((value) => { game = value; });
    const create = http.expectOne('/api/games');
    expect(create.request.body.determineTeamOrder).toBe(true);
    create.flush(teamOrderWireState(count, Array.from({ length: count }, (_, index) => index), 0, 'TEAM_ORDER', []));
    expect(game?.phase).toBe('ORDERING');

    const history: Array<{ teamId: string; teamName: string; teamIndex: number; inputIndex: number; result: ThrowResult; faces: string }> = [];
    let orderedIndices = Array.from({ length: count }, (_, index) => index);
    for (let index = 0; index < count; index++) {
      const teamIndex = index;
      const result = round[index];
      history.push({ teamId: `T${teamIndex + 1}`, teamName: `팀${teamIndex}`, teamIndex, inputIndex: teamIndex, result, faces: facesFor(result) });
      if (index === count - 1) orderedIndices = [...round.keys()].sort((a, b) => teamOrderScoreForTest(round[b]) - teamOrderScoreForTest(round[a]));
      const nextActive = index < count - 1 ? index + 1 : 0;
      api.throw('order-http').subscribe((value) => { game = value; });
      http.expectOne('/api/games/order-http/throws').flush({
        game: teamOrderWireState(count, orderedIndices, nextActive, index < count - 1 ? 'TEAM_ORDER' : 'THROW', history),
        thrown: { result, faces: facesFor(result) },
        extraThrowAvailable: false
      });
      expect(game?.phase).toBe(index < count - 1 ? 'ORDERING' : 'PLAYING');
      expect(game?.currentTeamId).toBe(game?.teams[nextActive]?.id);
    }
    expect(game?.teams.map((team) => team.name)).toEqual(orderedIndices.map((index) => `팀${index}`));
    expect(game?.teams.map((team) => team.color)).toEqual(orderedIndices.map((index) => (['blue', 'red', 'green', 'gold'] as const)[index]));
    expect(game?.teamOrderThrows).toHaveLength(count);
    expect(game?.canThrow).toBe(true);
  });

  it('maps a server tie rethrow to only the tied teams before match start', () => {
    const count = 3;
    const results: ThrowResult[] = ['DO', 'DO', 'MO', 'YUT', 'GEOL'];
    const activeTeams = [1, 2, 0, 1, 0];
    const history: Array<{ teamId: string; teamName: string; teamIndex: number; inputIndex: number; result: ThrowResult; faces: string }> = [];
    let game: GameState | undefined;
    api.createGame(orderingSetup(count)).subscribe((value) => { game = value; });
    http.expectOne('/api/games').flush(teamOrderWireState(count, [0, 1, 2], 0, 'TEAM_ORDER', []));
    for (let index = 0; index < results.length; index++) {
      const teamIndex = index < 3 ? index : index - 3;
      const result = results[index];
      history.push({ teamId: `T${teamIndex + 1}`, teamName: `팀${teamIndex}`, teamIndex, inputIndex: teamIndex, result, faces: facesFor(result) });
      const complete = index === results.length - 1;
      const order = complete ? [2, 0, 1] : [0, 1, 2];
      api.throw('tie-http').subscribe((value) => { game = value; });
      http.expectOne('/api/games/tie-http/throws').flush({
        game: teamOrderWireState(count, order, activeTeams[index], complete ? 'THROW' : 'TEAM_ORDER', history),
        thrown: { result, faces: facesFor(result) },
        extraThrowAvailable: false
      });
      expect(game?.phase).toBe(complete ? 'PLAYING' : 'ORDERING');
    }
    expect(game?.teamOrderThrows?.map((attempt) => attempt.teamName)).toEqual(['팀0', '팀1', '팀2', '팀0', '팀1']);
    expect(game?.teams.map((team) => team.name)).toEqual(['팀2', '팀0', '팀1']);
    expect(game?.teams.map((team) => team.color)).toEqual(['green', 'blue', 'red']);
    expect(game?.currentTeamId).toBe(game?.teams[0].id);
  });

  it('unwraps the Spring roll response and maps thrown and extraThrowAvailable', () => {
    let result: ReturnType<typeof api.throw> extends import('rxjs').Observable<infer T> ? T : never;
    api.throw('game/1').subscribe((game) => { result = game; });

    const request = http.expectOne('/api/games/game%2F1/throws');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({});
    request.flush({
      game: wireGame(),
      thrown: { result: 'YUT', faces: 'FFFF' },
      extraThrowAvailable: true
    });

    expect(result!.id).toBe('game/1');
    expect(result!.lastThrow).toBe('YUT');
    expect(result!.canThrow).toBe(true);
  });

  it.each([
    { status: 'PLAYING', phase: 'PLAYING', canThrow: false },
    { status: 'FINISHED', phase: 'FINISHED', canThrow: true }
  ] as const)('maps $status game and turn state without inventing a turn number', ({ status, phase, canThrow }) => {
    let game: ReturnType<typeof api.getGame> extends import('rxjs').Observable<infer T> ? T : never;
    api.getGame('g').subscribe((mapped) => { game = mapped; });

    http.expectOne('/api/games/g').flush({
      ...wireGame([
        { id: 'waiting', position: -1, finished: false },
        { id: 'sentinel', position: -2, finished: false },
        { id: 'flagged', position: 9, finished: true },
        { id: 'active', position: 7, finished: false }
      ]),
      status,
      activeTeam: 1,
      activeParticipant: '나',
      pendingResults: [{ result: 'BACK_DO', faces: 'BFFF' }, { result: 'YUT', faces: 'FFFF' }],
      canThrow
    });

    expect(game!.phase).toBe(phase);
    expect(game!.currentTeamId).toBe('team-1');
    expect(game!.currentParticipant).toBe('나');
    expect(game!.pendingResults).toEqual(['BACK_DO', 'YUT']);
    expect(game!.canThrow).toBe(canThrow);
    expect(game!.turnNumber).toBeUndefined();
    expect(game!.teams[0].pieces).toEqual([
      expect.objectContaining({ id: 'waiting', position: null, finished: false }),
      expect.objectContaining({ id: 'sentinel', position: null, finished: true }),
      expect.objectContaining({ id: 'flagged', position: null, finished: true }),
      expect.objectContaining({ id: 'active', position: 7, finished: false })
    ]);
  });

  it('flattens each server destination into a separately selectable move candidate', () => {
    let candidates: Array<{ pieceId: string; from?: number; destination: number | null; result: ThrowResult }> = [];
    api.getMoves('g', 'BACK_DO').subscribe((moves) => { candidates = moves; });

    const request = http.expectOne((candidate) => candidate.url === '/api/games/g/moves'
      && candidate.params.get('result') === 'BACK_DO');
    expect(request.request.method).toBe('GET');
    request.flush([{ pieceId: 'p1', from: 0, destination: 19, destinations: [19, 28], finishes: false }]);

    expect(candidates).toEqual([
      { pieceId: 'p1', pieceIds: ['p1'], pieceCount: 1, from: 0, destination: 19, captureCount: 0, finishes: false, result: 'BACK_DO' },
      { pieceId: 'p1', pieceIds: ['p1'], pieceCount: 1, from: 0, destination: 28, captureCount: 0, finishes: false, result: 'BACK_DO' }
    ]);
  });

  it('maps regular and BACK_DO capture counts onto their selected destinations', () => {
    let regular: Array<{ destination: number | null; captureCount?: number }> = [];
    api.getMoves('g', 'DO').subscribe((moves) => { regular = moves; });
    http.expectOne((request) => request.url === '/api/games/g/moves'
      && request.params.get('result') === 'DO').flush([
      { pieceId: 'p1', from: 1, destination: 2, finishes: false, captureCount: 2 }
    ]);
    expect(regular).toEqual([expect.objectContaining({ destination: 2, captureCount: 2 })]);

    let backward: Array<{ destination: number | null; captureCount?: number }> = [];
    api.getMoves('g', 'BACK_DO').subscribe((moves) => { backward = moves; });
    http.expectOne((request) => request.url === '/api/games/g/moves'
      && request.params.get('result') === 'BACK_DO').flush([
      {
        pieceId: 'p2', from: 22, destination: 21, destinations: [21, 26], finishes: false,
        captureCountsByDestination: { 21: 1, 26: 3 }
      }
    ]);
    expect(backward).toEqual([
      expect.objectContaining({ destination: 21, captureCount: 1 }),
      expect.objectContaining({ destination: 26, captureCount: 3 })
    ]);
  });

  it('maps a finishing server candidate to a null destination', () => {
    let candidates: Array<{ pieceId: string; destination: number | null; finishes?: boolean; result: ThrowResult }> = [];
    api.getMoves('g', 'MO').subscribe((moves) => { candidates = moves; });

    const request = http.expectOne((candidate) => candidate.url === '/api/games/g/moves'
      && candidate.params.get('result') === 'MO');
    request.flush([{ pieceId: 'p1', from: 28, destination: 0, finishes: true }]);

    expect(candidates).toEqual([
      { pieceId: 'p1', pieceIds: ['p1'], pieceCount: 1, from: 28, destination: null, captureCount: 0, finishes: true, result: 'MO' }
    ]);
  });

  it('sends move requests using the Spring destination contract', () => {
    let movedId = '';
    api.move('game/1', { pieceId: 'p1', destination: 28 }).subscribe((game) => { movedId = game.id; });

    const request = http.expectOne('/api/games/game%2F1/moves');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ pieceId: 'p1', destination: 28 });
    request.flush(wireGame());
    expect(movedId).toBe('game/1');
  });

  it('sends a finishing null destination as the Spring sentinel destination 0', () => {
    let movedId = '';
    api.move('game/1', { pieceId: 'p1', destination: null }).subscribe((game) => { movedId = game.id; });

    const request = http.expectOne('/api/games/game%2F1/moves');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ pieceId: 'p1', destination: 0 });
    request.flush(wireGame());
    expect(movedId).toBe('game/1');
  });
});

async function resolveMock<T>(observable: Observable<T>): Promise<T> {
  const response = firstValueFrom(observable);
  await vi.runAllTimersAsync();
  return response;
}

function parityWireGame(overrides: {
  activeTeam?: number;
  activeParticipant?: string;
  pendingResults?: ThrowResult[];
  selectedResult?: ThrowResult | null;
  canThrow?: boolean;
  piecePositions?: number[][];
  pieceTrails?: number[][][];
} = {}) {
  return {
    id: 'parity-game',
    activeTeam: overrides.activeTeam ?? 0,
    activeParticipant: overrides.activeParticipant ?? (overrides.activeTeam === 1 ? '나' : '가'),
    status: 'PLAYING',
    teams: [
      {
        name: '청팀', participants: ['가'], participantIndex: 0, rank: null,
        pieces: Array.from({ length: 2 }, (_, pieceIndex) => ({
          id: `T1-P${pieceIndex + 1}`,
          position: overrides.piecePositions?.[0]?.[pieceIndex] ?? -1,
          finished: false,
          trail: overrides.pieceTrails?.[0]?.[pieceIndex] ?? []
        }))
      },
      {
        name: '홍팀', participants: ['나'], participantIndex: 0, rank: null,
        pieces: Array.from({ length: 2 }, (_, pieceIndex) => ({
          id: `T2-P${pieceIndex + 1}`,
          position: overrides.piecePositions?.[1]?.[pieceIndex] ?? -1,
          finished: false,
          trail: overrides.pieceTrails?.[1]?.[pieceIndex] ?? []
        }))
      }
    ],
    pendingResults: (overrides.pendingResults ?? []).map((result) => ({ result, faces: 'BFFF' })),
    selectedResult: overrides.selectedResult ?? null,
    canThrow: overrides.canThrow ?? true
  };
}

function multiTeamMoveWire(teamCount: number, finishingIndex: number) {
  const gameFinished = finishingIndex === teamCount - 2;
  const activeTeam = gameFinished ? finishingIndex : finishingIndex + 1;
  const ranks = Array.from({ length: teamCount }, (_, index) => index <= finishingIndex ? index + 1
    : gameFinished && index === teamCount - 1 ? teamCount : null);
  return {
    id: 'multi-team',
    activeTeam,
    activeParticipant: `T${activeTeam}-P0`,
    status: gameFinished ? 'FINISHED' : 'PLAYING',
    teams: Array.from({ length: teamCount }, (_, teamIndex) => ({
      name: `팀${teamIndex}`,
      participants: [`T${teamIndex}-P0`, `T${teamIndex}-P1`],
      participantIndex: 0,
      rank: ranks[teamIndex],
      pieces: [0, 1].map((pieceIndex) => ({
        id: `T${teamIndex}-M${pieceIndex}`,
        position: teamIndex <= finishingIndex ? -2 : -1,
        finished: teamIndex <= finishingIndex,
        trail: teamIndex <= finishingIndex ? [28] : []
      }))
    })),
    pendingResults: [],
    selectedResult: null,
    canThrow: !gameFinished
  };
}

function normalizeState(state: GameState) {
  const currentTeam = state.teams.find((team) => team.id === state.currentTeamId);
  return {
    phase: state.phase,
    teams: state.teams.map((team) => ({
      name: team.name,
      participants: team.participants,
      participantIndex: team.participantIndex ?? 0,
      rank: team.rank ?? null,
      pieces: team.pieces.map(({ position, finished }) => ({ position, finished }))
    })),
    pendingResults: state.pendingResults,
    currentTeam: currentTeam?.name,
    currentParticipant: state.currentParticipant,
    winnerTeam: state.phase === 'FINISHED'
      ? state.teams.find((team) => team.id === state.winnerTeamId)?.name
      : undefined,
    canThrow: state.canThrow ?? false
  };
}

function fixedTurnState(teamCount: number): GameState {
  const teams = Array.from({ length: teamCount }, (_, teamIndex) => ({
    id: `team-${teamIndex}`,
    name: `팀${teamIndex}`,
    color: teamIndex === 0 ? 'blue' as const : 'red' as const,
    participants: [`T${teamIndex}-P0`, `T${teamIndex}-P1`],
    computerControlled: false,
    participantIndex: 0,
    rank: null,
    finishedCount: 0,
    pieces: [0, 1].map((pieceIndex) => ({
      id: `T${teamIndex}-M${pieceIndex}`,
      label: String(pieceIndex),
      position: null,
      finished: false
    }))
  }));
  return {
    id: `fixed-${teamCount}`,
    phase: 'PLAYING',
    teams,
    currentTeamId: 'team-0',
    currentParticipant: 'T0-P0',
    pendingResults: [],
    canThrow: false,
    turnStage: 'SELECT_RESULT'
  };
}

describe('MockGameApi deterministic stick rolling', () => {
  const combinations: Array<{ faces: string; result: ThrowResult }> = [
    { faces: 'FFFF', result: 'MO' },
    { faces: 'BFFF', result: 'DO' },
    { faces: 'FBFF', result: 'DO' },
    { faces: 'FFBF', result: 'DO' },
    { faces: 'FFFB', result: 'DO' },
    { faces: 'BBFF', result: 'GAE' },
    { faces: 'BFBF', result: 'GAE' },
    { faces: 'BFFB', result: 'GAE' },
    { faces: 'FBBF', result: 'GAE' },
    { faces: 'FBFB', result: 'GAE' },
    { faces: 'FFBB', result: 'GAE' },
    { faces: 'BBBF', result: 'GEOL' },
    { faces: 'BBFB', result: 'GEOL' },
    { faces: 'BFBB', result: 'GEOL' },
    { faces: 'FBBB', result: 'GEOL' },
    { faces: 'BBBB', result: 'YUT' }
  ];

  it.each([false, true])('classifies all 16 ordered faces with BACK_DO %s', (backDoEnabled) => {
    for (const combination of combinations) {
      const randomValues = [...combination.faces].map((face) => face === 'B' ? 0.1 : 0.9);
      const random = vi.fn(() => randomValues.shift()!);
      const rolled = rollSticks(random, backDoEnabled);
      const expectedResult = backDoEnabled && combination.faces === 'BFFF' ? 'BACK_DO' : combination.result;

      expect(rolled).toEqual({ faces: combination.faces, result: expectedResult });
      expect(random).toHaveBeenCalledTimes(4);
      expect(randomValues).toEqual([]);
    }
  });

  it('uses the injected random source in MockGameApi.throw', async () => {
    vi.useFakeTimers();
    const randomValues = [0.1, 0.9, 0.9, 0.9];
    const random = vi.fn(() => randomValues.shift()!);
    const mock = new MockGameApi(random);
    const game = await resolveMock(mock.createGame({
      teams: [{ name: '청팀', participants: ['가'], computerControlled: false }, { name: '홍팀', participants: ['나'], computerControlled: false }],
      piecesPerTeam: 2,
      backDoEnabled: true,
      noPiecesPolicy: 'ENTER_FIRST',
      startBackDoPolicy: 'RETURN_TO_START'
    }));

    const thrown = await resolveMock(mock.throw(game.id));

    expect(thrown.lastThrow).toBe('BACK_DO');
    expect(thrown.pendingResults).toEqual(['BACK_DO']);
    expect(random).toHaveBeenCalledTimes(4);
    expect(randomValues).toEqual([]);
  });

  it('stores YUT, YUT and GAE through the whole bonus chain before allowing one-at-a-time moves', async () => {
    vi.useFakeTimers();
    const rolls: ThrowResult[] = ['YUT', 'YUT', 'GAE'];
    const randomValues = rolls.flatMap((result) => facesFor(result).split('').map((face) => face === 'B' ? 0.1 : 0.9));
    const mock = new MockGameApi(() => randomValues.shift()!);
    const created = await resolveMock(mock.createGame({
      teams: [{ name: '청팀', participants: ['가'], computerControlled: false }, { name: '홍팀', participants: ['나'], computerControlled: false }],
      piecesPerTeam: 2, backDoEnabled: false, noPiecesPolicy: 'ENTER_FIRST', startBackDoPolicy: 'MOVE_TO_LAST'
    }));

    const first = await resolveMock(mock.throw(created.id));
    expect(first.turnStage).toBe('EXTRA_THROW');
    expect(first.pendingResults).toEqual(['YUT']);
    await expect(resolveMock(mock.selectResult(created.id, 'YUT'))).rejects.toThrow('추가 던지기를 마친 뒤');
    const second = await resolveMock(mock.throw(created.id));
    expect(second.turnStage).toBe('EXTRA_THROW');
    expect(second.pendingResults).toEqual(['YUT', 'YUT']);
    const final = await resolveMock(mock.throw(created.id));
    expect(final.turnStage).toBe('SELECT_RESULT');
    expect(final.pendingResults).toEqual(['YUT', 'YUT', 'GAE']);

    await resolveMock(mock.selectResult(created.id, 'YUT'));
    await expect(resolveMock(mock.selectResult(created.id, 'GAE'))).rejects.toThrow('현재 이동을 확정한 뒤');
    const firstMove = (await resolveMock(mock.getMoves(created.id, 'YUT')))[0];
    const afterFirst = await resolveMock(mock.move(created.id, { pieceId: firstMove.pieceId, destination: firstMove.destination }));
    expect(afterFirst.pendingResults).toEqual(['YUT', 'GAE']);
    expect(afterFirst.turnStage).toBe('SELECT_RESULT');
    await resolveMock(mock.selectResult(created.id, 'YUT'));
    const secondMove = (await resolveMock(mock.getMoves(created.id, 'YUT')))[0];
    const afterSecond = await resolveMock(mock.move(created.id, { pieceId: secondMove.pieceId, destination: secondMove.destination }));
    expect(afterSecond.pendingResults).toEqual(['GAE']);
    expect(afterSecond.turnStage).toBe('SELECT_RESULT');
    await resolveMock(mock.selectResult(created.id, 'GAE'));
    const finalMove = (await resolveMock(mock.getMoves(created.id, 'GAE')))[0];
    const completed = await resolveMock(mock.move(created.id, { pieceId: finalMove.pieceId, destination: finalMove.destination }));
    expect(completed.pendingResults).toEqual([]);
    expect(completed.currentTeamId).toBe('team-2');
  });

  it.each([
    { count: 2, results: ['DO', 'MO'] as ThrowResult[], ranking: ['팀1', '팀0'] },
    { count: 3, results: ['DO', 'GEOL', 'MO'] as ThrowResult[], ranking: ['팀2', '팀1', '팀0'] },
    { count: 4, results: ['DO', 'GAE', 'GEOL', 'MO'] as ThrowResult[], ranking: ['팀3', '팀2', '팀1', '팀0'] }
  ])('orders $count teams then enters the mock match', async ({ count, results, ranking }) => {
    vi.useFakeTimers();
    const randomValues = results.flatMap((result) => facesFor(result).split('').map((face) => face === 'B' ? 0.1 : 0.9));
    const mock = new MockGameApi(() => randomValues.shift()!);
    const created = await resolveMock(mock.createGame(orderingSetup(count)));
    expect(created.phase).toBe('ORDERING');
    expect(created.turnStage).toBe('TEAM_ORDER');
    expect(created.canThrow).toBe(true);
    expect(created.currentParticipant).toBe('참가자0');

    let state = created;
    for (let index = 0; index < count; index++) state = await resolveMock(mock.throw(created.id));

    expect(state.phase).toBe('PLAYING');
    expect(state.turnStage).toBe('THROW');
    expect(state.teams.map((team) => team.name)).toEqual(ranking);
    expect(state.teams.map((team) => team.orderRank)).toEqual(Array.from({ length: count }, (_, index) => index + 1));
    expect(state.teamOrderThrows?.map((attempt) => attempt.result)).toEqual(results);
    expect(state.currentParticipant).toBe(state.teams[0].participants[0]);
  });

  it('rethrows only tied teams and orders the completed tie before entering play', async () => {
    vi.useFakeTimers();
    const results: ThrowResult[] = ['DO', 'DO', 'MO', 'GEOL', 'YUT'];
    const randomValues = results.flatMap((result) => facesFor(result).split('').map((face) => face === 'B' ? 0.1 : 0.9));
    const mock = new MockGameApi(() => randomValues.shift()!);
    const created = await resolveMock(mock.createGame(orderingSetup(3)));
    for (let index = 0; index < 3; index++) await resolveMock(mock.throw(created.id));
    const tieBreaker = await resolveMock(mock.throw(created.id));
    expect(tieBreaker.phase).toBe('ORDERING');
    expect(tieBreaker.currentTeamId).toBe('team-2');
    expect(tieBreaker.currentParticipant).toBe('참가자1');
    expect(tieBreaker.teamOrderThrows).toHaveLength(4);

    const completed = await resolveMock(mock.throw(created.id));
    expect(completed.phase).toBe('PLAYING');
    expect(completed.teams.map((team) => team.name)).toEqual(['팀2', '팀1', '팀0']);
    expect(completed.teamOrderThrows).toHaveLength(5);
  });
});

function orderingSetup(count: number): GameSetup {
  return {
    teams: Array.from({ length: count }, (_, index) => ({ name: `팀${index}`, participants: [`참가자${index}`], computerControlled: false })),
    piecesPerTeam: 2,
    backDoEnabled: false,
    noPiecesPolicy: 'ENTER_FIRST',
    startBackDoPolicy: 'MOVE_TO_LAST',
    determineTeamOrder: true
  };
}

function facesFor(result: ThrowResult): string {
  return ({ DO: 'BFFF', BACK_DO: 'BFFF', GAE: 'BBFF', GEOL: 'BBBF', YUT: 'BBBB', MO: 'FFFF' } as const)[result];
}

function teamOrderScoreForTest(result: ThrowResult): number {
  return ({ MO: 5, YUT: 4, GEOL: 3, GAE: 2, DO: 1, BACK_DO: 1 } as const)[result];
}

function teamOrderWireState(
  count: number,
  orderedIndices: number[],
  activeTeam: number,
  turnStage: GameState['turnStage'],
  teamOrderThrows: Array<{ teamId: string; teamName: string; teamIndex: number; inputIndex: number; result: ThrowResult; faces: string }>
) {
  const teams = orderedIndices.map((inputIndex) => ({
    id: `T${inputIndex + 1}`,
    inputIndex,
    name: `팀${inputIndex}`,
    participants: [`참가자${inputIndex}`],
    participantIndex: 0,
    rank: null,
    pieces: []
  }));
  return {
    id: 'order-http',
    status: 'PLAYING',
    activeTeam,
    activeParticipant: teams[activeTeam]?.participants[0] ?? '',
    turnStage,
    determiningTeamOrder: turnStage === 'TEAM_ORDER',
    teamOrderThrows,
    teams,
    pendingResults: [],
    selectedResult: null,
    canThrow: turnStage !== 'TEAM_ORDER'
  };
}
