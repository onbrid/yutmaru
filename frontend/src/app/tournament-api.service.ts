import { HttpClient, HttpHeaders } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, defer, of, throwError } from 'rxjs';
import { catchError, concatMap, map, shareReplay, tap } from 'rxjs/operators';
import { ExtraThrowReason, TeamOrderThrow, ThrowResult } from './game.model';

export type TournamentStatus = 'RECRUITING' | 'REGISTRATION_CLOSED' | 'COMPLETED' | 'CANCELLED';
export type ApprovalMode = 'IMMEDIATE' | 'ORGANIZER';
export type RegistrationStatus = 'PENDING' | 'CONFIRMED' | 'REJECTED' | 'WITHDRAWN' | 'SUPERSEDED';
export type NoPiecesPolicy = 'SPEND_ONLY' | 'PLACE_FIRST' | 'PLACE_LAST_OUTER';
export type StartBackDoPolicy = 'FIRST_SQUARE' | 'LAST_BEFORE_START';

export interface TournamentRulesRequest {
  piecesPerTeam: 2 | 3 | 4;
  backDoEnabled: boolean;
  noPiecesPolicy: NoPiecesPolicy;
  startBackDoPolicy: StartBackDoPolicy;
  determineTeamOrder: boolean;
}

export interface PublicTournamentRules extends TournamentRulesRequest {}

export interface CreateTournamentRequest {
  title: string;
  capacity: number;
  approvalMode: ApprovalMode;
  rules: TournamentRulesRequest;
}

export interface CreatedTournamentDto {
  id: string;
  title: string;
  capacity: number;
  status: TournamentStatus;
  approvalMode: ApprovalMode;
  managerCapability: string;
}

export interface PublicTournamentDto {
  id: string;
  title: string;
  capacity: number;
  confirmedCount: number;
  pendingCount: number;
  status: TournamentStatus;
  approvalMode: ApprovalMode;
  manuallyClosed: boolean;
  rules?: PublicTournamentRules;
}

export interface PublicRegistrationDto {
  id: string;
  participantNumber: number;
  displayName: string;
  status: RegistrationStatus;
  appliedAt: string;
  rejectionReason: string | null;
}

export interface ApplicationReceiptDto {
  registrationId: string;
  participantNumber: number;
  status: RegistrationStatus;
  participantToken: string;
  replayed: boolean;
}

export type TournamentApiErrorCode =
  | 'INVALID_REQUEST' | 'NOT_FOUND' | 'FORBIDDEN' | 'TOURNAMENT_CANCELLED'
  | 'TOURNAMENT_FULL' | 'REGISTRATION_CLOSED' | 'IDEMPOTENCY_KEY_REUSED'
  | 'INVALID_TRANSITION';

export interface TournamentApiErrorDto {
  error: TournamentApiErrorCode | string;
  message?: string;
  [field: string]: unknown;
}

export interface ParticipantCredential {
  /** Client-side identifier; never sent to the server. */
  id: string;
  /** 256-bit capability sent only in request headers. */
  capability: string;
  registrationId?: string;
  /** Set when this credential came from a shared link rather than a local pending request. */
  imported?: boolean;
}

export type RoundParticipantState = 'WAITING' | 'QUALIFIED' | 'ELIMINATED' | 'ACTIVE' | 'ADVANCED' | 'ELIMINATED_BY_MATCH';
export type ParticipantActivityState = 'WAITING' | 'CHALLENGE_PENDING' | 'MATCH_ACTIVE' | 'QUALIFIED' | 'ELIMINATED' | 'ACTIVE' | 'ADVANCED' | 'ELIMINATED_BY_MATCH';
export type TournamentChallengeStatus = 'PENDING' | 'ACCEPTED' | 'ACTIVE' | 'COMPLETED' | 'DECLINED' | 'CANCELLED' | 'EXPIRED' | 'CANCELLED_BY_ROUND_CLOSE';

export interface RoundParticipantDto {
  registrationId: string;
  participantNumber: number;
  displayName: string;
  wins: number;
  state: RoundParticipantState;
  activityState: ParticipantActivityState;
}

