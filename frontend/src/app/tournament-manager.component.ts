import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectorRef, Component, EventEmitter, Input, OnDestroy, OnInit, Output, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import QRCode from 'qrcode';
import { forkJoin } from 'rxjs';
import { finalize } from 'rxjs/operators';
import {
  ApprovalMode, BracketGameStartedDto, CreateTournamentRequest, CreatedTournamentDto,
  PublicRegistrationDto, PublicTournamentDto, TournamentApiService, TournamentBracketMatchDto,
  TournamentBracketMatchStatus, TournamentBracketRoundDto, TournamentBracketSnapshotDto,
  TournamentBracketSnapshotRoundDto, TournamentRoundType, TournamentRulesRequest,
  TournamentSemifinalFollowUpsDto, TournamentFinalStandingDto,
  TournamentStandingsDto
} from './tournament-api.service';

type ManagerAction = 'reject' | 'remove';
type ManagerTab = 'overview' | 'roster' | 'round-one' | 'bracket';
type CreateSection = 'basic' | 'rules';

@Component({
  selector: 'ym-tournament-manager',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './tournament-manager.component.html',
  styleUrl: './tournament-manager.component.scss'
})
export class TournamentManagerComponent implements OnInit, OnDestroy {
  private readonly api = inject(TournamentApiService);
  private readonly changeDetector = inject(ChangeDetectorRef);

  @Input() initialCreate = false;
  @Input() tournamentId = '';
  @Output() close = new EventEmitter<void>();

  title = '';
  capacity = 16;
  approvalMode: ApprovalMode = 'ORGANIZER';
  piecesPerTeam: 2 | 3 | 4 = 4;
  backDoEnabled = false;
  noPiecesPolicy: TournamentRulesRequest['noPiecesPolicy'] = 'PLACE_FIRST';
  startBackDoPolicy: TournamentRulesRequest['startBackDoPolicy'] = 'LAST_BEFORE_START';
  determineTeamOrder = true;
  createSection: CreateSection = 'basic';

  tournament: PublicTournamentDto | null = null;
  registrations: PublicRegistrationDto[] = [];
  managerCapability = '';
  creating = false;
  loading = false;
  acting = false;
  errorMessage = '';
  noticeMessage = '';
  accessLost = false;
  actionRegistrationId: string | null = null;
  actionType: ManagerAction | null = null;
  actionReason = '';
  cancelConfirmation = false;
  cancelReason = '';
  copied: 'public' | 'manager' | null = null;
  publicQrDataUrl = '';
  publicQrFailed = false;
  roundOne: TournamentStandingsDto | null = null;
  roundLoading = false;
  targetQualifiers = 2;
  roundDeadlineLocal = '';
  bracketRounds: TournamentBracketSnapshotRoundDto[] = [];
  finalStandings: TournamentFinalStandingDto[] = [];
  bracketSnapshotInitialized = false;
  bracketLoading = false;
  bracketErrorMessage = '';
  bracketCreateAvailable = false;
  bracketActionMatchId: string | null = null;
  activeTab: ManagerTab = 'overview';
  registrationPage = 0;
  roundParticipantPage = 0;
  bracketRoundPage = 0;
  bracketMatchPage = 0;
  finalStandingPage = 0;
  readonly registrationPageSize = 3;
  readonly roundParticipantPageSize = 3;
  readonly bracketMatchPageSize = 2;
  readonly finalStandingPageSize = 4;
  private bracketRefreshQueued = false;
  private managerStateInitialized = false;
  private userSelectedTab = false;
  private roundPoll?: ReturnType<typeof setInterval>;

  ngOnInit(): void {
    if (typeof window === 'undefined') return;
    const params = new URLSearchParams(window.location.search);
    this.tournamentId ||= params.get('tournament')?.trim() ?? '';
    const fragment = new URLSearchParams(window.location.hash.slice(1));
    const incomingCapability = fragment.get('manager');
    if (incomingCapability && this.tournamentId) {
      try {
        this.api.importManagerCapability(this.tournamentId, incomingCapability);
        this.noticeMessage = '이 기기에 진행자 권한을 저장했어요.';
      } catch {
        this.errorMessage = '진행자 코드를 저장하지 못했어요. 브라우저 저장 공간을 확인해 주세요.';
      } finally {
        this.removeFragment();
      }
    }
    if (this.initialCreate && !this.tournamentId) return;
    if (this.tournamentId) {
      this.managerCapability = this.api.getManagerCapability(this.tournamentId) ?? '';
      if (!this.managerCapability) {
        this.accessLost = true;
        return;
      }
      this.refresh();
      this.startRoundPolling();
    }
  }

