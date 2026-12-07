import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectorRef, Component, inject, Injector, NgZone, OnDestroy, OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Observable, switchMap } from 'rxjs';
import QRCode from 'qrcode';
import { GAME_API, GameApi, persistentDeviceId } from './game-api.service';
import { BROWSER_NAVIGATION } from './browser-navigation';
import { TournamentApiService, TournamentChallengeResultDto, TournamentBracketMatchResultDto } from './tournament-api.service';
import { TournamentApplicationComponent } from './tournament-application.component';
import { TournamentManagerComponent } from './tournament-manager.component';
import {
  GameSetup, GameState, MoveCandidate, RESULT_LABEL, TeamColor, ThrowResult
} from './game.model';

@Component({
  selector: 'ym-root',
  standalone: true,
  imports: [CommonModule, FormsModule, TournamentApplicationComponent, TournamentManagerComponent],
  templateUrl: './app.component.html',
  styleUrl: './app.component.scss'
})
export class AppComponent implements OnInit, OnDestroy {
  readonly api = inject<GameApi>(GAME_API);
  private readonly changeDetector = inject(ChangeDetectorRef);
  private readonly ngZone = inject(NgZone);
  private readonly injector = inject(Injector);
  private readonly navigation = inject(BROWSER_NAVIGATION);
  readonly results: ThrowResult[] = ['BACK_DO', 'DO', 'GAE', 'GEOL', 'YUT', 'MO'];
  readonly resultLabel = RESULT_LABEL;
  readonly teamMarker: Record<TeamColor, string> = { blue: '청', red: '홍', green: '초록', gold: '금' };
  readonly spaces = Array.from({ length: 29 }, (_, index) => index);
  readonly teamNames = ['청팀', '홍팀'];
  readonly participants: string[][] = [['민수'], ['지우']];
  gameMode: 'HUMAN' | 'COMPUTER' = 'HUMAN';
  private humanTeamSetupBackup: { names: string[]; participants: string[][] } | null = null;
  piecesPerTeam: 2 | 3 | 4 = 4;
  playersPerTeam = 1;
  backDoEnabled = false;
  determineTeamOrder = true;
  noPiecesPolicy: GameSetup['noPiecesPolicy'] = 'ENTER_FIRST';
  startBackDoPolicy: GameSetup['startBackDoPolicy'] = 'MOVE_TO_LAST';
  game: GameState | null = null;
  tournamentId = '';
  tournamentGameContextValid = false;
  tournamentGameContextRequested = false;
  tournamentChallengeId: string | null = null;
  tournamentRoundNo: number | null = null;
  tournamentMatchId: string | null = null;
  tournamentCredentialId: string | null = null;
  tournamentResult: TournamentChallengeResultDto | TournamentBracketMatchResultDto | null = null;
  tournamentResultLoading = false;
  tournamentResultError = '';
  private tournamentResultRequestKey: string | null = null;
  tournamentManagerOpen = false;
  managerMode = false;
  moves: MoveCandidate[] = [];
  chosenMove: MoveCandidate | null = null;
  selectedDeparturePieceId: string | null = null;
  selectedDestination: number | null = null;
  selectedResult: ThrowResult | null = null;
  mobileBoardVisible = false;
  loading = false;
  isThrowing = false;
  revealedThrow: ThrowResult | null = null;
  shareUrl = '';
  qrCodeDataUrl = '';
  qrCodeFailed = false;
  inviteNeedsLanAddress = false;
  invitePanelOpen = false;
  copiedInvite = false;
  joiningGame = false;
  lobbyTeamId = '';
  lobbyParticipantName = '';
  errorMessage = '';
  announcement = '두 팀을 정하고 바로 한 판 시작해요.';
  teamOrderResultVisible = false;
  private readyParticipantKey: string | null = null;
  private pollingTimer: ReturnType<typeof setInterval> | null = null;
  private pollInFlight = false;
  private destroyed = false;
  private throwAnimationTimer: ReturnType<typeof setTimeout> | null = null;
  private throwAnimationFinished = false;
  private pendingThrowGame: GameState | null = null;
  readonly spaceNames: readonly string[] = [
    '참먹이', '도', '개', '걸', '윷', '모', '뒷도', '뒷개', '뒷걸', '뒷윷', '뒷모',
    '찌도', '찌개', '찌걸', '찌윷', '찌모', '날도', '날개', '날걸', '날윷',
    '앞모도', '앞모개', '방', '속윷', '속모', '뒷모도', '뒷모개', '사려', '안찌'
  ];
  private readonly pointBySpace: Record<number, { x: number; y: number }> = {
    0: { x: 270, y: 270 }, 1: { x: 270, y: 230 }, 2: { x: 270, y: 190 }, 3: { x: 270, y: 150 }, 4: { x: 270, y: 110 },
    5: { x: 270, y: 70 }, 6: { x: 230, y: 70 }, 7: { x: 190, y: 70 }, 8: { x: 150, y: 70 }, 9: { x: 110, y: 70 },
    10: { x: 70, y: 70 }, 11: { x: 70, y: 110 }, 12: { x: 70, y: 150 }, 13: { x: 70, y: 190 }, 14: { x: 70, y: 230 },
    15: { x: 70, y: 270 }, 16: { x: 110, y: 270 }, 17: { x: 150, y: 270 }, 18: { x: 190, y: 270 }, 19: { x: 230, y: 270 },
    20: { x: 242, y: 98 }, 21: { x: 212, y: 128 }, 22: { x: 170, y: 170 }, 23: { x: 128, y: 212 }, 24: { x: 98, y: 242 },
    25: { x: 98, y: 98 }, 26: { x: 128, y: 128 }, 27: { x: 212, y: 212 }, 28: { x: 242, y: 242 }
  };

