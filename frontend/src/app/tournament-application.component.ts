import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectorRef, Component, HostListener, Input, OnDestroy, OnInit, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { forkJoin, of, Subscription, timer } from 'rxjs';
import { catchError, finalize } from 'rxjs/operators';
import { persistentDeviceId } from './game-api.service';
import { BROWSER_NAVIGATION } from './browser-navigation';
import {
  ParticipantCredential, PublicRegistrationDto, PublicTournamentDto, TournamentApiService, WaitingPoolDto,
  TournamentBracketSnapshotDto, TournamentBracketSnapshotRoundDto, TournamentBracketMatchDto
} from './tournament-api.service';

interface RestoredRegistration {
  credentialId: string;
  registration: PublicRegistrationDto;
}

interface RegistrationLookupFailure {
  credentialId: string;
  error: unknown;
}

@Component({
  selector: 'ym-tournament-application',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './tournament-application.component.html',
  styleUrl: './tournament-application.component.scss'
})
export class TournamentApplicationComponent implements OnInit, OnDestroy {
  private readonly api = inject(TournamentApiService);
  private readonly navigation = inject(BROWSER_NAVIGATION);
  private readonly changeDetector = inject(ChangeDetectorRef);

  @Input({ required: true }) tournamentId = '';
  tournament: PublicTournamentDto | null = null;
  registrations: RestoredRegistration[] = [];
  displayName = '';
  activeCredentialId: string | null = null;
  loading = false;
  applying = false;
  errorMessage = '';
  noticeMessage = '';
  recoveryPending = false;
  recoveryError = '';
  recoveryLink = '';
  recoveryFeedback = '';
  activeView: 'application' | 'status' | 'waiting' | 'bracket' = 'application';
  waitingCategory: 'active' | 'incoming' | 'outgoing' | 'opponents' = 'active';
  selectedBracketView: 'final' | number | null = null;
  private waitingCategoryChosen = false;
  get pageSize(): number {
    if (typeof window === 'undefined') return 2;
    if (window.innerHeight <= 620 || window.innerWidth <= 360) return 1;
    if (window.innerHeight <= 780 || window.innerWidth <= 560) return 2;
    return 3;
  }
  private readonly listPages: Record<string, number> = {};
  private manuallySelectedView = false;
  shareMessage = '';
  shareLink = '';
  shareCredentialId: string | null = null;
  sharedCapabilityError = '';
  withdrawalConfirmationId: string | null = null;
  withdrawingCredentialId: string | null = null;
  withdrawalFeedback: Record<string, { kind: 'success' | 'error'; message: string }> = {};
  private reapplyCredentialId: string | null = null;
  applicationNeedsReview = false;
  waitingPool: WaitingPoolDto | null = null;
  selectedTournamentCredentialId: string | null = null;
  waitingPoolLoading = false;
  challengeBusyId: string | null = null;
  joiningChallengeId: string | null = null;
  challengingRegistrationId: string | null = null;
  tournamentActionMessage = '';
  tournamentActionError = '';
  bracketSnapshot: TournamentBracketSnapshotDto | null = null;
  bracketLoading = false;
  bracketError = '';
  joiningBracketMatchId: string | null = null;
  private expiryPoll?: Subscription;
  private waitingPoolRequest?: Subscription;
  private bracketRequest?: Subscription;
  private poolRecoveryRequest?: Subscription;

  ngOnInit(): void {
    if (typeof window === 'undefined') return;
    const imported = this.importSharedCapability();
    if (this.tournamentId.trim()) this.refresh();
    if (imported) this.noticeMessage = '이 기기에 참가 코드를 저장했어요. 참가 상태를 불러오고 있습니다.';
  }

  ngOnDestroy(): void {
    this.expiryPoll?.unsubscribe();
    this.waitingPoolRequest?.unsubscribe();
    this.bracketRequest?.unsubscribe();
    this.poolRecoveryRequest?.unsubscribe();
  }

  @HostListener('window:resize')
  onViewportResize(): void { this.changeDetector.markForCheck(); }

  get confirmedRegistrations(): RestoredRegistration[] {
    return this.registrations.filter((item) => item.registration.status === 'CONFIRMED');
  }

  get selectedTournamentParticipant(): RestoredRegistration | null {
    return this.confirmedRegistrations.find((item) => item.credentialId === this.selectedTournamentCredentialId) ?? null;
  }

  get roundParticipantStateLabel(): string {
    const me = this.waitingPool?.me;
    if (!me) return '';
    if (me.activityState === 'MATCH_ACTIVE') return '대전 진행 중';
    if (me.activityState === 'CHALLENGE_PENDING') return '대전 신청 응답 대기';
    if (me.activityState === 'QUALIFIED' || me.state === 'QUALIFIED') return '2라운드 진출';
    if (me.activityState === 'ELIMINATED' || me.state === 'ELIMINATED') return '1라운드 종료';
    return '대기 중';
  }