  ngOnDestroy(): void {
    if (this.roundPoll) clearInterval(this.roundPoll);
  }

  create(): void {
    const cleanTitle = this.title.trim().normalize('NFC');
    if (this.creating) return;
    if (!cleanTitle || Array.from(cleanTitle).length > 80) {
      this.errorMessage = '대회명을 1~80자로 입력해 주세요.';
      return;
    }
    if (!Number.isInteger(this.capacity) || this.capacity < 2 || this.capacity > 128) {
      this.errorMessage = '참가 정원은 2~128명으로 설정해 주세요.';
      return;
    }
    this.errorMessage = '';
    try {
      this.api.assertManagerStorageAvailable();
    } catch {
      this.errorMessage = '진행자 권한을 저장할 수 없어 대회를 만들지 않았어요. 브라우저 저장 공간을 확인해 주세요.';
      return;
    }
    const request: CreateTournamentRequest = {
      title: cleanTitle,
      capacity: this.capacity,
      approvalMode: this.approvalMode,
      rules: {
        piecesPerTeam: this.piecesPerTeam,
        backDoEnabled: this.backDoEnabled,
        noPiecesPolicy: this.noPiecesPolicy,
        startBackDoPolicy: this.startBackDoPolicy,
        determineTeamOrder: this.determineTeamOrder
      }
    };
    this.creating = true;
    this.api.create(request).pipe(finalize(() => {
      this.creating = false;
      this.changeDetector.markForCheck();
    })).subscribe({
      next: (created) => this.acceptCreated(created),
      error: (error: unknown) => {
        this.errorMessage = this.errorText(error, '대회를 만들지 못했어요. 연결을 확인하고 다시 시도해 주세요.');
        this.changeDetector.markForCheck();
      }
    });
  }

  refresh(): void {
    if (!this.tournamentId || !this.managerCapability || this.loading) return;
    this.loading = true;
    this.errorMessage = '';
    forkJoin({
      tournament: this.api.getPublic(this.tournamentId),
      registrations: this.api.getRegistrations(this.tournamentId, this.managerCapability)
    }).pipe(finalize(() => {
      this.loading = false;
      this.changeDetector.markForCheck();
    })).subscribe({
      next: (snapshot) => {
        this.tournament = snapshot.tournament;
        this.registrations = snapshot.registrations;
        this.registrationPage = 0;
        this.roundParticipantPage = 0;
        this.bracketRoundPage = 0;
        this.bracketMatchPage = 0;
        this.finalStandingPage = 0;
        this.resetPagesToValidRanges();
        if (snapshot.tournament.status === 'REGISTRATION_CLOSED' && !this.roundDeadlineLocal) {
          this.roundDeadlineLocal = this.defaultDeadlineLocal();
          this.targetQualifiers = Math.min(4, snapshot.tournament.confirmedCount);
        }
        this.accessLost = false;
        this.selectDefaultTab();
        this.generatePublicQr();
        this.refreshRoundOne();
      },
      error: (error: unknown) => {
        this.errorMessage = this.errorText(error, '대회 현황을 불러오지 못했어요.');
        if (error instanceof HttpErrorResponse && error.status === 403) this.accessLost = true;
        this.changeDetector.markForCheck();
      }
    });
  }

  approve(registration: PublicRegistrationDto): void {
    if (!this.tournament || this.tournament.status === 'CANCELLED' || registration.status !== 'PENDING' || this.acting) return;
    this.runAction(this.api.approve(this.tournamentId, registration.id, this.managerCapability), '참가를 승인했어요.');
  }

  beginReasonAction(registration: PublicRegistrationDto, type: ManagerAction): void {
    if (!this.tournament || this.tournament.status === 'CANCELLED' || this.acting
        || !['PENDING', 'CONFIRMED'].includes(registration.status)) return;
    this.actionRegistrationId = registration.id;
    this.actionType = type;
    this.actionReason = '';
    this.errorMessage = '';
  }

