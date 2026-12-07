import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { TestBed } from '@angular/core/testing';
import { of, throwError } from 'rxjs';
import QRCode from 'qrcode';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { TournamentApiService, TournamentBracketRoundDto, TournamentBracketSnapshotDto } from './tournament-api.service';
import { TournamentManagerComponent } from './tournament-manager.component';

const managerCode = 'x'.repeat(43);
const tournament = {
  id: 'tour-1', title: '우리 동네 척사대회', capacity: 16, confirmedCount: 1, pendingCount: 1,
  status: 'RECRUITING' as const, approvalMode: 'ORGANIZER' as const, manuallyClosed: false
};
const registration = {
  id: 'reg-1', participantNumber: 2, displayName: '지우', status: 'PENDING' as const,
  appliedAt: '2026-12-03T00:00:00Z', rejectionReason: null
};

describe('TournamentManagerComponent', () => {
  let api: any;

  beforeEach(() => {
    window.history.replaceState({}, '', '/?api=server');
    api = {
      assertManagerStorageAvailable: vi.fn(),
      create: vi.fn(() => of({ ...tournament, managerCapability: managerCode })),
      storeManagerCapability: vi.fn(),
      getManagerCapability: vi.fn(() => managerCode),
      importManagerCapability: vi.fn(),
      getPublic: vi.fn(() => of(tournament)),
      getRegistrations: vi.fn(() => of([registration])),
      approve: vi.fn(() => of({ ...registration, status: 'CONFIRMED' })),
      reject: vi.fn(() => of({ ...registration, status: 'REJECTED' })),
      remove: vi.fn(() => of({ ...registration, status: 'WITHDRAWN' })),
      closeRegistration: vi.fn(() => of({ ...tournament, manuallyClosed: true })),
      reopenRegistration: vi.fn(() => of(tournament)),
      cancel: vi.fn(() => of({ ...tournament, status: 'CANCELLED' })),
      startRoundOne: vi.fn(() => of({ round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'ACTIVE', targetQualifiers: 1,
        deadlineAt: '2026-12-06T00:00:00Z', startedAt: '2026-12-05T00:00:00Z', endedAt: null }, participantCount: 2 })),
      closeRoundOne: vi.fn(() => of({ roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSING', targetQualifiers: 1,
        deadlineAt: '2026-12-06T00:00:00Z', startedAt: '2026-12-05T00:00:00Z', endedAt: null })),
      finalizeRoundOne: vi.fn(() => of({ status: 'COMPLETED', championRegistrationId: 'reg-1', replayed: false })),
      createRoundTwoBracket: vi.fn(),
      createNextBracketRound: vi.fn(),
      createSemifinalFollowUps: vi.fn(),
      createOrRecoverBracketGame: vi.fn(),
      getManagerBracket: vi.fn(() => throwError(() => new HttpErrorResponse({ status: 404 }))),
      getRoundOneStandings: vi.fn(() => throwError(() => new HttpErrorResponse({ status: 409 }))),
      createPublicTournamentUrl: vi.fn(() => 'https://example.test/?tournament=tour-1'),
      createManagerShareUrl: vi.fn(() => `https://example.test/?tournament=tour-1#manager=${managerCode}`)
    };
    TestBed.configureTestingModule({
      imports: [TournamentManagerComponent],
      providers: [provideHttpClient(), { provide: TournamentApiService, useValue: api }]
    });
  });

  afterEach(() => { vi.restoreAllMocks(); });

  it('validates recruitment title and capacity before sending create', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.title = ' 대회 ';
    component.capacity = 129;
    component.create();
    expect(api.create).not.toHaveBeenCalled();
    expect(component.errorMessage).toContain('2~128명');

    component.capacity = 16;
    component.title = ' '.repeat(2);
    component.create();
    expect(api.create).not.toHaveBeenCalled();
    expect(component.errorMessage).toContain('대회명');
  });

  it('creates with the full existing rules contract and persists manager access before showing links', () => {
    const timerSpy = vi.spyOn(globalThis, 'setInterval');
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.initialCreate = true;
    component.title = ' 우리 동네 대회 ';
    component.capacity = 24;
    component.approvalMode = 'IMMEDIATE';
    component.piecesPerTeam = 3;
    component.backDoEnabled = true;
    component.noPiecesPolicy = 'PLACE_LAST_OUTER';
    component.startBackDoPolicy = 'FIRST_SQUARE';
    component.determineTeamOrder = false;
    component.create();

    expect(api.assertManagerStorageAvailable).toHaveBeenCalledOnce();
    expect(api.create).toHaveBeenCalledWith({
      title: '우리 동네 대회', capacity: 24, approvalMode: 'IMMEDIATE',
      rules: { piecesPerTeam: 3, backDoEnabled: true, noPiecesPolicy: 'PLACE_LAST_OUTER',
        startBackDoPolicy: 'FIRST_SQUARE', determineTeamOrder: false }
    });
    expect(api.storeManagerCapability).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.tournament?.id).toBe('tour-1');
    expect(component.managerCapability).toBe(managerCode);
    expect(timerSpy).toHaveBeenCalledWith(expect.any(Function), 8000);
    expect(new URL(window.location.href).searchParams.get('manage')).toBe('1');
    expect(window.location.hash).toBe('');
  });

  it('imports manager access from fragment, stores it, and removes the fragment from address', () => {
    window.history.replaceState({}, '', `/?api=server&tournament=tour-1&manage=1#manager=${managerCode}`);
    api.getManagerCapability.mockReturnValue('');
    api.importManagerCapability.mockImplementation(() => api.getManagerCapability.mockReturnValue(managerCode));
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.componentInstance.tournamentId = 'tour-1';
    fixture.detectChanges();
    expect(api.importManagerCapability).toHaveBeenCalledWith('tour-1', managerCode);
    expect(window.location.hash).toBe('');
    expect(fixture.nativeElement.textContent).not.toContain(managerCode);
    expect(api.getRegistrations).toHaveBeenCalledWith('tour-1', managerCode);
  });

  it('presents unrecoverable guidance when manager capability is absent', () => {
    window.history.replaceState({}, '', '/?api=server&tournament=tour-1&manage=1');
    api.getManagerCapability.mockReturnValue('');
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.componentInstance.tournamentId = 'tour-1';
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('복구할 수 없습니다');
    expect(api.getRegistrations).not.toHaveBeenCalled();
  });

  it('sends rejection reason and refreshes the manager roster', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = tournament;
    component.beginReasonAction(registration, 'reject');
    component.actionReason = '  정원 초과 확인  ';
    component.submitReasonAction();
    expect(api.reject).toHaveBeenCalledWith('tour-1', 'reg-1', managerCode, '정원 초과 확인');
    expect(api.getRegistrations).toHaveBeenCalled();
    expect(component.actionRegistrationId).toBeNull();
  });

  it('prevents participant decisions after tournament cancellation', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = tournament;
    component.beginReasonAction(registration, 'reject');
    component.actionReason = '취소 전 입력한 사유';
    component.tournament = { ...tournament, status: 'CANCELLED' };
    component.approve(registration);
    component.submitReasonAction();
    expect(api.approve).not.toHaveBeenCalled();
    expect(api.reject).not.toHaveBeenCalled();
    expect(component.actionRegistrationId).toBe('reg-1');
  });

  it('supports capacity-aware recruitment reopen and maps conflict/network errors', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED', manuallyClosed: true };
    component.changeRecruitment();
    expect(api.reopenRegistration).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.noticeMessage).toContain('다시 열었어요');

    api.closeRegistration.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })));
    component.tournament = tournament;
    component.changeRecruitment();
    expect(component.errorMessage).toContain('상태가 바뀌어');
  });

  it('treats a missing Round 1 standings record as the normal not-started state', () => {
    api.getPublic.mockReturnValue(of({ ...tournament, status: 'REGISTRATION_CLOSED', pendingCount: 0 }));
    api.getRoundOneStandings.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 404 })));
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.componentInstance.tournamentId = 'tour-1';
    fixture.detectChanges();
    expect(fixture.componentInstance.roundOne).toBeNull();
    expect(fixture.componentInstance.errorMessage).toBe('');
    expect(fixture.nativeElement.textContent).toContain('1라운드 운영');
  });

  it('starts Round 1 with the manager-configured qualifier target and ISO deadline after recruitment closes', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED', confirmedCount: 8, pendingCount: 0 };
    component.targetQualifiers = 3;
    component.roundDeadlineLocal = '2099-06-01T18:30';
    component.startFirstRound();
    expect(api.startRoundOne).toHaveBeenCalledWith('tour-1', managerCode, {
      targetQualifiers: 3, deadlineAt: new Date('2099-06-01T18:30').toISOString()
    });
    expect(component.noticeMessage).toContain('1라운드를 시작');
  });

  it('rejects invalid Round 1 settings and displays draining status and outstanding approved games', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.detectChanges();
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED', confirmedCount: 3, pendingCount: 0 };
    component.targetQualifiers = 4;
    component.roundDeadlineLocal = '2099-06-01T18:30';
    component.startFirstRound();
    expect(api.startRoundOne).not.toHaveBeenCalled();
    expect(component.errorMessage).toContain('진출 인원');

    component.roundOne = {
      round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSING', targetQualifiers: 2,
        deadlineAt: '2099-06-01T18:30:00Z', startedAt: '2026-12-05T00:00:00Z', endedAt: null },
      activeChallengeCount: 1,
      participants: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '지우', wins: 2,
        state: 'WAITING', activityState: 'MATCH_ACTIVE' }]
    };
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('진행 중 대전 마무리 중');
    expect(fixture.nativeElement.textContent).toContain('승인된');
    expect(fixture.nativeElement.textContent).toContain('1건');
  });

  it('allows manager close only after the deadline and finalizes a closed single-qualifier round', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.detectChanges();
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED' };
    component.roundOne = { round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'ACTIVE', targetQualifiers: 1,
      deadlineAt: '2000-01-01T00:00:00Z', startedAt: '1999-01-01T00:00:00Z', endedAt: null },
      activeChallengeCount: 1, participants: [] };
    component.closeFirstRound();
    expect(api.closeRoundOne).toHaveBeenCalledWith('tour-1', managerCode);
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED' };
    component.roundOne = { round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSED', targetQualifiers: 1,
      deadlineAt: '2000-01-01T00:00:00Z', startedAt: '1999-01-01T00:00:00Z', endedAt: '2000-01-01T00:01:00Z' },
      activeChallengeCount: 0,
      participants: [{ registrationId: 'reg-1', participantNumber: 1, displayName: '지우', wins: 3,
        state: 'QUALIFIED', activityState: 'QUALIFIED' }] };
    component.finalizeFirstRound();
    expect(api.finalizeRoundOne).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.noticeMessage).toContain('대회 결과 단계');
  });

  it('creates Round 2 only from a closed first round with multiple qualifiers', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.bracketSnapshotInitialized = true;
    component.roundOne = { round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSED', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null }, activeChallengeCount: 0,
      participants: [
        { registrationId: 'r1', participantNumber: 1, displayName: '가람', wins: 3, state: 'QUALIFIED', activityState: 'QUALIFIED' },
        { registrationId: 'r2', participantNumber: 2, displayName: '나래', wins: 3, state: 'QUALIFIED', activityState: 'QUALIFIED' }
      ] };
    component.bracketCreateAvailable = true;
    const round: TournamentBracketRoundDto = { roundNo: 2, type: 'FINAL', status: 'ACTIVE', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null, version: 1, replayed: false,
      participants: [
        { registrationId: 'r1', participantNumber: 1, displayName: '가람', state: 'ACTIVE' },
        { registrationId: 'r2', participantNumber: 2, displayName: '나래', state: 'ACTIVE' }
      ], matches: [{ matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2',
        status: 'SCHEDULED', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: null }] };
    api.createRoundTwoBracket.mockReturnValue(of(round));
    api.getManagerBracket.mockReturnValue(of({ rounds: [((({ replayed: _replayed, ...saved }) => saved)(round))] }));
    expect(component.canCreateInitialBracket).toBe(true);
    component.createInitialBracket();
    expect(api.createRoundTwoBracket).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.bracketRounds).toEqual([((({ replayed: _replayed, ...saved }) => saved)(round))]);
    expect(component.bracketCreateAvailable).toBe(false);
  });

  it.each([
    ['two entrants', 'FINAL', 'SCHEDULED'],
    ['three entrants with bye', 'KNOCKOUT', 'BYE'],
    ['four entrants', 'SEMIFINAL', 'SCHEDULED']
  ])('renders server generated %s bracket structure without inventing placements', (label, type, status) => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournament = { ...tournament, status: 'REGISTRATION_CLOSED' };
    component.bracketSnapshotInitialized = true;
    const participants = [1, 2, 3, 4].map((number) => ({ registrationId: `r${number}`,
      participantNumber: number, displayName: `선수${number}`, state: 'ACTIVE' as const }));
    const matches = status === 'BYE'
      ? [
        { matchId: 'm-bye', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: null,
          status: 'BYE' as const, winnerRegistrationId: 'r1', loserRegistrationId: null, publicGameId: null },
        { matchId: 'm-game', matchOrder: 2, participantARegistrationId: 'r2', participantBRegistrationId: 'r3',
          status: 'SCHEDULED' as const, winnerRegistrationId: null, loserRegistrationId: null, publicGameId: null }
      ]
      : [{ matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2',
        status: status as 'SCHEDULED' | 'BYE', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: null }];
    component.bracketRounds = [{ roundNo: 2, type: type as TournamentBracketRoundDto['type'], status: 'ACTIVE',
      targetQualifiers: 2, deadlineAt: null, startedAt: null, endedAt: null, version: 1,
      participants: participants.slice(0, status === 'BYE' ? 3 : type === 'FINAL' ? 2 : 4), matches }];
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('선수1');
    expect(fixture.nativeElement.textContent).toContain(type === 'FINAL' ? '결승 · 1·2위전' : type === 'SEMIFINAL' ? '준결승' : '토너먼트');
    expect(fixture.nativeElement.textContent).toContain(status === 'BYE' ? '부전승' : '경기 대기');
    expect(fixture.nativeElement.textContent).not.toContain('publicGameId');
  });

  it('does not allow the next round before all games resolve and creates both semifinal follow-up matches together', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    const semifinal: TournamentBracketRoundDto = { roundNo: 3, type: 'SEMIFINAL', status: 'ACTIVE', targetQualifiers: 4,
      deadlineAt: null, startedAt: null, endedAt: null, version: 1, replayed: false,
      participants: [], matches: [
        { matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2', status: 'ACTIVE', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: 'hidden-1' },
        { matchId: 'm2', matchOrder: 2, participantARegistrationId: 'r3', participantBRegistrationId: 'r4', status: 'COMPLETED', winnerRegistrationId: 'r3', loserRegistrationId: 'r4', publicGameId: 'hidden-2' }
      ] };
    component.bracketRounds = [semifinal];
    expect(component.canCreateNextRound(semifinal)).toBe(false);
    const completed = { ...semifinal, matches: semifinal.matches.map((match) => ({ ...match,
      status: 'COMPLETED' as const })) };
    component.bracketRounds = [completed];
    component.bracketSnapshotInitialized = true;
    expect(component.canCreateNextRound(completed)).toBe(true);
    const finalRound = { ...completed, roundNo: 4, type: 'FINAL' as const };
    const thirdPlaceRound = { ...completed, roundNo: 5, type: 'THIRD_PLACE' as const };
    api.createSemifinalFollowUps.mockReturnValue(of({ finalRound, thirdPlaceRound, replayed: false }));
    api.getManagerBracket.mockReturnValue(of({ rounds: [completed, finalRound, thirdPlaceRound] }));
    component.createNextRound(completed);
    expect(api.createSemifinalFollowUps).toHaveBeenCalledWith('tour-1', 3, managerCode);
    expect(component.bracketRounds.map((round) => round.type)).toEqual(['SEMIFINAL', 'FINAL', 'THIRD_PLACE']);
  });

  it('keeps public game identifiers hidden and handles create or recover only for one-to-one matches', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    const round: TournamentBracketRoundDto = { roundNo: 2, type: 'KNOCKOUT', status: 'ACTIVE', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null, version: 1, replayed: false,
      participants: [
        { registrationId: 'r1', participantNumber: 1, displayName: '가람', state: 'ACTIVE' },
        { registrationId: 'r2', participantNumber: 2, displayName: '나래', state: 'ACTIVE' }
      ], matches: [{ matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2',
        status: 'SCHEDULED', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: null }] };
    component.bracketRounds = [round];
    component.bracketSnapshotInitialized = true;
    api.createOrRecoverBracketGame.mockReturnValue(of({ matchId: 'm1', publicGameId: 'internal-public-id', status: 'ACTIVE', replayed: false }));
    api.getManagerBracket.mockReturnValue(of({ rounds: [{ ...round, matches: [{ ...round.matches[0], status: 'ACTIVE' }] }] }));
    component.createOrRecoverMatch(round, round.matches[0]);
    expect(api.createOrRecoverBracketGame).toHaveBeenCalledWith('tour-1', 2, 'm1', managerCode);
    expect(component.bracketRounds[0].matches[0].status).toBe('ACTIVE');
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).not.toContain('internal-public-id');
  });

  it('restores persisted rounds from manager snapshot after refresh without relying on replayed', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    const round: TournamentBracketRoundDto = { roundNo: 2, type: 'KNOCKOUT', status: 'ACTIVE', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null, version: 1, replayed: false,
      participants: [{ registrationId: 'r1', participantNumber: 1, displayName: '가람', state: 'ACTIVE' },
        { registrationId: 'r2', participantNumber: 2, displayName: '나래', state: 'ACTIVE' }],
      matches: [{ matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2',
        status: 'ACTIVE', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: 'private-id' }] };
    const { replayed: _replayed, ...snapshotRound } = round;
    const snapshot: TournamentBracketSnapshotDto = { rounds: [snapshotRound] };
    api.getManagerBracket.mockReturnValue(of(snapshot));
    component.refreshManagerBracket();
    expect(api.getManagerBracket).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.bracketRounds).toEqual([snapshotRound]);
    expect(component.bracketSnapshotInitialized).toBe(true);
    expect(component.bracketRounds[0]).not.toHaveProperty('replayed');
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).not.toContain('private-id');
  });

  it('renders final standings in rank order and leaves rankless entrants unranked', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    api.getManagerBracket.mockReturnValue(of({ rounds: [], finalStandings: [
      { registrationId: 'r-null', participantNumber: 5, displayName: '다온', finalRank: null,
        roundOneWins: 2, eliminationRoundNo: 2, eliminationMatchId: 'm5' },
      { registrationId: 'r-two', participantNumber: 2, displayName: '나래', finalRank: 2,
        roundOneWins: 3, eliminationRoundNo: 4, eliminationMatchId: 'm2' },
      { registrationId: 'r-one', participantNumber: 1, displayName: '가온', finalRank: 1,
        roundOneWins: 3, eliminationRoundNo: null, eliminationMatchId: null }
    ] }));

    component.refreshManagerBracket();
    fixture.detectChanges();

    expect(component.finalStandings.map((standing) => standing.registrationId)).toEqual(['r-one', 'r-two', 'r-null']);
    const text = fixture.nativeElement.querySelector('.final-standings-panel')?.textContent ?? '';
    expect(text).toContain('1위');
    expect(text).toContain('2라운드 탈락 · 1라운드 2승');
    expect(text).not.toContain('5위');
    expect(text).not.toContain('3위');
  });

  it('keeps older bracket snapshots without finalStandings unchanged', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    api.getManagerBracket.mockReturnValue(of({ rounds: [] }));
    component.refreshManagerBracket();
    fixture.detectChanges();
    expect(component.finalStandings).toEqual([]);
    expect(fixture.nativeElement.querySelector('.final-standings-panel')).toBeNull();
  });

  it('refreshes match state whenever Round 1 standings are refreshed', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    api.getRoundOneStandings.mockReturnValue(of({
      round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSED', targetQualifiers: 2,
        deadlineAt: null, startedAt: null, endedAt: null }, activeChallengeCount: 0, participants: []
    }));
    const savedRound = { roundNo: 2, type: 'KNOCKOUT' as const, status: 'ACTIVE' as const, targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null, version: 2, participants: [], matches: [
        { matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2',
          status: 'COMPLETED' as const, winnerRegistrationId: 'r1', loserRegistrationId: 'r2', publicGameId: null }
      ] };
    api.getManagerBracket.mockReturnValue(of({ rounds: [savedRound] }));
    component.refreshRoundOne();
    expect(api.getManagerBracket).toHaveBeenCalledWith('tour-1', managerCode);
    expect(component.bracketRounds[0].matches[0].status).toBe('COMPLETED');
    expect(component.canCreateNextRound(component.bracketRounds[0])).toBe(true);
  });

  it('treats a manager snapshot 404 as no bracket and enables Round 2 creation after closed standings', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.roundOne = { round: { roundNo: 1, type: 'RANDOM_LEAGUE', status: 'CLOSED', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null }, activeChallengeCount: 0, participants: [
        { registrationId: 'r1', participantNumber: 1, displayName: '가람', wins: 3, state: 'QUALIFIED', activityState: 'QUALIFIED' },
        { registrationId: 'r2', participantNumber: 2, displayName: '나래', wins: 3, state: 'QUALIFIED', activityState: 'QUALIFIED' }
      ] };
    component.bracketCreateAvailable = true;
    api.getManagerBracket.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 404 })));
    component.refreshManagerBracket();
    expect(component.bracketRounds).toEqual([]);
    expect(component.bracketSnapshotInitialized).toBe(true);
    expect(component.canCreateInitialBracket).toBe(true);
    expect(component.bracketErrorMessage).toBe('');
    expect(api.createRoundTwoBracket).not.toHaveBeenCalled();
  });

  it('marks access lost on manager snapshot 403 and offers refresh recovery for server errors', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    api.getManagerBracket.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 403 })));
    component.refreshManagerBracket();
    expect(component.accessLost).toBe(true);
    expect(component.bracketErrorMessage).toContain('진행자 권한');
    api.getManagerBracket.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })));
    component.refreshManagerBracket();
    expect(component.bracketErrorMessage).toContain('새로고침');
  });

  it('uses the knockout next-round API only after all bracket games are resolved', () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.bracketSnapshotInitialized = true;
    const round: TournamentBracketRoundDto = { roundNo: 2, type: 'KNOCKOUT', status: 'ACTIVE', targetQualifiers: 2,
      deadlineAt: null, startedAt: null, endedAt: null, version: 1, replayed: false,
      participants: [], matches: [
        { matchId: 'm1', matchOrder: 1, participantARegistrationId: 'r1', participantBRegistrationId: 'r2', status: 'ACTIVE', winnerRegistrationId: null, loserRegistrationId: null, publicGameId: null }
      ] };
    const savedRound = (({ replayed: _replayed, ...saved }) => saved)(round);
    component.bracketRounds = [savedRound];
    expect(component.canCreateNextRound(savedRound)).toBe(false);
    const next: TournamentBracketRoundDto = { ...round, roundNo: 3, type: 'FINAL', status: 'ACTIVE',
      matches: [{ ...round.matches[0], matchId: 'm2', status: 'SCHEDULED' }] };
    api.createNextBracketRound.mockReturnValue(of(next));
    api.getManagerBracket.mockReturnValue(of({ rounds: [savedRound, (({ replayed: _r, ...s }) => s)(next)] }));
    component.bracketRounds = [{ ...savedRound, matches: [{ ...savedRound.matches[0], status: 'COMPLETED' }] }];
    component.createNextRound(component.bracketRounds[0]);
    expect(api.createNextBracketRound).toHaveBeenCalledWith('tour-1', 2, managerCode);
    expect(api.createSemifinalFollowUps).not.toHaveBeenCalled();
  });

  it('constructs and copies distinct public and manager links without rendering the secret', async () => {
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    const component = fixture.componentInstance;
    component.tournamentId = 'tour-1';
    component.managerCapability = managerCode;
    component.tournament = tournament;
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: vi.fn().mockResolvedValue(undefined) } });
    await component.copyLink('manager');
    expect(api.createManagerShareUrl).toHaveBeenCalledWith('tour-1', managerCode, window.location.href);
    expect(fixture.nativeElement.textContent).not.toContain(managerCode);
    await component.copyLink('public');
    expect(api.createPublicTournamentUrl).toHaveBeenCalled();
  });

  it('renders a scannable public tournament QR and keeps the copy-link action', async () => {
    vi.spyOn(QRCode, 'toDataURL').mockResolvedValue('data:image/png;base64,c2Nhbm5hYmxl' as never);
    const fixture = TestBed.createComponent(TournamentManagerComponent);
    fixture.componentInstance.tournamentId = 'tour-1';
    fixture.detectChanges();
    fixture.componentInstance.managerCapability = managerCode;
    fixture.componentInstance.refresh();
    await vi.waitFor(() => {
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.public-link-qr img')).not.toBeNull();
    });
    const qr = fixture.nativeElement.querySelector('.public-link-qr img') as HTMLImageElement;
    expect(qr.alt).toBe('대회 참가 신청 링크 QR 코드');
    expect(qr.src).toMatch(/^data:image\/png;base64,/);
    expect(QRCode.toDataURL).toHaveBeenCalledWith('https://example.test/?tournament=tour-1', {
      width: 192, margin: 2, errorCorrectionLevel: 'M'
    });
    expect(fixture.nativeElement.textContent).toContain('링크 복사');
    expect(api.createPublicTournamentUrl).toHaveBeenCalledWith('tour-1', window.location.href);
  });
});