export interface ChallengeSummaryDto {
  challengeId: string;
  otherParticipantRegistrationId: string;
  otherParticipantNumber: number;
  otherParticipantName: string;
  createdAt: string;
  expiresAt: string;
  status: TournamentChallengeStatus;
  publicGameId: string | null;
}

export interface WaitingPoolDto {
  me: RoundParticipantDto;
  opponents: RoundParticipantDto[];
  incomingChallenges: ChallengeSummaryDto[];
  outgoingChallenges: ChallengeSummaryDto[];
  activeChallenges: ChallengeSummaryDto[];
}

export interface TournamentChallengeDto {
  challengeId: string;
  challengerRegistrationId: string;
  challengedRegistrationId: string;
  createdAt: string;
  expiresAt: string;
  respondedAt: string | null;
  status: TournamentChallengeStatus;
  publicGameId: string | null;
}

export type TournamentRoundStatus = 'PLANNED' | 'ACTIVE' | 'CLOSING' | 'CLOSED';
export type TournamentRoundType = 'RANDOM_LEAGUE' | 'KNOCKOUT' | 'SEMIFINAL' | 'FINAL' | 'THIRD_PLACE';
export type TournamentRoundParticipantStatus =
  'WAITING' | 'QUALIFIED' | 'ELIMINATED' | 'ACTIVE' | 'ADVANCED' | 'ELIMINATED_BY_MATCH';
export type TournamentBracketMatchStatus = 'SCHEDULED' | 'ACTIVE' | 'COMPLETED' | 'BYE' | 'CANCELLED';
export interface TournamentRoundDto {
  roundNo: number;
  type: TournamentRoundType;
  status: TournamentRoundStatus;
  targetQualifiers: number;
  deadlineAt: string | null;
  startedAt: string | null;
  endedAt: string | null;
}
export interface TournamentBracketParticipantDto {
  registrationId: string;
  participantNumber: number;
  displayName: string;
  state: TournamentRoundParticipantStatus;
}
export interface TournamentBracketMatchDto {
  matchId: string;
  matchOrder: number;
  participantARegistrationId: string | null;
  participantBRegistrationId: string | null;
  status: TournamentBracketMatchStatus;
  winnerRegistrationId: string | null;
  loserRegistrationId: string | null;
  publicGameId: string | null;
}
/** Controller projection for a generated knockout round; internal game IDs are omitted. */
export interface TournamentBracketRoundDto {
  roundNo: number;
  type: TournamentRoundType;
  status: TournamentRoundStatus;
  targetQualifiers: number;
  deadlineAt: string | null;
  startedAt: string | null;
  endedAt: string | null;
  version: number;
  participants: TournamentBracketParticipantDto[];
  matches: TournamentBracketMatchDto[];
  replayed: boolean;
}
/** Persisted bracket snapshot returned by both participant and manager GET endpoints. */
export interface TournamentBracketSnapshotRoundDto {
  roundNo: number;
  type: TournamentRoundType;
  status: TournamentRoundStatus;
  targetQualifiers: number;
  deadlineAt: string | null;
  startedAt: string | null;
  endedAt: string | null;
  version: number;
  participants: TournamentBracketParticipantDto[];
  matches: TournamentBracketMatchDto[];
}
export interface TournamentBracketSnapshotDto {
  rounds: TournamentBracketSnapshotRoundDto[];
  /** Omitted by older servers/snapshots; null finalRank means no final placement is assigned. */
  finalStandings?: TournamentFinalStandingDto[];
}
export interface TournamentFinalStandingDto {
  registrationId: string;
  participantNumber: number;
  displayName: string;
  finalRank: number | null;
  roundOneWins: number;
  eliminationRoundNo: number | null;
  eliminationMatchId: string | null;
}
export interface TournamentSemifinalFollowUpsDto {
  finalRound: TournamentBracketRoundDto;
  thirdPlaceRound: TournamentBracketRoundDto;
  replayed: boolean;
}
export interface BracketGameStartedDto {
  matchId: string;
  publicGameId: string;
  status: TournamentBracketMatchStatus;
  replayed: boolean;
}
export interface TournamentRoundParticipantDto {
  registrationId: string;
  participantNumber: number;
  displayName: string;
  wins: number;
  state: RoundParticipantState;
  activityState: ParticipantActivityState;
}
export interface TournamentRoundStartedDto { round: TournamentRoundDto; participantCount: number; }
export interface TournamentStandingsDto {
  round: TournamentRoundDto;
  participants: TournamentRoundParticipantDto[];
  activeChallengeCount: number;
}
export interface TournamentFinalizedDto {
  status: 'COMPLETED';
  championRegistrationId: string | null;
  replayed: boolean;
}

