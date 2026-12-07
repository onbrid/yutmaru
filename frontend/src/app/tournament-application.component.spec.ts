import { TestBed } from '@angular/core/testing';
import { HttpErrorResponse } from '@angular/common/http';
import { of, Subject, throwError } from 'rxjs';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ParticipantCredential, PublicRegistrationDto, PublicTournamentDto, TournamentApiService, WaitingPoolDto, TournamentBracketSnapshotDto } from './tournament-api.service';
import { TournamentApplicationComponent } from './tournament-application.component';
import { BROWSER_NAVIGATION } from './browser-navigation';

describe('TournamentApplicationComponent', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<TournamentApplicationComponent>>;
  let api: {
    getPublic: ReturnType<typeof vi.fn>;
    getParticipantCredentials: ReturnType<typeof vi.fn>;
    getMyRegistration: ReturnType<typeof vi.fn>;
    prepareApplication: ReturnType<typeof vi.fn>;
    apply: ReturnType<typeof vi.fn>;
    reapply: ReturnType<typeof vi.fn>;
    withdraw: ReturnType<typeof vi.fn>;
    createParticipantShareUrl: ReturnType<typeof vi.fn>;
    importParticipantCapability: ReturnType<typeof vi.fn>;
    getRoundOneWaitingPool: ReturnType<typeof vi.fn>;
    getParticipantBracket: ReturnType<typeof vi.fn>;
    createRoundOneChallenge: ReturnType<typeof vi.fn>;
    acceptRoundOneChallenge: ReturnType<typeof vi.fn>;
    declineRoundOneChallenge: ReturnType<typeof vi.fn>;
    cancelRoundOneChallenge: ReturnType<typeof vi.fn>;
    joinRoundOneChallengeGame: ReturnType<typeof vi.fn>;
    joinBracketMatchGame: ReturnType<typeof vi.fn>;
  };
  const navigation = { assign: vi.fn() };

  const tournament: PublicTournamentDto = {
    id: 'cup-1', title: '우리 동네 척사대회', capacity: 8, confirmedCount: 3, pendingCount: 2,
    status: 'RECRUITING', approvalMode: 'ORGANIZER', manuallyClosed: false,
    rules: { piecesPerTeam: 3, backDoEnabled: true, noPiecesPolicy: 'SPEND_ONLY',
      startBackDoPolicy: 'FIRST_SQUARE', determineTeamOrder: false }
  };
  const registration: PublicRegistrationDto = {
    id: 'registration-1', participantNumber: 4, displayName: '홍길동', status: 'PENDING',
    appliedAt: '2026-12-03T00:00:00Z', rejectionReason: null
  };
  const waitingPool: WaitingPoolDto = {
    me: { registrationId: 'registration-1', participantNumber: 4, displayName: '홍길동', wins: 2,
      state: 'WAITING', activityState: 'WAITING' },
    opponents: [{ registrationId: 'registration-2', participantNumber: 5, displayName: '김철수', wins: 1,
      state: 'WAITING', activityState: 'WAITING' }],
    incomingChallenges: [], outgoingChallenges: [], activeChallenges: []
  };

  beforeEach(() => {
    navigation.assign.mockReset();
    api = {
      getPublic: vi.fn().mockReturnValue(of(tournament)),
      getParticipantCredentials: vi.fn().mockReturnValue([]),
      getMyRegistration: vi.fn().mockReturnValue(of(registration)),
      prepareApplication: vi.fn().mockReturnValue({ id: 'credential-1', capability: 'not-rendered' } satisfies ParticipantCredential),
      apply: vi.fn().mockReturnValue(of({ registrationId: registration.id, participantNumber: 4, status: 'PENDING', participantToken: 'secret-token', replayed: false })),
      reapply: vi.fn().mockReturnValue(of({ registrationId: 'registration-new', participantNumber: 4, status: 'PENDING', participantToken: 'secret-token', replayed: false })),
      withdraw: vi.fn().mockReturnValue(of({ ...registration, status: 'WITHDRAWN' })),
      createParticipantShareUrl: vi.fn().mockReturnValue('https://example.test/?tournament=cup-1#participant=secret'),
      importParticipantCapability: vi.fn().mockReturnValue({ id: 'imported-credential', capability: 'secret' }),
      getRoundOneWaitingPool: vi.fn().mockReturnValue(of(waitingPool)),
      getParticipantBracket: vi.fn().mockReturnValue(of({ rounds: [] } satisfies TournamentBracketSnapshotDto)),
      createRoundOneChallenge: vi.fn().mockReturnValue(of({ challengeId: 'challenge-1' })),
      acceptRoundOneChallenge: vi.fn().mockReturnValue(of({ challengeId: 'challenge-1' })),
      declineRoundOneChallenge: vi.fn().mockReturnValue(of({ challengeId: 'challenge-1' })),
      cancelRoundOneChallenge: vi.fn().mockReturnValue(of({ challengeId: 'challenge-1' })),
      joinRoundOneChallengeGame: vi.fn().mockReturnValue(of({ id: 'game-1' })),
      joinBracketMatchGame: vi.fn().mockReturnValue(of({ id: 'bracket-game-1' }))
    };
    TestBed.configureTestingModule({
      imports: [TournamentApplicationComponent],
      providers: [{ provide: TournamentApiService, useValue: api }, { provide: BROWSER_NAVIGATION, useValue: navigation }]
    });
    fixture = TestBed.createComponent(TournamentApplicationComponent);
    fixture.detectChanges();
  });

  afterEach(() => {
    vi.useRealTimers();
    TestBed.resetTestingModule();
  });

  it('shows public capacity and manual closure distinctly', () => {
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('참가 확정');
    expect(fixture.nativeElement.textContent).toContain('승인 대기');
    expect(fixture.nativeElement.textContent).toContain('남은 자리');

    api.getPublic.mockReturnValue(of({ ...tournament, status: 'REGISTRATION_CLOSED', manuallyClosed: true }));
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('진행자가 모집을 마감했어요');
    expect(fixture.nativeElement.querySelector('#participant-name')).toBeNull();
  });

  it('shows public tournament rules and a short privacy notice', () => {
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('팀별 말 3개');
    expect(fixture.nativeElement.textContent).toContain('윷 결과만 소비해요');
    expect(fixture.nativeElement.textContent).toContain('참가 상태 확인용 코드는 이 기기의 브라우저에 저장됩니다');
  });

  it('shows the rejection reason with the participant status', () => {
    const rejected = { ...registration, status: 'REJECTED' as const, rejectionReason: '신청 정원 초과' };
    api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: rejected.id }]);
    api.getMyRegistration.mockReturnValue(of(rejected));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('신청 거절');
    expect(fixture.nativeElement.textContent).toContain('거절 사유 · 신청 정원 초과');
  });

  it.each([409, 410])('refreshes tournament and own registration after an application %s and blocks stale retry', (status) => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of(registration));
    api.apply.mockReturnValue(throwError(() => new HttpErrorResponse({ status })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    const publicCallsBeforeSubmit = api.getPublic.mock.calls.length;
    const ownStatusCallsBeforeSubmit = api.getMyRegistration.mock.calls.length;
    fixture.componentInstance.displayName = '홍길동';
    fixture.componentInstance.apply();
    fixture.detectChanges();

    expect(api.getPublic).toHaveBeenCalledTimes(publicCallsBeforeSubmit + 1);
    expect(api.getMyRegistration).toHaveBeenCalledTimes(ownStatusCallsBeforeSubmit + 1);
    expect(fixture.componentInstance.applicationNeedsReview).toBe(false);
    expect(fixture.nativeElement.textContent).not.toContain('대회 및 신청 상태 새로고침');
    expect(fixture.nativeElement.textContent).not.toContain('같은 신청 재시도');
    fixture.componentInstance.apply();
    expect(api.apply).toHaveBeenCalledTimes(2);
  });

  it('stores one participant identity before applying and keeps it for retry', () => {
    api.apply.mockReturnValueOnce(throwError(() => new Error('offline')));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.displayName = '홍길동';
    fixture.componentInstance.apply();
    expect(api.prepareApplication).toHaveBeenCalledOnce();
    expect(api.apply).toHaveBeenNthCalledWith(1, 'cup-1', '홍길동', 'credential-1');

    fixture.componentInstance.retryApplication();
    expect(api.prepareApplication).toHaveBeenCalledOnce();
    expect(api.apply).toHaveBeenNthCalledWith(2, 'cup-1', '홍길동', 'credential-1');
    expect(fixture.nativeElement.textContent).not.toContain('secret-token');
  });

  it('renders a successful application after state restoration and preserves it after a withdrawal conflict', async () => {
    let savedCredentials: ParticipantCredential[] = [];
    let serverRegistration = registration;
    api.getParticipantCredentials.mockImplementation(() => savedCredentials);
    api.prepareApplication.mockImplementation(() => {
      const credential = { id: 'credential-1', capability: 'not-rendered' } satisfies ParticipantCredential;
      savedCredentials = [credential];
      return credential;
    });
    api.apply.mockImplementation(() => {
      serverRegistration = registration;
      savedCredentials = [{ ...savedCredentials[0], registrationId: registration.id }];
      return of({ registrationId: registration.id, participantNumber: 4, status: 'PENDING', participantToken: 'secret-token', replayed: false });
    });
    api.getMyRegistration.mockImplementation(() => of(serverRegistration));
    api.withdraw.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409, error: { error: 'INVALID_TRANSITION' } })));

    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    const input = fixture.nativeElement.querySelector('#participant-name') as HTMLInputElement;
    input.value = '홍길동';
    fixture.componentInstance.displayName = input.value;
    fixture.detectChanges();
    await fixture.whenStable();
    (fixture.nativeElement.querySelector('.application-form button[type="submit"]') as HTMLButtonElement).click();
    await fixture.whenStable();
    fixture.detectChanges();

    expect(api.apply).toHaveBeenCalledWith('cup-1', '홍길동', 'credential-1');
    expect(fixture.componentInstance.registrations[0]?.registration.displayName).toBe('홍길동');
    expect(fixture.nativeElement.textContent).toContain('승인 대기');
    expect(fixture.nativeElement.textContent).not.toContain('secret-token');

    fixture.destroy();
    fixture = TestBed.createComponent(TournamentApplicationComponent);
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();

    expect(api.getMyRegistration).toHaveBeenCalledWith('cup-1', 'credential-1');
    expect(api.apply).toHaveBeenCalledOnce();
    expect(api.reapply).not.toHaveBeenCalled();
    expect(fixture.nativeElement.textContent).toContain('홍길동');
    expect(fixture.nativeElement.textContent).toContain('승인 대기');
    expect(fixture.nativeElement.textContent).not.toContain('not-rendered');
    expect(fixture.nativeElement.textContent).not.toContain('secret-token');

    (fixture.nativeElement.querySelector('.withdraw-button') as HTMLButtonElement).click();
    fixture.detectChanges();
    (fixture.nativeElement.querySelector('.withdraw-confirm button') as HTMLButtonElement).click();
    fixture.detectChanges();

    expect(api.withdraw).toHaveBeenCalledWith('cup-1', 'credential-1');
    expect(fixture.nativeElement.textContent).toContain('대진이 잠겨 철회할 수 없어요');
    expect(fixture.nativeElement.textContent).toContain('승인 대기');
    expect(fixture.nativeElement.querySelector('.withdraw-confirm')).not.toBeNull();
  });

  it('restores all saved participants independently on the same device', () => {
    const second = { ...registration, id: 'registration-2', participantNumber: 7, displayName: '김철수', status: 'CONFIRMED' as const };
    api.getParticipantCredentials.mockReturnValue([{ id: 'one', capability: 'secret-one' }, { id: 'two', capability: 'secret-two' }]);
    api.getMyRegistration.mockReturnValueOnce(of(registration)).mockReturnValueOnce(of(second));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(api.getMyRegistration).toHaveBeenNthCalledWith(1, 'cup-1', 'one');
    expect(api.getMyRegistration).toHaveBeenNthCalledWith(2, 'cup-1', 'two');
    expect(fixture.nativeElement.textContent).toContain('홍길동');
    expect(fixture.nativeElement.textContent).toContain('김철수');
    expect(fixture.nativeElement.textContent).toContain('승인 대기');
    expect(fixture.nativeElement.textContent).toContain('참가 확정');
    expect(fixture.nativeElement.textContent).not.toContain('secret-one');
  });

  it('blocks application when full or cancelled and reports name length accessibly', () => {
    fixture.componentInstance.tournamentId = 'cup-1';
    api.getPublic.mockReturnValue(of({ ...tournament, confirmedCount: 6, pendingCount: 2 }));
    fixture.componentInstance.refresh();
    expect(fixture.componentInstance.canApply).toBe(false);
    fixture.componentInstance.apply();
    expect(api.apply).not.toHaveBeenCalled();

    api.getPublic.mockReturnValue(of({ ...tournament, status: 'CANCELLED' }));
    fixture.componentInstance.refresh();
    expect(fixture.componentInstance.canApply).toBe(false);
    fixture.componentInstance.displayName = '😀'.repeat(21);
    api.getPublic.mockReturnValue(of(tournament));
    fixture.componentInstance.refresh();
    fixture.componentInstance.apply();
    expect(fixture.componentInstance.errorMessage).toContain('1~20자');
    expect(api.prepareApplication).not.toHaveBeenCalled();
  });

  it('uses the reapply endpoint for a rejected participant and preserves both credential IDs on retry', () => {
    const rejected = { ...registration, status: 'REJECTED' as const };
    api.getParticipantCredentials.mockReturnValue([{ id: 'old-credential', capability: 'old-secret', registrationId: rejected.id }]);
    api.getMyRegistration.mockReturnValue(of(rejected));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    api.reapply.mockReturnValueOnce(throwError(() => new Error('offline')));
    fixture.componentInstance.beginReapplication(fixture.componentInstance.registrations[0]);
    expect(api.reapply).toHaveBeenNthCalledWith(1, 'cup-1', '홍길동', 'old-credential', 'credential-1');
    fixture.componentInstance.retryApplication();
    expect(api.reapply).toHaveBeenNthCalledWith(2, 'cup-1', '홍길동', 'old-credential', 'credential-1');
    expect(api.apply).not.toHaveBeenCalled();
  });

  it('shows a state lookup network error instead of claiming there is no application', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: 'r-1' }]);
    api.getMyRegistration.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 0 })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.componentInstance.recoveryError).toContain('네트워크');
    expect(fixture.nativeElement.textContent).toContain('연결할 수 없어요. 네트워크를 확인하고 다시 시도해 주세요.');
    expect(fixture.nativeElement.textContent).not.toContain('아직 이 기기에서 확인된 신청이 없어요');
  });

  it('explains that this device has no saved participant code and how to restore one', () => {
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.setActiveView('status');
    fixture.detectChanges();

    expect(fixture.nativeElement.textContent).toContain('참가 코드가 이 기기에 저장되지 않았어요');
    expect(fixture.nativeElement.textContent).toContain('원래 기기');
    expect(fixture.nativeElement.querySelector('#participant-recovery-link')).not.toBeNull();
    expect(fixture.nativeElement.textContent).not.toContain('저장된 참가 신청을 확인하고 있어요');
  });

  it('does not save a participant capability from a link for another tournament', () => {
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.recoveryLink = `https://example.test/?tournament=other-cup#participant=${'A'.repeat(43)}`;
    fixture.componentInstance.restoreParticipantAccess();
    fixture.detectChanges();

    expect(api.importParticipantCapability).not.toHaveBeenCalled();
    expect(api.getParticipantCredentials).not.toHaveBeenCalled();
    expect(fixture.componentInstance.recoveryError).toContain('현재 대회');
    expect(fixture.componentInstance.recoveryLink).toBe('');
    expect(fixture.nativeElement.textContent).not.toContain('A'.repeat(43));
  });

  it('restores a matching participant link and looks up the participant status', () => {
    const imported = { id: 'restored', capability: 'secret', imported: true } satisfies ParticipantCredential;
    api.importParticipantCapability.mockReturnValue(imported);
    api.getParticipantCredentials.mockReturnValue([imported]);
    api.getMyRegistration.mockReturnValue(of(registration));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.recoveryLink = `https://example.test/?tournament=cup-1#participant=${'A'.repeat(43)}`;
    fixture.componentInstance.restoreParticipantAccess();
    fixture.detectChanges();

    expect(api.importParticipantCapability).toHaveBeenCalledWith('cup-1', 'A'.repeat(43));
    expect(api.getMyRegistration).toHaveBeenCalledWith('cup-1', 'restored');
    expect(fixture.componentInstance.activeView).toBe('status');
    expect(fixture.nativeElement.textContent).toContain('홍길동');
    expect(fixture.componentInstance.recoveryFeedback).toContain('저장했어요');
    expect(fixture.componentInstance.recoveryLink).toBe('');
    expect(fixture.nativeElement.textContent).not.toContain('A'.repeat(43));
  });

  it.each([true, false])('shows the participant link only after requesting device transfer and reports clipboard success=%s', async (copySucceeds) => {
    const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
    const writeText = copySucceeds ? vi.fn().mockResolvedValue(undefined) : vi.fn().mockRejectedValue(new Error('clipboard denied'));
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    try {
      api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: registration.id }]);
      api.getMyRegistration.mockReturnValue(of(registration));
      fixture.componentInstance.tournamentId = 'cup-1';
      fixture.componentInstance.refresh();
      fixture.componentInstance.setActiveView('status');
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.share-link-panel')).toBeNull();

      await fixture.componentInstance.copyParticipantAccess(fixture.componentInstance.registrations[0]);
      fixture.detectChanges();

      const linkInput = fixture.nativeElement.querySelector('.share-link-panel input') as HTMLInputElement;
      expect(linkInput).not.toBeNull();
      expect(linkInput.readOnly).toBe(true);
      expect(linkInput.value).toContain('participant=secret');
      expect(writeText).toHaveBeenCalledWith(linkInput.value);
      expect(fixture.nativeElement.textContent).toContain(copySucceeds ? '참가 링크를 복사했어요' : '자동 복사에 실패했어요');
    } finally {
      if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard);
      else Reflect.deleteProperty(navigator, 'clipboard');
    }
  });

  it('withdraws a pending or confirmed entry and shows the resulting status', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of(registration));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    const item = fixture.componentInstance.registrations[0];
    fixture.componentInstance.requestWithdrawal(item);
    fixture.componentInstance.withdraw(item);
    fixture.detectChanges();
    expect(api.withdraw).toHaveBeenCalledWith('cup-1', 'saved');
    expect(item.registration.status).toBe('WITHDRAWN');
    expect(fixture.nativeElement.textContent).toContain('참가를 철회했어요.');
  });

  it('preserves the current registration state and explains a 409 withdrawal conflict', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'saved', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of(registration));
    api.withdraw.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409, error: { error: 'INVALID_TRANSITION' } })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    const item = fixture.componentInstance.registrations[0];
    fixture.componentInstance.requestWithdrawal(item);
    fixture.componentInstance.withdraw(item);
    fixture.detectChanges();
    expect(item.registration.status).toBe('PENDING');
    expect(fixture.nativeElement.textContent).toContain('대진이 잠겨 철회할 수 없어요');
    expect(fixture.nativeElement.textContent).toContain('상태 새로고침');
  });

  it('imports a shared capability from the fragment, persists it, then removes the fragment', () => {
    const originalUrl = `${window.location.pathname}${window.location.search}${window.location.hash}`;
    try {
      window.history.replaceState(window.history.state, '', '/?tournament=cup-1#participant=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA');
      api.importParticipantCapability.mockImplementation(() => {
        expect(window.location.hash).toContain('participant=');
        return { id: 'imported-credential', capability: 'secret' };
      });
      fixture.componentInstance.tournamentId = 'cup-1';
      fixture.componentInstance.ngOnInit();
      expect(api.importParticipantCapability).toHaveBeenCalledWith('cup-1', 'A'.repeat(43));
      expect(window.location.hash).toBe('');
      expect(fixture.componentInstance.noticeMessage).toContain('저장했어요');
    } finally {
      window.history.replaceState(window.history.state, '', originalUrl || '/');
    }
  });

  it('explains when an imported capability has no matching participant registration', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'imported', capability: 'bad-capability', imported: true }]);
    api.getMyRegistration.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 403 })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('참가 코드를 확인할 수 없어요');
    expect(fixture.nativeElement.textContent).not.toContain('아직 이 기기에서 확인된 신청이 없어요');
  });

  it('lets the user select among multiple confirmed participant codes and loads that participant pool', () => {
    const confirmedOne = { ...registration, status: 'CONFIRMED' as const };
    const confirmedTwo = { ...registration, id: 'registration-2', participantNumber: 5,
      displayName: '김철수', status: 'CONFIRMED' as const };
    api.getParticipantCredentials.mockReturnValue([
      { id: 'code-one', capability: 'secret-one', registrationId: confirmedOne.id },
      { id: 'code-two', capability: 'secret-two', registrationId: confirmedTwo.id }
    ]);
    api.getMyRegistration.mockReturnValueOnce(of(confirmedOne)).mockReturnValueOnce(of(confirmedTwo));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    expect(fixture.nativeElement.querySelector('#tournament-player')).not.toBeNull();
    expect(fixture.componentInstance.selectedTournamentCredentialId).toBe('code-one');
    expect(api.getRoundOneWaitingPool).toHaveBeenCalledWith('cup-1', 'code-one');
    fixture.componentInstance.selectTournamentCredential('code-two');
    fixture.detectChanges();
    expect(api.getRoundOneWaitingPool).toHaveBeenLastCalledWith('cup-1', 'code-two');
    expect(fixture.nativeElement.textContent).toContain('김철수');
    expect(fixture.nativeElement.textContent).toContain('대전 상대 찾기');
    expect(fixture.nativeElement.textContent).toContain('대전 신청');
  });

  it('renders waiting-pool incoming, outgoing, and active challenges with their available actions', () => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool: WaitingPoolDto = {
      ...waitingPool,
      incomingChallenges: [{ challengeId: 'incoming', otherParticipantRegistrationId: 'r-in',
        otherParticipantNumber: 6, otherParticipantName: '받은사람', createdAt: new Date().toISOString(),
        expiresAt: future, status: 'PENDING', publicGameId: null }],
      outgoingChallenges: [{ challengeId: 'outgoing', otherParticipantRegistrationId: 'r-out',
        otherParticipantNumber: 7, otherParticipantName: '신청상대', createdAt: new Date().toISOString(),
        expiresAt: future, status: 'PENDING', publicGameId: null }],
      activeChallenges: [{ challengeId: 'active', otherParticipantRegistrationId: 'r-active',
        otherParticipantNumber: 8, otherParticipantName: '진행상대', createdAt: new Date().toISOString(),
        expiresAt: future, status: 'ACTIVE', publicGameId: 'game-1' }]
    };
    api.getParticipantCredentials.mockReturnValue([{ id: 'confirmed', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    expect(fixture.nativeElement.textContent).toContain('받은 대전 신청');
    expect(fixture.nativeElement.textContent).toContain('보낸 대전 신청');
    expect(fixture.nativeElement.textContent).toContain('진행 중인 대전');
    expect(fixture.nativeElement.textContent).toContain('경기 진행 중');
    expect(fixture.nativeElement.querySelectorAll('.accept-challenge')).toHaveLength(1);
    expect(fixture.nativeElement.querySelectorAll('.decline-challenge')).toHaveLength(2);
    fixture.componentInstance.respondToChallenge('incoming', 'accept');
    fixture.componentInstance.respondToChallenge('incoming', 'decline');
    fixture.componentInstance.respondToChallenge('outgoing', 'cancel');
    expect(api.acceptRoundOneChallenge).toHaveBeenCalledWith('cup-1', 'confirmed', 'incoming');
    expect(api.declineRoundOneChallenge).toHaveBeenCalledWith('cup-1', 'confirmed', 'incoming');
    expect(api.cancelRoundOneChallenge).toHaveBeenCalledWith('cup-1', 'confirmed', 'outgoing');
  });

  it('lets only the selected participant enter an accepted or active fixed-seat match without putting capability in the URL', () => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool: WaitingPoolDto = { ...waitingPool, activeChallenges: [{ challengeId: 'challenge-1',
      otherParticipantRegistrationId: 'r-active', otherParticipantNumber: 8, otherParticipantName: '상대',
      createdAt: new Date().toISOString(), expiresAt: future, status: 'ACCEPTED', publicGameId: 'game-1' }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'local-credential-id', capability: 'never-put-this-in-url', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    const button = fixture.nativeElement.querySelector('.enter-challenge') as HTMLButtonElement;
    expect(button.textContent).toContain('경기 입장');
    button.click();
    expect(api.joinRoundOneChallengeGame).toHaveBeenCalledWith('cup-1', 'local-credential-id', 'challenge-1', expect.any(String));
    const target = new URL(navigation.assign.mock.calls[0][0] as string);
    expect(target.searchParams.get('game')).toBe('game-1');
    expect(target.searchParams.get('tournament')).toBe('cup-1');
    expect(target.searchParams.get('tournamentChallenge')).toBe('challenge-1');
    expect(target.searchParams.get('tournamentCredential')).toBe('local-credential-id');
    expect(target.toString()).not.toContain('never-put-this-in-url');
  });

  it('does not navigate when join returns a game id different from the accepted challenge snapshot', () => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool: WaitingPoolDto = { ...waitingPool, activeChallenges: [{ challengeId: 'challenge-1',
      otherParticipantRegistrationId: 'r-active', otherParticipantNumber: 8, otherParticipantName: '상대',
      createdAt: new Date().toISOString(), expiresAt: future, status: 'ACTIVE', publicGameId: 'expected-game' }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'credential', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    api.joinRoundOneChallengeGame.mockReturnValue(of({ id: 'different-game' }));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    fixture.componentInstance.selectedTournamentCredentialId = 'credential';
    fixture.componentInstance.waitingPool = pool;
    fixture.componentInstance.enterChallengeGame('challenge-1');
    expect(api.joinRoundOneChallengeGame).toHaveBeenCalled();
    expect(navigation.assign).not.toHaveBeenCalled();
    expect(fixture.componentInstance.tournamentActionError).toContain('일치하지 않아');
  });

  it('loads saved knockout rounds for the selected participant and offers entry only for their ACTIVE match', () => {
    const snapshot: TournamentBracketSnapshotDto = { rounds: [{ roundNo: 2, type: 'KNOCKOUT', status: 'ACTIVE',
      targetQualifiers: 4, deadlineAt: null, startedAt: null, endedAt: null, version: 1,
      participants: [
        { registrationId: registration.id, participantNumber: 4, displayName: '홍길동', state: 'ACTIVE' },
        { registrationId: 'registration-2', participantNumber: 5, displayName: '김철수', state: 'ACTIVE' },
        { registrationId: 'registration-3', participantNumber: 6, displayName: '이영희', state: 'ACTIVE' }
      ], matches: [
        { matchId: 'my-match', matchOrder: 1, participantARegistrationId: registration.id,
          participantBRegistrationId: 'registration-2', status: 'ACTIVE', winnerRegistrationId: null,
          loserRegistrationId: null, publicGameId: 'bracket-game-1' },
        { matchId: 'bye-match', matchOrder: 2, participantARegistrationId: 'registration-3',
          participantBRegistrationId: null, status: 'BYE', winnerRegistrationId: 'registration-3',
          loserRegistrationId: null, publicGameId: null }
      ] }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'local-code', capability: 'private', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getParticipantBracket.mockReturnValue(of(snapshot));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    expect(api.getParticipantBracket).toHaveBeenCalledWith('cup-1', 'local-code');
    expect(fixture.nativeElement.textContent).toContain('토너먼트 대진');
    expect(fixture.nativeElement.textContent).toContain('부전승');
    expect(fixture.nativeElement.querySelectorAll('.bracket-match .enter-challenge')).toHaveLength(1);
  });

  it('shows confirmed places first and rankless elimination facts without inventing a place', () => {
    const snapshot: TournamentBracketSnapshotDto = { rounds: [], finalStandings: [
      { registrationId: 'r-null', participantNumber: 5, displayName: '다온', finalRank: null,
        roundOneWins: 2, eliminationRoundNo: 2, eliminationMatchId: 'm5' },
      { registrationId: 'r-four', participantNumber: 4, displayName: '라온', finalRank: 4,
        roundOneWins: 3, eliminationRoundNo: 4, eliminationMatchId: 'm4' },
      { registrationId: 'r-one', participantNumber: 1, displayName: '가온', finalRank: 1,
        roundOneWins: 3, eliminationRoundNo: null, eliminationMatchId: null }
    ] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'local-code', capability: 'private', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getParticipantBracket.mockReturnValue(of(snapshot));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    expect(fixture.componentInstance.finalStandings.map((standing) => standing.registrationId))
      .toEqual(['r-one', 'r-four', 'r-null']);
    const text = fixture.nativeElement.querySelector('.final-standings')?.textContent ?? '';
    expect(text).toContain('가온');
    expect(text).toContain('1위');
    expect(text).toContain('2라운드 탈락 · 1라운드 2승');
    expect(text).not.toContain('3위');

    api.getParticipantBracket.mockReturnValue(of({ rounds: [] }));
    fixture.componentInstance.loadBracket();
    fixture.detectChanges();
    expect(fixture.componentInstance.finalStandings).toEqual([]);
    expect(fixture.nativeElement.querySelector('.final-standings')).toBeNull();
  });

  it('joins only the selected participant bracket match and keeps participant capability out of the URL', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'local-code', capability: 'never-in-url', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.selectedTournamentCredentialId = 'local-code';
    const match = { matchId: 'match/2', matchOrder: 1, participantARegistrationId: registration.id,
      participantBRegistrationId: 'opponent', status: 'ACTIVE' as const, winnerRegistrationId: null,
      loserRegistrationId: null, publicGameId: 'bracket-game-1' };
    fixture.componentInstance.bracketSnapshot = { rounds: [{ roundNo: 3, type: 'SEMIFINAL', status: 'ACTIVE',
      targetQualifiers: 4, deadlineAt: null, startedAt: null, endedAt: null, version: 1,
      participants: [], matches: [match] }] };
    fixture.componentInstance.enterBracketGame(3, match);
    const target = new URL(navigation.assign.mock.calls[0][0] as string);
    expect(api.joinBracketMatchGame).toHaveBeenCalledWith('cup-1', 3, 'match/2', 'local-code', expect.any(String));
    expect(target.searchParams.get('tournamentRound')).toBe('3');
    expect(target.searchParams.get('tournamentMatch')).toBe('match/2');
    expect(target.searchParams.get('tournamentCredential')).toBe('local-code');
    expect(target.searchParams.has('tournamentChallenge')).toBe(false);
    expect(target.toString()).not.toContain('never-in-url');
  });

  it('rejects a bracket join whose game id differs from the saved match snapshot', () => {
    api.joinBracketMatchGame.mockReturnValue(of({ id: 'wrong-game' }));
    fixture.componentInstance.selectedTournamentCredentialId = 'local-code';
    fixture.componentInstance.registrations = [{ credentialId: 'local-code', registration: { ...registration, status: 'CONFIRMED' } }];
    const match = { matchId: 'match-1', matchOrder: 1, participantARegistrationId: registration.id,
      participantBRegistrationId: 'opponent', status: 'ACTIVE' as const, winnerRegistrationId: null,
      loserRegistrationId: null, publicGameId: 'expected-game' };
    fixture.componentInstance.enterBracketGame(2, match);
    expect(navigation.assign).not.toHaveBeenCalled();
    expect(fixture.componentInstance.bracketError).toContain('대진 정보가 달라요');
  });

  it('shows a recoverable error when local participant credentials disappear before game entry', () => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool: WaitingPoolDto = { ...waitingPool, activeChallenges: [{ challengeId: 'challenge-1',
      otherParticipantRegistrationId: 'r-active', otherParticipantNumber: 8, otherParticipantName: '상대',
      createdAt: new Date().toISOString(), expiresAt: future, status: 'ACTIVE', publicGameId: 'game-1' }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'credential', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    api.joinRoundOneChallengeGame.mockImplementation(() => { throw new Error('참가 인증 정보를 찾을 수 없습니다.'); });
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    fixture.componentInstance.selectedTournamentCredentialId = 'credential';
    fixture.componentInstance.waitingPool = pool;
    fixture.componentInstance.enterChallengeGame('challenge-1');
    expect(api.joinRoundOneChallengeGame).toHaveBeenCalled();
    expect(fixture.componentInstance.tournamentActionError).toContain('경기에 입장하지 못했어요');
    expect(fixture.componentInstance.joiningChallengeId).toBeNull();
  });

  it.each([
    ['GAME_SEAT_CONFLICT', '다른 참가자 좌석에 연결되어 있거나 해당 좌석에 충돌'],
    ['INVALID_TRANSITION', '대전 상태가 변경되었거나 만료'],
    ['CHALLENGE_EXPIRED', '대전 상태가 변경되었거나 만료']
  ])('explains the %s cause when entering a first-round game', (code, message) => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool: WaitingPoolDto = { ...waitingPool, activeChallenges: [{ challengeId: 'challenge-1',
      otherParticipantRegistrationId: 'r-active', otherParticipantNumber: 8, otherParticipantName: '상대',
      createdAt: new Date().toISOString(), expiresAt: future, status: 'ACTIVE', publicGameId: 'game-1' }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'credential', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    api.joinRoundOneChallengeGame.mockReturnValue(throwError(() => new HttpErrorResponse({
      status: 409, error: { error: code }
    })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();
    fixture.componentInstance.selectedTournamentCredentialId = 'credential';
    fixture.componentInstance.waitingPool = pool;

    fixture.componentInstance.enterChallengeGame('challenge-1');

    expect(fixture.componentInstance.tournamentActionError).toContain(message);
    expect(fixture.componentInstance.joiningChallengeId).toBeNull();
    expect(navigation.assign).not.toHaveBeenCalled();
  });

  it('preserves the existing generic conflict message for bracket game entry', () => {
    api.joinBracketMatchGame.mockReturnValue(throwError(() => new HttpErrorResponse({
      status: 409, error: { error: 'INVALID_TRANSITION' }
    })));
    fixture.componentInstance.selectedTournamentCredentialId = 'local-code';
    fixture.componentInstance.registrations = [{ credentialId: 'local-code', registration: { ...registration, status: 'CONFIRMED' } }];
    const match = { matchId: 'match-1', matchOrder: 1, participantARegistrationId: registration.id,
      participantBRegistrationId: 'opponent', status: 'ACTIVE' as const, winnerRegistrationId: null,
      loserRegistrationId: null, publicGameId: 'bracket-game-1' };

    fixture.componentInstance.enterBracketGame(2, match);

    expect(fixture.componentInstance.bracketError).toBe('대회 모집 상태가 바뀌었어요. 최신 상태를 다시 확인해 주세요.');
  });

  it.each([409, 410])('reloads the authoritative waiting pool after a challenge action conflict (%s)', (status) => {
    const future = new Date(Date.now() + 120_000).toISOString();
    const pool = { ...waitingPool, incomingChallenges: [{ challengeId: 'incoming',
      otherParticipantRegistrationId: 'r-in', otherParticipantNumber: 6, otherParticipantName: '받은사람',
      createdAt: new Date().toISOString(), expiresAt: future, status: 'PENDING' as const, publicGameId: null }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'confirmed', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    api.acceptRoundOneChallenge.mockReturnValue(throwError(() => new HttpErrorResponse({ status })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.respondToChallenge('incoming', 'accept');
    fixture.detectChanges();
    expect(api.getRoundOneWaitingPool).toHaveBeenCalledTimes(2);
    expect(fixture.componentInstance.tournamentActionError).toContain('최신 상태를 불러옵니다');
    expect(fixture.componentInstance.waitingPool).toEqual(pool);
  });

  it.each([409, 410])('does not apply participant A recovery response after switching to participant B (%s)', (status) => {
    const participantA = { ...registration, id: 'registration-a', displayName: '참가자 A', status: 'CONFIRMED' as const };
    const participantB = { ...registration, id: 'registration-b', participantNumber: 5, displayName: '참가자 B', status: 'CONFIRMED' as const };
    const poolA: WaitingPoolDto = {
      ...waitingPool,
      me: { ...waitingPool.me, registrationId: participantA.id, displayName: participantA.displayName },
      incomingChallenges: [{ challengeId: 'challenge-a', otherParticipantRegistrationId: 'other',
        otherParticipantNumber: 6, otherParticipantName: '상대', createdAt: new Date().toISOString(),
        expiresAt: new Date(Date.now() + 120_000).toISOString(), status: 'PENDING', publicGameId: null }]
    };
    const poolB: WaitingPoolDto = { ...waitingPool, me: { ...waitingPool.me, registrationId: participantB.id, displayName: participantB.displayName } };
    const delayedRecovery = new Subject<WaitingPoolDto>();
    api.getParticipantCredentials.mockReturnValue([
      { id: 'credential-a', capability: 'secret-a', registrationId: participantA.id },
      { id: 'credential-b', capability: 'secret-b', registrationId: participantB.id }
    ]);
    api.getMyRegistration.mockReturnValueOnce(of(participantA)).mockReturnValueOnce(of(participantB));
    api.getRoundOneWaitingPool
      .mockReturnValueOnce(of(poolA))
      .mockReturnValueOnce(delayedRecovery)
      .mockReturnValue(of(poolB));
    api.acceptRoundOneChallenge.mockReturnValue(throwError(() => new HttpErrorResponse({ status })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.respondToChallenge('challenge-a', 'accept');

    expect(api.getRoundOneWaitingPool).toHaveBeenLastCalledWith('cup-1', 'credential-a');
    fixture.componentInstance.selectTournamentCredential('credential-b');
    expect(fixture.componentInstance.waitingPool).toEqual(poolB);

    delayedRecovery.next(poolA);
    expect(fixture.componentInstance.selectedTournamentCredentialId).toBe('credential-b');
    expect(fixture.componentInstance.waitingPool).toEqual(poolB);
  });

  it('locks participant selection during a challenge action and applies its response to that participant', () => {
    const participantA = { ...registration, id: 'registration-a', displayName: '참가자 A', status: 'CONFIRMED' as const };
    const participantB = { ...registration, id: 'registration-b', participantNumber: 5, displayName: '참가자 B', status: 'CONFIRMED' as const };
    const poolA: WaitingPoolDto = {
      ...waitingPool,
      me: { ...waitingPool.me, registrationId: participantA.id, displayName: participantA.displayName },
      incomingChallenges: [{ challengeId: 'challenge-a', otherParticipantRegistrationId: 'other',
        otherParticipantNumber: 6, otherParticipantName: '상대', createdAt: new Date().toISOString(),
        expiresAt: new Date(Date.now() + 120_000).toISOString(), status: 'PENDING', publicGameId: null }]
    };
    const delayedAccept = new Subject<{ challengeId: string }>();
    api.getParticipantCredentials.mockReturnValue([
      { id: 'credential-a', capability: 'secret-a', registrationId: participantA.id },
      { id: 'credential-b', capability: 'secret-b', registrationId: participantB.id }
    ]);
    api.getMyRegistration.mockReturnValueOnce(of(participantA)).mockReturnValueOnce(of(participantB));
    api.getRoundOneWaitingPool.mockReturnValue(of(poolA));
    api.acceptRoundOneChallenge.mockReturnValue(delayedAccept);
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.respondToChallenge('challenge-a', 'accept');

    fixture.componentInstance.selectTournamentCredential('credential-b');
    expect(fixture.componentInstance.selectedTournamentCredentialId).toBe('credential-a');
    expect(api.acceptRoundOneChallenge).toHaveBeenCalledWith('cup-1', 'credential-a', 'challenge-a');

    delayedAccept.next({ challengeId: 'challenge-a' });
    expect(fixture.componentInstance.selectedTournamentCredentialId).toBe('credential-a');
    expect(fixture.componentInstance.tournamentActionMessage).toBe('대전을 수락했어요.');
    expect(api.getRoundOneWaitingPool).toHaveBeenLastCalledWith('cup-1', 'credential-a');
  });

  it('stops the challenge polling timer after pending challenges disappear', () => {
    vi.useFakeTimers();
    const future = new Date(Date.now() + 120_000).toISOString();
    const pendingPool: WaitingPoolDto = {
      ...waitingPool,
      incomingChallenges: [{ challengeId: 'pending', otherParticipantRegistrationId: 'other',
        otherParticipantNumber: 6, otherParticipantName: '상대', createdAt: new Date().toISOString(),
        expiresAt: future, status: 'PENDING', publicGameId: null }]
    };
    api.getParticipantCredentials.mockReturnValue([{ id: 'confirmed', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pendingPool));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    expect(api.getRoundOneWaitingPool).toHaveBeenCalledTimes(1);

    fixture.componentInstance.waitingPool = { ...pendingPool, incomingChallenges: [] };
    vi.advanceTimersByTime(45_000);

    expect(api.getRoundOneWaitingPool).toHaveBeenCalledTimes(1);
  });

  it('refreshes expired challenges without sending an action and reports ordinary action failures', () => {
    const pool = { ...waitingPool, incomingChallenges: [{ challengeId: 'expired',
      otherParticipantRegistrationId: 'r-in', otherParticipantNumber: 6, otherParticipantName: '받은사람',
      createdAt: '2020-01-01T00:00:00Z', expiresAt: '2020-01-01T00:01:00Z',
      status: 'PENDING' as const, publicGameId: null }] };
    api.getParticipantCredentials.mockReturnValue([{ id: 'confirmed', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(of(pool));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.componentInstance.respondToChallenge('expired', 'accept');
    expect(api.acceptRoundOneChallenge).not.toHaveBeenCalled();
    expect(api.getRoundOneWaitingPool).toHaveBeenCalledTimes(2);

    api.createRoundOneChallenge.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })));
    fixture.componentInstance.waitingPool = waitingPool;
    fixture.componentInstance.challenge(waitingPool.opponents[0]);
    fixture.detectChanges();
    expect(fixture.componentInstance.tournamentActionError).toContain('대전 신청을 보내지 못했어요');
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('대전 신청을 보내지 못했어요');
  });

  it('shows a waiting-pool loading error and exposes the retry action', () => {
    api.getParticipantCredentials.mockReturnValue([{ id: 'confirmed', capability: 'secret', registrationId: registration.id }]);
    api.getMyRegistration.mockReturnValue(of({ ...registration, status: 'CONFIRMED' }));
    api.getRoundOneWaitingPool.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 0 })));
    fixture.componentInstance.tournamentId = 'cup-1';
    fixture.componentInstance.refresh();
    fixture.detectChanges();

    expect(fixture.nativeElement.textContent).toContain('연결할 수 없어요. 네트워크를 확인하고 다시 시도해 주세요.');
    expect(fixture.nativeElement.querySelector('.pool-error[role="alert"]')).not.toBeNull();
    expect(fixture.componentInstance.waitingPool).toBeNull();
    expect(fixture.nativeElement.querySelector('[aria-label="대기 현황 새로고침"]')).not.toBeNull();
  });

  it('keeps malformed participant-link errors visible after public details start loading', () => {
    const originalUrl = `${window.location.pathname}${window.location.search}${window.location.hash}`;
    try {
      window.history.replaceState(window.history.state, '', '/?tournament=cup-1#participant=bad');
      api.importParticipantCapability.mockImplementation(() => { throw new Error('참가 링크의 코드 형식이 올바르지 않습니다.'); });
      fixture.componentInstance.tournamentId = 'cup-1';
      fixture.componentInstance.ngOnInit();
      fixture.detectChanges();
      expect(fixture.componentInstance.sharedCapabilityError).toContain('코드 형식이 올바르지 않아요');
      expect(fixture.nativeElement.textContent).toContain('참가 링크 코드 형식이 올바르지 않아요');
      expect(window.location.hash).toBe('');
    } finally {
      window.history.replaceState(window.history.state, '', originalUrl || '/');
    }
  });
});