  submitReasonAction(): void {
    const reason = this.actionReason.trim().normalize('NFC');
    if (!this.tournament || this.tournament.status === 'CANCELLED'
        || !this.actionRegistrationId || !this.actionType || !reason || this.acting) return;
    const id = this.actionRegistrationId;
    const request = this.actionType === 'reject'
      ? this.api.reject(this.tournamentId, id, this.managerCapability, reason)
      : this.api.remove(this.tournamentId, id, this.managerCapability, reason);
    this.runAction(request, this.actionType === 'reject' ? '신청을 거절했어요.' : '참가자를 제외했어요.', () => {
      this.actionRegistrationId = null;
      this.actionType = null;
      this.actionReason = '';
    });
  }

  cancelReasonAction(): void {
    this.actionRegistrationId = null;
    this.actionType = null;
    this.actionReason = '';
  }

  changeRecruitment(): void {
    if (!this.tournament || this.acting) return;
    const request = this.tournament.manuallyClosed
      ? this.api.reopenRegistration(this.tournamentId, this.managerCapability)
      : this.api.closeRegistration(this.tournamentId, this.managerCapability);
    this.runAction(request, this.tournament.manuallyClosed ? '모집을 다시 열었어요.' : '모집을 마감했어요.');
  }

  startFirstRound(): void {
    if (!this.tournament || this.tournament.status !== 'REGISTRATION_CLOSED' || this.acting) return;
    const deadline = new Date(this.roundDeadlineLocal);
    if (!Number.isInteger(this.targetQualifiers) || this.targetQualifiers < 1
        || this.targetQualifiers > this.tournament.confirmedCount || !this.roundDeadlineLocal
        || this.tournament.pendingCount > 0
        || Number.isNaN(deadline.getTime()) || deadline.getTime() <= Date.now()) {
      this.errorMessage = this.tournament.pendingCount > 0
        ? '아직 승인 대기 중인 신청이 있어요. 신청을 승인하거나 거절한 뒤 1라운드를 시작해 주세요.'
        : '진출 인원과 현재보다 늦은 마감 시각을 확인해 주세요.';
      return;
    }
    this.runAction(this.api.startRoundOne(this.tournamentId, this.managerCapability, {
      targetQualifiers: this.targetQualifiers, deadlineAt: deadline.toISOString()
    }), '1라운드를 시작했어요. 참가자 대전 현황을 확인할 수 있어요.');
  }

  closeFirstRound(): void {
    if (!this.roundOne || this.roundOne.round.status !== 'ACTIVE' || this.acting
        || !this.isRoundDeadlinePassed) return;
    this.runAction(this.api.closeRoundOne(this.tournamentId, this.managerCapability),
      '마감 요청을 반영했어요. 승인된 대전이 모두 끝날 때까지 1라운드를 정리합니다.',
      () => { this.bracketCreateAvailable = true; });
  }

  finalizeFirstRound(): void {
    if (!this.roundOne || this.roundOne.round.status !== 'CLOSED' || this.acting
        || this.qualifiedCount > 1) return;
    this.runAction(this.api.finalizeRoundOne(this.tournamentId, this.managerCapability),
      '1라운드가 확정되어 대회 결과 단계로 전달됐어요.');
  }

  refreshRoundOne(): void {
    if (!this.tournamentId || !this.managerCapability || this.roundLoading
        || this.tournament?.status === 'CANCELLED') return;
    this.roundLoading = true;
    this.api.getRoundOneStandings(this.tournamentId, this.managerCapability).pipe(finalize(() => {
      this.roundLoading = false;
      this.changeDetector.markForCheck();
    })).subscribe({
      next: (standings) => {
        const wasClosed = this.roundOne?.round.status === 'CLOSED';
        this.roundOne = standings;
        this.resetPagesToValidRanges();
        if (standings.round.status === 'CLOSED') this.bracketCreateAvailable = true;
        this.refreshManagerBracket();
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        // No round exists before the manager starts it; the service returns 404 in this state.
        if (error instanceof HttpErrorResponse && (error.status === 404 || error.status === 409)) {
          this.roundOne = null;
          return;
        }
        this.errorMessage = this.errorText(error, '1라운드 현황을 불러오지 못했어요.');
        if (error instanceof HttpErrorResponse && error.status === 403) this.accessLost = true;
      }
    });
  }