/** Public round-one challenge result; internal numeric game IDs are intentionally omitted. */
export interface TournamentChallengeResultDto {
  challengeId: string;
  publicGameId: string;
  tournamentId: string;
  roundNo: number;
  winnerRegistrationId: string;
  loserRegistrationId: string;
  gameVersion: number;
  gameEndedAt: string;
  consumedAt: string;
}

/** Public bracket match result; internal numeric game IDs are intentionally omitted. */
export interface TournamentBracketMatchResultDto {
  matchId: string;
  publicGameId: string;
  tournamentId: string;
  roundNo: number;
  winnerRegistrationId: string;
  loserRegistrationId: string;
  gameVersion: number;
  gameEndedAt: string;
  consumedAt: string;
}

/** GameState wire shape returned by the tournament join endpoints (before GameApi normalization). */
export interface TournamentGameStateDto {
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
  turnStage?: 'LOBBY' | 'TEAM_ORDER' | 'THROW' | 'EXTRA_THROW' | 'SELECT_RESULT' | 'MOVE' | 'FINISHED';
  determiningTeamOrder?: boolean;
  teamOrderThrows?: TeamOrderThrow[];
  determinedTeamOrder?: number[];
  devices?: Array<{ deviceId: string | null; label: string; teamId: string | null;
    participantIndex: number | null; isHost: boolean; isCurrentDevice?: boolean }>;
  deviceRoster?: Array<{ deviceId: string | null; label: string; teamId: string | null;
    participantIndex: number | null; isHost: boolean; isCurrentDevice?: boolean }>;
}

interface StoredCredential extends ParticipantCredential {
  tournamentId: string;
}

const API_ROOT = '/api/tournaments';
const CSRF_URL = '/api/auth/csrf';
const PARTICIPANT_HEADER = 'X-Tournament-Participant-Capability';
const MANAGER_HEADER = 'X-Tournament-Manager-Capability';
const CREDENTIALS_KEY = 'yutmaru.tournament.participant-credentials.v1';
const MANAGER_CREDENTIALS_KEY = 'yutmaru.tournament.manager-credentials.v1';

@Injectable({ providedIn: 'root' })
export class TournamentApiService {
  private readonly http = inject(HttpClient);
  private csrfReady = false;
  private csrfRequest?: Observable<void>;

  create(request: CreateTournamentRequest): Observable<CreatedTournamentDto> {
    return this.mutate(() => this.http.post<CreatedTournamentDto>(API_ROOT, request));
  }

  /** Checks storage before creating a tournament whose manager capability cannot be recovered. */
  assertManagerStorageAvailable(): void {
    const storage = this.storage();
    const key = `${MANAGER_CREDENTIALS_KEY}.probe`;
    storage.setItem(key, '1');
    storage.removeItem(key);
  }

  storeManagerCapability(tournamentId: string, capability: string): void {
    if (!/^[A-Za-z0-9_-]{43}$/.test(capability)) throw new Error('진행자 관리 코드를 확인할 수 없습니다.');
    const stored = this.readManagerCredentials().filter((item) => item.tournamentId !== tournamentId);
    this.storage().setItem(MANAGER_CREDENTIALS_KEY, JSON.stringify([...stored, { tournamentId, capability }]));
  }

  getManagerCapability(tournamentId: string): string | null {
    return this.readManagerCredentials().find((item) => item.tournamentId === tournamentId)?.capability ?? null;
  }

  importManagerCapability(tournamentId: string, capability: string): void {
    this.storeManagerCapability(tournamentId, capability);
  }