  get openSeats(): number {
    if (!this.tournament) return 0;
    return Math.max(0, this.tournament.capacity - this.tournament.confirmedCount - this.tournament.pendingCount);
  }

  get canApply(): boolean {
    return !!this.tournament && this.tournament.status === 'RECRUITING'
      && !this.tournament.manuallyClosed && this.openSeats > 0;
  }

  get manualClosure(): boolean {
    return this.tournament?.status === 'REGISTRATION_CLOSED' && this.tournament.manuallyClosed;
  }

  get fullClosure(): boolean {
    return this.tournament?.status === 'REGISTRATION_CLOSED' && !this.tournament.manuallyClosed;
  }

  refresh(): void {
    if (!this.tournamentId || this.loading) return;
    this.loading = true;
    this.errorMessage = '';
    this.noticeMessage = '';
    this.recoveryFeedback = '';
    this.api.getPublic(this.tournamentId).subscribe({
      next: (tournament) => {
        this.tournament = tournament;
        this.loading = false;
        this.restoreRegistrations();
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        this.loading = false;
        this.errorMessage = this.errorText(error, '대회 정보를 불러오지 못했어요.');
        this.changeDetector.markForCheck();
      }
    });
  }

  apply(): void {
    const name = this.displayName.trim().normalize('NFC');
    const length = Array.from(name).length;
    if (!this.canApply || this.applying || this.applicationNeedsReview) return;
    if (length < 1 || length > 20) {
      this.errorMessage = '이름은 공백을 제외하고 1~20자로 입력해 주세요.';
      return;
    }
    this.errorMessage = '';
    this.noticeMessage = '';
    if (!this.activeCredentialId) {
      const credential: ParticipantCredential = this.api.prepareApplication(this.tournamentId);
      this.activeCredentialId = credential.id;
    }
    this.applying = true;
    const request = this.reapplyCredentialId
      ? this.api.reapply(this.tournamentId, name, this.reapplyCredentialId, this.activeCredentialId)
      : this.api.apply(this.tournamentId, name, this.activeCredentialId);
    request.pipe(
      finalize(() => { this.applying = false; this.changeDetector.markForCheck(); })
    ).subscribe({
      next: (receipt) => {
        this.activeView = 'status';
        this.manuallySelectedView = false;
        this.noticeMessage = receipt.status === 'PENDING'
          ? '참가 신청을 받았어요. 진행자 확인을 기다려 주세요.'
          : '참가 신청이 완료됐어요. 대회 참가자 목록에서 상태를 확인할 수 있어요.';
        this.displayName = '';
        this.applicationNeedsReview = false;
        this.activeCredentialId = null;
        this.reapplyCredentialId = null;
        this.refresh();
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        if (error instanceof HttpErrorResponse && (error.status === 409 || error.status === 410)) {
          this.applicationNeedsReview = true;
          this.errorMessage = error.status === 410
            ? '이 대회는 모집이 끝났거나 취소됐어요. 최신 대회와 내 신청 상태를 확인해 주세요.'
            : '대회 모집 상태가 바뀌어 신청하지 못했어요. 최신 대회와 내 신청 상태를 확인해 주세요.';
          this.noticeMessage = '기존 신청을 반복 전송하지 않도록 잠시 막았어요. 아래에서 현황을 다시 확인할 수 있어요.';
          this.refresh();
        } else {
          this.errorMessage = this.errorText(error, '신청을 완료하지 못했어요. 저장된 같은 참가 코드로 결과를 다시 확인해 주세요.');
          this.noticeMessage = '재시도하면 저장된 같은 참가 코드로 신청 결과를 확인합니다.';
        }
        this.changeDetector.markForCheck();
      }
    });
  }

  retryApplication(): void {
    if (this.activeCredentialId) this.apply();
  }

  requestWithdrawal(item: RestoredRegistration): void {
    if (item.registration.status === 'PENDING' || item.registration.status === 'CONFIRMED') {
      this.withdrawalConfirmationId = item.credentialId;
    }
  }

  cancelWithdrawal(): void { this.withdrawalConfirmationId = null; }

  withdraw(item: RestoredRegistration): void {
    if (this.withdrawingCredentialId || this.withdrawalConfirmationId !== item.credentialId) return;
    this.withdrawalFeedback = { ...this.withdrawalFeedback };
    delete this.withdrawalFeedback[item.credentialId];
    this.withdrawingCredentialId = item.credentialId;
    this.api.withdraw(this.tournamentId, item.credentialId).pipe(
      finalize(() => { this.withdrawingCredentialId = null; this.changeDetector.markForCheck(); })
    ).subscribe({
      next: (registration) => {
        item.registration = registration;
        this.withdrawalConfirmationId = null;
        this.withdrawalFeedback[item.credentialId] = { kind: 'success', message: '참가를 철회했어요.' };
        this.refresh();
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        const message = error instanceof HttpErrorResponse && error.status === 409
          ? this.conflictText(error)
          : this.errorText(error, '참가를 철회하지 못했어요. 연결 상태를 확인하고 다시 시도해 주세요.');
        this.withdrawalFeedback[item.credentialId] = { kind: 'error', message };
        this.changeDetector.markForCheck();
      }
    });
  }