  refreshManagerBracket(): void {
    if (!this.tournamentId || !this.managerCapability || this.tournament?.status === 'CANCELLED') return;
    if (this.bracketLoading) {
      this.bracketRefreshQueued = true;
      return;
    }
    this.bracketLoading = true;
    this.api.getManagerBracket(this.tournamentId, this.managerCapability).pipe(finalize(() => {
      this.bracketLoading = false;
      this.changeDetector.markForCheck();
      if (this.bracketRefreshQueued) {
        this.bracketRefreshQueued = false;
        this.refreshManagerBracket();
      }
    })).subscribe({
      next: (snapshot: TournamentBracketSnapshotDto) => {
        this.applyBracketSnapshot(snapshot);
        this.bracketSnapshotInitialized = true;
        this.bracketErrorMessage = '';
      },
      error: (error: unknown) => {
        if (error instanceof HttpErrorResponse && error.status === 404) {
          this.applyBracketSnapshot({ rounds: [] });
          this.bracketSnapshotInitialized = true;
          this.bracketErrorMessage = '';
          return;
        }
        if (error instanceof HttpErrorResponse && error.status === 403) {
          this.accessLost = true;
          this.bracketErrorMessage = this.errorText(error, '진행자 권한을 확인해 주세요.');
          return;
        }
        this.bracketErrorMessage = '대진 현황을 불러오지 못했어요. 현황 새로고침을 눌러 다시 불러와 주세요.';
      }
    });
  }

  private applyBracketSnapshot(snapshot: TournamentBracketSnapshotDto): void {
    this.bracketRounds = [...snapshot.rounds].sort((a, b) => a.roundNo - b.roundNo);
    this.finalStandings = [...(snapshot.finalStandings ?? [])].sort((a, b) => {
      if (a.finalRank === null && b.finalRank !== null) return 1;
      if (a.finalRank !== null && b.finalRank === null) return -1;
      return (a.finalRank ?? Number.MAX_SAFE_INTEGER) - (b.finalRank ?? Number.MAX_SAFE_INTEGER)
        || a.participantNumber - b.participantNumber;
    });
    if (this.bracketRounds.length > 0) this.bracketCreateAvailable = false;
    this.resetPagesToValidRanges();
    if (!this.managerStateInitialized) {
      this.selectDefaultTab();
      this.managerStateInitialized = true;
    }
  }

  selectTab(tab: ManagerTab): void {
    this.userSelectedTab = true;
    this.activeTab = tab;
  }

  get pageRegistrations(): PublicRegistrationDto[] {
    const start = this.registrationPage * this.registrationPageSize;
    return this.registrations.slice(start, start + this.registrationPageSize);
  }

  get registrationPageCount(): number { return Math.max(1, Math.ceil(this.registrations.length / this.registrationPageSize)); }
  get pageRoundParticipants(): TournamentStandingsDto['participants'] {
    const participants = this.roundOne?.participants ?? [];
    const start = this.roundParticipantPage * this.roundParticipantPageSize;
    return participants.slice(start, start + this.roundParticipantPageSize);
  }
  get roundParticipantPageCount(): number {
    return Math.max(1, Math.ceil((this.roundOne?.participants.length ?? 0) / this.roundParticipantPageSize));
  }
  get currentBracketRound(): TournamentBracketSnapshotRoundDto | null {
    return this.bracketRounds[this.bracketRoundPage] ?? null;
  }
  get bracketMatchPageCount(): number { return Math.max(1, Math.ceil((this.currentBracketRound?.matches.length ?? 0) / this.bracketMatchPageSize)); }
  get pageBracketMatches(): TournamentBracketMatchDto[] {
    const matches = this.currentBracketRound?.matches ?? [];
    const start = this.bracketMatchPage * this.bracketMatchPageSize;
    return matches.slice(start, start + this.bracketMatchPageSize);
  }
  get finalStandingPageCount(): number { return Math.max(1, Math.ceil(this.finalStandings.length / this.finalStandingPageSize)); }
  get pageFinalStandings(): TournamentFinalStandingDto[] {
    const start = this.finalStandingPage * this.finalStandingPageSize;
    return this.finalStandings.slice(start, start + this.finalStandingPageSize);
  }

  private resetPagesToValidRanges(): void {
    this.registrationPage = this.clampPage(this.registrationPage, this.registrationPageCount);
    this.roundParticipantPage = this.clampPage(this.roundParticipantPage, this.roundParticipantPageCount);
    this.bracketRoundPage = this.clampPage(this.bracketRoundPage, Math.max(1, this.bracketRounds.length));
    this.bracketMatchPage = this.clampPage(this.bracketMatchPage, this.bracketMatchPageCount);
    this.finalStandingPage = this.clampPage(this.finalStandingPage, this.finalStandingPageCount);
  }