  ngOnInit(): void {
    if (typeof window === 'undefined') return;
    const params = new URLSearchParams(window.location.search);
    this.tournamentId = params.get('tournament')?.trim() ?? '';
    const gameId = params.get('game')?.trim() ?? '';
    const challengeId = params.get('tournamentChallenge')?.trim() ?? '';
    const roundRaw = params.get('tournamentRound')?.trim() ?? '';
    const matchId = params.get('tournamentMatch')?.trim() ?? '';
    const credentialId = params.get('tournamentCredential')?.trim() ?? '';
    const hasRound = params.has('tournamentRound');
    const hasMatch = params.has('tournamentMatch');
    this.tournamentGameContextRequested = params.has('game') && params.has('tournament')
      || params.has('tournamentChallenge') || params.has('tournamentRound')
      || params.has('tournamentMatch') || params.has('tournamentCredential');
    const roundNo = /^\d+$/.test(roundRaw) ? Number(roundRaw) : NaN;
    const challengeContext = !!challengeId && !hasRound && !hasMatch;
    const bracketContext = !challengeId && hasRound && hasMatch && !!matchId && Number.isSafeInteger(roundNo) && roundNo >= 2;
    this.tournamentGameContextValid = this.api.mode === 'server' && !!gameId && !!this.tournamentId
      && !!credentialId && (challengeContext || bracketContext);
    if (this.tournamentGameContextValid) {
      this.tournamentChallengeId = challengeContext ? challengeId : null;
      this.tournamentRoundNo = challengeContext ? 1 : roundNo;
      this.tournamentMatchId = bracketContext ? matchId : null;
      this.tournamentCredentialId = credentialId;
    }
    this.managerMode = params.get('manage') === '1'
      || new URLSearchParams(window.location.hash.slice(1)).has('manager');
    this.tournamentManagerOpen = params.get('tournamentMode') === 'create';
    if (this.tournamentGameContextRequested && !this.tournamentGameContextValid) return;
    if (this.api.mode !== 'server') return;
    if (!gameId) return;
    this.loadPublicGame(gameId);
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.stopPolling();
    this.clearThrowAnimation();
  }

  openOnlineSetup(): void {
    if (typeof window === 'undefined') return;
    const url = new URL(window.location.href);
    url.searchParams.set('api', 'server');
    url.searchParams.delete('game');
    this.navigation.assign(url.toString());
  }

  openTournamentManager(): void { this.tournamentManagerOpen = true; }

  chooseLandingMode(mode: 'HUMAN' | 'COMPUTER'): void {
    this.setGameMode(mode);
  }

  openTournamentMode(): void {
    if (this.api.mode === 'server') {
      this.openTournamentManager();
      return;
    }
    if (typeof window === 'undefined') return;
    const url = new URL(window.location.href);
    url.searchParams.set('api', 'server');
    url.searchParams.set('tournamentMode', 'create');
    url.searchParams.delete('game');
    url.searchParams.delete('tournament');
    this.navigation.assign(url.toString());
  }

  closeTournamentManager(): void {
    this.tournamentManagerOpen = false;
    this.managerMode = false;
    this.tournamentId = '';
    if (typeof window !== 'undefined') {
      const url = new URL(window.location.href);
      if (url.searchParams.has('tournamentMode')) {
        url.searchParams.delete('tournamentMode');
        window.history.replaceState({}, '', url);
      }
    }
  }

  get currentTeam() { return this.game?.teams.find((team) => team.id === this.game?.currentTeamId); }
  get isOnlineLobbySetup(): boolean { return this.api.mode === 'server' && this.gameMode === 'HUMAN'; }
  get lobbyIsFull(): boolean { return this.game?.lobbyFull === true; }
  get currentDeviceJoinedLobby(): boolean {
    const device = this.currentDevice;
    return this.game?.phase === 'LOBBY' && !!device?.teamId && device.participantIndex !== null
      && device.participantIndex !== undefined;
  }
  get isUnjoinedAfterLobby(): boolean {
    return this.api.mode === 'server' && !!this.game && this.game.phase !== 'LOBBY'
      && !this.currentDevice && !this.tournamentGameContextValid;
  }
  get inviteUsesLocalhost(): boolean {
    if (!this.shareUrl) return false;
    try {
      return ['localhost', '127.0.0.1', '::1'].includes(new URL(this.shareUrl).hostname.toLowerCase());
    } catch { return true; }
  }
  get opponentTeam() { return this.game?.teams.find((team) => team.id !== this.game?.currentTeamId); }
  get isComputerTurn(): boolean { return this.currentTeam?.computerControlled === true; }
  get currentDevice() { return this.game?.devices?.find((device) => device.isCurrentDevice === true)
    ?? this.game?.devices?.find((device) => device.deviceId === persistentDeviceId()); }
  get deviceAssignmentLabel(): string {
    if (this.api.mode !== 'server') return '';
    const device = this.currentDevice;
    if (!device?.teamId || device.participantIndex === null) return '이 기기는 아직 참가자에게 배정되지 않았어요.';
    const team = this.game?.teams.find((item) => item.id === device.teamId);
    if (!team) return '배정 확인 중';
    const participant = team.participants[device.participantIndex] ?? `참가자 ${device.participantIndex + 1}`;
    return `${team.name} · ${participant}${this.isMappedActiveDevice ? ' 차례' : ''}`;
  }
  get isMappedActiveDevice(): boolean {
    if (this.api.mode !== 'server') return true;
    const device = this.currentDevice;
    const team = this.currentTeam;
    if (!device || !team || device.teamId !== team.id || device.participantIndex === null) return false;
    if (this.game?.turnStage === 'TEAM_ORDER') return device.participantIndex === 0;
    return device.participantIndex === (team.participantIndex ?? -1);
  }
  get canControlGame(): boolean { return this.api.mode === 'mock' || this.isMappedActiveDevice; }
  get hasComputerTeam(): boolean { return this.game?.teams.some((team) => team.computerControlled) === true; }
  get canThrow(): boolean { return !!this.game && this.canControlGame && !this.isComputerTurn && this.game.phase !== 'FINISHED' && !this.teamOrderResultVisible
    && (this.game.turnStage === 'TEAM_ORDER' || this.game.canThrow !== false) && this.moves.length === 0
    && (!this.needsReadyConfirmation || this.isCurrentParticipantReady); }
  get isExtraThrow(): boolean {
    return !!this.game && this.game.phase === 'PLAYING' && this.game.turnStage !== 'TEAM_ORDER'
      && (!!this.game.extraThrowReason || this.game.turnStage === 'EXTRA_THROW');
  }
  get extraThrowHint(): string {
    switch (this.game?.extraThrowReason) {
      case 'CAPTURE': return '상대 말을 잡아 한 번 더 던져요.';
      case 'YUT_MO': return this.game?.lastThrow === 'MO'
        ? '모가 나와 한 번 더 던져요.'
        : '윷이 나와 한 번 더 던져요.';
      default: return '추가 던지기를 진행해요.';
    }
  }
  get extraThrowAnnouncement(): string {
    switch (this.game?.extraThrowReason) {
      case 'CAPTURE': return '상대 말을 잡았어요! 추가로 한 번 더 던져요.';
      case 'YUT_MO': return this.game?.lastThrow === 'MO'
        ? '모가 나와 한 번 더 던져요.'
        : '윷이 나와 한 번 더 던져요.';
      default: return `${this.resultLabel[this.game?.lastThrow ?? 'DO']}! 추가 던지기를 마친 뒤 결과를 골라요.`;
    }
  }
  get currentParticipantKey(): string {
    return `${this.game?.currentTeamId ?? ''}:${this.game?.currentParticipant ?? ''}:${this.currentTeam?.participantIndex ?? ''}`;
  }
  get needsReadyConfirmation(): boolean {
    return !!this.game && !this.isComputerTurn && this.game.phase !== 'FINISHED'
      && (this.game.turnStage === 'TEAM_ORDER' || this.game.turnStage === 'THROW'
        || (!this.game.turnStage && this.game.canThrow !== false));
  }
  get readyDeviceHint(): string {
    if (!this.currentDevice?.teamId || this.currentDevice.participantIndex === null) {
      return '이 기기는 참가자로 연결되지 않았어요. 대회 화면에서 참가자 계정으로 다시 입장해 주세요.';
    }
    return `현재 차례는 ${this.currentTeam?.name ?? ''} ${this.game?.currentParticipant ?? ''}예요. ${this.deviceAssignmentLabel} 기기에서 준비해 주세요.`;
  }
  get isCurrentParticipantReady(): boolean { return this.readyParticipantKey === this.currentParticipantKey; }
  get activeCandidates(): MoveCandidate[] { return this.moves; }
  get departurePieceIds(): string[] { return this.chosenMove?.pieceIds ?? (this.chosenMove ? [this.chosenMove.pieceId] : []); }
  get canConfirmMove(): boolean { return this.canControlGame && !this.isComputerTurn && !!this.chosenMove && !!this.selectedDeparturePieceId && !this.loading; }
  get canSelectResult(): boolean { return this.canControlGame && !this.isComputerTurn && !!this.game && this.game.phase === 'PLAYING'
    && (this.game.turnStage ? this.game.turnStage === 'SELECT_RESULT' : this.game.canThrow !== true)
    && this.game.pendingResults.length > 0 && this.moves.length === 0; }
  get visibleResults(): ThrowResult[] {
    return this.game?.pendingResults ?? [];
  }
  get winner() { return this.game?.teams.find((team) => team.id === this.game?.winnerTeamId); }
  get teamOrderParticipants(): string {
    return (this.game?.teamOrderThrows ?? []).map((attempt) => attempt.teamName).join(' · ');
  }
  get lastTeamOrderThrow() {
    const throws = this.game?.teamOrderThrows ?? [];
    return throws[throws.length - 1] ?? null;
  }