  async copyParticipantAccess(item: RestoredRegistration): Promise<void> {
    this.shareMessage = '';
    this.shareLink = '';
    this.shareCredentialId = null;
    try {
      const link = this.api.createParticipantShareUrl(this.tournamentId, item.credentialId, window.location.href);
      this.shareLink = link;
      this.shareCredentialId = item.credentialId;
      this.changeDetector.markForCheck();
      if (!navigator.clipboard?.writeText) throw new Error('이 브라우저에서는 안전한 링크 복사를 지원하지 않습니다.');
      await navigator.clipboard.writeText(link);
      this.shareMessage = '참가 링크를 복사했어요. 링크를 받은 사람이 열면 참가 코드가 해당 기기에 저장됩니다.';
    } catch {
      this.shareMessage = this.shareLink
        ? '자동 복사에 실패했어요. 아래 참가 링크를 직접 복사해 주세요.'
        : '참가 링크를 만들지 못했어요. 참가 상태를 새로고침한 뒤 다시 시도해 주세요.';
    }
    this.changeDetector.markForCheck();
  }

  restoreParticipantAccess(): void {
    const link = this.recoveryLink.trim();
    this.recoveryLink = '';
    this.recoveryError = '';
    this.recoveryFeedback = '';
    if (!link) {
      this.recoveryError = '참가 링크를 붙여 넣어 주세요.';
      return;
    }

    let capability: string;
    try {
      const url = new URL(link, window.location.origin);
      if (url.protocol !== 'http:' && url.protocol !== 'https:') {
        this.recoveryError = 'HTTP 또는 HTTPS 참가 링크를 사용해 주세요.';
        return;
      }
      if (url.searchParams.get('tournament') !== this.tournamentId) {
        this.recoveryError = '이 링크는 현재 대회 참가 링크가 아니에요. 대회가 맞는 링크인지 확인해 주세요.';
        return;
      }
      const capabilities = new URLSearchParams(url.hash.slice(1)).getAll('participant');
      if (capabilities.length !== 1 || !/^[A-Za-z0-9_-]{43}$/.test(capabilities[0])) {
        this.recoveryError = '참가 링크 형식이 올바르지 않아요. 원래 기기에서 참가 링크를 다시 복사해 주세요.';
        return;
      }
      capability = capabilities[0];
    } catch {
      this.recoveryError = '참가 링크를 읽을 수 없어요. 링크 전체를 다시 붙여 넣어 주세요.';
      return;
    }

    try {
      this.api.importParticipantCapability(this.tournamentId, capability);
      this.sharedCapabilityError = '';
      this.activeView = 'status';
      this.manuallySelectedView = true;
      this.restoreRegistrations();
      this.recoveryFeedback = '참가 코드를 이 기기에 저장했어요. 참가 상태를 확인하고 있습니다.';
    } catch {
      this.recoveryError = '참가 코드를 이 기기에 저장하지 못했어요. 브라우저 저장 공간을 확인해 주세요.';
    }
    this.changeDetector.markForCheck();
  }

  beginReapplication(item: RestoredRegistration): void {
    if (!this.canApply || this.applying) return;
    const credential = this.api.prepareApplication(this.tournamentId);
    this.displayName = item.registration.displayName;
    this.reapplyCredentialId = item.credentialId;
    this.activeCredentialId = credential.id;
    this.errorMessage = '';
    this.noticeMessage = '새 참가 코드로 다시 신청합니다.';
    this.apply();
  }

  statusLabel(status: PublicRegistrationDto['status']): string {
    switch (status) {
      case 'PENDING': return '승인 대기';
      case 'CONFIRMED': return '참가 확정';
      case 'REJECTED': return '신청 거절';
      case 'WITHDRAWN': return '참가 취소';
      default: return '상태 확인';
    }
  }

  trackRegistration(_: number, item: RestoredRegistration): string { return item.registration.id; }

  setActiveView(view: 'application' | 'status' | 'waiting' | 'bracket'): void {
    if ((view === 'waiting' || view === 'bracket') && !this.confirmedRegistrations.length) return;
    this.activeView = view;
    this.manuallySelectedView = true;
  }

  setWaitingCategory(category: 'active' | 'incoming' | 'outgoing' | 'opponents'): void {
    this.waitingCategory = category;
    this.waitingCategoryChosen = true;
  }

  selectBracketView(view: 'final' | number): void { this.selectedBracketView = view; }