  private clampPage(page: number, pageCount: number): number { return Math.min(Math.max(0, page), pageCount - 1); }

  private selectDefaultTab(): void {
    if (this.userSelectedTab) return;
    if (this.bracketRounds.length > 0 || this.finalStandings.length > 0) this.activeTab = 'bracket';
    else if (this.roundOne || this.tournament?.status === 'REGISTRATION_CLOSED' || this.tournament?.status === 'COMPLETED') this.activeTab = 'round-one';
    else this.activeTab = 'overview';
  }

  previousPage(kind: 'registration' | 'round' | 'bracket-round' | 'bracket-match' | 'final'): void {
    if (kind === 'registration') this.registrationPage = Math.max(0, this.registrationPage - 1);
    if (kind === 'round') this.roundParticipantPage = Math.max(0, this.roundParticipantPage - 1);
    if (kind === 'bracket-round') { this.bracketRoundPage = Math.max(0, this.bracketRoundPage - 1); this.bracketMatchPage = 0; }
    if (kind === 'bracket-match') this.bracketMatchPage = Math.max(0, this.bracketMatchPage - 1);
    if (kind === 'final') this.finalStandingPage = Math.max(0, this.finalStandingPage - 1);
  }

  nextPage(kind: 'registration' | 'round' | 'bracket-round' | 'bracket-match' | 'final'): void {
    if (kind === 'registration') this.registrationPage = Math.min(this.registrationPageCount - 1, this.registrationPage + 1);
    if (kind === 'round') this.roundParticipantPage = Math.min(this.roundParticipantPageCount - 1, this.roundParticipantPage + 1);
    if (kind === 'bracket-round') { this.bracketRoundPage = Math.min(this.bracketRounds.length - 1, this.bracketRoundPage + 1); this.bracketMatchPage = 0; }
    if (kind === 'bracket-match') this.bracketMatchPage = Math.min(this.bracketMatchPageCount - 1, this.bracketMatchPage + 1);
    if (kind === 'final') this.finalStandingPage = Math.min(this.finalStandingPageCount - 1, this.finalStandingPage + 1);
  }

  finalStandingSummary(standing: TournamentFinalStandingDto): string {
    const facts: string[] = [];
    if (standing.eliminationRoundNo !== null) facts.push(`${standing.eliminationRoundNo}라운드 탈락`);
    facts.push(`1라운드 ${standing.roundOneWins}승`);
    return facts.join(' · ');
  }

  createInitialBracket(): void {
    if (!this.canCreateInitialBracket || this.acting) return;
    this.runBracketRequest(this.api.createRoundTwoBracket(this.tournamentId, this.managerCapability),
      '2라운드 대진을 만들었어요. 각 경기의 진행자가 경기 생성을 실행해 주세요.',
      (round) => {
        this.applyBracketSnapshot({ rounds: [this.toSnapshotRound(round)] });
        this.bracketSnapshotInitialized = true;
        this.activeTab = 'bracket';
        this.refreshManagerBracket();
      });
  }

  createNextRound(previous: TournamentBracketSnapshotRoundDto): void {
    if (!this.canCreateNextRound(previous) || this.acting) return;
    if (previous.type === 'SEMIFINAL') {
      this.runBracketRequest(this.api.createSemifinalFollowUps(this.tournamentId, previous.roundNo, this.managerCapability),
        '결승과 3·4위전을 함께 만들었어요.', (followUps) => {
          this.bracketRounds = [...this.bracketRounds, this.toSnapshotRound(followUps.finalRound),
            this.toSnapshotRound(followUps.thirdPlaceRound)].sort((a, b) => a.roundNo - b.roundNo);
          this.bracketSnapshotInitialized = true;
          this.refreshManagerBracket();
        });
      return;
    }
    if (previous.type !== 'KNOCKOUT') return;
    this.runBracketRequest(this.api.createNextBracketRound(this.tournamentId, previous.roundNo, this.managerCapability),
      '다음 라운드 대진을 만들었어요.', (round) => {
        this.bracketRounds = [...this.bracketRounds, this.toSnapshotRound(round)].sort((a, b) => a.roundNo - b.roundNo);
        this.bracketSnapshotInitialized = true;
        this.refreshManagerBracket();
      });
  }