  createPublicTournamentUrl(tournamentId: string, currentUrl: string): string {
    const url = new URL(currentUrl);
    url.searchParams.set('api', 'server');
    url.searchParams.set('tournament', tournamentId);
    url.searchParams.delete('manage');
    url.hash = '';
    return url.toString();
  }

  createManagerShareUrl(tournamentId: string, capability: string, currentUrl: string): string {
    const url = new URL(this.createPublicTournamentUrl(tournamentId, currentUrl));
    url.searchParams.set('manage', '1');
    url.hash = new URLSearchParams({ manager: capability }).toString();
    return url.toString();
  }

  getPublic(tournamentId: string): Observable<PublicTournamentDto> {
    return this.http.get<PublicTournamentDto>(`${this.tournamentUrl(tournamentId)}/public`);
  }

  /** Creates and persists a distinct participant capability before any application request. */
  prepareApplication(tournamentId: string): ParticipantCredential {
    const credential: StoredCredential = {
      id: this.randomToken(),
      capability: this.randomToken(),
      tournamentId
    };
    this.saveCredentials([...this.readCredentials(), credential]);
    return { id: credential.id, capability: credential.capability };
  }

  /** The caller keeps credential.id for retries; the same saved capability is reused. */
  apply(tournamentId: string, displayName: string, credentialId: string): Observable<ApplicationReceiptDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<ApplicationReceiptDto>(
      `${this.tournamentUrl(tournamentId)}/registrations`, { displayName },
      { headers: this.participantHeaders(credential.capability, credential.capability) }
    )).pipe(tap((receipt) => this.recordRegistration(tournamentId, credentialId, receipt.registrationId)));
  }

  getMyRegistration(tournamentId: string, credentialId: string): Observable<PublicRegistrationDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.http.get<PublicRegistrationDto>(`${this.tournamentUrl(tournamentId)}/registrations/me`, {
      headers: this.participantHeaders(credential.capability)
    });
  }

  getRoundOneWaitingPool(tournamentId: string, credentialId: string): Observable<WaitingPoolDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.http.get<WaitingPoolDto>(`${this.tournamentUrl(tournamentId)}/rounds/1/waiting-pool`, {
      headers: this.participantHeaders(credential.capability)
    });
  }

  getParticipantBracket(tournamentId: string, credentialId: string): Observable<TournamentBracketSnapshotDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.http.get<TournamentBracketSnapshotDto>(`${this.tournamentUrl(tournamentId)}/bracket`, {
      headers: this.participantHeaders(credential.capability)
    });
  }

  getManagerBracket(tournamentId: string, managerCapability: string): Observable<TournamentBracketSnapshotDto> {
    return this.http.get<TournamentBracketSnapshotDto>(`${this.tournamentUrl(tournamentId)}/manager/bracket`, {
      headers: this.managerHeaders(managerCapability)
    });
  }

  createRoundOneChallenge(tournamentId: string, credentialId: string,
                          opponentRegistrationId: string): Observable<TournamentChallengeDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentChallengeDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/1/challenges`, { opponentRegistrationId },
      { headers: this.participantHeaders(credential.capability) }
    ));
  }

  acceptRoundOneChallenge(tournamentId: string, credentialId: string,
                          challengeId: string): Observable<TournamentChallengeDto> {
    return this.roundOneChallengeAction(tournamentId, credentialId, challengeId, 'accept');
  }

  declineRoundOneChallenge(tournamentId: string, credentialId: string,
                           challengeId: string): Observable<TournamentChallengeDto> {
    return this.roundOneChallengeAction(tournamentId, credentialId, challengeId, 'decline');
  }

  cancelRoundOneChallenge(tournamentId: string, credentialId: string,
                          challengeId: string): Observable<TournamentChallengeDto> {
    return this.roundOneChallengeAction(tournamentId, credentialId, challengeId, 'cancel');
  }

  joinRoundOneChallengeGame(tournamentId: string, credentialId: string, challengeId: string,
                            deviceId: string): Observable<TournamentGameStateDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentGameStateDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/1/challenges/${this.segment(challengeId)}/join`, {},
      { headers: this.participantDeviceHeaders(credential.capability, deviceId) }
    ));
  }

  consumeRoundOneChallengeResult(tournamentId: string, credentialId: string,
                                 challengeId: string): Observable<TournamentChallengeResultDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentChallengeResultDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/1/challenges/${this.segment(challengeId)}/result`, null,
      { headers: this.participantHeaders(credential.capability) }
    ));
  }

  joinBracketMatchGame(tournamentId: string, roundNo: number, matchId: string, credentialId: string,
                       deviceId: string): Observable<TournamentGameStateDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentGameStateDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/${roundNo}/matches/${this.segment(matchId)}/join`, {},
      { headers: this.participantDeviceHeaders(credential.capability, deviceId) }
    ));
  }

  consumeBracketMatchResult(tournamentId: string, roundNo: number, matchId: string,
                            credentialId: string): Observable<TournamentBracketMatchResultDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentBracketMatchResultDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/${roundNo}/matches/${this.segment(matchId)}/result`, null,
      { headers: this.participantHeaders(credential.capability) }
    ));
  }

  /** Imports a participant capability from a same-origin URL fragment and persists it locally. */
  importParticipantCapability(tournamentId: string, capability: string): ParticipantCredential {
    if (!/^[A-Za-z0-9_-]{43}$/.test(capability)) throw new Error('참가 링크의 코드 형식이 올바르지 않습니다.');
    const existing = this.readCredentials().find((item) =>
      item.tournamentId === tournamentId && item.capability === capability);
    if (existing) return { id: existing.id, capability: existing.capability, registrationId: existing.registrationId, imported: existing.imported };
    const credential: StoredCredential = {
      id: this.randomToken(), capability, tournamentId, imported: true
    };
    this.saveCredentials([...this.readCredentials(), credential]);
    return { id: credential.id, capability: credential.capability, imported: true };
  }

  /** Builds a share URL with the secret exclusively in the URL fragment. */
  createParticipantShareUrl(tournamentId: string, credentialId: string, currentUrl: string): string {
    const credential = this.requireCredential(tournamentId, credentialId);
    const url = new URL(currentUrl);
    url.searchParams.set('tournament', tournamentId);
    url.hash = new URLSearchParams({ participant: credential.capability }).toString();
    return url.toString();
  }

  withdraw(tournamentId: string, credentialId: string): Observable<PublicRegistrationDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<PublicRegistrationDto>(
      `${this.tournamentUrl(tournamentId)}/registrations/withdraw`, {},
      { headers: this.participantHeaders(credential.capability) }
    ));
  }

  reapply(tournamentId: string, displayName: string, previousCredentialId: string,
          newCredentialId: string): Observable<ApplicationReceiptDto> {
    const previous = this.requireCredential(tournamentId, previousCredentialId);
    const next = this.requireCredential(tournamentId, newCredentialId);
    if (previous.capability === next.capability) {
      return throwError(() => new Error('재신청에는 새 참가 코드가 필요합니다.'));
    }
    return this.mutate(() => this.http.post<ApplicationReceiptDto>(
      `${this.tournamentUrl(tournamentId)}/registrations/reapply`, { displayName },
      { headers: this.participantHeaders(previous.capability, next.capability) }
    )).pipe(tap((receipt) => this.recordRegistration(tournamentId, newCredentialId, receipt.registrationId)));
  }

  getRegistrations(tournamentId: string, managerCapability: string): Observable<PublicRegistrationDto[]> {
    return this.http.get<PublicRegistrationDto[]>(`${this.tournamentUrl(tournamentId)}/registrations`, {
      headers: this.managerHeaders(managerCapability)
    });
  }

  approve(tournamentId: string, registrationId: string, managerCapability: string): Observable<PublicRegistrationDto> {
    return this.managerPost(tournamentId, `registrations/${this.segment(registrationId)}/approve`, managerCapability);
  }

  reject(tournamentId: string, registrationId: string, managerCapability: string,
         reason?: string): Observable<PublicRegistrationDto> {
    return this.managerPost(tournamentId, `registrations/${this.segment(registrationId)}/reject`, managerCapability,
      reason ? { reason } : null);
  }

  remove(tournamentId: string, registrationId: string, managerCapability: string,
         reason: string): Observable<PublicRegistrationDto> {
    return this.managerPost(tournamentId, `registrations/${this.segment(registrationId)}/remove`, managerCapability,
      { reason });
  }

  closeRegistration(tournamentId: string, managerCapability: string): Observable<PublicTournamentDto> {
    return this.managerPost(tournamentId, 'close-registration', managerCapability);
  }

  reopenRegistration(tournamentId: string, managerCapability: string): Observable<PublicTournamentDto> {
    return this.managerPost(tournamentId, 'reopen-registration', managerCapability);
  }

  cancel(tournamentId: string, managerCapability: string, reason: string): Observable<PublicTournamentDto> {
    return this.managerPost(tournamentId, 'cancel', managerCapability, { reason });
  }

  startRoundOne(tournamentId: string, managerCapability: string,
                request: { targetQualifiers: number; deadlineAt: string }): Observable<TournamentRoundStartedDto> {
    return this.managerPost(tournamentId, 'rounds/1/start', managerCapability, request);
  }

  closeRoundOne(tournamentId: string, managerCapability: string): Observable<TournamentRoundDto> {
    return this.managerPost(tournamentId, 'rounds/1/close', managerCapability);
  }

  finalizeRoundOne(tournamentId: string, managerCapability: string): Observable<TournamentFinalizedDto> {
    return this.managerPost(tournamentId, 'rounds/1/finalize', managerCapability);
  }

  createRoundTwoBracket(tournamentId: string, managerCapability: string): Observable<TournamentBracketRoundDto> {
    return this.managerPost(tournamentId, 'rounds/2/bracket', managerCapability);
  }

  createNextBracketRound(tournamentId: string, roundNo: number,
                         managerCapability: string): Observable<TournamentBracketRoundDto> {
    return this.managerPost(tournamentId, `rounds/${roundNo}/next-bracket`, managerCapability);
  }

  createSemifinalFollowUps(tournamentId: string, roundNo: number,
                           managerCapability: string): Observable<TournamentSemifinalFollowUpsDto> {
    return this.managerPost(tournamentId, `rounds/${roundNo}/semifinal-follow-ups`, managerCapability);
  }

  createOrRecoverBracketGame(tournamentId: string, roundNo: number, matchId: string,
                             managerCapability: string): Observable<BracketGameStartedDto> {
    return this.managerPost(tournamentId,
      `rounds/${roundNo}/matches/${this.segment(matchId)}/game`, managerCapability);
  }

  getRoundOneStandings(tournamentId: string, managerCapability: string): Observable<TournamentStandingsDto> {
    return this.http.get<TournamentStandingsDto>(`${this.tournamentUrl(tournamentId)}/rounds/1/standings`, {
      headers: this.managerHeaders(managerCapability)
    });
  }

  /** Lists all locally stored participant codes, including multiple people in one browser. */
  getParticipantCredentials(tournamentId: string): ParticipantCredential[] {
    return this.readCredentials().filter((credential) => credential.tournamentId === tournamentId)
      .map(({ id, capability, registrationId, imported }) => ({ id, capability, registrationId, imported }));
  }

  private managerPost<T>(tournamentId: string, path: string, capability: string,
                         body: object | null = {}): Observable<T> {
    return this.mutate(() => this.http.post<T>(`${this.tournamentUrl(tournamentId)}/${path}`, body, {
      headers: this.managerHeaders(capability)
    }));
  }

  private roundOneChallengeAction(tournamentId: string, credentialId: string, challengeId: string,
                                  action: 'accept' | 'decline' | 'cancel'): Observable<TournamentChallengeDto> {
    const credential = this.requireCredential(tournamentId, credentialId);
    return this.mutate(() => this.http.post<TournamentChallengeDto>(
      `${this.tournamentUrl(tournamentId)}/rounds/1/challenges/${this.segment(challengeId)}/${action}`, {},
      { headers: this.participantHeaders(credential.capability) }
    ));
  }

  private mutate<T>(request: () => Observable<T>): Observable<T> {
    return defer(() => this.ensureCsrf().pipe(concatMap(() => request())));
  }

  private ensureCsrf(): Observable<void> {
    if (this.csrfReady) return of(void 0);
    if (!this.csrfRequest) {
      this.csrfRequest = this.http.get<void>(CSRF_URL, { observe: 'response' }).pipe(
        tap(() => { this.csrfReady = true; }),
        map(() => void 0),
        catchError((error: unknown) => {
          this.csrfRequest = undefined;
          return throwError(() => error);
        }),
        shareReplay({ bufferSize: 1, refCount: false })
      );
    }
    return this.csrfRequest;
  }

  private participantHeaders(capability: string, idempotencyKey?: string): HttpHeaders {
    let headers = new HttpHeaders().set(PARTICIPANT_HEADER, capability);
    if (idempotencyKey !== undefined) headers = headers.set('Idempotency-Key', idempotencyKey);
    return headers;
  }

  private participantDeviceHeaders(capability: string, deviceId: string): HttpHeaders {
    return this.participantHeaders(capability).set('X-Yutmaru-Device-Id', deviceId);
  }

  private managerHeaders(capability: string): HttpHeaders {
    return new HttpHeaders().set(MANAGER_HEADER, capability);
  }

  private requireCredential(tournamentId: string, credentialId: string): StoredCredential {
    const credential = this.readCredentials().find((item) => item.tournamentId === tournamentId && item.id === credentialId);
    if (!credential) throw new Error('이 대회의 참가 코드가 이 브라우저에 저장되어 있지 않습니다.');
    return credential;
  }

  private recordRegistration(tournamentId: string, credentialId: string, registrationId: string): void {
    this.saveCredentials(this.readCredentials().map((credential) =>
      credential.tournamentId === tournamentId && credential.id === credentialId
        ? { ...credential, registrationId } : credential));
  }

  private readCredentials(): StoredCredential[] {
    const raw = this.storage().getItem(CREDENTIALS_KEY);
    if (!raw) return [];
    try {
      const parsed: unknown = JSON.parse(raw);
      if (!Array.isArray(parsed)) return [];
      return parsed.filter((item): item is StoredCredential => this.isStoredCredential(item));
    } catch {
      return [];
    }
  }

  private readManagerCredentials(): Array<{ tournamentId: string; capability: string }> {
    const raw = this.storage().getItem(MANAGER_CREDENTIALS_KEY);
    if (!raw) return [];
    try {
      const parsed: unknown = JSON.parse(raw);
      if (!Array.isArray(parsed)) return [];
      return parsed.filter((item): item is { tournamentId: string; capability: string } =>
        typeof item === 'object' && item !== null
          && typeof (item as { tournamentId?: unknown }).tournamentId === 'string'
          && typeof (item as { capability?: unknown }).capability === 'string'
          && /^[A-Za-z0-9_-]{43}$/.test((item as { capability: string }).capability));
    } catch {
      return [];
    }
  }

  private saveCredentials(credentials: StoredCredential[]): void {
    this.storage().setItem(CREDENTIALS_KEY, JSON.stringify(credentials));
  }

  private isStoredCredential(value: unknown): value is StoredCredential {
    if (typeof value !== 'object' || value === null) return false;
    const item = value as Partial<StoredCredential>;
    return typeof item.id === 'string' && typeof item.capability === 'string'
      && typeof item.tournamentId === 'string'
      && (item.imported === undefined || typeof item.imported === 'boolean')
      && (item.registrationId === undefined || typeof item.registrationId === 'string');
  }

  private storage(): Storage {
    if (typeof localStorage === 'undefined') throw new Error('참가 코드를 안전하게 저장할 수 없습니다.');
    return localStorage;
  }

  private randomToken(): string {
    if (typeof crypto === 'undefined' || typeof crypto.getRandomValues !== 'function') {
      throw new Error('안전한 참가 코드를 생성할 수 없습니다.');
    }
    const bytes = crypto.getRandomValues(new Uint8Array(32));
    let binary = '';
    for (const byte of bytes) binary += String.fromCharCode(byte);
    return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
  }

  private tournamentUrl(id: string): string {
    return `${API_ROOT}/${this.segment(id)}`;
  }

  private segment(value: string): string {
    return encodeURIComponent(value);
  }
}