  addParticipant(teamIndex: number): void {
    if (this.isComputerTeamSetup(teamIndex)) return;
    if (this.participants[teamIndex] && this.participants[teamIndex].length < 8) this.participants[teamIndex].push('');
  }

  lobbyTeamHasSeat(teamId: string): boolean {
    const team = this.game?.teams.find((item) => item.id === teamId);
    if (!team || team.computerControlled || this.lobbyIsFull) return false;
    const capacity = team.participantCapacity ?? team.participants.length;
    return team.participants.slice(0, capacity).some((name) => !name.trim());
  }

  lobbyOccupiedSeatCount(teamId: string): number {
    const team = this.game?.teams.find((item) => item.id === teamId);
    if (!team) return 0;
    const capacity = team.participantCapacity ?? team.participants.length;
    return team.participants.slice(0, capacity).filter((name) => !!name.trim()).length;
  }

  selectFirstAvailableLobbyTeam(): void {
    if (this.game?.phase !== 'LOBBY') return;
    const available = this.game.teams.find((team) => this.lobbyTeamHasSeat(team.id));
    if (available && !this.lobbyTeamHasSeat(this.lobbyTeamId)) this.lobbyTeamId = available.id;
    if (!this.lobbyTeamHasSeat(this.lobbyTeamId)) this.lobbyTeamId = available?.id ?? '';
  }