  createOrRecoverMatch(round: TournamentBracketSnapshotRoundDto, match: TournamentBracketMatchDto): void {
    if (!this.canCreateOrRecoverMatch(round, match) || this.acting) return;
    this.bracketActionMatchId = match.matchId;
    this.acting = true;
    this.errorMessage = '';
    this.api.createOrRecoverBracketGame(this.tournamentId, round.roundNo, match.matchId, this.managerCapability)
      .pipe(finalize(() => {
        this.acting = false;
        this.bracketActionMatchId = null;
        this.changeDetector.markForCheck();
      })).subscribe({
        next: (started: BracketGameStartedDto) => {
          if (started.matchId !== match.matchId || !started.publicGameId) {
            this.errorMessage = '경기 응답이 선택한 대진과 일치하지 않아요. 현황을 새로고침해 주세요.';
            return;
          }
          this.bracketRounds = this.bracketRounds.map((item) => item.roundNo !== round.roundNo
            ? item : { ...item, matches: item.matches.map((entry) => entry.matchId === match.matchId
              ? { ...entry, status: started.status, publicGameId: started.publicGameId } : entry) });
          this.noticeMessage = started.replayed ? '기존 경기를 복구했어요.' : '경기를 만들었어요. 참가자가 입장해 진행할 수 있어요.';
          this.refreshManagerBracket();
        },
        error: (error: unknown) => { this.errorMessage = this.errorText(error, '경기를 만들거나 복구하지 못했어요.'); }
      });
  }

  get canCreateInitialBracket(): boolean {
    return !this.accessLost && !this.bracketErrorMessage && this.bracketSnapshotInitialized
      && this.bracketCreateAvailable && this.bracketRounds.length === 0
      && this.roundOne?.round.status === 'CLOSED' && this.qualifiedCount > 1;
  }

  canCreateNextRound(round: TournamentBracketSnapshotRoundDto): boolean {
    if (this.accessLost || this.bracketErrorMessage || !this.bracketSnapshotInitialized
        || this.acting || !this.isLatestRound(round)
        || !this.allMatchesResolved(round)) return false;
    if (round.type === 'SEMIFINAL') return round.matches.length === 2;
    return round.type === 'KNOCKOUT';
  }

  canCreateOrRecoverMatch(round: TournamentBracketSnapshotRoundDto, match: TournamentBracketMatchDto): boolean {
    return !this.accessLost && !this.bracketErrorMessage && this.bracketSnapshotInitialized && !this.acting
      && (match.status === 'SCHEDULED' || match.status === 'ACTIVE')
      && !!this.participantFor(round, match.participantARegistrationId)
      && !!this.participantFor(round, match.participantBRegistrationId);
  }

  bracketMatchStatus(status: TournamentBracketMatchStatus): string {
    switch (status) {
      case 'SCHEDULED': return '경기 대기';
      case 'ACTIVE': return '경기 진행 중';
      case 'COMPLETED': return '경기 완료';
      case 'BYE': return '부전승';
      case 'CANCELLED': return '취소';
    }
  }

  bracketRoundTitle(type: TournamentRoundType): string {
    switch (type) {
      case 'KNOCKOUT': return '토너먼트';
      case 'SEMIFINAL': return '준결승';
      case 'FINAL': return '결승 · 1·2위전';
      case 'THIRD_PLACE': return '3·4위전';
      case 'RANDOM_LEAGUE': return '무작위 리그전';
    }
  }

  participantFor(round: TournamentBracketSnapshotRoundDto, registrationId: string | null) {
    return registrationId ? round.participants.find((item) => item.registrationId === registrationId) ?? null : null;
  }

  private allMatchesResolved(round: TournamentBracketSnapshotRoundDto): boolean {
    return round.matches.length > 0 && round.matches.every((match) =>
      match.status === 'COMPLETED' || match.status === 'BYE');
  }

  private isLatestRound(round: TournamentBracketSnapshotRoundDto): boolean {
    return this.bracketRounds.every((item) => item.roundNo <= round.roundNo);
  }

  private toSnapshotRound(round: TournamentBracketRoundDto): TournamentBracketSnapshotRoundDto {
    const { replayed: _replayed, ...snapshotRound } = round;
    return snapshotRound;
  }