  get selectedBracketRound(): TournamentBracketSnapshotRoundDto | null {
    const rounds = this.bracketSnapshot?.rounds ?? [];
    if (typeof this.selectedBracketView === 'number') {
      return rounds.find((round) => round.roundNo === this.selectedBracketView) ?? null;
    }
    return null;
  }

  private chooseBracketView(snapshot: TournamentBracketSnapshotDto): void {
    const finalStandings = snapshot.finalStandings ?? [];
    if (typeof this.selectedBracketView === 'number'
        && snapshot.rounds.some((round) => round.roundNo === this.selectedBracketView)) return;
    if (this.selectedBracketView === 'final' && finalStandings.length) return;
    const activeRound = snapshot.rounds.find((round) => round.status === 'ACTIVE');
    this.selectedBracketView = activeRound?.roundNo
      ?? snapshot.rounds[snapshot.rounds.length - 1]?.roundNo
      ?? (finalStandings.length ? 'final' : null);
  }

  pageItems<T>(items: readonly T[], key: string): readonly T[] {
    const pageCount = Math.max(1, Math.ceil(items.length / this.pageSize));
    const page = Math.min(this.listPages[key] ?? 0, pageCount - 1);
    return items.slice(page * this.pageSize, (page + 1) * this.pageSize);
  }

  currentPage(key: string, items?: readonly unknown[]): number {
    const current = this.listPages[key] ?? 0;
    return items ? Math.min(current, Math.max(0, this.pageCount(items) - 1)) : current;
  }

  pageCount(items: readonly unknown[]): number { return Math.max(1, Math.ceil(items.length / this.pageSize)); }

  changePage(key: string, delta: number): void {
    const current = this.listPages[key] ?? 0;
    this.listPages[key] = Math.max(0, current + delta);
  }

  selectTournamentCredential(credentialId: string): void {
    if (this.challengeBusyId || this.challengingRegistrationId) return;
    if (!this.confirmedRegistrations.some((item) => item.credentialId === credentialId)) return;
    this.expiryPoll?.unsubscribe();
    this.expiryPoll = undefined;
    this.waitingPoolRequest?.unsubscribe();
    this.bracketRequest?.unsubscribe();
    this.bracketRequest = undefined;
    this.bracketLoading = false;
    this.poolRecoveryRequest?.unsubscribe();
    this.selectedTournamentCredentialId = credentialId;
    Object.keys(this.listPages).forEach((key) => delete this.listPages[key]);
    this.waitingPool = null;
    this.bracketSnapshot = null;
    this.tournamentActionError = '';
    this.tournamentActionMessage = '';
    this.waitingPoolLoading = false;
    this.loadWaitingPool();
    this.loadBracket();
  }

