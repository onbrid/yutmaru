export type ThrowResult = 'BACK_DO' | 'DO' | 'GAE' | 'GEOL' | 'YUT' | 'MO';
export type ExtraThrowReason = 'YUT_MO' | 'CAPTURE';
export type GamePhase = 'SETUP' | 'LOBBY' | 'ORDERING' | 'PLAYING' | 'FINISHED';
export type NoPiecesPolicy = 'CONSUME_ONLY' | 'ENTER_FIRST' | 'ENTER_LAST';
export type StartBackDoPolicy = 'RETURN_TO_START' | 'MOVE_TO_LAST' | 'MOVE_TO_FIRST';
export type TeamColor = 'blue' | 'red' | 'green' | 'gold';

export interface TeamSetup {
  name: string;
  participants: string[];
  computerControlled: boolean;
}

export interface GameSetup {
  teams: TeamSetup[];
  /** Equal human seats per team for an online lobby. */
  playersPerTeam?: number;
  piecesPerTeam: 2 | 3 | 4;
  backDoEnabled: boolean;
  noPiecesPolicy: NoPiecesPolicy;
  startBackDoPolicy: StartBackDoPolicy;
  determineTeamOrder?: boolean;
}

export interface TeamOrderThrow {
  teamId: string;
  teamName: string;
  teamIndex: number;
  inputIndex: number;
  result: ThrowResult;
  faces: string;
}

export interface PieceState {
  id: string;
  label: string;
  position: number | null;
  finished: boolean;
  stackedPieceIds?: string[];
  trail?: number[];
}

export interface TeamState {
  id: string;
  name: string;
  color: TeamColor;
  participants: string[];
  participantCapacity?: number;
  computerControlled: boolean;
  participantIndex?: number;
  pieces: PieceState[];
  finishedCount: number;
  rank?: number | null;
  orderRank?: number | null;
}

export interface MoveCandidate {
  pieceId: string;
  pieceIds?: string[];
  pieceCount?: number;
  destination: number | null;
  result: ThrowResult;
  path?: number[];
  captureCount?: number;
  stackCount?: number;
  finishes?: boolean;
  from?: number;
}

export interface GameState {
  id: string;
  /** Monotonic server state version; absent for the local mock game. */
  version?: number;
  phase: GamePhase;
  lobbyFull?: boolean;
  teams: TeamState[];
  currentTeamId: string;
  currentParticipant: string;
  pendingResults: ThrowResult[];
  /** Result selected on the server while the active move is awaiting a destination. */
  selectedResult?: ThrowResult | null;
  lastThrow?: ThrowResult;
  lastThrowFaces?: string;
  winnerTeamId?: string;
  turnNumber?: number;
  canThrow?: boolean;
  extraThrowReason?: ExtraThrowReason | null;
  turnStage?: 'LOBBY' | 'TEAM_ORDER' | 'THROW' | 'EXTRA_THROW' | 'SELECT_RESULT' | 'MOVE' | 'FINISHED';
  teamOrderThrows?: TeamOrderThrow[];
  devices?: GameDevice[];
}

export interface GameDevice {
  deviceId: string | null;
  label: string;
  teamId: string | null;
  participantIndex: number | null;
  isHost: boolean;
  isCurrentDevice?: boolean;
}

export interface MoveRequest {
  pieceId: string;
  destination: number | null;
}

export const RESULT_LABEL: Record<ThrowResult, string> = {
  BACK_DO: '빽도', DO: '도', GAE: '개', GEOL: '걸', YUT: '윷', MO: '모'
};

export const RESULT_STEPS: Partial<Record<ThrowResult, number>> = {
  BACK_DO: -1, DO: 1, GAE: 2, GEOL: 3, YUT: 4, MO: 5
};