  private runBracketRequest<T extends TournamentBracketRoundDto | TournamentSemifinalFollowUpsDto>(
    request: import('rxjs').Observable<T>, success: string,
    accept: (value: T) => void
  ): void {
    this.acting = true;
    this.errorMessage = '';
    request.pipe(finalize(() => {
      this.acting = false;
      this.changeDetector.markForCheck();
    })).subscribe({
      next: (value) => {
        accept(value);
        this.noticeMessage = success;
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        this.errorMessage = this.errorText(error, '대진 상태가 바뀌어 진행하지 못했어요. 현황을 새로고침해 주세요.');
        this.changeDetector.markForCheck();
      }
    });
  }

  get qualifiedCount(): number {
    return this.roundOne?.participants.filter((p) => p.state === 'QUALIFIED').length ?? 0;
  }

  get waitingCount(): number {
    return this.roundOne?.participants.filter((p) => p.activityState === 'WAITING').length ?? 0;
  }

  get activeParticipantsCount(): number {
    return this.roundOne?.participants.filter((p) => p.activityState === 'MATCH_ACTIVE').length ?? 0;
  }

  get isRoundDeadlinePassed(): boolean {
    const value = this.roundOne?.round.deadlineAt;
    return !!value && Date.now() >= new Date(value).getTime();
  }

  get canStartRoundOne(): boolean {
    return this.tournament?.status === 'REGISTRATION_CLOSED' && !this.roundOne
      && this.tournament.confirmedCount >= 2 && this.tournament.pendingCount === 0;
  }

  trackRoundParticipant(_: number, participant: TournamentStandingsDto['participants'][number]): string {
    return participant.registrationId;
  }

  private defaultDeadlineLocal(): string {
    const date = new Date(Date.now() + 3 * 60 * 60 * 1000);
    date.setMinutes(Math.ceil(date.getMinutes() / 5) * 5, 0, 0);
    const local = new Date(date.getTime() - date.getTimezoneOffset() * 60000);
    return local.toISOString().slice(0, 16);
  }

  beginCancel(): void { this.cancelConfirmation = true; this.cancelReason = ''; }
  abortCancel(): void { this.cancelConfirmation = false; this.cancelReason = ''; }

  cancelTournament(): void {
    const reason = this.cancelReason.trim().normalize('NFC');
    if (!reason || this.acting) return;
    this.runAction(this.api.cancel(this.tournamentId, this.managerCapability, reason), '대회를 취소했어요.', () => {
      this.cancelConfirmation = false;
      this.cancelReason = '';
    });
  }

  async copyLink(kind: 'public' | 'manager'): Promise<void> {
    if (!this.tournamentId || !this.managerCapability || typeof window === 'undefined') return;
    this.copied = null;
    try {
      const url = kind === 'public'
        ? this.api.createPublicTournamentUrl(this.tournamentId, window.location.href)
        : this.api.createManagerShareUrl(this.tournamentId, this.managerCapability, window.location.href);
      if (!navigator.clipboard?.writeText) throw new Error('clipboard');
      await navigator.clipboard.writeText(url);
      this.copied = kind;
      this.noticeMessage = kind === 'public'
        ? '참가 링크를 복사했어요. 이 링크에는 진행자 권한이 포함되지 않아요.'
        : '진행자 링크를 복사했어요. 관리 권한이 담겨 있으니 신뢰하는 기기에만 전달해 주세요.';
    } catch {
      this.errorMessage = '링크를 복사하지 못했어요. HTTPS 또는 브라우저 클립보드 권한을 확인해 주세요.';
    }
  }

  private generatePublicQr(): void {
    if (!this.tournamentId || typeof window === 'undefined') return;
    const url = this.api.createPublicTournamentUrl(this.tournamentId, window.location.href);
    this.publicQrDataUrl = '';
    this.publicQrFailed = false;
    void QRCode.toDataURL(url, { width: 192, margin: 2, errorCorrectionLevel: 'M' })
      .then((dataUrl) => {
        if (this.tournamentId !== new URL(url).searchParams.get('tournament')) return;
        this.publicQrDataUrl = dataUrl;
        this.changeDetector.markForCheck();
      })
      .catch(() => {
        this.publicQrFailed = true;
        this.changeDetector.markForCheck();
      });
  }

  exit(): void {
    if (typeof window !== 'undefined') {
      const url = new URL(window.location.href);
      url.searchParams.delete('tournament');
      url.searchParams.delete('manage');
      url.hash = '';
      window.history.replaceState(window.history.state, '', url);
    }
    this.close.emit();
  }