  joinLobby(): void {
    const game = this.game;
    const teamId = this.lobbyTeamId;
    const name = this.lobbyParticipantName.trim();
    if (this.api.mode !== 'server' || !game || game.phase !== 'LOBBY' || this.loading || this.currentDeviceJoinedLobby) return;
    if (!teamId || !this.lobbyTeamHasSeat(teamId)) {
      this.errorMessage = this.lobbyIsFull ? '모든 자리가 찼어요.' : '참가할 수 있는 팀을 선택해 주세요.';
      return;
    }
    if (!name || name.length > 12) {
      this.errorMessage = '이름을 1~12자로 입력해 주세요.';
      return;
    }
    this.loading = true;
    this.errorMessage = '';
    this.api.join(game.id, teamId, name).subscribe({
      next: (updated) => {
        this.game = updated;
        this.loading = false;
        this.announcement = updated.phase === 'LOBBY' ? '입장했어요. 다른 참가자를 기다리고 있어요.' : '모든 참가자가 모였어요. 경기를 시작합니다.';
        if (updated.phase !== 'LOBBY') this.restorePendingMove(updated);
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => this.fail(error)
    });
  }

  isComputerTeamSetup(teamIndex: number): boolean { return this.gameMode === 'COMPUTER' && teamIndex === 1; }

  setGameMode(mode: 'HUMAN' | 'COMPUTER'): void {
    if (this.gameMode === mode) return;
    if (mode === 'COMPUTER') {
      this.humanTeamSetupBackup = {
        names: this.teamNames.slice(1),
        participants: this.participants.slice(1).map((team) => [...team])
      };
    }
    this.gameMode = mode;
    if (mode === 'COMPUTER') {
      this.teamNames.splice(2);
      this.participants.splice(2);
      this.teamNames[1] = '컴퓨터';
    } else if (this.humanTeamSetupBackup) {
      this.teamNames.splice(1, this.teamNames.length - 1, ...this.humanTeamSetupBackup.names);
      this.participants.splice(1, this.participants.length - 1,
        ...this.humanTeamSetupBackup.participants.map((team) => [...team]));
      this.humanTeamSetupBackup = null;
    }
    this.errorMessage = '';
  }

  removeParticipant(teamIndex: number, participantIndex: number): void {
    if (this.participants[teamIndex]?.length > 1) this.participants[teamIndex].splice(participantIndex, 1);
  }

  addTeam(): void {
    if (this.gameMode === 'COMPUTER' || this.teamNames.length >= 4) return;
    this.teamNames.push(`팀 ${this.teamNames.length + 1}`);
    this.participants.push(['']);
    this.errorMessage = '';
  }

  removeTeam(teamIndex: number): void {
    if (this.gameMode === 'COMPUTER' || this.teamNames.length <= 2 || teamIndex < 0 || teamIndex >= this.teamNames.length) return;
    this.teamNames.splice(teamIndex, 1);
    this.participants.splice(teamIndex, 1);
    this.errorMessage = '';
  }

  startGame(): void {
    const setup: GameSetup = {
      teams: this.teamNames.map((name, index) => ({
        name: name.trim(),
        participants: this.isComputerTeamSetup(index) || this.isOnlineLobbySetup
          ? [] : (this.participants[index] ?? []).map((participant) => participant.trim()),
        computerControlled: this.isComputerTeamSetup(index)
      })),
      ...(this.isOnlineLobbySetup ? { playersPerTeam: this.playersPerTeam } : {}),
      piecesPerTeam: this.piecesPerTeam,
      backDoEnabled: this.backDoEnabled,
      noPiecesPolicy: this.noPiecesPolicy,
      startBackDoPolicy: this.startBackDoPolicy,
      determineTeamOrder: this.determineTeamOrder
    };
    if (setup.teams.length < 2 || setup.teams.length > 4) {
      this.errorMessage = '팀은 2~4개로 구성해 주세요.';
      return;
    }
    const invalidTeamIndex = setup.teams.findIndex((team) => team.name.length > 12 || !team.name
      || (!team.computerControlled && !this.isOnlineLobbySetup && (team.participants.length < 1 || team.participants.length > 8
      || team.participants.some((participant) => !participant || participant.length > 12))));
    if (invalidTeamIndex !== -1) {
      const teamName = setup.teams[invalidTeamIndex].name || `${invalidTeamIndex + 1}번째 팀`;
      const team = setup.teams[invalidTeamIndex];
      this.errorMessage = team.name.length > 12 || team.participants.some((participant) => participant.length > 12)
        ? '팀과 참가자 이름은 12자 이내로 입력해 주세요.'
        : !this.isOnlineLobbySetup && (team.participants.length < 1 || team.participants.length > 8)
          ? `${teamName}의 참가자는 1~8명으로 구성해 주세요.`
          : !this.isOnlineLobbySetup ? `${teamName}의 팀 이름과 참가자 이름을 모두 입력해 주세요.` : '팀 이름을 입력해 주세요.';
      return;
    }
    this.run(this.api.createGame(setup), (game) => {
      this.game = game;
      this.revealedThrow = null;
      this.readyParticipantKey = null;
      this.teamOrderResultVisible = false;
      this.moves = [];
      this.selectedResult = null;
      this.mobileBoardVisible = false;
      const activeTeam = game.teams.find((team) => team.id === game.currentTeamId);
      this.announcement = `${activeTeam?.name ?? ''} ${game.currentParticipant} 차례예요.`;
      if (this.api.mode === 'server') {
        this.setInviteUrl(game.id);
        this.startPolling();
        if (game.phase === 'LOBBY') {
          this.lobbyParticipantName = '';
          this.lobbyTeamId = game.teams[0]?.id ?? '';
          this.selectFirstAvailableLobbyTeam();
        } else {
          this.invitePanelOpen = false;
          this.restorePendingMove(game);
        }
      }
      if (game.teams.some((team) => team.computerControlled)) this.startPolling();
    });
  }

  throwSticks(): void {
    if (!this.game || !this.canThrow || this.loading || this.isThrowing) return;
    const wasOrdering = this.game.turnStage === 'TEAM_ORDER';
    const previousParticipantKey = this.currentParticipantKey;
    this.loading = true;
    this.errorMessage = '';
    this.isThrowing = true;
    this.revealedThrow = null;
    this.throwAnimationFinished = false;
    this.pendingThrowGame = null;
    const animationDuration = typeof window !== 'undefined'
      && typeof window.matchMedia === 'function'
      && window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 760;
    this.throwAnimationTimer = setTimeout(() => {
      this.throwAnimationFinished = true;
      this.finishThrowWhenReady(wasOrdering, previousParticipantKey);
    }, animationDuration);
    this.api.throw(this.game.id).subscribe({
      next: (game) => {
        this.pendingThrowGame = game;
        this.finishThrowWhenReady(wasOrdering, previousParticipantKey);
      },
      error: (error: unknown) => {
        this.clearThrowAnimation();
        this.loading = false;
        this.isThrowing = false;
        this.fail(error);
      }
    });
  }

  continueAfterTeamOrder(): void {
    if (this.game?.phase === 'PLAYING' && this.game.turnStage !== 'TEAM_ORDER') {
      this.game = {
        ...this.game,
        lastThrow: undefined,
        lastThrowFaces: undefined,
        extraThrowReason: null
      };
    }
    this.teamOrderResultVisible = false;
    this.readyParticipantKey = null;
    this.revealedThrow = null;
    this.moves = [];
    this.selectedResult = null;
    this.announcement = `${this.currentTeam?.name ?? ''} ${this.game?.currentParticipant ?? ''} 차례예요.`;
  }

  confirmReady(): void {
    if (!this.game || this.isComputerTurn || !this.needsReadyConfirmation) return;
    if (!this.canControlGame) {
      this.errorMessage = this.readyDeviceHint;
      this.changeDetector.markForCheck();
      return;
    }
    this.errorMessage = '';
    this.readyParticipantKey = this.currentParticipantKey;
    this.announcement = `${this.currentTeam?.name ?? ''} ${this.game.currentParticipant} 준비 완료 · 윷을 던져 주세요.`;
    this.changeDetector.markForCheck();
  }

  assignDevice(deviceId: string | null, teamId: string | null, participantIndex: number | null): void {
    if (!deviceId || this.api.mode !== 'server' || !this.game || !this.currentDevice?.isHost || this.loading) return;
    this.loading = true;
    this.errorMessage = '';
    this.api.assignDevice(this.game.id, deviceId, teamId, participantIndex).subscribe({
      next: (game) => { this.game = game; this.loading = false; this.changeDetector.markForCheck(); },
      error: (error: unknown) => this.fail(error)
    });
  }

  assignDeviceTeam(deviceId: string | null, value: string): void {
    if (!deviceId) return;
    if (!value) { this.assignDevice(deviceId, null, null); return; }
    const team = this.game?.teams.find((item) => item.id === value);
    const firstAvailable = this.availableParticipantIndexes(value, deviceId)[0];
    if (team && firstAvailable !== undefined) this.assignDevice(deviceId, team.id, firstAvailable);
  }

  assignDeviceParticipant(deviceId: string | null, value: string): void {
    if (!deviceId) return;
    const device = this.game?.devices?.find((item) => item.deviceId === deviceId);
    const participantIndex = Number(value);
    if (device?.teamId && value !== '' && this.availableParticipantIndexes(device.teamId, deviceId).includes(participantIndex)) {
      this.assignDevice(deviceId, device.teamId, participantIndex);
    }
  }

  participantsForDevice(teamId: string): string[] {
    return this.game?.teams.find((team) => team.id === teamId)?.participants ?? [];
  }

  participantName(teamId: string, participantIndex: number): string {
    return this.participantsForDevice(teamId)[participantIndex] ?? `참가자 ${participantIndex + 1}`;
  }

  availableParticipantIndexes(teamId: string, deviceId: string | null): number[] {
    const team = this.game?.teams.find((item) => item.id === teamId);
    if (!team || team.computerControlled) return [];
    const occupied = new Set((this.game?.devices ?? [])
      .filter((device) => device.deviceId !== deviceId && device.teamId === teamId)
      .map((device) => device.participantIndex));
    return team.participants.map((_, index) => index).filter((index) => !occupied.has(index));
  }

  teamsAvailableForDevice(deviceId: string | null) {
    return (this.game?.teams ?? []).filter((team) => this.availableParticipantIndexes(team.id, deviceId).length > 0);
  }

  chooseResult(result: ThrowResult): void {
    if (!this.game || !this.canSelectResult) return;
    this.loading = true;
    this.errorMessage = '';
    this.teamOrderResultVisible = false;
    this.api.selectResult(this.game.id, result).pipe(
      switchMap((updated) => {
        this.game = updated;
        return this.api.getMoves(this.game!.id, result);
      })
    ).subscribe({
      next: (moves) => {
        const uniqueActions = this.uniqueEffectiveActions(moves);
        this.moves = moves;
        this.cancelMoveSelection();
        this.selectedResult = result;
        this.mobileBoardVisible = true;
        this.loading = false;
        if (uniqueActions.length === 1) {
          const move = uniqueActions[0];
          if (move) {
            this.announcement = `${this.resultLabel[result]} · 가능한 이동이 하나라 자동으로 확정해요.`;
            this.chooseMove(move);
          }
        } else {
          this.announcement = moves.length ? `${this.resultLabel[result]} · 말판에서 강조된 도착 위치를 누르세요.` : '이 결과로 움직일 수 있는 말이 없어요.';
        }
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => this.fail(error)
    });
  }

  chooseMove(move: MoveCandidate): void {
    if (!this.game || this.loading || this.isComputerTurn || !this.canControlGame) return;
    this.chosenMove = move;
    // pieceId identifies the representative of an already stacked group; the server
    // moves that group together, so selecting one of its members is unnecessary.
    this.selectedDeparturePieceId = move.pieceId;
    this.selectedDestination = this.boardDestination(move.destination);
    this.confirmMove();
  }

  selectDeparturePiece(pieceId: string): void {
    if (this.canControlGame && this.departurePieceIds.includes(pieceId)) this.selectedDeparturePieceId = pieceId;
  }

  cancelMoveSelection(): void {
    this.chosenMove = null;
    this.selectedDeparturePieceId = null;
    this.selectedDestination = null;
  }

  confirmMove(): void {
    if (!this.game || !this.canConfirmMove || !this.chosenMove || !this.selectedDeparturePieceId) return;
    const move = this.chosenMove;
    const movingTeamId = this.game.currentTeamId;
    const previousParticipantKey = this.currentParticipantKey;
    this.run(this.api.move(this.game.id, { pieceId: this.selectedDeparturePieceId!, destination: move.destination }), (game) => {
      if (!game.extraThrowReason && (move.captureCount ?? 0) > 0
        && move.result !== 'YUT' && move.result !== 'MO'
        && game.phase === 'PLAYING' && game.currentTeamId === movingTeamId) {
        game.extraThrowReason = 'CAPTURE';
      }
      this.game = game;
      if (previousParticipantKey !== this.currentParticipantKey) this.readyParticipantKey = null;
      this.moves = [];
      this.cancelMoveSelection();
      this.selectedResult = null;
      this.revealedThrow = null;
      this.mobileBoardVisible = false;
      this.announcement = game.phase === 'FINISHED'
        ? `${this.winner?.name ?? '승리 팀'} 승리!` : game.extraThrowReason
          ? this.extraThrowAnnouncement
          : `${game.currentTeamId === movingTeamId ? '한 번 더' : '다음 팀'} · ${game.currentParticipant} 차례예요.`;
    });
  }

  resetToSetup(): void {
    if (this.tournamentGameContextValid) {
      this.returnToTournament();
      return;
    }
    this.stopPolling();
    this.shareUrl = '';
    this.qrCodeDataUrl = '';
    this.qrCodeFailed = false;
    this.inviteNeedsLanAddress = false;
    this.invitePanelOpen = false;
    if (this.api.mode === 'server' && typeof window !== 'undefined') {
      const url = new URL(window.location.href);
      url.searchParams.delete('game');
      window.history.replaceState({}, '', url);
    }
    this.game = null;
    this.moves = [];
    this.cancelMoveSelection();
    this.selectedResult = null;
    this.revealedThrow = null;
    this.mobileBoardVisible = false;
    this.errorMessage = '';
    this.teamOrderResultVisible = false;
    this.readyParticipantKey = null;
  }

  returnToTournament(): void {
    if (typeof window === 'undefined' || !this.tournamentId) return;
    const url = new URL(window.location.href);
    url.searchParams.delete('game');
    url.searchParams.delete('tournamentChallenge');
    url.searchParams.delete('tournamentRound');
    url.searchParams.delete('tournamentMatch');
    url.searchParams.delete('tournamentCredential');
    url.searchParams.delete('manage');
    url.hash = '';
    this.navigation.assign(url.toString());
  }

  retryTournamentResultConsumption(): void {
    this.tournamentResultError = '';
    if (this.game) this.consumeTournamentResultIfFinished(this.game, true);
  }

  retryTournamentGameLoad(): void {
    if (!this.tournamentGameContextValid) return;
    const gameId = new URLSearchParams(window.location.search).get('game')?.trim();
    if (gameId) this.loadPublicGame(gameId);
  }

  point(space: number): { x: number; y: number } {
    return this.pointBySpace[space];
  }
  piecesAt(space: number) {
    return this.game?.teams.flatMap((team) => team.pieces
      .filter((piece) => !piece.finished && piece.position === space)
      .map((piece) => {
        const stackSize = team.pieces.filter((member) => !member.finished && member.position === space).length;
        return { ...piece, color: team.color, teamName: team.name, stackSize,
          accessibleLabel: `${team.name} ${stackSize > 1 ? `${stackSize}개 업힌 말 묶음, ` : ''}${piece.label}` };
      })) ?? [];
  }
  waitingPieces(teamId: string) {
    const team = this.game?.teams.find((item) => item.id === teamId);
    return team?.pieces.filter((piece) => piece.position === null && !piece.finished) ?? [];
  }
  finishedPieces(teamId: string) {
    const team = this.game?.teams.find((item) => item.id === teamId);
    return team?.pieces.filter((piece) => piece.finished) ?? [];
  }
  boardPieces(teamId: string) {
    const team = this.game?.teams.find((item) => item.id === teamId);
    return team?.pieces.filter((piece) => piece.position !== null && !piece.finished) ?? [];
  }
  pieceNames(pieces: { label: string }[]): string { return pieces.map((piece) => piece.label).join(' · '); }
  candidateEffectLabel(move: MoveCandidate): string {
    const effects: string[] = [];
    const stackCount = move.pieceCount ?? move.pieceIds?.length ?? move.stackCount ?? 0;
    if (stackCount > 1) effects.push(`${stackCount}개 말이 함께 이동`);
    if ((move.captureCount ?? 0) > 0) effects.push(`상대 말 ${move.captureCount}개 잡기 예상`);
    if (move.destination === null || move.finishes) effects.push('완주 예정');
    return effects.join(' · ') || '특수 효과 없음';
  }
  isCandidateDestination(space: number): boolean {
    return this.activeCandidates.some((candidate) => this.boardDestination(candidate.destination) === space);
  }
  candidateFinishesAt(space: number): boolean {
    return this.destinationCandidates(space).some((candidate) => candidate.destination === null || candidate.finishes === true);
  }
  candidateCountAt(space: number): number {
    return this.destinationCandidates(space).length;
  }
  candidateDestinationCount(): number {
    return new Set(this.activeCandidates.map((candidate) => this.boardDestination(candidate.destination))).size;
  }
  isWaitingCandidate(move: MoveCandidate): boolean {
    if (move.from !== undefined) return move.from < 0;
    const piece = this.game?.teams.flatMap((team) => team.pieces).find((item) => item.id === move.pieceId);
    return piece?.position === null || piece?.position === undefined || piece.position < 0;
  }
  candidateOriginLabel(move: MoveCandidate): string {
    if (this.isWaitingCandidate(move)) return '출발 대기';
    const position = move.from ?? this.game?.teams.flatMap((team) => team.pieces).find((piece) => piece.id === move.pieceId)?.position;
    return position === null || position === undefined ? '출발 대기' : this.spaceName(position);
  }
  destinationCandidates(space: number): MoveCandidate[] {
    const candidates = this.activeCandidates.filter((candidate) => this.boardDestination(candidate.destination) === space);
    return this.uniqueEffectiveActions(candidates);
  }
  private uniqueEffectiveActions(moves: readonly MoveCandidate[]): MoveCandidate[] {
    const actions = new Map<string, MoveCandidate>();
    for (const move of moves) {
      const piece = this.game?.teams.flatMap((team) => team.pieces).find((item) => item.id === move.pieceId);
      const origin = move.from ?? piece?.position;
      const originKey = origin === null || origin === undefined || origin < 0 ? 'waiting' : `space:${origin}`;
      const destinationKey = move.destination === null || move.finishes ? 'finish' : `space:${move.destination}`;
      const actionKey = `${originKey}->${destinationKey}`;
      if (!actions.has(actionKey)) actions.set(actionKey, move);
    }
    return [...actions.values()];
  }
  boardDestination(destination: number | null): number { return destination ?? 0; }
  onDestinationClick(space: number): void {
    if (this.loading || !this.canControlGame) return;
    const candidates = this.destinationCandidates(space);
    if (candidates.length === 1) {
      this.chooseMove(candidates[0]);
      return;
    }
    if (candidates.length > 1) {
      this.selectedDestination = space;
      this.chosenMove = null;
      this.selectedDeparturePieceId = null;
      this.announcement = `${this.spaceName(space)} 도착 후보가 여러 개예요. 출발 말을 선택해 주세요.`;
    }
  }
  onDestinationKeydown(event: KeyboardEvent, space: number): void {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    event.preventDefault();
    this.onDestinationClick(space);
  }
  chooseDestinationCandidate(move: MoveCandidate): void { this.chooseMove(move); }
  moveLabel(move: MoveCandidate): string {
    const piece = this.game?.teams.flatMap((team) => team.pieces).find((item) => item.id === move.pieceId);
    return `${piece?.label ?? '말'} · ${move.destination === null ? '완주' : this.spaceLabel(move.destination)}`;
  }
  spaceLabel(space: number): string { return String(space).padStart(2, '0'); }
  spaceName(space: number): string { return this.spaceNames[space] ?? ''; }
  spaceAccessibleLabel(space: number): string {
    return `${this.spaceLabel(space)}번 ${this.spaceName(space)}${space === 0 ? ', 출발 및 완주 지점' : ''}`;
  }
  progress(teamId: string): number {
    const team = this.game?.teams.find((item) => item.id === teamId);
    return team ? Math.round(team.finishedCount / team.pieces.length * 100) : 0;
  }
  trackByIndex(index: number): number { return index; }
  setPieceCount(count: number): void { if (count >= 2 && count <= 4) this.piecesPerTeam = count as 2 | 3 | 4; }
  pieceLabel(pieceId: string): string {
    return this.game?.teams.flatMap((team) => team.pieces).find((piece) => piece.id === pieceId)?.label ?? '말';
  }
  resultOccurrence(result: ThrowResult, index: number): number {
    return this.visibleResults.slice(0, index + 1).filter((item) => item === result).length;
  }
  stickFlipped(index: number, throwFaces?: string): boolean {
    const faces = throwFaces ?? (this.revealedThrow ? this.game?.lastThrowFaces : undefined);
    if (faces && /^[BF]{4}/.test(faces)) return faces[index] === 'B';
    return (index + 1 + (this.game?.turnNumber ?? 0)) % 2 === 0;
  }
  pendingResultCount(): number { return this.game?.pendingResults.length ?? 0; }
  remainingResultCount(): number { return Math.max(0, this.pendingResultCount() - (this.chosenMove ? 1 : 0)); }

  async copyInviteLink(): Promise<void> {
    if (!this.shareUrl) return;
    try {
      await navigator.clipboard.writeText(this.shareUrl);
      this.copiedInvite = true;
      this.changeDetector.markForCheck();
      setTimeout(() => { this.copiedInvite = false; this.changeDetector.markForCheck(); }, 1800);
    } catch {
      this.errorMessage = '링크를 복사하지 못했어요. 주소를 직접 선택해 복사해 주세요.';
      this.changeDetector.markForCheck();
    }
  }

  onInvitePanelToggle(event: Event): void {
    this.invitePanelOpen = (event.currentTarget as HTMLDetailsElement).open;
  }

  private setInviteUrl(id: string): void {
    if (typeof window === 'undefined') return;
    const currentUrl = new URL(window.location.href);
    currentUrl.searchParams.set('api', 'server');
    currentUrl.searchParams.set('game', id);
    window.history.replaceState({}, '', currentUrl);

    const runtimeBaseUrl = (window as Window & { YUTMARU_PUBLIC_BASE_URL?: string }).YUTMARU_PUBLIC_BASE_URL?.trim();
    const localHost = ['localhost', '127.0.0.1', '::1'].includes(window.location.hostname.toLowerCase());
    this.inviteNeedsLanAddress = !runtimeBaseUrl && localHost;
    this.qrCodeDataUrl = '';
    this.qrCodeFailed = false;
    if (this.inviteNeedsLanAddress) {
      this.shareUrl = '';
      return;
    }

    let inviteUrl: URL;
    try {
      inviteUrl = new URL(runtimeBaseUrl || window.location.origin);
      if (!['http:', 'https:'].includes(inviteUrl.protocol)) throw new Error('Unsupported protocol');
    } catch {
      this.shareUrl = '';
      this.inviteNeedsLanAddress = true;
      return;
    }
    inviteUrl.searchParams.set('api', 'server');
    inviteUrl.searchParams.set('game', id);
    this.shareUrl = inviteUrl.toString();
    void QRCode.toDataURL(this.shareUrl, { width: 192, margin: 2, errorCorrectionLevel: 'M' })
      .then((dataUrl) => {
        if (this.shareUrl === inviteUrl.toString()) {
          this.qrCodeDataUrl = dataUrl;
          this.changeDetector.markForCheck();
        }
      })
      .catch(() => {
        if (this.shareUrl !== inviteUrl.toString()) return;
        this.qrCodeFailed = true;
        this.changeDetector.markForCheck();
      });
  }

  private startPolling(): void {
    this.stopPolling();
    if (!this.game || this.game.phase === 'FINISHED'
      || (this.api.mode !== 'server' && !this.hasComputerTeam)) return;
    this.ngZone.runOutsideAngular(() => {
      this.pollingTimer = setInterval(() => this.pollGameState(), this.api.mode === 'server' ? 1500 : 1100);
    });
  }

  private loadPublicGame(gameId: string): void {
    this.joiningGame = true;
    this.loading = true;
    this.errorMessage = '';
    this.announcement = '초대받은 경기를 불러오고 있어요.';
    this.api.getGame(gameId).subscribe({
      next: (game) => {
        if (this.tournamentGameContextValid && game.id !== gameId) {
          this.joiningGame = false;
          this.loading = false;
          this.errorMessage = '대회 경기 링크와 서버 경기 정보가 일치하지 않아요. 대회 화면에서 다시 입장해 주세요.';
          this.changeDetector.markForCheck();
          return;
        }
        this.game = game;
        this.joiningGame = false;
        this.loading = false;
        this.setInviteUrl(game.id);
        this.startPolling();
        this.announcement = `${this.currentTeam?.name ?? ''} ${game.currentParticipant} 차례예요. 경기 상태를 함께 확인하고 있어요.`;
        if (game.phase === 'LOBBY') this.selectFirstAvailableLobbyTeam();
        this.restorePendingMove(game);
        this.consumeTournamentResultIfFinished(game);
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => {
        this.joiningGame = false;
        if (this.tournamentGameContextValid) {
          this.loading = false;
          this.errorMessage = '대회 경기를 불러오지 못했어요. 연결을 확인하고 다시 시도해 주세요.';
        } else this.fail(error);
        this.changeDetector.markForCheck();
      }
    });
  }

  private stopPolling(): void {
    if (this.pollingTimer !== null) clearInterval(this.pollingTimer);
    this.pollingTimer = null;
    this.pollInFlight = false;
  }

  private pollGameState(): void {
    const current = this.game;
    if (this.destroyed || (this.api.mode !== 'server' && !this.hasComputerTeam) || !current || current.phase === 'FINISHED'
      || this.loading || this.pollInFlight) return;
    this.pollInFlight = true;
    const currentVersion = current.version ?? -1;
    this.api.getGame(current.id).subscribe({
      next: (latest) => {
        this.pollInFlight = false;
        const latestVersion = latest.version ?? -1;
        if (this.loading) return;
        if (this.destroyed || this.game?.id !== latest.id) return;
        const mockComputerStep = this.api.mode === 'mock' && current.teams.some((team) => team.computerControlled)
          && current.teams.find((team) => team.id === current.currentTeamId)?.computerControlled === true;
        if (!mockComputerStep && latestVersion <= (this.game.version ?? currentVersion)) {
          if (latestVersion === (this.game.version ?? currentVersion) && current.turnStage === 'MOVE'
            && current.selectedResult && this.moves.length === 0 && this.selectedResult === null) {
            this.restorePendingMove(current);
          }
          return;
        }
        const preserveCaptureBonus = current.phase === 'PLAYING' && current.turnStage !== 'TEAM_ORDER'
          && current.extraThrowReason === 'CAPTURE'
          && latest.extraThrowReason == null
          && latest.phase === 'PLAYING'
          && latest.currentTeamId === current.currentTeamId
          && latest.canThrow === true
          && (!latest.turnStage || latest.turnStage === 'THROW' || latest.turnStage === 'EXTRA_THROW');
        this.game = preserveCaptureBonus ? { ...latest, extraThrowReason: 'CAPTURE' } : latest;
        this.revealedThrow = this.game.lastThrow ?? null;
        this.readyParticipantKey = null;
        this.teamOrderResultVisible = false;
        if (!this.isComputerTurn && this.restorePendingMove(this.game)) return;
        this.moves = [];
        this.selectedResult = null;
        this.cancelMoveSelection();
        this.announcement = this.game.phase === 'FINISHED'
          ? `${this.winner?.name ?? '경기'} 경기 종료` : this.game.turnStage === 'TEAM_ORDER'
            ? `${this.currentTeam?.name ?? ''} 순서 정하기 던지기예요.` : this.game.extraThrowReason === 'CAPTURE'
            ? '상대 말을 잡았어요! 추가로 한 번 더 던져요.' : this.game.extraThrowReason === 'YUT_MO'
            ? this.game.lastThrow === 'MO' ? '모가 나와 한 번 더 던져요.' : '윷이 나와 한 번 더 던져요.'
              : `${this.currentTeam?.name ?? ''} ${latest.currentParticipant} 차례 · 최신 경기 상태를 받았어요.`;
        if (this.game.phase === 'FINISHED') this.stopPolling();
        this.consumeTournamentResultIfFinished(this.game);
        this.changeDetector.markForCheck();
      },
      error: () => { this.pollInFlight = false; }
    });
  }

  private run<T>(request: import('rxjs').Observable<T>, onSuccess: (value: T) => void): void {
    this.loading = true;
    this.errorMessage = '';
    request.subscribe({ next: (value) => { onSuccess(value); this.loading = false; this.consumeTournamentResultIfFinished(this.game); this.changeDetector.markForCheck(); }, error: (error: unknown) => this.fail(error) });
  }

  private consumeTournamentResultIfFinished(game: GameState | null, retry = false): void {
    const tournamentId = this.tournamentId;
    const challengeId = this.tournamentChallengeId;
    const matchId = this.tournamentMatchId;
    const roundNo = this.tournamentRoundNo;
    const credentialId = this.tournamentCredentialId;
    if (!this.tournamentGameContextValid || !game || game.phase !== 'FINISHED'
      || !tournamentId || (!challengeId && !matchId) || !credentialId || this.tournamentResult) return;
    const tournamentApi = this.injector.get(TournamentApiService, null, { optional: true });
    if (!tournamentApi) {
      this.tournamentResultError = '대회 결과 연결을 사용할 수 없어요. 화면을 새로고침해 주세요.';
      return;
    }
    const requestKey = `${tournamentId}:${challengeId ?? `${roundNo}:${matchId}`}:${game.id}`;
    if (this.tournamentResultRequestKey === requestKey || (this.tournamentResultError && !retry)) return;
    this.tournamentResultError = '';
    this.tournamentResultRequestKey = requestKey;
    this.tournamentResultLoading = true;
    let request: Observable<TournamentChallengeResultDto | TournamentBracketMatchResultDto>;
    try {
      request = (challengeId
        ? tournamentApi.consumeRoundOneChallengeResult(tournamentId, credentialId, challengeId)
        : tournamentApi.consumeBracketMatchResult(tournamentId, roundNo!, matchId!, credentialId)) as Observable<TournamentChallengeResultDto | TournamentBracketMatchResultDto>;
    } catch {
      this.tournamentResultRequestKey = null;
      this.tournamentResultLoading = false;
      this.tournamentResultError = '참가 인증 정보를 찾지 못했어요. 대회에 다시 입장해 주세요.';
      this.changeDetector.markForCheck();
      return;
    }
    request.subscribe({
      next: (result) => {
        if (this.destroyed) return;
        if (this.tournamentResultRequestKey !== requestKey || this.game?.id !== game.id) return;
        const identityMatches = 'challengeId' in result
          ? result.challengeId === challengeId && result.roundNo === 1
          : result.matchId === matchId && result.roundNo === roundNo;
        if (!identityMatches || result.publicGameId !== game.id || result.tournamentId !== tournamentId) {
          this.tournamentResultError = '서버가 돌려준 대회 결과가 현재 경기와 일치하지 않아요. 다시 확인해 주세요.';
        } else {
          this.tournamentResult = result;
        }
        this.tournamentResultLoading = false;
        this.tournamentResultRequestKey = null;
        this.changeDetector.markForCheck();
      },
      error: () => {
        if (this.destroyed) return;
        if (this.tournamentResultRequestKey !== requestKey) return;
        this.tournamentResultLoading = false;
        this.tournamentResultRequestKey = null;
        this.tournamentResultError = '경기 결과를 대회에 반영하지 못했어요. 연결을 확인하고 다시 시도해 주세요.';
        this.changeDetector.markForCheck();
      }
    });
  }

  private finishThrowWhenReady(wasOrdering: boolean, previousParticipantKey: string): void {
    const game = this.pendingThrowGame;
    if (!game || !this.throwAnimationFinished) return;
    this.clearThrowAnimation();
    this.isThrowing = false;
    this.game = game;
    this.revealedThrow = game.lastThrow ?? null;
    if (previousParticipantKey !== this.currentParticipantKey) this.readyParticipantKey = null;
    this.moves = [];
    this.selectedResult = null;
    this.mobileBoardVisible = false;
    this.teamOrderResultVisible = wasOrdering && game.turnStage !== 'TEAM_ORDER';
    this.announcement = game.turnStage === 'TEAM_ORDER'
      ? `${game.teams.find((team) => team.id === game.currentTeamId)?.name ?? ''} 순서 정하기 던지기예요.`
      : this.teamOrderResultVisible ? '팀 순서가 정해졌어요. 순위를 확인하고 본경기를 시작해요.'
      : this.isExtraThrow ? this.extraThrowAnnouncement
      : `${this.resultLabel[game.lastThrow ?? 'DO']}! 결과를 고르거나 다시 던져요.`;
    this.loading = false;
    this.changeDetector.markForCheck();
  }

  private clearThrowAnimation(): void {
    if (this.throwAnimationTimer !== null) clearTimeout(this.throwAnimationTimer);
    this.throwAnimationTimer = null;
    this.throwAnimationFinished = false;
    this.pendingThrowGame = null;
  }

  private restorePendingMove(game: GameState): boolean {
    const result = game.turnStage === 'MOVE' ? game.selectedResult : null;
    if (this.api.mode !== 'server' || !result) return false;
    this.loading = true;
    this.moves = [];
    this.selectedResult = result;
    this.mobileBoardVisible = true;
    this.cancelMoveSelection();
    this.api.getMoves(game.id, result).subscribe({
      next: (moves) => {
        if (this.destroyed || this.game?.id !== game.id || this.game.version !== game.version) return;
        this.moves = moves;
        this.selectedResult = result;
        this.loading = false;
        this.announcement = `${this.resultLabel[result]} · 다른 기기에서 고른 결과예요. 말판에서 도착 위치를 누르세요.`;
        this.changeDetector.markForCheck();
      },
      error: (error: unknown) => this.fail(error)
    });
    return true;
  }

  private fail(error: unknown): void {
    this.loading = false;
    if (this.api.mode === 'server' && error instanceof HttpErrorResponse
      && (error.status === 409 || error.status === 400 || error.status === 0) && this.game) {
      const gameId = this.game.id;
      this.loading = true;
      this.api.getGame(gameId).subscribe({
        next: (latest) => {
          if (this.destroyed || this.game?.id !== latest.id) return;
          this.game = latest;
          this.revealedThrow = latest.lastThrow ?? null;
          this.moves = [];
          this.cancelMoveSelection();
          this.selectedResult = null;
          this.readyParticipantKey = null;
          this.loading = false;
          this.restorePendingMove(latest);
          this.errorMessage = latest.phase === 'LOBBY'
            ? error.status === 409 ? '방금 자리가 찼거나 다른 참가자가 먼저 입장했어요. 팀별 자리를 확인해 주세요.'
              : '입장 정보를 확인해 주세요.'
            : error.status === 409
            ? '다른 기기에서 먼저 진행해 최신 상태를 불러왔어요. 현재 차례를 확인해 주세요.'
            : error.status === 0
              ? '연결이 끊겨 최신 상태를 다시 확인했어요. 화면의 현재 차례를 확인해 주세요.'
              : '경기 상태를 다시 불러왔어요. 현재 차례를 확인해 주세요.';
          this.changeDetector.markForCheck();
        },
        error: () => {
          this.loading = false;
          this.errorMessage = '경기 상태가 바뀌었지만 최신 상태를 불러오지 못했어요. 잠시 후 다시 시도해 주세요.';
          this.changeDetector.markForCheck();
        }
      });
      return;
    }
    this.errorMessage = error instanceof Error ? error.message : '요청을 처리하지 못했어요. 잠시 후 다시 시도해 주세요.';
    this.changeDetector.markForCheck();
  }
}
