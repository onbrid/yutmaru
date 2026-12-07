import { provideHttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  ApplicationReceiptDto, CreateTournamentRequest, PublicRegistrationDto, PublicTournamentDto,
  TournamentApiService, WaitingPoolDto, TournamentChallengeDto, TournamentFinalizedDto,
  TournamentRoundStartedDto, TournamentStandingsDto, TournamentChallengeResultDto,
  TournamentBracketMatchResultDto, TournamentGameStateDto, TournamentBracketRoundDto,
  TournamentSemifinalFollowUpsDto, BracketGameStartedDto, TournamentBracketSnapshotDto
} from './tournament-api.service';

const STORAGE_KEY = 'yutmaru.tournament.participant-credentials.v1';
const MANAGER_STORAGE_KEY = 'yutmaru.tournament.manager-credentials.v1';
const CSRF_URL = '/api/auth/csrf';

describe('TournamentApiService', () => {
  let api: TournamentApiService;
  let http: HttpTestingController;

  beforeEach(() => {
    localStorage.clear();
    document.cookie = 'XSRF-TOKEN=csrf-test-token; path=/';
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting(), TournamentApiService]
    });
    api = TestBed.inject(TournamentApiService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    localStorage.clear();
    document.cookie = 'XSRF-TOKEN=; Max-Age=0; path=/';
  });

  const rules = {
    piecesPerTeam: 4 as const,
    backDoEnabled: false,
    noPiecesPolicy: 'PLACE_FIRST' as const,
    startBackDoPolicy: 'LAST_BEFORE_START' as const,
    determineTeamOrder: true
  };

  const publicTournament: PublicTournamentDto = {
    id: 'tour/1', title: '척사대회', capacity: 16, confirmedCount: 1, pendingCount: 0,
    status: 'RECRUITING', approvalMode: 'ORGANIZER', manuallyClosed: false
  };

  const publicRegistration: PublicRegistrationDto = {
    id: 'reg/1', participantNumber: 1, displayName: '민수', status: 'PENDING',
    appliedAt: '2026-12-03T00:00:00Z', rejectionReason: null
  };

  const waitingPool: WaitingPoolDto = {
    me: { registrationId: 'reg/1', participantNumber: 1, displayName: '민수', wins: 2,
      state: 'WAITING', activityState: 'WAITING' },
    opponents: [{ registrationId: 'reg/2', participantNumber: 2, displayName: '지우', wins: 1,
      state: 'WAITING', activityState: 'WAITING' }],
    incomingChallenges: [], outgoingChallenges: [], activeChallenges: []
  };

  function challenge(status: TournamentChallengeDto['status']): TournamentChallengeDto {
    return { challengeId: 'challenge/1', challengerRegistrationId: 'reg/1', challengedRegistrationId: 'reg/2',
      createdAt: '2026-12-03T00:00:00Z', expiresAt: '2026-12-03T00:05:00Z', respondedAt: null,
      status, publicGameId: null };
  }

  function csrf(): void {
    const request = http.expectOne(CSRF_URL);
    expect(request.request.method).toBe('GET');
    request.flush(null, { status: 204, statusText: 'No Content' });
  }

  it('initializes the existing CSRF flow before a mutation and uses Angular XSRF headers', () => {
    const request: CreateTournamentRequest = {
      title: '척사대회', capacity: 16, approvalMode: 'ORGANIZER', rules
    };
    api.create(request).subscribe();

    const csrfRequest = http.expectOne(CSRF_URL);
    expect(csrfRequest.request.method).toBe('GET');
    csrfRequest.flush(null, { status: 204, statusText: 'No Content' });

    const create = http.expectOne('/api/tournaments');
    expect(create.request.method).toBe('POST');
    expect(create.request.body).toEqual(request);
    expect(create.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    create.flush({
      id: 'tour-1', title: request.title, capacity: request.capacity, status: 'RECRUITING',
      approvalMode: request.approvalMode, managerCapability: 'manager-secret'
    });
  });

  it('loads public details with an escaped path segment and no capability in the URL', () => {
    api.getPublic('tour/1').subscribe((value) => expect(value).toEqual(publicTournament));
    const request = http.expectOne('/api/tournaments/tour%2F1/public');
    expect(request.request.method).toBe('GET');
    expect(request.request.urlWithParams).not.toContain('Capability');
    request.flush(publicTournament);
  });

  it('stores distinct participant capabilities before requests and reuses the same key on retry', () => {
    const first = api.prepareApplication('tour-1');
    const second = api.prepareApplication('tour-1');
    expect(first.capability).not.toBe(second.capability);
    expect(api.getParticipantCredentials('tour-1')).toHaveLength(2);

    api.apply('tour-1', '민수', first.id).subscribe({ error: () => undefined });
    csrf();
    const failedAttempt = http.expectOne('/api/tournaments/tour-1/registrations');
    expect(failedAttempt.request.headers.get('X-Tournament-Participant-Capability')).toBe(first.capability);
    expect(failedAttempt.request.headers.get('Idempotency-Key')).toBe(first.capability);
    expect(failedAttempt.request.urlWithParams).not.toContain(first.capability);
    failedAttempt.flush({ error: 'TOURNAMENT_FULL' }, { status: 409, statusText: 'Conflict' });

    let receipt: ApplicationReceiptDto | undefined;
    api.apply('tour-1', '민수', first.id).subscribe((value) => { receipt = value; });
    const retried = http.expectOne('/api/tournaments/tour-1/registrations');
    expect(retried.request.headers.get('X-Tournament-Participant-Capability')).toBe(first.capability);
    expect(retried.request.headers.get('Idempotency-Key')).toBe(first.capability);
    expect(retried.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    retried.flush({ registrationId: 'reg-1', participantNumber: 3, status: 'PENDING',
      participantToken: first.capability, replayed: true } satisfies ApplicationReceiptDto);

    expect(receipt?.registrationId).toBe('reg-1');
    const stored = JSON.parse(localStorage.getItem(STORAGE_KEY)!) as Array<{ id: string; registrationId?: string }>;
    expect(stored).toHaveLength(2);
    expect(stored.find((item) => item.id === first.id)?.registrationId).toBe('reg-1');
    expect(stored.find((item) => item.id === second.id)?.registrationId).toBeUndefined();
  });

  it('does not expose participant capabilities in status URLs or returned registration DTOs', () => {
    const credential = api.prepareApplication('tour-1');
    api.getMyRegistration('tour-1', credential.id).subscribe((value) => {
      expect(value).toEqual(publicRegistration);
      expect(JSON.stringify(value)).not.toContain(credential.capability);
    });
    const request = http.expectOne('/api/tournaments/tour-1/registrations/me');
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(publicRegistration);
  });

  it('shares participant access only in the URL fragment and safely imports it once per tournament', () => {
    const source = api.prepareApplication('tour/1');
    const shareUrl = api.createParticipantShareUrl('tour/1', source.id,
      'https://example.test/join?tournament=old#other=fragment');
    const parsed = new URL(shareUrl);
    expect(parsed.pathname).toBe('/join');
    expect(parsed.searchParams.get('tournament')).toBe('tour/1');
    expect(parsed.search).not.toContain(source.capability);
    expect(parsed.pathname).not.toContain(source.capability);
    expect(new URLSearchParams(parsed.hash.slice(1)).get('participant')).toBe(source.capability);

    localStorage.clear();
    const imported = api.importParticipantCapability('tour/1', source.capability);
    const duplicate = api.importParticipantCapability('tour/1', source.capability);
    expect(imported.id).toBe(duplicate.id);
    expect(api.getParticipantCredentials('tour/1')).toEqual([expect.objectContaining(imported)]);
    expect(() => api.importParticipantCapability('tour/1', 'invalid')).toThrow('형식이 올바르지');
  });

  it('uses the manager capability header and established management routes', () => {
    const manager = 'manager-secret';
    api.getRegistrations('tour-1', manager).subscribe((items) => expect(items).toEqual([publicRegistration]));
    const list = http.expectOne('/api/tournaments/tour-1/registrations');
    expect(list.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    list.flush([publicRegistration]);

    api.approve('tour-1', 'reg/1', manager).subscribe();
    csrf();
    const approve = http.expectOne('/api/tournaments/tour-1/registrations/reg%2F1/approve');
    expect(approve.request.method).toBe('POST');
    expect(approve.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    approve.flush(publicRegistration);

    api.closeRegistration('tour-1', manager).subscribe();
    const close = http.expectOne('/api/tournaments/tour-1/close-registration');
    close.flush(publicTournament);
    api.reopenRegistration('tour-1', manager).subscribe();
    const reopen = http.expectOne('/api/tournaments/tour-1/reopen-registration');
    reopen.flush(publicTournament);
  });

  it('starts, closes, finalizes and reads Round 1 using only the manager capability and real JSON contracts', () => {
    const manager = 'm'.repeat(43);
    const started: TournamentRoundStartedDto = {
      round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'ACTIVE', targetQualifiers: 2,
        deadlineAt: '2026-12-05T12:00:00Z', startedAt: '2026-12-05T09:00:00Z', endedAt: null },
      participantCount: 8
    };
    api.startRoundOne('tour-1', manager, { targetQualifiers: 2, deadlineAt: started.round.deadlineAt! }).subscribe();
    csrf();
    const start = http.expectOne('/api/tournaments/tour-1/rounds/1/start');
    expect(start.request.method).toBe('POST');
    expect(start.request.body).toEqual({ targetQualifiers: 2, deadlineAt: started.round.deadlineAt });
    expect(start.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(start.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    expect(start.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    start.flush(started);

    api.closeRoundOne('tour-1', manager).subscribe();
    const close = http.expectOne('/api/tournaments/tour-1/rounds/1/close');
    expect(close.request.method).toBe('POST');
    expect(close.request.body).toEqual({});
    expect(close.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    close.flush({ ...started.round, status: 'CLOSING' });

    const standings: TournamentStandingsDto = { round: { ...started.round, status: 'CLOSING' }, activeChallengeCount: 1,
      participants: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '민수', wins: 3,
        state: 'QUALIFIED', activityState: 'QUALIFIED' }] };
    api.getRoundOneStandings('tour-1', manager).subscribe((value) => expect(value).toEqual(standings));
    const get = http.expectOne('/api/tournaments/tour-1/rounds/1/standings');
    expect(get.request.method).toBe('GET');
    expect(get.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(get.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    get.flush(standings);

    const finalized: TournamentFinalizedDto = { status: 'COMPLETED', championRegistrationId: 'reg-1', replayed: false };
    api.finalizeRoundOne('tour-1', manager).subscribe((value) => expect(value).toEqual(finalized));
    const finalize = http.expectOne('/api/tournaments/tour-1/rounds/1/finalize');
    expect(finalize.request.method).toBe('POST');
    expect(finalize.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(finalize.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    finalize.flush(finalized);
  });

  it('stores manager capability locally and keeps it only in the copied link fragment', () => {
    const capability = 'm'.repeat(43);
    api.assertManagerStorageAvailable();
    api.storeManagerCapability('tour-1', capability);
    expect(api.getManagerCapability('tour-1')).toBe(capability);
    const stored = localStorage.getItem(MANAGER_STORAGE_KEY)!;
    expect(stored).toContain(capability);

    const managerUrl = new URL(api.createManagerShareUrl('tour-1', capability,
      'https://game.example/play?api=server#old=secret'));
    expect(managerUrl.searchParams.get('tournament')).toBe('tour-1');
    expect(managerUrl.searchParams.get('manage')).toBe('1');
    expect(managerUrl.search).not.toContain(capability);
    expect(managerUrl.pathname).not.toContain(capability);
    expect(new URLSearchParams(managerUrl.hash.slice(1)).get('manager')).toBe(capability);

    const publicUrl = new URL(api.createPublicTournamentUrl('tour-1', managerUrl.toString()));
    expect(publicUrl.searchParams.has('manage')).toBe(false);
    expect(publicUrl.hash).toBe('');
    expect(publicUrl.href).not.toContain(capability);
  });

  it('imports manager capability from a copied-link fragment and rejects invalid token formats', () => {
    const capability = 'q'.repeat(43);
    api.importManagerCapability('tour-2', capability);
    expect(api.getManagerCapability('tour-2')).toBe(capability);
    expect(() => api.importManagerCapability('tour-2', 'bad')).toThrow('관리 코드를');
  });

  it('sends participant lifecycle and manager decision endpoints with the required bodies', () => {
    const original = api.prepareApplication('tour-1');
    const replacement = api.prepareApplication('tour-1');

    api.withdraw('tour-1', original.id).subscribe();
    csrf();
    const withdraw = http.expectOne('/api/tournaments/tour-1/registrations/withdraw');
    expect(withdraw.request.headers.get('X-Tournament-Participant-Capability')).toBe(original.capability);
    withdraw.flush(publicRegistration);

    api.reapply('tour-1', '민수', original.id, replacement.id).subscribe();
    const reapply = http.expectOne('/api/tournaments/tour-1/registrations/reapply');
    expect(reapply.request.body).toEqual({ displayName: '민수' });
    expect(reapply.request.headers.get('X-Tournament-Participant-Capability')).toBe(original.capability);
    expect(reapply.request.headers.get('Idempotency-Key')).toBe(replacement.capability);
    reapply.flush({ registrationId: 'reg-2', participantNumber: 2, status: 'PENDING',
      participantToken: replacement.capability, replayed: false } satisfies ApplicationReceiptDto);

    api.reject('tour-1', 'reg-1', 'manager-secret').subscribe();
    const reject = http.expectOne('/api/tournaments/tour-1/registrations/reg-1/reject');
    expect(reject.request.body).toBeNull();
    reject.flush(publicRegistration);

    api.remove('tour-1', 'reg-1', 'manager-secret', '본인 확인 후 제외').subscribe();
    const remove = http.expectOne('/api/tournaments/tour-1/registrations/reg-1/remove');
    expect(remove.request.body).toEqual({ reason: '본인 확인 후 제외' });
    remove.flush(publicRegistration);

    api.cancel('tour-1', 'manager-secret', '운영 취소').subscribe();
    const cancel = http.expectOne('/api/tournaments/tour-1/cancel');
    expect(cancel.request.body).toEqual({ reason: '운영 취소' });
    cancel.flush(publicTournament);
  });

  it('creates knockout rounds, semifinal follow-ups and bracket games using the controller DTOs', () => {
    const manager = 'm'.repeat(43);
    const semifinal: TournamentBracketRoundDto = {
      roundNo: 3, type: 'SEMIFINAL', status: 'ACTIVE', targetQualifiers: 4,
      deadlineAt: null, startedAt: '2026-12-05T09:00:00Z', endedAt: null, version: 2,
      participants: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '민수', state: 'ACTIVE' }],
      matches: [{ matchId: 'match-1', matchOrder: 1, participantARegistrationId: 'reg-1',
        participantBRegistrationId: 'reg-2', status: 'ACTIVE', winnerRegistrationId: null,
        loserRegistrationId: null, publicGameId: 'public-game-1' }], replayed: false
    };
    const finalRound: TournamentBracketRoundDto = { ...semifinal, roundNo: 4, type: 'FINAL' };
    const thirdPlaceRound: TournamentBracketRoundDto = { ...finalRound, type: 'THIRD_PLACE' };
    const followUps: TournamentSemifinalFollowUpsDto = { finalRound, thirdPlaceRound, replayed: false };
    const startedGame: BracketGameStartedDto = {
      matchId: 'match/4', publicGameId: 'public-game-4', status: 'ACTIVE', replayed: true
    };

    api.createRoundTwoBracket('tour/1', manager).subscribe((value) => expect(value).toEqual({
      ...semifinal, roundNo: 2, type: 'KNOCKOUT'
    }));
    csrf();
    const createRoundTwo = http.expectOne('/api/tournaments/tour%2F1/rounds/2/bracket');
    expect(createRoundTwo.request.method).toBe('POST');
    expect(createRoundTwo.request.body).toEqual({});
    expect(createRoundTwo.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(createRoundTwo.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    expect(createRoundTwo.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(createRoundTwo.request.urlWithParams).not.toContain(manager);
    createRoundTwo.flush({ ...semifinal, roundNo: 2, type: 'KNOCKOUT' } satisfies TournamentBracketRoundDto);

    api.createNextBracketRound('tour/1', 3, manager).subscribe((value) => expect(value).toEqual(semifinal));
    const nextRound = http.expectOne('/api/tournaments/tour%2F1/rounds/3/next-bracket');
    expect(nextRound.request.method).toBe('POST');
    expect(nextRound.request.body).toEqual({});
    expect(nextRound.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(nextRound.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    nextRound.flush(semifinal satisfies TournamentBracketRoundDto);

    api.createSemifinalFollowUps('tour/1', 3, manager).subscribe((value) => expect(value).toEqual(followUps));
    const followUpRequest = http.expectOne('/api/tournaments/tour%2F1/rounds/3/semifinal-follow-ups');
    expect(followUpRequest.request.method).toBe('POST');
    expect(followUpRequest.request.body).toEqual({});
    expect(followUpRequest.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(followUpRequest.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    followUpRequest.flush(followUps satisfies TournamentSemifinalFollowUpsDto);

    api.createOrRecoverBracketGame('tour/1', 4, 'match/4', manager)
      .subscribe((value) => expect(value).toEqual(startedGame));
    const gameRequest = http.expectOne('/api/tournaments/tour%2F1/rounds/4/matches/match%2F4/game');
    expect(gameRequest.request.method).toBe('POST');
    expect(gameRequest.request.body).toEqual({});
    expect(gameRequest.request.headers.get('X-Tournament-Manager-Capability')).toBe(manager);
    expect(gameRequest.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    expect(gameRequest.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(gameRequest.request.urlWithParams).not.toContain(manager);
    gameRequest.flush(startedGame satisfies BracketGameStartedDto);
  });

  it('loads the round-one waiting pool using the selected participant capability header', () => {
    const credential = api.prepareApplication('tour/1');
    api.getRoundOneWaitingPool('tour/1', credential.id).subscribe((value) => expect(value).toEqual(waitingPool));
    const request = http.expectOne('/api/tournaments/tour%2F1/rounds/1/waiting-pool');
    expect(request.request.method).toBe('GET');
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(waitingPool);
  });

  it('loads the participant bracket snapshot with participant capability header and snapshot DTO casing', () => {
    const credential = api.prepareApplication('tour/1');
    const snapshot: TournamentBracketSnapshotDto = {
      rounds: [{ roundNo: 2, type: 'KNOCKOUT', status: 'ACTIVE', targetQualifiers: 2,
        deadlineAt: null, startedAt: '2026-12-05T09:00:00Z', endedAt: null, version: 3,
        participants: [{ registrationId: 'reg/1', participantNumber: 1, displayName: '민수', state: 'ACTIVE' }],
        matches: [{ matchId: 'match/1', matchOrder: 1, participantARegistrationId: 'reg/1',
          participantBRegistrationId: 'reg/2', status: 'ACTIVE', winnerRegistrationId: null,
          loserRegistrationId: null, publicGameId: 'game-1' }] }],
      finalStandings: [{ registrationId: 'reg/1', participantNumber: 1, displayName: '민수', finalRank: 1,
        roundOneWins: 3, eliminationRoundNo: null, eliminationMatchId: null }]
    };
    api.getParticipantBracket('tour/1', credential.id).subscribe((value) => {
      expect(value).toEqual(snapshot);
      expect(JSON.stringify(value)).not.toContain(credential.capability);
    });
    const request = http.expectOne('/api/tournaments/tour%2F1/bracket');
    expect(request.request.method).toBe('GET');
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.headers.has('X-Tournament-Manager-Capability')).toBe(false);
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(snapshot);
  });

  it('loads the manager bracket snapshot with manager capability header and no CSRF mutation flow', () => {
    const capability = 'm'.repeat(43);
    const snapshot: TournamentBracketSnapshotDto = {
      rounds: [{ roundNo: 4, type: 'FINAL', status: 'CLOSED', targetQualifiers: 2,
        deadlineAt: null, startedAt: '2026-12-05T11:00:00Z', endedAt: '2026-12-05T11:20:00Z', version: 5,
        participants: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '민수', state: 'ADVANCED' }],
        matches: [{ matchId: 'match-4', matchOrder: 1, participantARegistrationId: 'reg-1',
          participantBRegistrationId: 'reg-2', status: 'COMPLETED', winnerRegistrationId: 'reg-1',
          loserRegistrationId: 'reg-2', publicGameId: 'game-4' }] }],
      finalStandings: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '민수', finalRank: 1,
        roundOneWins: 3, eliminationRoundNo: null, eliminationMatchId: null }]
    };
    api.getManagerBracket('tour/1', capability).subscribe((value) => {
      expect(value).toEqual(snapshot);
      expect(JSON.stringify(value)).not.toContain(capability);
    });
    const request = http.expectOne('/api/tournaments/tour%2F1/manager/bracket');
    expect(request.request.method).toBe('GET');
    expect(request.request.headers.get('X-Tournament-Manager-Capability')).toBe(capability);
    expect(request.request.headers.has('X-Tournament-Participant-Capability')).toBe(false);
    expect(request.request.headers.has('X-XSRF-TOKEN')).toBe(false);
    expect(request.request.urlWithParams).not.toContain(capability);
    request.flush(snapshot);
  });

  it('creates a round-one challenge after CSRF initialization with participant capability and opponent body', () => {
    const credential = api.prepareApplication('tour-1');
    api.createRoundOneChallenge('tour-1', credential.id, 'reg/2').subscribe((value) => expect(value.status).toBe('PENDING'));
    csrf();
    const request = http.expectOne('/api/tournaments/tour-1/rounds/1/challenges');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ opponentRegistrationId: 'reg/2' });
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(challenge('PENDING'));
  });

  it.each([
    ['accept', 'accept', 'ACCEPTED'], ['decline', 'decline', 'DECLINED'], ['cancel', 'cancel', 'CANCELLED']
  ] as const)('sends participant challenge %s action with CSRF and capability headers', (method, route, status) => {
    const credential = api.prepareApplication('tour-1');
    const result = method === 'accept' ? api.acceptRoundOneChallenge('tour-1', credential.id, 'challenge/1')
      : method === 'decline' ? api.declineRoundOneChallenge('tour-1', credential.id, 'challenge/1')
        : api.cancelRoundOneChallenge('tour-1', credential.id, 'challenge/1');
    result.subscribe((value) => expect(value.status).toBe(status));
    csrf();
    const request = http.expectOne(`/api/tournaments/tour-1/rounds/1/challenges/challenge%2F1/${route}`);
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({});
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(challenge(status));
  });

  it.each([
    ['round-one challenge', '/api/tournaments/tour%2F1/rounds/1/challenges/challenge%2F1/join',
      (credentialId: string, deviceId: string) => api.joinRoundOneChallengeGame('tour/1', credentialId, 'challenge/1', deviceId)],
    ['bracket match', '/api/tournaments/tour%2F1/rounds/3/matches/match%2F1/join',
      (credentialId: string, deviceId: string) => api.joinBracketMatchGame('tour/1', 3, 'match/1', credentialId, deviceId)]
  ] as const)('joins a %s game with participant, device and CSRF headers', (_name, url, invoke) => {
    const credential = api.prepareApplication('tour/1');
    const game: TournamentGameStateDto = {
      id: 'public-game-1', activeTeam: 0, activeParticipant: '민수', status: 'PLAYING', teams: [],
      pendingResults: [], selectedResult: null, canThrow: true
    };
    invoke(credential.id, 'device-id-1').subscribe((value) => expect(value).toEqual(game));
    csrf();
    const request = http.expectOne(url);
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({});
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.headers.get('X-Yutmaru-Device-Id')).toBe('device-id-1');
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(game);
  });

  it.each([
    ['round-one challenge', '/api/tournaments/tour%2F1/rounds/1/challenges/challenge%2F1/result',
      (credentialId: string, _deviceId: string) => api.consumeRoundOneChallengeResult('tour/1', credentialId, 'challenge/1'),
      { challengeId: 'challenge/1', publicGameId: 'public-game-1', tournamentId: 'tour/1', roundNo: 1,
        winnerRegistrationId: 'reg/1', loserRegistrationId: 'reg/2', gameVersion: 17,
        gameEndedAt: '2026-12-05T09:00:00Z', consumedAt: '2026-12-05T09:01:00Z' } satisfies TournamentChallengeResultDto],
    ['bracket match', '/api/tournaments/tour%2F1/rounds/3/matches/match%2F1/result',
      (credentialId: string, _deviceId: string) => api.consumeBracketMatchResult('tour/1', 3, 'match/1', credentialId),
      { matchId: 'match/1', publicGameId: 'public-game-1', tournamentId: 'tour/1', roundNo: 3,
        winnerRegistrationId: 'reg/1', loserRegistrationId: 'reg/2', gameVersion: 17,
        gameEndedAt: '2026-12-05T09:00:00Z', consumedAt: '2026-12-05T09:01:00Z' } satisfies TournamentBracketMatchResultDto]
  ] as const)('consumes a %s result with an empty body and public response DTO', (_name, url, invoke, result) => {
    const credential = api.prepareApplication('tour/1');
    const consume = invoke as unknown as (credentialId: string, deviceId: string) =>
      Observable<TournamentChallengeResultDto | TournamentBracketMatchResultDto>;
    consume(credential.id, '').subscribe((value) => {
      expect(value).toEqual(result);
      expect(value).not.toHaveProperty('gameId');
    });
    csrf();
    const request = http.expectOne(url);
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toBeNull();
    expect(request.request.headers.get('X-Tournament-Participant-Capability')).toBe(credential.capability);
    expect(request.request.headers.get('X-Yutmaru-Device-Id')).toBeNull();
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('csrf-test-token');
    expect(request.request.urlWithParams).not.toContain(credential.capability);
    request.flush(result);
  });

  it('surfaces a server rejection from tournament game join without changing the response contract', () => {
    const credential = api.prepareApplication('tour-1');
    let error: unknown;
    api.joinRoundOneChallengeGame('tour-1', credential.id, 'challenge-1', 'device-1')
      .subscribe({ error: (value) => { error = value; } });
    csrf();
    const request = http.expectOne('/api/tournaments/tour-1/rounds/1/challenges/challenge-1/join');
    request.flush({ error: 'FORBIDDEN' }, { status: 403, statusText: 'Forbidden' });
    expect(error).toMatchObject({ status: 403, error: { error: 'FORBIDDEN' } });
  });
});