  statusLabel(status: PublicRegistrationDto['status']): string {
    switch (status) {
      case 'PENDING': return '승인 대기';
      case 'CONFIRMED': return '참가 확정';
      case 'REJECTED': return '거절';
      case 'WITHDRAWN': return '제외';
      default: return '이전 신청';
    }
  }

  trackRegistration(_: number, item: PublicRegistrationDto): string { return item.id; }
  get reservedCount(): number { return (this.tournament?.confirmedCount ?? 0) + (this.tournament?.pendingCount ?? 0); }
  get remainingSeats(): number { return Math.max(0, (this.tournament?.capacity ?? 0) - this.reservedCount); }
  setPieceCount(count: number): void { if (count >= 2 && count <= 4) this.piecesPerTeam = count as 2 | 3 | 4; }

  private acceptCreated(created: CreatedTournamentDto): void {
    this.tournamentId = created.id;
    try {
      this.api.storeManagerCapability(created.id, created.managerCapability);
      this.managerCapability = created.managerCapability;
      this.startRoundPolling();
      this.accessLost = false;
      this.noticeMessage = '대회를 만들었어요. 참가 링크와 진행자 관리 링크를 각각 복사해 공유해 주세요.';
      if (typeof window !== 'undefined') {
        const url = new URL(window.location.href);
        url.searchParams.set('api', 'server');
        url.searchParams.set('tournament', created.id);
        url.searchParams.set('manage', '1');
        url.hash = '';
        window.history.replaceState(window.history.state, '', url);
      }
      this.refresh();
    } catch {
      this.managerCapability = created.managerCapability;
      this.startRoundPolling();
      this.accessLost = false;
      this.errorMessage = '대회는 만들어졌지만 진행자 권한을 저장하지 못했어요. 이 화면을 닫거나 새로고침하지 말고 브라우저 저장 공간을 확인해 주세요.';
      this.tournament = {
        id: created.id, title: created.title, capacity: created.capacity,
        confirmedCount: 0, pendingCount: 0, status: created.status,
        approvalMode: created.approvalMode, manuallyClosed: false
      };
      if (typeof window !== 'undefined') {
        const url = new URL(window.location.href);
        url.searchParams.set('api', 'server');
        url.searchParams.set('tournament', created.id);
        url.searchParams.set('manage', '1');
        url.hash = '';
        window.history.replaceState(window.history.state, '', url);
      }
      this.changeDetector.markForCheck();
    }
  }

  private startRoundPolling(): void {
    if (this.roundPoll || !this.tournamentId || !this.managerCapability) return;
    this.roundPoll = setInterval(() => this.refreshRoundOne(), 8000);
  }

  private runAction(request: import('rxjs').Observable<unknown>, success: string, beforeRefresh?: () => void): void {
    this.acting = true;
    this.errorMessage = '';
    request.pipe(finalize(() => {
      this.acting = false;
      this.changeDetector.markForCheck();
    })).subscribe({
      next: () => {
        beforeRefresh?.();
        this.noticeMessage = success;
        this.refresh();
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        this.errorMessage = this.errorText(error, '요청을 처리하지 못했어요. 상태를 새로고침해 주세요.');
        if (error instanceof HttpErrorResponse && error.status === 403) this.accessLost = true;
        this.changeDetector.markForCheck();
      }
    });
  }

  private errorText(error: unknown, fallback: string): string {
    if (!(error instanceof HttpErrorResponse)) return error instanceof Error ? error.message : fallback;
    if (error.status === 0) return '서버에 연결할 수 없어요. 네트워크를 확인한 뒤 다시 시도해 주세요.';
    if (error.status === 403) return '진행자 권한이 없거나 관리 코드가 유효하지 않아요. 관리 링크를 다시 가져와 주세요.';
    if (error.status === 404) return '대회를 찾을 수 없어요. 링크가 올바른지 확인해 주세요.';
    if (error.status === 409) return '대회 상태가 바뀌어 요청을 처리하지 못했어요. 현황을 새로고침해 주세요.';
    if (error.status === 400) return '입력한 내용을 확인해 주세요.';
    return fallback;
  }

  private removeFragment(): void {
    window.history.replaceState(window.history.state, '', `${window.location.pathname}${window.location.search}`);
  }
}
