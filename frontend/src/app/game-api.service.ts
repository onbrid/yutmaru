import { Inject, Injectable, InjectionToken, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, of, throwError } from 'rxjs';
import { delay, map } from 'rxjs/operators';
import forwardMoveTable from '../../../shared/forward-move-table.json';
import {
  GameDevice, GameSetup, GameState, MoveCandidate, MoveRequest, PieceState, RESULT_STEPS, TeamColor,
  ExtraThrowReason, TeamOrderThrow, TeamState, ThrowResult
} from './game.model';

export interface GameApi {
  readonly mode: 'mock' | 'server';
  createGame(setup: GameSetup): Observable<GameState>;
  getGame(id: string): Observable<GameState>;
  join(id: string, teamId: string, name: string): Observable<GameState>;
  throw(id: string): Observable<GameState>;
  selectResult(id: string, result: ThrowResult): Observable<GameState>;
  getMoves(id: string, result: ThrowResult): Observable<MoveCandidate[]>;
  move(id: string, request: MoveRequest): Observable<GameState>;
  assignDevice(id: string, deviceId: string, teamId: string | null, participantIndex: number | null): Observable<GameState>;
}

export const GAME_API = new InjectionToken<GameApi>('GAME_API');
export type MockRandomSource = () => number;
export const MOCK_RANDOM_SOURCE = new InjectionToken<MockRandomSource>('MOCK_RANDOM_SOURCE', {
  providedIn: 'root',
  factory: () => Math.random
});
const API_ROOT = '/api/games';
const DEVICE_STORAGE_KEY = 'yutmaru.device-id';
let fallbackDeviceId: string | null = null;

export function persistentDeviceId(): string {
  if (typeof window !== 'undefined') {
    try {
      const existing = window.localStorage.getItem(DEVICE_STORAGE_KEY);
      if (existing) return existing;
      const created = newDeviceUuid();
      window.localStorage.setItem(DEVICE_STORAGE_KEY, created);
      return window.localStorage.getItem(DEVICE_STORAGE_KEY) ?? created;
    } catch { /* Keep the ID stable for this runtime when storage is unavailable. */ }
  }
  return fallbackDeviceId ??= newDeviceUuid();
}

function newDeviceUuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = [...bytes].map((value) => value.toString(16).padStart(2, '0')).join('');
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (char) => {
    const value = Math.floor(Math.random() * 16);
    return (char === 'x' ? value : (value & 0x3) | 0x8).toString(16);
  });
}
const TEAM_COLORS: readonly TeamColor[] = ['blue', 'red', 'green', 'gold'];
const COMPUTER_FINISH_VALUE = 1_000_000;
const COMPUTER_CAPTURE_BASE_VALUE = 7_000;
const COMPUTER_CAPTURE_PROGRESS_VALUE = 350;
const COMPUTER_CAPTURE_REENTRY_COST = 1_500;
const COMPUTER_CAPTURE_EXTRA_THROW_BONUS = 32_000;
const COMPUTER_MISSED_CAPTURE_PENALTY = 1.75;
const COMPUTER_CHASE_BONUS_PER_THROW = 650;
const COMPUTER_EXACT_PENDING_LIMIT = 4;
const COMPUTER_SEARCH_NODE_LIMIT = 120_000;
const COMPUTER_EXPOSURE_CACHE_LIMIT = 16_384;

interface ComputerSearchPlan {
  score: number;
  result: ThrowResult | null;
  move: MoveCandidate | null;
}

@Injectable()
export class HttpGameApi implements GameApi {
  readonly mode = 'server' as const;
  private readonly http = inject(HttpClient);
  private readonly knownVersions = new Map<string, number>();
  private commandSequence = 0;