  loadBracket(): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId || this.bracketLoading) return;
    this.bracketLoading = true;
    this.bracketError = '';
    let request: ReturnType<TournamentApiService['getParticipantBracket']>;
    try { request = this.api.getParticipantBracket(this.tournamentId, credentialId); }
    catch (error) {
      this.bracketLoading = false;
      this.bracketError = this.errorText(error, '대진표를 불러오지 못했어요.');
      this.changeDetector.markForCheck();
      return;
    }
    this.bracketRequest = request.pipe(finalize(() => { this.bracketLoading = false; this.changeDetector.markForCheck(); }))
      .subscribe({
        next: (snapshot) => {
          if (credentialId !== this.selectedTournamentCredentialId) return;
          this.bracketSnapshot = snapshot;
          this.chooseBracketView(snapshot);
          this.changeDetector.markForCheck();
        },
        error: (error: unknown) => {
          if (credentialId !== this.selectedTournamentCredentialId) return;
          this.bracketSnapshot = null;
          this.bracketError = this.errorText(error, '대진표를 불러오지 못했어요.');
          this.changeDetector.markForCheck();
        }
      });
  }

  bracketMatchState(match: TournamentBracketMatchDto): string {
    const myRegistrationId = this.selectedTournamentParticipant?.registration.id;
    const participantState = this.bracketSnapshot?.rounds
      .flatMap((round) => round.participants)
      .find((participant) => participant.registrationId === myRegistrationId)?.state;
    if (participantState === 'ELIMINATED' || participantState === 'ELIMINATED_BY_MATCH') return '탈락';
    if (participantState === 'ADVANCED' || participantState === 'QUALIFIED') return '다음 라운드 진출';
    if (match.status === 'BYE') return '부전승 · 자동 진출';
    if (match.status === 'COMPLETED') return match.winnerRegistrationId === myRegistrationId ? '승리 · 다음 라운드 진출' : '경기 종료';
    if (match.status === 'ACTIVE') return '경기 진행 중';
    if (match.status === 'CANCELLED') return '취소';
    return '대기';
  }

  get finalStandings() {
    return [...(this.bracketSnapshot?.finalStandings ?? [])].sort((a, b) => {
      if (a.finalRank === null && b.finalRank !== null) return 1;
      if (a.finalRank !== null && b.finalRank === null) return -1;
      return (a.finalRank ?? Number.MAX_SAFE_INTEGER) - (b.finalRank ?? Number.MAX_SAFE_INTEGER)
        || a.participantNumber - b.participantNumber;
    });
  }

  finalStandingSummary(standing: (typeof this.finalStandings)[number]): string {
    const facts: string[] = [];
    if (standing.eliminationRoundNo !== null) facts.push(`${standing.eliminationRoundNo}라운드 탈락`);
    facts.push(`1라운드 ${standing.roundOneWins}승`);
    return facts.join(' · ');
  }

  matchParticipantName(round: TournamentBracketSnapshotRoundDto, registrationId: string | null): string {
    if (!registrationId) return '부전승';
    return round.participants.find((participant) => participant.registrationId === registrationId)?.displayName ?? '참가자';
  }

  isMyActiveBracketMatch(match: TournamentBracketMatchDto): boolean {
    const registrationId = this.selectedTournamentParticipant?.registration.id;
    return !!registrationId && match.status === 'ACTIVE' && !!match.publicGameId
      && (match.participantARegistrationId === registrationId || match.participantBRegistrationId === registrationId);
  }

  enterBracketGame(roundNo: number, match: TournamentBracketMatchDto): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId || !this.isMyActiveBracketMatch(match) || !match.publicGameId || this.joiningBracketMatchId) return;
    this.joiningBracketMatchId = match.matchId;
    this.bracketError = '';
    let request: ReturnType<TournamentApiService['joinBracketMatchGame']>;
    try { request = this.api.joinBracketMatchGame(this.tournamentId, roundNo, match.matchId, credentialId, persistentDeviceId()); }
    catch (error) {
      this.joiningBracketMatchId = null;
      this.bracketError = this.errorText(error, '경기에 입장하지 못했어요. 참가 정보를 확인해 주세요.');
      this.changeDetector.markForCheck();
      return;
    }
    request.pipe(finalize(() => { this.joiningBracketMatchId = null; this.changeDetector.markForCheck(); }))
      .subscribe({
        next: (game) => {
          if (credentialId !== this.selectedTournamentCredentialId) return;
          if (!game.id || game.id !== match.publicGameId) {
            this.bracketError = '입장 경기와 저장된 대진 정보가 달라요. 대진표를 새로고침해 주세요.';
            this.changeDetector.markForCheck();
            return;
          }
          const url = new URL(window.location.href);
          url.searchParams.set('api', 'server');
          url.searchParams.set('game', game.id);
          url.searchParams.set('tournament', this.tournamentId);
          url.searchParams.delete('tournamentChallenge');
          url.searchParams.set('tournamentRound', String(roundNo));
          url.searchParams.set('tournamentMatch', match.matchId);
          url.searchParams.set('tournamentCredential', credentialId);
          url.hash = '';
          this.navigation.assign(url.toString());
        },
        error: (error: unknown) => {
          this.bracketError = this.errorText(error, '경기에 입장하지 못했어요. 대진표를 새로고침한 뒤 다시 시도해 주세요.');
          this.changeDetector.markForCheck();
        }
      });
  }

  loadWaitingPool(): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId || this.waitingPoolLoading) return;
    this.waitingPoolLoading = true;
    this.tournamentActionError = '';
    this.waitingPoolRequest = this.api.getRoundOneWaitingPool(this.tournamentId, credentialId).pipe(
      finalize(() => { this.waitingPoolLoading = false; this.changeDetector.markForCheck(); })
    ).subscribe({
      next: (pool) => {
        if (credentialId !== this.selectedTournamentCredentialId) return;
        this.waitingPool = pool;
        if (!this.waitingCategoryChosen || !this.waitingPoolHasCategory(pool, this.waitingCategory)) {
          this.waitingCategory = this.firstWaitingCategory(pool);
          this.waitingCategoryChosen = false;
        }
        if (!this.manuallySelectedView && this.activeView === 'waiting'
            && ['QUALIFIED', 'ACTIVE', 'ADVANCED', 'ELIMINATED', 'ELIMINATED_BY_MATCH'].includes(pool.me.activityState)) {
          this.activeView = 'bracket';
        }
        this.expiryPoll?.unsubscribe();
        if (this.hasPendingChallenges(pool)) {
          this.expiryPoll = timer(15000, 15000).subscribe(() => {
            if (!this.hasPendingChallenges(this.waitingPool)) {
              this.expiryPoll?.unsubscribe();
              this.expiryPoll = undefined;
              return;
            }
            this.changeDetector.markForCheck();
            this.loadWaitingPool();
          });
        } else this.expiryPoll = undefined;
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        this.waitingPool = null;
        this.expiryPoll?.unsubscribe();
        this.expiryPoll = undefined;
        if (error instanceof HttpErrorResponse && (error.status === 409 || error.status === 410)) {
          this.tournamentActionError = '대기 상태가 바뀌었습니다. 최신 상태를 다시 확인하고 있어요.';
          this.changeDetector.markForCheck();
          this.reloadAuthoritativePool();
        } else {
          this.tournamentActionError = this.errorText(error, '1라운드 대기 현황을 불러오지 못했어요.');
        }
        this.changeDetector.markForCheck();
      }
    });
  }

  challenge(opponent: { registrationId: string; displayName: string }): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId || this.challengingRegistrationId || !this.waitingPool?.opponents.some((p) => p.registrationId === opponent.registrationId)) return;
    this.challengingRegistrationId = opponent.registrationId;
    this.tournamentActionError = '';
    this.tournamentActionMessage = '';
    this.api.createRoundOneChallenge(this.tournamentId, credentialId, opponent.registrationId).pipe(
      finalize(() => { this.challengingRegistrationId = null; this.changeDetector.markForCheck(); })
    ).subscribe({
      next: () => {
        if (credentialId !== this.selectedTournamentCredentialId) return;
        this.tournamentActionMessage = `${opponent.displayName}님에게 대전을 신청했어요.`;
        this.loadWaitingPool();
      },
      error: (error: unknown) => {
        if (credentialId === this.selectedTournamentCredentialId) this.handleTournamentActionError(error, '대전 신청을 보내지 못했어요.');
      }
    });
  }

  respondToChallenge(challengeId: string, action: 'accept' | 'decline' | 'cancel'): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId || this.challengeBusyId) return;
    const challenge = [...(this.waitingPool?.incomingChallenges ?? []), ...(this.waitingPool?.outgoingChallenges ?? [])]
      .find((item) => item.challengeId === challengeId && item.status === 'PENDING');
    if (!challenge || Date.parse(challenge.expiresAt) <= Date.now()) {
      this.tournamentActionError = '대전 신청이 만료됐을 수 있어 최신 상태를 불러옵니다.';
      this.loadWaitingPool();
      return;
    }
    this.challengeBusyId = challengeId;
    this.tournamentActionError = '';
    const request = action === 'accept'
      ? this.api.acceptRoundOneChallenge(this.tournamentId, credentialId, challengeId)
      : action === 'decline'
        ? this.api.declineRoundOneChallenge(this.tournamentId, credentialId, challengeId)
        : this.api.cancelRoundOneChallenge(this.tournamentId, credentialId, challengeId);
    request.pipe(finalize(() => { this.challengeBusyId = null; this.changeDetector.markForCheck(); }))
      .subscribe({
        next: () => {
          if (credentialId !== this.selectedTournamentCredentialId) return;
          this.tournamentActionMessage = action === 'accept' ? '대전을 수락했어요.'
            : action === 'decline' ? '대전 신청을 거절했어요.' : '대전 신청을 취소했어요.';
          this.loadWaitingPool();
        },
        error: (error: unknown) => {
          if (credentialId === this.selectedTournamentCredentialId) this.handleTournamentActionError(error, '대전 신청을 처리하지 못했어요.');
        }
      });
  }

  enterChallengeGame(challengeId: string): void {
    const credentialId = this.selectedTournamentCredentialId;
    const challenge = this.waitingPool?.activeChallenges.find((item) => item.challengeId === challengeId);
    if (!credentialId || !challenge || !challenge.publicGameId
      || !['ACCEPTED', 'ACTIVE'].includes(challenge.status) || this.joiningChallengeId) return;
    this.joiningChallengeId = challengeId;
    this.tournamentActionError = '';
    this.tournamentActionMessage = '';
    let joinRequest: ReturnType<TournamentApiService['joinRoundOneChallengeGame']>;
    try {
      joinRequest = this.api.joinRoundOneChallengeGame(this.tournamentId, credentialId, challengeId, persistentDeviceId());
    } catch (error) {
      this.joiningChallengeId = null;
      this.tournamentActionError = this.gameEntryErrorText(error, '경기에 입장하지 못했어요. 참가 정보를 다시 확인해 주세요.');
      this.changeDetector.markForCheck();
      return;
    }
    joinRequest.pipe(
      finalize(() => { this.joiningChallengeId = null; this.changeDetector.markForCheck(); })
    ).subscribe({
      next: (game) => {
        if (credentialId !== this.selectedTournamentCredentialId) return;
        if (!game.id || game.id !== challenge.publicGameId) {
          this.loadWaitingPool();
          this.tournamentActionError = '대전 경기 정보가 대회 상태와 일치하지 않아 입장하지 않았어요. 대기 현황을 새로고침해 주세요.';
          this.changeDetector.markForCheck();
          return;
        }
        const url = new URL(window.location.href);
        url.searchParams.set('api', 'server');
        url.searchParams.set('game', game.id);
        url.searchParams.set('tournament', this.tournamentId);
        url.searchParams.set('tournamentChallenge', challengeId);
        url.searchParams.set('tournamentCredential', credentialId);
        url.hash = '';
        this.navigation.assign(url.toString());
      },
      error: (error: unknown) => {
        this.tournamentActionError = this.gameEntryErrorText(error, '경기에 입장하지 못했어요. 대기 현황을 새로고침한 뒤 다시 시도해 주세요.');
        this.changeDetector.markForCheck();
      }
    });
  }

  private gameEntryErrorText(error: unknown, fallback: string): string {
    if (error instanceof HttpErrorResponse && error.status === 409) {
      const code = (error.error as { error?: string } | null)?.error;
      if (code === 'GAME_SEAT_CONFLICT') {
        return '이 브라우저는 이미 다른 참가자 좌석에 연결되어 있거나 해당 좌석에 충돌이 있어요. 참가자별 기기에서 다시 입장해 주세요.';
      }
      if (code === 'INVALID_TRANSITION' || code === 'CHALLENGE_EXPIRED') {
        return '대전 상태가 변경되었거나 만료되어 입장할 수 없어요. 대기 현황을 새로고침해 주세요.';
      }
    }
    return this.errorText(error, fallback);
  }

  challengeExpiry(expiresAt: string): string {
    const seconds = Math.max(0, Math.ceil((Date.parse(expiresAt) - Date.now()) / 1000));
    if (!Number.isFinite(seconds)) return '만료 시간 확인 중';
    return seconds === 0 ? '만료됨' : `응답까지 ${Math.floor(seconds / 60)}분 ${seconds % 60}초`;
  }

  isChallengeExpired(expiresAt: string): boolean { return Date.parse(expiresAt) <= Date.now(); }

  private handleTournamentActionError(error: unknown, fallback: string): void {
    if (error instanceof HttpErrorResponse && (error.status === 409 || error.status === 410)) {
      this.tournamentActionError = error.status === 410
        ? '대전 신청이 만료되었거나 라운드가 종료됐어요. 최신 상태를 불러옵니다.'
        : '대기 상태가 변경됐어요. 최신 상태를 불러옵니다.';
      this.reloadAuthoritativePool();
    } else {
      this.tournamentActionError = this.errorText(error, fallback);
    }
    this.changeDetector.markForCheck();
  }

  private reloadAuthoritativePool(): void {
    const credentialId = this.selectedTournamentCredentialId;
    if (!credentialId) return;
    this.poolRecoveryRequest?.unsubscribe();
    this.poolRecoveryRequest = this.api.getRoundOneWaitingPool(this.tournamentId, credentialId).subscribe({
      next: (pool) => {
        if (credentialId !== this.selectedTournamentCredentialId) return;
        this.waitingPool = pool;
        this.changeDetector.markForCheck();
      },
      error: () => {
        if (credentialId !== this.selectedTournamentCredentialId) return;
        this.waitingPool = null;
        this.tournamentActionError = '라운드가 종료됐거나 참가 상태가 바뀌었습니다. 참가자 상태를 새로고침해 주세요.';
        this.changeDetector.markForCheck();
      }
    });
  }

  private restoreRegistrations(): void {
    Object.keys(this.listPages).forEach((key) => delete this.listPages[key]);
    this.expiryPoll?.unsubscribe();
    this.expiryPoll = undefined;
    this.waitingPoolRequest?.unsubscribe();
    this.waitingPoolRequest = undefined;
    this.bracketRequest?.unsubscribe();
    this.bracketRequest = undefined;
    this.bracketLoading = false;
    this.poolRecoveryRequest?.unsubscribe();
    this.poolRecoveryRequest = undefined;
    this.waitingPoolLoading = false;
    const credentials = this.api.getParticipantCredentials(this.tournamentId);
    this.recoveryPending = credentials.length > 0;
    this.recoveryError = '';
    if (!credentials.length) {
      this.registrations = [];
      this.selectedTournamentCredentialId = null;
      this.waitingPool = null;
      this.applicationNeedsReview = false;
      this.errorMessage = '';
      return;
    }
    forkJoin(credentials.map((credential) => this.api.getMyRegistration(this.tournamentId, credential.id).pipe(
      catchError((error: unknown) => of({ credentialId: credential.id, error } satisfies RegistrationLookupFailure))
    ))).subscribe((results) => {
      this.registrations = [];
      results.forEach((result, index) => {
        if ('error' in result) {
          const credential = credentials[index];
          if (result.error instanceof HttpErrorResponse && result.error.status === 403
              && !credential?.registrationId && !credential?.imported) return;
          this.recoveryError = this.errorText(result.error, '저장된 참가 상태를 확인하지 못했어요.');
          return;
        }
        this.registrations.push({ credentialId: credentials[index].id, registration: result });
      });
      this.recoveryPending = false;
      const confirmed = this.confirmedRegistrations;
      if (!confirmed.some((item) => item.credentialId === this.selectedTournamentCredentialId)) {
        this.selectedTournamentCredentialId = confirmed[0]?.credentialId ?? null;
      }
      if (this.selectedTournamentCredentialId) {
        if (!this.manuallySelectedView && this.activeView !== 'status') this.activeView = 'waiting';
        this.loadWaitingPool();
        this.loadBracket();
      }
      else { this.waitingPool = null; this.expiryPoll?.unsubscribe(); }
      if (!this.recoveryError && this.applicationNeedsReview) {
        this.applicationNeedsReview = false;
        this.activeCredentialId = null;
        this.errorMessage = '';
        this.noticeMessage = '최신 대회와 내 신청 상태를 확인했어요.';
      }
      this.changeDetector.markForCheck();
    });
  }

  private hasPendingChallenges(pool: WaitingPoolDto | null): boolean {
    return [...(pool?.incomingChallenges ?? []), ...(pool?.outgoingChallenges ?? [])]
      .some((challenge) => challenge.status === 'PENDING');
  }

  private waitingPoolHasCategory(pool: WaitingPoolDto, category: 'active' | 'incoming' | 'outgoing' | 'opponents'): boolean {
    if (category === 'active') return pool.activeChallenges.length > 0;
    if (category === 'incoming') return pool.incomingChallenges.length > 0;
    if (category === 'outgoing') return pool.outgoingChallenges.length > 0;
    return pool.opponents.length > 0;
  }

  private firstWaitingCategory(pool: WaitingPoolDto): 'active' | 'incoming' | 'outgoing' | 'opponents' {
    if (pool.activeChallenges.length) return 'active';
    if (pool.incomingChallenges.length) return 'incoming';
    if (pool.outgoingChallenges.length) return 'outgoing';
    return 'opponents';
  }

  private importSharedCapability(): boolean {
    const fragment = window.location.hash;
    if (!fragment) return false;
    const params = new URLSearchParams(fragment.slice(1));
    if (!params.has('participant')) return false;
    try {
      const currentUrl = new URL(window.location.href);
      if (currentUrl.searchParams.get('tournament') !== this.tournamentId) {
        throw new Error('TOURNAMENT_MISMATCH');
      }
      const capabilities = params.getAll('participant');
      if (capabilities.length !== 1 || !/^[A-Za-z0-9_-]{43}$/.test(capabilities[0])) {
        throw new Error('INVALID_CAPABILITY');
      }
      this.api.importParticipantCapability(this.tournamentId, capabilities[0]);
      window.history.replaceState(window.history.state, '', `${window.location.pathname}${window.location.search}`);
      return true;
    } catch (error) {
      this.sharedCapabilityError = error instanceof Error && error.message === 'TOURNAMENT_MISMATCH'
        ? '이 링크는 현재 대회 참가 링크가 아니에요. 대회가 맞는 링크인지 확인해 주세요.'
        : error instanceof Error && error.message === 'INVALID_CAPABILITY'
          ? '참가 링크 코드 형식이 올바르지 않아요. 원래 기기에서 링크를 다시 복사해 주세요.'
          : '참가 코드를 이 기기에 저장하지 못했어요. 브라우저 저장 공간을 확인하고 링크를 다시 열어 주세요.';
      window.history.replaceState(window.history.state, '', `${window.location.pathname}${window.location.search}`);
      return false;
    }
  }

  private conflictText(error: HttpErrorResponse): string {
    const code = (error.error as { error?: string } | null)?.error;
    if (code === 'INVALID_TRANSITION') {
      return '현재 참가 상태가 바뀌었거나 대진이 잠겨 철회할 수 없어요. 참가 상태를 새로고침해 확인해 주세요.';
    }
    return '참가 상태가 변경되어 철회할 수 없어요. 최신 상태를 다시 확인해 주세요.';
  }

  private errorText(error: unknown, fallback: string): string {
    if (error instanceof HttpErrorResponse && error.status === 0) return '연결할 수 없어요. 네트워크를 확인하고 다시 시도해 주세요.';
    if (error instanceof HttpErrorResponse && error.status === 404) return '대회 링크를 확인해 주세요. 대회를 찾을 수 없어요.';
    if (error instanceof HttpErrorResponse && error.status === 403) return '참가 코드를 확인할 수 없어요. 참가 링크를 원래 기기에서 다시 복사해 주세요.';
    if (error instanceof HttpErrorResponse && error.status === 409) return '대회 모집 상태가 바뀌었어요. 최신 상태를 다시 확인해 주세요.';
    if (error instanceof HttpErrorResponse && error.status === 410) return '대회 모집이 끝났거나 취소됐어요. 최신 상태를 다시 확인해 주세요.';
    return fallback;
  }
}