  createGame(setup: GameSetup): Observable<GameState> {
    return this.http.post<GameWireState>(API_ROOT, toWireCreateRequest(setup), this.deviceOptions()).pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  getGame(id: string): Observable<GameState> {
    return this.http.get<GameWireState>(`${API_ROOT}/${encodeURIComponent(id)}`, this.deviceOptions()).pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  join(id: string, teamId: string, name: string): Observable<GameState> {
    return this.http.post<GameWireState>(`${this.gameUrl(id)}/join`, { teamId, name }, this.deviceOptions())
      .pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  throw(id: string): Observable<GameState> {
    return this.http.post<RollWireResponse>(`${this.gameUrl(id)}/throws`, {}, this.commandOptions(id)).pipe(
      map(({ game, thrown, extraThrowAvailable }) => {
        // Team-order tosses never grant a bonus throw, but the final toss can
        // still leave the nested game ready for the first regular throw.
        const canThrow = extraThrowAvailable || game.canThrow;
        return this.remember({
          ...fromWireState(game),
          lastThrow: thrown?.result,
          lastThrowFaces: thrown?.faces,
          canThrow,
          extraThrowReason: game.turnStage !== 'TEAM_ORDER' && !game.determiningTeamOrder
            && canThrow && (thrown?.result === 'YUT' || thrown?.result === 'MO') ? 'YUT_MO' : null
        });
      })
    );
  }

  selectResult(id: string, result: ThrowResult): Observable<GameState> {
    return this.http.post<GameWireState>(`${this.gameUrl(id)}/result`, { result }, this.commandOptions(id))
      .pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  getMoves(id: string, result: ThrowResult): Observable<MoveCandidate[]> {
    return this.http.get<WireMoveCandidate[]>(`${this.gameUrl(id)}/moves`, { ...this.deviceOptions(), params: { result } }).pipe(
      map((moves) => moves.flatMap((move) => {
        const destinations = move.finishes
          ? [move.destination]
          : move.destinations?.length ? move.destinations : [move.destination];
        return destinations.map((destination) => ({
          pieceId: move.pieceId,
          pieceIds: move.pieceIds ?? [move.pieceId],
          pieceCount: move.pieceCount ?? move.pieceIds?.length ?? 1,
          from: move.from,
          destination: move.finishes ? null : destination,
          captureCount: move.captureCountsByDestination?.[destination] ?? move.captureCount ?? 0,
          finishes: move.finishes,
          result
        }));
      }))
    );
  }

  move(id: string, request: MoveRequest): Observable<GameState> {
    return this.http.post<GameWireState>(`${this.gameUrl(id)}/moves`, {
      pieceId: request.pieceId,
      destination: request.destination === null ? 0 : request.destination
    }, this.commandOptions(id)).pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  assignDevice(id: string, deviceId: string, teamId: string | null, participantIndex: number | null): Observable<GameState> {
    const assignment = teamId === null ? null : { teamId, participantIndex };
    return this.http.put<GameWireState>(`${this.gameUrl(id)}/devices/${encodeURIComponent(deviceId)}/assignment`, assignment, this.deviceOptions())
      .pipe(map((wire) => this.remember(fromWireState(wire))));
  }

  private remember(game: GameState): GameState {
    const currentVersion = this.knownVersions.get(game.id);
    if (Number.isSafeInteger(game.version) && game.version! >= 0
      && (currentVersion === undefined || game.version! >= currentVersion)) {
      this.knownVersions.set(game.id, game.version!);
    }
    return game;
  }

  private deviceOptions(): { headers: Record<string, string> } {
    return { headers: { 'X-Yutmaru-Device-Id': persistentDeviceId() } };
  }

  private commandOptions(id: string): { headers: Record<string, string> } {
    const version = this.knownVersions.get(id);
    if (version === undefined) return this.deviceOptions();
    return {
      headers: {
        ...this.deviceOptions().headers,
        'If-Match': `"v${version}"`,
        'Idempotency-Key': this.newIdempotencyKey()
      }
    };
  }

  private newIdempotencyKey(): string {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
    this.commandSequence += 1;
    return `ym-${Date.now().toString(36)}-${this.commandSequence.toString(36)}-${Math.random().toString(36).slice(2)}`;
  }

  private gameUrl(id: string): string {
    return `${API_ROOT}/${encodeURIComponent(id)}`;
  }
}

interface GameWireState {
  id: string;
  version?: number;
  activeTeam: number | null;
  activeParticipant: string | null;
  status: string;
  lobbyFull?: boolean;
  teams: Array<{
    id?: string;
    inputIndex?: number;
    name: string;
    participants: string[];
    participantCapacity?: number;
    computerControlled?: boolean;
    participantIndex: number;
    rank: number | null;
    pieces: Array<{ id: string; position: number; finished: boolean; trail: number[] }>;
  }>;
  pendingResults: Array<{ result: ThrowResult; faces: string }> | null;
  selectedResult: ThrowResult | null;
  canThrow: boolean;
  extraThrowReason?: ExtraThrowReason | null;
  turnStage?: GameState['turnStage'];
  determiningTeamOrder?: boolean;
  teamOrderThrows?: TeamOrderThrow[];
  determinedTeamOrder?: number[];
  devices?: GameDevice[];
  deviceRoster?: GameDevice[];
}

interface RollWireResponse {
  game: GameWireState;
  thrown: { result: ThrowResult; faces: string } | null;
  extraThrowAvailable: boolean;
}

interface WireMoveCandidate {
  pieceId: string;
  pieceIds?: string[];
  pieceCount?: number;
  from: number;
  destination: number;
  destinations?: number[];
  captureCount?: number;
  captureCountsByDestination?: Record<number, number>;
  finishes: boolean;
}

function fromWireState(wire: GameWireState): GameState {
  const teams: TeamState[] = (wire.teams ?? []).map((team, teamIndex) => ({
    id: team.id ?? `team-${teamIndex}`,
    name: team.name,
    color: TEAM_COLORS[originalTeamIndex(team, teamIndex) % TEAM_COLORS.length],
    participants: team.computerControlled ? ['컴퓨터'] : team.participants,
    participantCapacity: team.participantCapacity,
    computerControlled: team.computerControlled ?? false,
    participantIndex: team.participantIndex,
    rank: team.rank,
    finishedCount: team.pieces.filter((piece) => piece.finished || piece.position === -2).length,
    pieces: team.pieces.map((piece, pieceIndex): PieceState => ({
      id: piece.id,
      label: String.fromCharCode(65 + pieceIndex),
      position: piece.finished || piece.position === -2 || piece.position < 0 ? null : piece.position,
      finished: piece.finished || piece.position === -2,
      trail: piece.trail
    }))
  }));
  const phase = wire.status === 'LOBBY' ? 'LOBBY' : wire.status === 'FINISHED' ? 'FINISHED'
    : wire.turnStage === 'TEAM_ORDER' ? 'ORDERING' : 'PLAYING';
  const activeTeam = typeof wire.activeTeam === 'number' && Number.isInteger(wire.activeTeam)
    && wire.activeTeam >= 0 && wire.activeTeam < teams.length
    ? wire.activeTeam : null;
  const currentTeam = activeTeam === null ? undefined : teams[activeTeam];
  const lastTeamOrderThrow = wire.teamOrderThrows?.[wire.teamOrderThrows.length - 1];
  const lastPendingThrow = wire.pendingResults?.[wire.pendingResults.length - 1];
  const lastThrow = wire.determiningTeamOrder ? lastTeamOrderThrow : lastPendingThrow;
  return {
    id: wire.id,
    version: wire.version,
    phase,
    lobbyFull: wire.lobbyFull ?? (phase === 'LOBBY' && teams.length > 0 && teams.every((team) =>
      team.computerControlled || ((team.participantCapacity ?? team.participants.length) > 0
        && team.participants.filter((name) => name.trim()).length >= (team.participantCapacity ?? team.participants.length)))),
    teams,
    currentTeamId: currentTeam?.id ?? '',
    currentParticipant: wire.activeParticipant ?? '',
    pendingResults: (wire.pendingResults ?? []).map((item) => item.result),
    lastThrow: lastThrow?.result,
    lastThrowFaces: lastThrow?.faces,
    selectedResult: wire.selectedResult,
    extraThrowReason: wire.turnStage === 'TEAM_ORDER' || wire.determiningTeamOrder
      ? null : wire.extraThrowReason ?? null,
    winnerTeamId: phase === 'FINISHED' ? teams.find((team) => team.rank === 1)?.id : undefined,
    canThrow: wire.canThrow ?? false,
    turnStage: wire.turnStage ?? (phase === 'FINISHED' ? 'FINISHED' : 'THROW'),
    teamOrderThrows: wire.teamOrderThrows ?? [],
    devices: wire.devices ?? wire.deviceRoster ?? []
  };
}

function originalTeamIndex(team: { id?: string; inputIndex?: number }, fallback: number): number {
  if (Number.isInteger(team.inputIndex) && team.inputIndex! >= 0 && team.inputIndex! < TEAM_COLORS.length) return team.inputIndex!;
  const idMatch = /^T(\d+)$/i.exec(team.id ?? '');
  const teamNumber = idMatch ? Number(idMatch[1]) : 0;
  return teamNumber > 0 ? teamNumber - 1 : fallback;
}

function toWireCreateRequest(setup: GameSetup) {
  const noPiecesPolicy: Record<GameSetup['noPiecesPolicy'], string> = {
    CONSUME_ONLY: 'SPEND_ONLY',
    ENTER_FIRST: 'PLACE_FIRST',
    ENTER_LAST: 'PLACE_LAST_OUTER'
  };
  const startBackDoPolicy: Record<GameSetup['startBackDoPolicy'], string> = {
    RETURN_TO_START: 'FIRST_SQUARE',
    MOVE_TO_FIRST: 'FIRST_SQUARE',
    MOVE_TO_LAST: 'LAST_BEFORE_START'
  };
  return {
    ...setup,
    teams: setup.teams.map((team) => ({
      ...team,
      participants: team.computerControlled ? ['컴퓨터'] : team.participants,
      computerControlled: team.computerControlled ?? false
    })),
    determineTeamOrder: setup.determineTeamOrder ?? false,
    noPiecesPolicy: noPiecesPolicy[setup.noPiecesPolicy],
    startBackDoPolicy: startBackDoPolicy[setup.startBackDoPolicy]
  };
}

@Injectable()
export class MockGameApi implements GameApi {
  readonly mode = 'mock' as const;
  private state: GameState | null = null;
  private candidates: MoveCandidate[] = [];
  private readonly computerProgress = new Map<number, number>();
  private readonly computerDistance = new Map<string, number>();
  private backDoEnabled = false;
  private noPiecesPolicy: GameSetup['noPiecesPolicy'] = 'ENTER_FIRST';
  private startBackDoPolicy: GameSetup['startBackDoPolicy'] = 'MOVE_TO_LAST';
  private ordering = false;
  private orderingResults: Array<ThrowResult | null> = [];
  private orderingGroups: number[][] = [];
  private orderedTeamIndices: number[] = [];
  private orderThrows: TeamOrderThrow[] = [];

  constructor(@Inject(MOCK_RANDOM_SOURCE) private readonly randomSource: MockRandomSource = Math.random) {}

  assignDevice(_id: string, _deviceId: string, _teamId: string | null, _participantIndex: number | null): Observable<GameState> {
    return this.state ? this.emitState() : this.notFound();
  }

  createGame(setup: GameSetup): Observable<GameState> {
    this.computerPlannedMove = null;
    this.backDoEnabled = setup.backDoEnabled;
    this.noPiecesPolicy = setup.noPiecesPolicy;
    this.startBackDoPolicy = setup.startBackDoPolicy;
    this.ordering = setup.determineTeamOrder === true;
    this.orderingResults = setup.teams.map(() => null);
    this.orderingGroups = [setup.teams.map((_, index) => index)];
    this.orderedTeamIndices = [];
    this.orderThrows = [];
    this.state = {
      id: `local-${Date.now()}`,
      phase: this.ordering ? 'ORDERING' : 'PLAYING',
      teams: setup.teams.map((team, teamIndex) => ({
        id: `team-${teamIndex + 1}`,
        name: team.name,
        color: TEAM_COLORS[teamIndex % TEAM_COLORS.length],
        participants: team.computerControlled ? ['컴퓨터'] : team.participants,
        computerControlled: team.computerControlled,
        participantIndex: 0,
        rank: null,
        finishedCount: 0,
        pieces: Array.from({ length: setup.piecesPerTeam }, (_, pieceIndex) => ({
          id: `team-${teamIndex + 1}-piece-${pieceIndex + 1}`,
          label: String.fromCharCode(65 + pieceIndex),
          position: null,
          finished: false
        }))
      })),
      currentTeamId: 'team-1',
      currentParticipant: setup.teams[0].computerControlled ? '컴퓨터' : setup.teams[0].participants[0],
      pendingResults: [],
      extraThrowReason: null,
      canThrow: !this.ordering,
      turnStage: this.ordering ? 'TEAM_ORDER' : 'THROW',
      teamOrderThrows: [],
      turnNumber: 1
    };
    if (this.ordering) this.setOrderingActor();
    return this.emitState();
  }

  getGame(id: string): Observable<GameState> {
    if (!this.state || this.state.id !== id) return this.notFound();
    this.advanceComputerOneStep();
    return this.emitState();
  }

  join(_id: string, _teamId: string, _name: string): Observable<GameState> {
    return this.state ? this.emitState() : this.notFound();
  }

  private advanceComputerOneStep(): void {
    const state = this.state;
    const team = state?.teams.find((item) => item.id === state.currentTeamId);
    if (!state || !team?.computerControlled || state.phase === 'FINISHED') return;

    if (state.phase === 'ORDERING' && state.turnStage === 'TEAM_ORDER') {
      const { result, faces } = rollSticks(this.randomSource, this.backDoEnabled);
      this.throwForTeamOrder(state, result, faces);
      return;
    }
    if (state.turnStage === 'THROW' || state.turnStage === 'EXTRA_THROW') {
      this.throw(state.id);
      return;
    }
    if (state.turnStage === 'SELECT_RESULT') {
      const plan = this.planComputerTurn(state);
      if (!plan) return;
      const candidates = this.buildCandidates(state, plan.result);
      if (!candidates.length) {
        this.computerPlannedMove = null;
        state.pendingResults.splice(state.pendingResults.indexOf(plan.result), 1);
        state.selectedResult = null;
        const transitioned = transitionAfterMove(state, team.id, state.pendingResults.length === 0);
        const finished = transitioned.phase === 'FINISHED';
        Object.assign(state, transitioned);
        state.canThrow = !finished && state.pendingResults.length === 0;
        state.turnStage = finished ? 'FINISHED' : state.canThrow ? 'THROW' : 'SELECT_RESULT';
        state.extraThrowReason = null;
        return;
      }
      this.candidates = candidates;
      this.computerPlannedMove = plan.move;
      state.selectedResult = plan.result;
      state.turnStage = 'MOVE';
      state.canThrow = false;
      return;
    }
    if (state.turnStage === 'MOVE') {
      const candidate = this.candidates.find((move) => move.pieceId === this.computerPlannedMove?.pieceId
          && move.destination === this.computerPlannedMove?.destination)
        ?? this.candidates
        .map((move) => ({ move, score: this.scoreComputerMove(state, move) }))
        .sort((a, b) => b.score - a.score)[0]?.move;
      this.computerPlannedMove = null;
      if (candidate) this.move(state.id, { pieceId: candidate.pieceId, destination: candidate.destination });
    }
  }

  private computerPlannedMove: MoveCandidate | null = null;

  private scoreComputerMove(state: GameState, candidate: MoveCandidate): number {
    if (candidate.pieceId === 'SPEND_BACK_DO') return -100;
    const simulated = this.simulateComputerMove(state, candidate);
    if (!simulated) return -100;
    const remaining = [...state.pendingResults];
    const consumedIndex = remaining.indexOf(candidate.result);
    if (consumedIndex >= 0) remaining.splice(consumedIndex, 1);
    const baseScore = this.scoreComputerMoveWithoutRisk(state, candidate);
    const memo = new Map<string, ComputerSearchPlan>();
    const exposureMemo = new Map<string, number>();
    const continuation = this.searchPendingResults(simulated, remaining, memo, exposureMemo, { visited: 0 });
    return baseScore + continuation.score;
  }

  private planComputerTurn(state: GameState): { result: ThrowResult; move: MoveCandidate | null } | null {
    const results = [...state.pendingResults];
    if (!results.length) return null;
    const memo = new Map<string, ComputerSearchPlan>();
    const exposureMemo = new Map<string, number>();
    const plan = this.searchPendingResults(state, results, memo, exposureMemo, { visited: 0 });
    return plan.result ? { result: plan.result, move: plan.move } : null;
  }

  private searchPendingResults(
    state: GameState,
    remaining: ThrowResult[],
    memo: Map<string, ComputerSearchPlan>,
    exposureMemo: Map<string, number>,
    budget: { visited: number }
  ): ComputerSearchPlan {
    if (state.phase === 'FINISHED' || !remaining.length) {
      const team = state.teams.find((item) => item.id === state.currentTeamId);
      if (!team || state.phase === 'FINISHED') return { score: 0, result: null, move: null };
      const boardKey = this.computerBoardKey(state);
      let exposure = exposureMemo.get(boardKey);
      if (exposure === undefined) {
        exposure = Math.round(this.computerCaptureExposure(state, team.id) * this.riskConservatism(state, team.id));
        if (exposureMemo.size < COMPUTER_EXPOSURE_CACHE_LIMIT) exposureMemo.set(boardKey, exposure);
      }
      // This terminal exposure already prices every isolated piece by its own capture chance and loss.
      // A separate unproductive-spread surcharge would charge that same exposure a second time.
      return { score: -exposure, result: null, move: null };
    }

    if (remaining.length > COMPUTER_EXACT_PENDING_LIMIT || budget.visited >= COMPUTER_SEARCH_NODE_LIMIT) {
      return this.greedyPendingPlan(state, remaining, exposureMemo);
    }

    const key = `${this.computerBoardKey(state)}|${[...remaining].sort().join(',')}`;
    const cached = memo.get(key);
    if (cached) return cached;
    budget.visited += 1;

    let best: ComputerSearchPlan = {
      score: Number.NEGATIVE_INFINITY, result: null, move: null
    };
    const distinctResults = [...new Set(remaining)];
    for (const result of distinctResults) {
      const nextRemaining = [...remaining];
      nextRemaining.splice(nextRemaining.indexOf(result), 1);
      const candidates = this.buildCandidates(state, result).filter((candidate) => candidate.pieceId !== 'SPEND_BACK_DO');
      if (!candidates.length) {
        const continuation = this.searchPendingResults(state, nextRemaining, memo, exposureMemo, budget);
        const total = continuation.score;
        if (total > best.score) best = { score: total, result, move: null };
        continue;
      }

      const equivalentBoards = new Set<string>();
      for (const candidate of candidates) {
        const nextState = this.simulateComputerMove(state, candidate);
        if (!nextState) continue;
        const resultingBoard = this.computerBoardKey(nextState);
        if (equivalentBoards.has(resultingBoard)) continue;
        equivalentBoards.add(resultingBoard);
        const moveScore = this.scoreComputerMoveWithoutRisk(state, candidate);
        const continuation = this.searchPendingResults(nextState, nextRemaining, memo, exposureMemo, budget);
        const total = moveScore + continuation.score;
        if (total > best.score) {
          best = { score: total, result, move: candidate };
        }
      }
    }
    if (!Number.isFinite(best.score)) best = { score: 0, result: null, move: null };
    memo.set(key, best);
    return best;
  }

  private greedyPendingPlan(
    initialState: GameState,
    initialResults: ThrowResult[],
    exposureMemo: Map<string, number>
  ): ComputerSearchPlan {
    let state = initialState;
    let remaining = [...initialResults];
    let score = 0;
    let firstResult: ThrowResult | null = null;
    let firstMove: MoveCandidate | null = null;

    while (remaining.length && state.phase !== 'FINISHED') {
      let bestMove: { result: ThrowResult; candidate: MoveCandidate; score: number } | null = null;
      let firstUnplayable: ThrowResult | null = null;
      for (const result of new Set(remaining)) {
        const candidates = this.buildCandidates(state, result).filter((candidate) => candidate.pieceId !== 'SPEND_BACK_DO');
        if (!candidates.length) {
          firstUnplayable ??= result;
          continue;
        }
        for (const candidate of candidates) {
          const candidateScore = this.scoreComputerMoveWithoutRisk(state, candidate);
          if (!bestMove || candidateScore > bestMove.score) bestMove = { result, candidate, score: candidateScore };
        }
      }
      const best = bestMove ?? (firstUnplayable ? { result: firstUnplayable, candidate: null, score: 0 } : null);
      if (!best) break;
      const consumedIndex = remaining.indexOf(best.result);
      if (consumedIndex >= 0) remaining.splice(consumedIndex, 1);
      if (firstResult === null) {
        firstResult = best.result;
        firstMove = best.candidate;
      }
      score += best.score;
      if (best.candidate) {
        const next = this.simulateComputerMove(state, best.candidate);
        if (next) state = next;
      }
    }

    const team = state.teams.find((item) => item.id === state.currentTeamId);
    if (team && state.phase !== 'FINISHED') {
      const boardKey = this.computerBoardKey(state);
      let exposure = exposureMemo.get(boardKey);
      if (exposure === undefined) {
        exposure = Math.round(this.computerCaptureExposure(state, team.id) * this.riskConservatism(state, team.id));
        if (exposureMemo.size < COMPUTER_EXPOSURE_CACHE_LIMIT) exposureMemo.set(boardKey, exposure);
      }
      score -= exposure;
    }
    return { score, result: firstResult, move: firstMove };
  }

  private computerBoardKey(state: GameState): string {
    return state.teams.map((team) => `${team.id}:${team.rank ?? '-'}:${team.pieces.map((piece) =>
      `${piece.position ?? 'x'}${piece.finished ? 'f' : ''}[${(piece.trail ?? []).join('.')}]`).join(';')}`).join('|');
  }

  private scoreComputerMoveWithoutRisk(state: GameState, candidate: MoveCandidate): number {
    if (candidate.pieceId === 'SPEND_BACK_DO') return 0;
    const team = state.teams.find((item) => item.id === state.currentTeamId);
    const piece = team?.pieces.find((item) => item.id === candidate.pieceId);
    if (!team || !piece) return -100;

    const movingPieces = piece.position === null
      ? [piece]
      : team.pieces.filter((member) => !member.finished && member.position === piece.position);
    const pieceCount = movingPieces.length;
    const priorProgress = piece.position === null ? 0 : this.positionProgress(piece.position);
    const destinationProgress = candidate.destination === null ? 20 : this.positionProgress(candidate.destination);
    const progressScale = this.progressUrgency(state, team.id);
    let score = candidate.finishes || candidate.destination === null
      ? COMPUTER_FINISH_VALUE * pieceCount
      : (destinationProgress - priorProgress) * 1_000 * pieceCount * progressScale;
    const piecesAlreadyAtDestination = candidate.destination === null ? 0 : team.pieces
      .filter((member) => !member.finished && member.position === candidate.destination).length;
    const joinedPieces = Math.max(0, piecesAlreadyAtDestination
      - (piece.position === candidate.destination ? pieceCount : 0));
    score += Math.max(0, pieceCount - 1) * 160 + joinedPieces * 260;

    score += this.captureValueForCandidate(state, candidate);
    score += this.captureExtraThrowBonus(state, candidate);

    const bestCaptureForResult = this.buildCandidates(state, candidate.result)
      .reduce((best, alternative) => Math.max(best, this.capturePriorityValue(state, alternative)), 0);
    const missedCaptureValue = Math.max(0, bestCaptureForResult - this.capturePriorityValue(state, candidate));
    score -= Math.round(missedCaptureValue * COMPUTER_MISSED_CAPTURE_PENALTY);
    score += this.chaseAndOvertakeAdjustment(state, candidate, team, piece.position);

    return score;
  }

  private captureValueForCandidate(state: GameState, candidate: MoveCandidate): number {
    if (candidate.destination === null || candidate.pieceId === 'SPEND_BACK_DO') return 0;
    const attacker = state.teams.find((team) => team.id === state.currentTeamId);
    if (!attacker) return 0;
    return state.teams.filter((team) => team.id !== attacker.id)
      .flatMap((team) => team.pieces.map((piece) => ({ team, piece })))
      .filter(({ piece }) => !piece.finished && piece.position === candidate.destination)
      .reduce((sum, { team, piece }) => sum + (COMPUTER_CAPTURE_BASE_VALUE
        + this.positionProgress(piece.position!) * COMPUTER_CAPTURE_PROGRESS_VALUE)
        * this.captureUrgency(state, attacker, team, piece)
        + (team.pieces.filter((member) => !member.finished).length === 1 ? 8_000 : 0), 0);
  }

  private capturePriorityValue(state: GameState, candidate: MoveCandidate): number {
    return this.captureValueForCandidate(state, candidate) + this.captureExtraThrowBonus(state, candidate);
  }

  private captureExtraThrowBonus(state: GameState, candidate: MoveCandidate): number {
    if (candidate.result === 'YUT' || candidate.result === 'MO'
        || this.captureCountFor(state, candidate) === 0) return 0;
    return COMPUTER_CAPTURE_EXTRA_THROW_BONUS;
  }

  private teamRaceProgress(state: GameState, team: TeamState): number {
    return team.finishedCount * 20 + team.pieces
      .filter((piece) => !piece.finished && piece.position !== null)
      .reduce((sum, piece) => sum + this.positionProgress(piece.position!), 0);
  }

  private raceGap(state: GameState, team: TeamState): number {
    const strongestOpponent = Math.max(0, ...state.teams
      .filter((other) => other.id !== team.id && other.rank == null)
      .map((other) => this.teamRaceProgress(state, other)));
    const capacity = Math.max(1, team.pieces.length * 20);
    return Math.max(-1, Math.min(1, (this.teamRaceProgress(state, team) - strongestOpponent) / capacity));
  }

  private captureUrgency(state: GameState, attacker: TeamState, targetTeam: TeamState, targetPiece: PieceState): number {
    const attackerProgress = this.teamRaceProgress(state, attacker);
    const targetProgress = this.teamRaceProgress(state, targetTeam);
    const leaderProgress = Math.max(0, ...state.teams.filter((team) => team.rank == null)
      .map((team) => this.teamRaceProgress(state, team)));
    const capacity = Math.max(1, attacker.pieces.length * 20);
    const attackerDeficit = Math.max(0, Math.min(1, (leaderProgress - attackerProgress) / capacity));
    const targetLead = Math.max(0, Math.min(1, (targetProgress - attackerProgress) / capacity));
    const targetIsLeader = targetProgress >= leaderProgress - 1;
    const targetNearFinish = this.positionProgress(targetPiece.position!) / 20;
    return 1 + 0.5 * attackerDeficit + 0.55 * targetLead
      + targetNearFinish * (targetIsLeader ? 0.4 : 0.15);
  }

  private progressUrgency(state: GameState, teamId: string): number {
    const team = state.teams.find((item) => item.id === teamId);
    if (!team) return 1;
    const gap = this.raceGap(state, team);
    return gap < 0 ? 1 - Math.min(0.3, -gap * 0.3) : 1 + Math.min(0.18, gap * 0.18);
  }

  private riskConservatism(state: GameState, teamId: string): number {
    const team = state.teams.find((item) => item.id === teamId);
    if (!team) return 1;
    return 1 + Math.max(-0.15, Math.min(0.2, this.raceGap(state, team) * 0.2));
  }

  private chaseAndOvertakeAdjustment(
    state: GameState,
    candidate: MoveCandidate,
    team: TeamState,
    origin: number | null
  ): number {
    if (candidate.destination === null) return 0;
    const opponents = state.teams
      .filter((otherTeam) => otherTeam.id !== team.id && otherTeam.rank == null)
      .flatMap((otherTeam) => otherTeam.pieces)
      .filter((piece) => !piece.finished && piece.position !== null);
    if (!opponents.length) return 0;

    const passed = opponents.filter((piece) => piece.position !== candidate.destination
      && candidate.path?.includes(piece.position!));
    if (passed.length) {
      const alternatives = this.buildCandidates(state, candidate.result);
      const hasSafeAlternative = alternatives.some((alternative) => {
        if (alternative.pieceId === 'SPEND_BACK_DO') return false;
        return !opponents.some((piece) => piece.position !== alternative.destination
          && alternative.path?.includes(piece.position!));
      });
      if (hasSafeAlternative) {
        const missedOpportunity = passed.reduce((sum, target) => {
          const targetTeam = state.teams.find((otherTeam) => otherTeam.pieces.includes(target));
          if (!targetTeam) return sum;
          const captureValue = (COMPUTER_CAPTURE_BASE_VALUE
            + this.positionProgress(target.position!) * COMPUTER_CAPTURE_PROGRESS_VALUE)
            * this.captureUrgency(state, team, targetTeam, target);
          const distanceLost = this.throwsBetween(candidate.destination!, target.position!)
            - this.throwsBetween(origin ?? 0, target.position!);
          return sum + Math.max(18_000, captureValue * 1.75
            + Math.max(0, distanceLost) * COMPUTER_CHASE_BONUS_PER_THROW);
        }, 0);
        return -missedOpportunity;
      }
    }

    const from = origin ?? 0;
    const urgency = 1 + Math.max(0, -this.raceGap(state, team)) * 0.8;
    return opponents.reduce((best, targetPiece) => {
      const targetTeam = state.teams.find((otherTeam) => otherTeam.pieces.includes(targetPiece));
      if (!targetTeam) return best;
      const before = this.throwsBetween(from, targetPiece.position!);
      const after = this.throwsBetween(candidate.destination!, targetPiece.position!);
      if (!Number.isFinite(before) || !Number.isFinite(after) || after >= before) return best;
      const targetPriority = this.captureUrgency(state, team, targetTeam, targetPiece);
      return Math.max(best, Math.min(4_000,
        (before - after) * COMPUTER_CHASE_BONUS_PER_THROW * urgency * targetPriority));
    }, 0);
  }

  private throwsBetween(from: number, target: number): number {
    if (from === target) return 0;
    const key = `${from}:${target}`;
    const cached = this.computerDistance.get(key);
    if (cached !== undefined) return cached;
    const distances = Array<number>(29).fill(Number.POSITIVE_INFINITY);
    const queue = [from];
    distances[from] = 0;
    for (let index = 0; index < queue.length; index++) {
      const position = queue[index];
      for (const result of FORWARD_RESULTS) {
        const destination = forwardDestination(position, result);
        if (destination === null || distances[destination] <= distances[position] + 1) continue;
        distances[destination] = distances[position] + 1;
        if (destination === target) {
          this.computerDistance.set(key, distances[destination]);
          return distances[destination];
        }
        queue.push(destination);
      }
    }
    this.computerDistance.set(key, distances[target]);
    return distances[target];
  }

  private simulateComputerMove(state: GameState, candidate: MoveCandidate): GameState | null {
    if (candidate.pieceId === 'SPEND_BACK_DO') return null;
    const simulated = structuredClone(state);
    const team = simulated.teams.find((item) => item.id === simulated.currentTeamId);
    const piece = team?.pieces.find((item) => item.id === candidate.pieceId);
    if (!team || !piece) return null;
    const movingPieces = piece.position === null
      ? [piece]
      : team.pieces.filter((member) => !member.finished && member.position === piece.position);
    for (const member of movingPieces) {
      if (candidate.result === 'BACK_DO' && candidate.destination !== null) {
        if (member.position === null) member.trail = [...(member.trail ?? []), candidate.destination];
        else recordBackward(member, candidate.destination);
      } else if (candidate.result !== 'BACK_DO') {
        member.trail = [...(member.trail ?? []), ...(candidate.path ?? [])];
      }
      member.position = candidate.destination;
      member.finished = candidate.destination === null;
      if (member.finished) team.finishedCount += 1;
    }
    if (candidate.destination !== null) {
      for (const opponent of simulated.teams.filter((item) => item.id !== team.id)) {
        for (const other of opponent.pieces) {
          if (!other.finished && other.position === candidate.destination) {
            other.position = null;
            other.trail = [];
          }
        }
      }
    }
    if (team.rank == null && team.finishedCount === team.pieces.length) {
      const nextRank = Math.max(0, ...simulated.teams.map((member) => member.rank ?? 0)) + 1;
      team.rank = nextRank;
      const remaining = simulated.teams.filter((member) => member.rank == null);
      if (remaining.length === 1) remaining[0].rank = nextRank + 1;
      if (simulated.teams.every((member) => member.rank != null)) {
        simulated.phase = 'FINISHED';
        simulated.winnerTeamId = simulated.teams.find((member) => member.rank === 1)?.id;
      }
    }
    return simulated;
  }

  /** Expected score-equivalent progress lost if an opponent captures our pieces. */
  private computerCaptureExposure(state: GameState, protectedTeamId: string): number {
    if (state.phase === 'FINISHED') return 0;
    const protectedTeam = state.teams.find((team) => team.id === protectedTeamId);
    if (!protectedTeam) return 0;
    const targets = [...new Set(protectedTeam.pieces
      .filter((piece) => !piece.finished && piece.position !== null)
      .map((piece) => piece.position!))];
    const outcomes = this.throwOutcomeProbabilities();
    let expectedProgressLoss = 0;
    const teamProgress = this.teamRaceProgress(state, protectedTeam);
    const strongestOpponent = Math.max(0, ...state.teams
      .filter((team) => team.id !== protectedTeamId && team.rank == null)
      .map((team) => this.teamRaceProgress(state, team)));
    const stackLossMultiplier = 1 + Math.min(0.25,
      Math.max(0, strongestOpponent - teamProgress) / Math.max(1, protectedTeam.pieces.length * 80));

    for (const target of targets) {
      const stack = protectedTeam.pieces.filter((piece) => !piece.finished && piece.position === target);
      const stackProgressLoss = stack.reduce((sum, piece) => sum
        + (COMPUTER_CAPTURE_REENTRY_COST + this.positionProgress(piece.position!) * 1_000), 0);
      let survival = 1;
      for (let offset = 1; offset < state.teams.length && survival > 0.001; offset++) {
        const opponent = state.teams[(state.teams.findIndex((team) => team.id === protectedTeamId) + offset) % state.teams.length];
        if (!opponent || opponent.rank != null) continue;
        let hitProbability = 0;
        for (const { result, probability } of outcomes) {
          const opponentState = { ...state, currentTeamId: opponent.id };
          const bestMove = this.bestComputerMove(opponentState, result);
          const capturesTarget = bestMove?.destination === target
            && (bestMove.captureCount ?? this.captureCountFor(opponentState, bestMove)) > 0;
          if (capturesTarget) {
            hitProbability += probability;
            continue;
          }

          const earnsExtraThrow = result === 'YUT' || result === 'MO'
            || !!bestMove && (bestMove.captureCount ?? this.captureCountFor(opponentState, bestMove)) > 0;
          if (earnsExtraThrow) {
            const afterFirstMove = bestMove ? this.simulateComputerMove(opponentState, bestMove) : opponentState;
            if (afterFirstMove) {
              afterFirstMove.currentTeamId = opponent.id;
              hitProbability += probability * this.probabilityBestMoveCaptures(afterFirstMove, opponent.id, protectedTeamId, target, outcomes);
            }
          }
        }

        const hitChance = Math.min(1, hitProbability);
        expectedProgressLoss += survival * hitChance * stackProgressLoss * stackLossMultiplier;
        survival *= 1 - hitChance;
      }
    }
    return expectedProgressLoss;
  }

  private bestComputerMove(state: GameState, result: ThrowResult): MoveCandidate | undefined {
    return this.buildCandidates(state, result)
      .filter((candidate) => candidate.pieceId !== 'SPEND_BACK_DO')
      .map((candidate) => ({ candidate, score: this.scoreComputerMoveWithoutRisk(state, candidate) }))
      .sort((left, right) => right.score - left.score)[0]?.candidate;
  }

  private probabilityBestMoveCaptures(
    state: GameState,
    attackerId: string,
    protectedTeamId: string,
    target: number,
    outcomes: Array<{ result: ThrowResult; probability: number }>
  ): number {
    let probability = 0;
    for (const { result, probability: outcomeProbability } of outcomes) {
      const rollState = { ...state, currentTeamId: attackerId };
      const bestMove = this.bestComputerMove(rollState, result);
      if (bestMove?.destination === target && this.captureCountFor(rollState, bestMove) > 0
          && rollState.teams.find((team) => team.id === protectedTeamId)?.pieces.some((piece) =>
            !piece.finished && piece.position === target)) {
        probability += outcomeProbability;
      }
    }
    return probability;
  }

  private throwOutcomeProbabilities(): Array<{ result: ThrowResult; probability: number }> {
    const counts = new Map<ThrowResult, number>();
    for (let mask = 0; mask < 16; mask++) {
      const faces = Array.from({ length: 4 }, (_, index) => (mask & (1 << index)) ? 'B' : 'F').join('');
      const result = classifyMockFaces(faces, this.backDoEnabled);
      counts.set(result, (counts.get(result) ?? 0) + 1);
    }
    return [...counts].map(([result, count]) => ({ result, probability: count / 16 }));
  }

  private positionProgress(position: number): number {
    const cached = this.computerProgress.get(position);
    if (cached !== undefined) return cached;
    const distances = Array<number>(29).fill(Number.POSITIVE_INFINITY);
    for (let pass = 0; pass < 29; pass++) {
      let changed = false;
      for (let current = 0; current < distances.length; current++) {
        for (const result of FORWARD_RESULTS) {
          const destination = forwardDestination(current, result);
          const cost = 1;
          const distance = cost + (destination === null ? 0 : distances[destination]);
          if (distance < distances[current]) {
            distances[current] = distance;
            changed = true;
          }
        }
      }
      if (!changed) break;
    }
    const progress = Math.max(0, 20 - (distances[position] ?? 20));
    this.computerProgress.set(position, progress);
    return progress;
  }

  throw(id: string): Observable<GameState> {
    const state = this.requireState(id);
    if (!state.canThrow || state.turnStage === 'MOVE') return throwError(() => new Error('현재 단계에서는 던질 수 없습니다.'));
    const { result, faces } = rollSticks(this.randomSource, this.backDoEnabled);
    if (this.ordering) return this.throwForTeamOrder(state, result, faces);
    state.lastThrow = result;
    state.lastThrowFaces = faces;
    state.pendingResults.push(result);
    state.canThrow = result === 'YUT' || result === 'MO';
    state.extraThrowReason = state.canThrow ? 'YUT_MO' : null;
    state.turnStage = state.canThrow ? 'EXTRA_THROW' : 'SELECT_RESULT';
    return this.emitState();
  }

  private throwForTeamOrder(state: GameState, result: ThrowResult, faces: string): Observable<GameState> {
    const group = this.orderingGroups[0];
    const teamIndex = group.find((index) => this.orderingResults[index] === null);
    if (teamIndex === undefined) return throwError(() => new Error('순서 정하기 상태가 올바르지 않습니다.'));
    const team = state.teams[teamIndex];
    this.orderingResults[teamIndex] = result;
    this.orderThrows.push({ teamId: team.id, teamName: team.name, teamIndex, inputIndex: teamIndex, result, faces });
    state.teamOrderThrows = [...this.orderThrows];
    state.lastThrow = result;
    state.lastThrowFaces = faces;
    state.extraThrowReason = null;
    if (group.some((index) => this.orderingResults[index] === null)) {
      this.setOrderingActor();
      return this.emitState();
    }
    const ordered = [...group].sort((a, b) => teamOrderScore(this.orderingResults[b]!) - teamOrderScore(this.orderingResults[a]!));
    const nextGroups: number[][] = [];
    for (const index of ordered) {
      const score = teamOrderScore(this.orderingResults[index]!);
      const lastGroup = nextGroups[nextGroups.length - 1];
      if (!lastGroup || teamOrderScore(this.orderingResults[lastGroup[0]]!) !== score) nextGroups.push([index]);
      else lastGroup.push(index);
    }
    this.orderingGroups.shift();
    let firstTie = nextGroups.findIndex((items) => items.length > 1);
    if (firstTie === -1) firstTie = nextGroups.length;
    this.orderedTeamIndices.push(...nextGroups.slice(0, firstTie).flat());
    this.orderingGroups.unshift(...nextGroups.slice(firstTie));
    if (!this.orderingGroups.length) {
      const ranking = this.orderedTeamIndices;
      const reordered = ranking.map((index) => state.teams[index]);
      reordered.forEach((orderedTeam, index) => orderedTeam.orderRank = index + 1);
      state.teams = reordered;
      state.currentTeamId = reordered[0].id;
      state.currentParticipant = reordered[0].participants[0];
      state.phase = 'PLAYING';
      state.turnStage = 'THROW';
      state.canThrow = true;
      state.extraThrowReason = null;
      this.ordering = false;
    } else {
      const unresolved = new Set(this.orderingGroups.flat());
      this.orderingResults = this.orderingResults.map((value, index) => unresolved.has(index) ? null : value);
      this.setOrderingActor();
    }
    return this.emitState();
  }

  private setOrderingActor(): void {
    const index = this.orderingGroups[0]?.find((teamIndex) => this.orderingResults[teamIndex] === null);
    const team = index === undefined ? undefined : this.state?.teams[index];
    if (this.state && team) {
      this.state.currentTeamId = team.id;
      this.state.currentParticipant = team.participants[0];
      this.state.canThrow = true;
      this.state.turnStage = 'TEAM_ORDER';
      this.state.extraThrowReason = null;
    }
  }

  selectResult(id: string, result: ThrowResult): Observable<GameState> {
    const state = this.requireState(id);
    if (state.canThrow) return throwError(() => new Error('추가 던지기를 마친 뒤 결과를 선택해 주세요.'));
    if (state.turnStage === 'MOVE') return throwError(() => new Error('현재 이동을 확정한 뒤 다음 결과를 선택해 주세요.'));
    if (!state.pendingResults.includes(result)) return throwError(() => new Error('보관된 결과가 아닙니다.'));
    state.turnStage = 'MOVE';
    this.candidates = this.buildCandidates(state, result);
    return this.emitState();
  }

  getMoves(id: string, result: ThrowResult): Observable<MoveCandidate[]> {
    const state = this.requireState(id);
    return of(this.candidates
      .filter((candidate) => candidate.result === result)
      .map((candidate) => ({ ...candidate, captureCount: this.captureCountFor(state, candidate) })))
      .pipe(delay(120));
  }

  move(id: string, request: MoveRequest): Observable<GameState> {
    const state = this.requireState(id);
    const candidate = this.candidates.find((item) => item.pieceId === request.pieceId && item.destination === request.destination);
    if (!candidate) return throwError(() => new Error('선택한 이동 후보가 유효하지 않습니다.'));
    const team = state.teams.find((item) => item.id === state.currentTeamId)!;
    if (candidate.pieceId === 'SPEND_BACK_DO') {
      state.pendingResults.splice(state.pendingResults.indexOf(candidate.result), 1);
      this.candidates = [];
      const transitioned = transitionAfterMove(state, team.id, state.pendingResults.length === 0);
      Object.assign(state, transitioned);
      state.canThrow = state.pendingResults.length === 0;
      state.turnStage = state.phase === 'FINISHED' ? 'FINISHED' : state.canThrow ? 'THROW' : 'SELECT_RESULT';
      state.extraThrowReason = null;
      return this.emitState();
    }
    const piece = team.pieces.find((item) => item.id === request.pieceId)!;
    const group = piece.position === null
      ? [piece]
      : team.pieces.filter((member) => !member.finished && member.position === piece.position);
    for (const member of group) {
      if (candidate.result === 'BACK_DO' && candidate.destination !== null) {
        if (member.position === null) member.trail = [...(member.trail ?? []), candidate.destination];
        else recordBackward(member, candidate.destination);
      } else if (candidate.result !== 'BACK_DO') {
        member.trail = [ ...(member.trail ?? []), ...(candidate.path ?? []) ];
      }
      member.position = candidate.destination;
      member.finished = candidate.destination === null;
      if (member.finished) team.finishedCount += 1;
    }
    state.pendingResults.splice(state.pendingResults.indexOf(candidate.result), 1);
    this.candidates = [];

    if (candidate.destination !== null) {
      const captured = state.teams
        .filter((opponent) => opponent.id !== team.id)
        .flatMap((opponent) => opponent.pieces)
        .filter((other) => other.position === candidate.destination && !other.finished);
      captured.forEach((other) => {
        other.position = null;
        other.trail = [];
      });
    }

    const turnContinues = !!candidate.captureCount && candidate.result !== 'YUT' && candidate.result !== 'MO';
    const turnEnds = !turnContinues && state.pendingResults.length === 0;
    const transitioned = transitionAfterMove(state, team.id, turnEnds);
    Object.assign(state, transitioned);
    if (state.phase === 'FINISHED') {
      this.candidates = [];
      state.extraThrowReason = null;
    } else if (turnContinues) {
      state.canThrow = true;
      state.turnStage = state.pendingResults.length ? 'EXTRA_THROW' : 'THROW';
      state.extraThrowReason = 'CAPTURE';
    } else if (state.pendingResults.length > 0) {
      state.canThrow = false;
      state.turnStage = 'SELECT_RESULT';
      state.extraThrowReason = null;
    } else {
      state.turnStage = 'THROW';
      state.extraThrowReason = null;
    }
    return this.emitState();
  }

  private buildCandidates(state: GameState, result: ThrowResult): MoveCandidate[] {
    const team = state.teams.find((item) => item.id === state.currentTeamId)!;
    const steps = RESULT_STEPS[result] ?? 1;
    const hasBoardPiece = team.pieces.some((piece) => !piece.finished && piece.position !== null);
    const candidates = team.pieces.filter((piece) => !piece.finished).flatMap<MoveCandidate>((piece) => {
      if (piece.position === null) {
        if (result === 'BACK_DO' && hasBoardPiece) return [];
        if (result === 'BACK_DO' && this.noPiecesPolicy === 'CONSUME_ONLY') {
          if (piece.id !== team.pieces[0]?.id) return [];
          return [{ pieceId: 'SPEND_BACK_DO', from: -1, destination: 0, result, finishes: false }];
        }
        const destination = steps < 0
          ? (this.noPiecesPolicy === 'CONSUME_ONLY' ? null : this.noPiecesPolicy === 'ENTER_FIRST' ? 1 : 19)
          : steps;
        return [{ pieceId: piece.id, from: -1, destination, path: result === 'BACK_DO' ? [destination!] : Array.from({ length: steps }, (_, index) => index + 1), finishes: false, result }];
      }
      const position = piece.position;
      if (result === 'BACK_DO') {
        return reverseDestinations(position, piece.trail ?? [], this.startBackDoPolicy).map((destination) => ({
          pieceId: piece.id, from: position, destination, result, finishes: false
        }));
      }
      const destination = forwardDestination(position, result);
      return [{ pieceId: piece.id, from: position, destination, path: forwardPath(position, result), result, finishes: destination === null }];
    });
    return candidates.map((candidate) => ({
      ...candidate,
      captureCount: this.captureCountFor(state, candidate)
    }));
  }

  private captureCountFor(state: GameState, candidate: MoveCandidate): number {
    if (candidate.destination === null || candidate.pieceId === 'SPEND_BACK_DO') return 0;
    const activeTeamId = state.currentTeamId;
    return state.teams
      .filter((team) => team.id !== activeTeamId)
      .flatMap((team) => team.pieces)
      .filter((piece) => !piece.finished && piece.position === candidate.destination).length;
  }

  private requireState(id: string): GameState {
    if (!this.state || this.state.id !== id) throw new Error('경기를 찾을 수 없습니다.');
    return this.state;
  }

  private emitState(): Observable<GameState> {
    return of(structuredClone(this.state!)).pipe(delay(120));
  }

  private notFound(): Observable<never> {
    return throwError(() => new Error('경기를 찾을 수 없습니다.'));
  }
}

/** Rolls sticks in fixed 1..4 order; values below 0.5 show B and other values show F. */
export function rollSticks(random: MockRandomSource, backDoEnabled: boolean): { faces: string; result: ThrowResult } {
  const faces = Array.from({ length: 4 }, () => random() < 0.5 ? 'B' : 'F').join('');
  const backs = [...faces].filter((face) => face === 'B').length;
  const result: ThrowResult = backDoEnabled && backs === 1 && faces[0] === 'B' ? 'BACK_DO'
    : backs === 0 ? 'MO'
    : backs === 1 ? 'DO'
    : backs === 2 ? 'GAE'
    : backs === 3 ? 'GEOL' : 'YUT';
  return { faces, result };
}

function classifyMockFaces(faces: string, backDoEnabled: boolean): ThrowResult {
  const backs = [...faces].filter((face) => face === 'B').length;
  return backDoEnabled && backs === 1 && faces[0] === 'B' ? 'BACK_DO'
    : backs === 0 ? 'MO'
    : backs === 1 ? 'DO'
    : backs === 2 ? 'GAE'
    : backs === 3 ? 'GEOL' : 'YUT';
}

function teamOrderScore(result: ThrowResult): number {
  return ({ MO: 5, YUT: 4, GEOL: 3, GAE: 2, DO: 1, BACK_DO: 1 } as const)[result];
}

/** Applies the server's rank and team-turn rules after a mock move. */
export function transitionAfterMove(state: GameState, completedTeamId: string, turnEnds: boolean): GameState {
  const teams = state.teams.map((team) => ({ ...team }));
  const completedIndex = teams.findIndex((team) => team.id === completedTeamId);
  if (completedIndex < 0) return state;
  const completed = teams[completedIndex];
  let nextRank = teams.reduce((rank, team) => Math.max(rank, team.rank ?? 0), 0) + 1;

  if (!completed.rank && completed.finishedCount === completed.pieces.length) {
    completed.rank = nextRank++;
    if (teams.filter((team) => !team.rank).length === 1) {
      const last = teams.find((team) => !team.rank)!;
      last.rank = nextRank;
    }
  }

  const winnerTeamId = teams.find((team) => team.rank === 1)?.id;
  const finished = teams.every((team) => team.rank != null);
  if (finished) {
    return { ...state, teams, phase: 'FINISHED', winnerTeamId, canThrow: false };
  }
  if (!turnEnds) return { ...state, teams, winnerTeamId };

  if (!completed.rank && completed.participants.length > 0) {
    completed.participantIndex = ((completed.participantIndex ?? 0) + 1) % completed.participants.length;
  }
  for (let offset = 1; offset <= teams.length; offset++) {
    const candidate = teams[(completedIndex + offset) % teams.length];
    if (candidate.rank == null) {
      return {
        ...state,
        teams,
        currentTeamId: candidate.id,
        currentParticipant: candidate.participants[candidate.participantIndex ?? 0] ?? '',
        winnerTeamId,
        canThrow: true,
        turnNumber: (state.turnNumber ?? 1) + 1
      };
    }
  }
  return { ...state, teams, phase: 'FINISHED', winnerTeamId, canThrow: false };
}

type ForwardThrowResult = Exclude<ThrowResult, 'BACK_DO'>;
type ForwardMoveCell = number | 'FINISH';

const FORWARD_RESULTS: readonly ForwardThrowResult[] = ['DO', 'GAE', 'GEOL', 'YUT', 'MO'];
function forwardPath(position: number, result: ForwardThrowResult): number[] {
  if (position === 0) return [];
  const path: number[] = [];
  let current = position;
  let track = current === 5 || (current >= 20 && current <= 24 && current !== 22) ? 1
    : current === 10 || (current >= 25 && current <= 28) ? 2 : current === 22 ? 3 : 0;
  const next = (p: number, route: number): number => {
    if (route === 1) return ({ 5: 20, 20: 21, 21: 22, 22: 23, 23: 24, 24: 15 } as Record<number, number>)[p] ?? (p === 19 ? 0 : p + 1);
    if (route === 2) return ({ 10: 25, 25: 26, 26: 22, 22: 27, 27: 28, 28: 0 } as Record<number, number>)[p] ?? (p === 19 ? 0 : p + 1);
    if (route === 3 && p === 22) return 27;
    return p === 19 ? 0 : p + 1;
  };
  for (let step = 0; step < RESULT_STEPS[result]! && current !== 0; step++) {
    current = next(current, track);
    path.push(current);
    if (track === 3 && current === 27) track = 2;
    if (track === 1 && current === 15) track = 0;
  }
  return path;
}

function reverseDestinations(position: number, trail: number[], startPolicy: GameSetup['startBackDoPolicy']): number[] {
  const previous = trail.length >= 2 && trail[trail.length - 1] === position ? trail[trail.length - 2] : undefined;
  if (position === 1) return [0];
  if (position === 0) {
    if (previous === 19 || previous === 28) return [previous];
    if (previous === 1) return [startPolicy === 'MOVE_TO_LAST' ? 19 : 1];
    return [19, 28];
  }
  if (position === 15) return [previous === 14 || previous === 24 ? previous : 14];
  if (position === 22) return [previous === 21 || previous === 26 ? previous : 21, ...(previous === 21 || previous === 26 ? [] : [26])];
  return [position - 1];
}

function recordBackward(piece: PieceState, destination: number): void {
  const trail = [...(piece.trail ?? [])];
  const last = trail.at(-1);
  const previous = trail.at(-2);
  if (last === piece.position && previous === destination) trail.pop();
  else trail.push(destination);
  piece.trail = trail;
}

function forwardDestination(position: number, result: ForwardThrowResult): number | null {
  const row = (forwardMoveTable.rows as ForwardMoveCell[][])[position];
  const column = FORWARD_RESULTS.indexOf(result);
  const cell = row?.[column];
  return typeof cell === 'number' ? cell : null;
}

export function provideGameApi(): { provide: InjectionToken<GameApi>; useClass: typeof HttpGameApi | typeof MockGameApi } {
  const serverMode = typeof window !== 'undefined' && new URLSearchParams(window.location.search).get('api') === 'server';
  return { provide: GAME_API, useClass: serverMode ? HttpGameApi : MockGameApi };
}
