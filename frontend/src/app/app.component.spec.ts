import { provideZonelessChangeDetection } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { TestBed } from '@angular/core/testing';
import { NEVER, Observable, of, Subject, throwError } from 'rxjs';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AppComponent } from './app.component';
import { BROWSER_NAVIGATION } from './browser-navigation';
import { GAME_API, GameApi } from './game-api.service';
import { TournamentApiService, TournamentChallengeResultDto, TournamentBracketMatchResultDto } from './tournament-api.service';
import { GameSetup, GameState } from './game.model';

afterEach(() => {
  if (typeof window !== 'undefined') window.history.replaceState({}, '', '/');
  vi.useRealTimers();
});

beforeEach(() => {
  if (typeof window !== 'undefined' && typeof window.matchMedia !== 'function') {
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      value: vi.fn(() => ({ matches: true, media: '(prefers-reduced-motion: reduce)' }))
    });
  }
});

describe('AppComponent zoneless server responses', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let createdGame: Subject<GameState>;

  beforeEach(async () => {
    createdGame = new Subject<GameState>();
    const api: GameApi = {
      mode: 'server',
      createGame: vi.fn(() => createdGame.asObservable()),
      getGame: vi.fn(),
      join: vi.fn(),
      assignDevice: vi.fn(),
      throw: vi.fn(),
      selectResult: vi.fn(),
      getMoves: vi.fn(),
      move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  it('renders the game screen after an asynchronous create response', () => {
    fixture.componentInstance.startGame();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('경기판 준비 중');

    createdGame.next({
      id: 'server-game',
      phase: 'PLAYING',
      currentTeamId: 'team-blue',
      currentParticipant: 'SERVER_PLAYER',
      turnNumber: 1,
      pendingResults: [],
      canThrow: true,
      turnStage: 'TEAM_ORDER',
      teamOrderThrows: [{ teamId: 'T1', teamName: '청팀', teamIndex: 0, inputIndex: 0, result: 'DO', faces: 'FBBB' }],
      devices: [{ deviceId: 'host-device', label: '방장 기기', teamId: 'team-blue', participantIndex: 0, isHost: true, isCurrentDevice: true }],
      teams: [
        { id: 'team-blue', name: '청팀', color: 'blue', participants: ['SERVER_PLAYER'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'blue-1', label: '청팀 말 1', position: -1, finished: false }, { id: 'blue-2', label: '청팀 말 2', position: -1, finished: false }] },
        { id: 'team-red', name: '홍팀', color: 'red', participants: ['홍팀 참가자'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'red-1', label: '홍팀 말 1', position: -1, finished: false }, { id: 'red-2', label: '홍팀 말 2', position: -1, finished: false }] }
      ]
    } as GameState);
    fixture.detectChanges();

    expect(fixture.nativeElement.textContent).toContain('SERVER_PLAYER');
    expect(fixture.nativeElement.textContent).toContain('TEAM ORDER · 순서 정하기');
    expect(fixture.nativeElement.textContent).toContain('청팀');
    expect(fixture.nativeElement.textContent).not.toContain('경기판 준비 중');
  });

  it('renders an asynchronous create error and clears the loading state', async () => {
    fixture.componentInstance.startGame();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('경기판 준비 중');

    await new Promise<void>((resolve) => {
      setTimeout(() => {
        createdGame.error(new Error('서버 연결 오류'));
        resolve();
      }, 0);
    });
    // Allow Angular's zoneless render scheduler to flush without fixture.whenStable().
    await new Promise<void>((resolve) => setTimeout(resolve, 0));

    const alert = fixture.nativeElement.querySelector('[role="alert"]');
    expect(alert?.textContent).toContain('서버 연결 오류');
    expect(fixture.nativeElement.textContent).not.toContain('경기판 준비 중');
    expect(fixture.nativeElement.querySelector('.start-button').disabled).toBe(false);
  });
});

describe('AppComponent team setup interactions', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let createGame: (setup: GameSetup) => Observable<GameState>;

  beforeEach(async () => {
    createGame = vi.fn((_setup: GameSetup): Observable<GameState> => NEVER);
    const api: GameApi = {
      mode: 'mock', createGame, getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  const refresh = () => fixture.detectChanges();
  const button = (label: string): HTMLButtonElement => {
    const found = [...fixture.nativeElement.querySelectorAll('button')]
      .find((element: HTMLButtonElement) => element.getAttribute('aria-label') === label);
    if (!found) throw new Error(`button not found: ${label}`);
    return found as HTMLButtonElement;
  };
  const input = (label: string, value: string): void => {
    const found = fixture.nativeElement.querySelector(`input[aria-label="${label}"]`) as HTMLInputElement | null;
    if (!found) throw new Error(`input not found: ${label}`);
    found.value = value;
    found.dispatchEvent(new Event('input', { bubbles: true }));
    refresh();
  };
  const startFromScreen = (): void => {
    (fixture.nativeElement.querySelector('.start-button') as HTMLButtonElement).click();
    refresh();
  };

  it('starts with two teams, adds through four, and never adds a fifth', () => {
    expect(fixture.componentInstance.teamNames).toEqual(['청팀', '홍팀']);
    button('팀 추가').click(); refresh();
    expect(fixture.componentInstance.teamNames).toHaveLength(3);
    button('팀 추가').click(); refresh();
    expect(fixture.componentInstance.teamNames).toHaveLength(4);
    expect(button('팀 추가').disabled).toBe(true);
  });

  it('removes added teams but keeps the minimum of two', () => {
    expect(button('청팀 삭제').disabled).toBe(true);
    button('청팀 삭제').click(); refresh();
    expect(fixture.componentInstance.teamNames).toEqual(['청팀', '홍팀']);
    button('팀 추가').click(); refresh();
    expect(fixture.componentInstance.teamNames).toHaveLength(3);
    button('팀 3 삭제').click(); refresh();
    expect(fixture.componentInstance.teamNames).toEqual(['청팀', '홍팀']);
    expect(button('청팀 삭제').disabled).toBe(true);
  });

  it('enforces one to eight participants per team through the screen controls', () => {
    for (let index = 0; index < 7; index++) button('청팀 참가자 추가').click(), refresh();
    expect(fixture.componentInstance.participants[0]).toHaveLength(8);
    expect(fixture.nativeElement.querySelector('[aria-label="청팀 참가자 추가"]')).toBeNull();
    for (let index = 0; index < 7; index++) {
      const remove = [...fixture.nativeElement.querySelectorAll('.remove-person')][0] as HTMLButtonElement;
      remove.click(); refresh();
    }
    expect(fixture.componentInstance.participants[0]).toHaveLength(1);
    expect(fixture.nativeElement.querySelectorAll('.remove-person')).toHaveLength(0);
  });

  it('rejects more than four teams or names longer than twelve characters before creating a game', () => {
    fixture.componentInstance.participants[0] = [];
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('1~8명');
    expect(createGame).not.toHaveBeenCalled();

    fixture.componentInstance.participants[0] = Array.from({ length: 9 }, (_, index) => `참가자${index + 1}`);
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('1~8명');
    expect(createGame).not.toHaveBeenCalled();
    fixture.componentInstance.participants[0] = ['민수'];

    fixture.componentInstance.teamNames.push('팀 3', '팀 4', '팀 5');
    fixture.componentInstance.participants.push(['나래'], ['도윤'], ['서연']);
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('2~4개');
    expect(createGame).not.toHaveBeenCalled();

    fixture.componentInstance.teamNames.splice(2);
    fixture.componentInstance.participants.splice(2);
    input('청팀 참가자 1', '가나다라마바사아자차카타파하');
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('12자 이내');
    expect(createGame).not.toHaveBeenCalled();
  });

  it('blocks blank team names and participant names through the rendered inputs', () => {
    button('팀 추가').click(); refresh();
    input('팀 3 참가자 1', '나래');
    input('팀 3 이름', '   ');
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('3번째 팀');
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('모두 입력');
    expect(createGame).not.toHaveBeenCalled();

    input('팀 3 이름', '노랑팀');
    input('노랑팀 참가자 1', '   ');
    startFromScreen();
    expect(fixture.nativeElement.querySelector('[role="alert"]')?.textContent).toContain('노랑팀');
    expect(createGame).not.toHaveBeenCalled();
  });

  it('trims DOM input values and submits the selected common piece count from the screen', () => {
    button('팀 추가').click(); refresh();
    input('팀 1 이름', ' 청팀 ');
    input(' 청팀  참가자 1', ' 민수 ');
    input('팀 2 이름', ' 홍팀 ');
    input(' 홍팀  참가자 1', ' 지우 ');
    input('팀 3 이름', ' 노랑팀 ');
    input(' 노랑팀  참가자 1', ' 나래 ');
    const threePieces = [...fixture.nativeElement.querySelectorAll('.segmented button')]
      .find((element: HTMLButtonElement) => element.textContent?.includes('3')) as HTMLButtonElement | undefined;
    if (!threePieces) throw new Error('three-piece option not found');
    threePieces.click(); refresh();
    startFromScreen();
    expect(createGame).toHaveBeenCalledWith(expect.objectContaining({
      teams: [
        { name: '청팀', participants: ['민수'], computerControlled: false },
        { name: '홍팀', participants: ['지우'], computerControlled: false },
        { name: '노랑팀', participants: ['나래'], computerControlled: false }
      ],
      piecesPerTeam: 3,
      determineTeamOrder: true
    }));
  });

  it('shows the server-confirmed team order before exposing the first match throw', async () => {
    const orderedState = {
      id: 'ordered-game', phase: 'PLAYING', turnStage: 'THROW', currentTeamId: 'team-1',
      currentParticipant: '지우', pendingResults: [], canThrow: true,
      teams: [
        { id: 'team-1', name: '홍팀', color: 'red', participants: ['지우'], computerControlled: false, finishedCount: 0, orderRank: 1, pieces: [{ id: 'r1', label: 'A', position: null, finished: false }] },
        { id: 'team-0', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0, orderRank: 2, pieces: [{ id: 'b1', label: 'A', position: null, finished: false }] }
      ],
      teamOrderThrows: []
    } as GameState;
    const orderingState = { ...orderedState, phase: 'ORDERING' as const, turnStage: 'TEAM_ORDER' as const,
      currentTeamId: 'team-0', currentParticipant: '민수', teams: [...orderedState.teams].reverse() };
    fixture.componentInstance.api.createGame = vi.fn(() => of(orderingState));

    fixture.componentInstance.startGame();
    fixture.componentInstance.api.throw = vi.fn(() => of(orderedState));
    fixture.componentInstance.confirmReady();
    fixture.componentInstance.throwSticks();
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
    refresh();

    expect(fixture.nativeElement.textContent).toContain('본경기 순서');
    expect(fixture.nativeElement.textContent.indexOf('홍팀')).toBeLessThan(fixture.nativeElement.textContent.indexOf('청팀'));
    const continueButton = [...fixture.nativeElement.querySelectorAll('button')]
      .find((element: HTMLButtonElement) => element.textContent?.includes('본경기 시작')) as HTMLButtonElement | undefined;
    expect(continueButton).toBeTruthy();
    continueButton!.click();
    refresh();
    expect(fixture.nativeElement.textContent).toContain('윷 던지기');
  });

  it('announces the active team correctly when the first ordered team is team three or four', () => {
    const game: GameState = {
      id: 'fourth-team', phase: 'ORDERING', turnStage: 'TEAM_ORDER', currentTeamId: 'team-4',
      currentParticipant: '나래', pendingResults: [], canThrow: true,
      teams: [
        { id: 'team-1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0, pieces: [] },
        { id: 'team-2', name: '홍팀', color: 'red', participants: ['지우'], computerControlled: false, finishedCount: 0, pieces: [] },
        { id: 'team-3', name: '초록팀', color: 'green', participants: ['도윤'], computerControlled: false, finishedCount: 0, pieces: [] },
        { id: 'team-4', name: '금팀', color: 'gold', participants: ['나래'], computerControlled: false, finishedCount: 0, pieces: [] }
      ]
    };
    createGame = vi.fn(() => of(game));
    fixture.componentInstance.api.createGame = createGame;

    fixture.componentInstance.startGame(); refresh();

    expect(fixture.componentInstance.announcement).toBe('금팀 나래 차례예요.');
  });

  it('requires the displayed participant to confirm ready before the first order toss and again after handoff', async () => {
    const teams: GameState['teams'] = [
      { id: 'T1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'b1', label: 'A', position: null, finished: false }] },
      { id: 'T2', name: '홍팀', color: 'red', participants: ['지우'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'r1', label: 'A', position: null, finished: false }] }
    ];
    const first: GameState = { id: 'ready', phase: 'ORDERING', turnStage: 'TEAM_ORDER', teams,
      currentTeamId: 'T1', currentParticipant: '민수', pendingResults: [], canThrow: true };
    const second: GameState = { ...first, currentTeamId: 'T2', currentParticipant: '지우',
      teamOrderThrows: [{ teamId: 'T1', teamName: '청팀', teamIndex: 0, inputIndex: 0, result: 'DO', faces: 'BFFF' }] };
    fixture.componentInstance.api.createGame = vi.fn(() => of(first));
    fixture.componentInstance.api.throw = vi.fn(() => of(second));

    fixture.componentInstance.startGame(); refresh();
    expect(fixture.nativeElement.textContent).toContain('던질 팀장 · 민수');
    expect(fixture.nativeElement.querySelector('.team-order-actions .throw-button')).toBeNull();
    expect(fixture.componentInstance.api.throw).not.toHaveBeenCalled();

    [...fixture.nativeElement.querySelectorAll('.ready-prompt button')][0].click(); refresh();
    const toss = () => [...fixture.nativeElement.querySelectorAll('.team-order-actions .throw-button')][0] as HTMLButtonElement;
    expect(toss().disabled).toBe(false);
    toss().click();
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
    refresh();
    expect(fixture.nativeElement.textContent).toContain('던질 팀장 · 지우');
    expect(fixture.nativeElement.querySelector('.team-order-actions .throw-button')).toBeNull();
  });

  it('runs the first ordinary throw, result selection, candidate and move after team order', async () => {
    const teams: GameState['teams'] = [
      { id: 'T1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'T1-P1', label: 'A', position: null, finished: false }] },
      { id: 'T2', name: '홍팀', color: 'red', participants: ['지우'], computerControlled: false, finishedCount: 0, pieces: [{ id: 'T2-P1', label: 'A', position: null, finished: false }] }
    ];
    const orderingState: GameState = { id: 'flow', phase: 'ORDERING', turnStage: 'TEAM_ORDER', teams, currentTeamId: 'T1', currentParticipant: '민수', pendingResults: [], canThrow: false };
    const orderedState: GameState = { ...orderingState, phase: 'PLAYING', turnStage: 'THROW', teams: [teams[0], teams[1]], currentTeamId: 'T1', currentParticipant: '민수', canThrow: true,
      lastThrow: 'MO', lastThrowFaces: 'FFFF', extraThrowReason: 'YUT_MO',
      teamOrderThrows: [{ teamId: 'T2', teamName: '홍팀', teamIndex: 1, inputIndex: 1, result: 'DO', faces: 'BFFF' }, { teamId: 'T1', teamName: '청팀', teamIndex: 0, inputIndex: 0, result: 'MO', faces: 'FFFF' }] };
    const thrownState: GameState = { ...orderedState, turnStage: 'SELECT_RESULT', pendingResults: ['DO'], lastThrow: 'DO', canThrow: false, extraThrowReason: null };
    const selectedState: GameState = { ...thrownState, turnStage: 'MOVE' };
    const movedState: GameState = { ...selectedState, turnStage: 'THROW', pendingResults: [], canThrow: true,
      teams: orderedState.teams.map((team) => team.id === 'T1'
        ? { ...team, pieces: [{ ...team.pieces[0], position: 1 }] }
        : team) };
    const api = fixture.componentInstance.api;
    api.createGame = vi.fn(() => of(orderingState));
    let throwCount = 0;
    api.throw = vi.fn(() => of(++throwCount === 1 ? orderedState : thrownState));
    api.selectResult = vi.fn(() => of(selectedState));
    api.getMoves = vi.fn(() => of([{ pieceId: 'T1-P1', destination: 1, result: 'DO' as const }]));
    api.move = vi.fn(() => of(movedState));

    startFromScreen();
    (fixture.nativeElement.querySelector('.ready-prompt button') as HTMLButtonElement).click(); refresh();
    (fixture.nativeElement.querySelector('.team-order-actions .throw-button') as HTMLButtonElement).click();
    await new Promise<void>((resolve) => setTimeout(resolve, 0)); refresh();
    expect(fixture.componentInstance.game?.extraThrowReason).toBe('YUT_MO');
    [...fixture.nativeElement.querySelectorAll('button')]
      .find((element: HTMLButtonElement) => element.textContent?.includes('본경기 시작'))!.click(); refresh();
    expect(fixture.componentInstance.game?.turnStage).toBe('THROW');
    expect(fixture.componentInstance.game?.canThrow).toBe(true);
    expect(fixture.componentInstance.game?.lastThrow).toBeUndefined();
    expect(fixture.componentInstance.game?.lastThrowFaces).toBeUndefined();
    expect(fixture.componentInstance.game?.extraThrowReason).toBeNull();
    expect(fixture.componentInstance.revealedThrow).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('윷 던지기');
    expect(fixture.nativeElement.textContent).not.toContain('추가 던지기');
    expect(fixture.componentInstance.isExtraThrow).toBe(false);
    (fixture.nativeElement.querySelector('.ready-prompt button') as HTMLButtonElement).click(); refresh();
    (fixture.nativeElement.querySelector('.throw-stage .throw-button') as HTMLButtonElement).click();
    await new Promise<void>((resolve) => setTimeout(resolve, 0)); refresh();
    (fixture.nativeElement.querySelector('.result-chip') as HTMLButtonElement).click(); refresh();
    expect(api.throw).toHaveBeenCalledTimes(2);
    expect(api.selectResult).toHaveBeenCalledWith('flow', 'DO');
    expect(api.getMoves).toHaveBeenCalledWith('flow', 'DO');
    expect(api.move).toHaveBeenCalledWith('flow', { pieceId: 'T1-P1', destination: 1 });
    expect(fixture.componentInstance.game?.teams.find((team) => team.id === 'T1')?.pieces[0].position).toBe(1);
  });
});

describe('AppComponent landing game mode selection', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let navigate: ReturnType<typeof vi.fn>;
  let api: GameApi;

  beforeEach(async () => {
    api = {
      mode: 'mock', createGame: vi.fn(), getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    navigate = vi.fn();
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [
        provideZonelessChangeDetection(),
        { provide: GAME_API, useValue: api },
        { provide: BROWSER_NAVIGATION, useValue: { assign: navigate } }
      ]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  it('shows three distinct mode choices on the main landing screen', () => {
    const text = fixture.nativeElement.textContent as string;
    expect(fixture.nativeElement.querySelectorAll('.landing-mode-card')).toHaveLength(3);
    expect(text).toContain('팀전 대결');
    expect(text).toContain('컴퓨터와 대결');
    expect(text).toContain('척사대회 운영');
    expect(fixture.nativeElement.querySelector('.human-mode')?.getAttribute('aria-pressed')).toBe('true');
  });

  it('selects computer mode from its landing card and preserves the game setup flow', () => {
    (fixture.nativeElement.querySelector('.computer-mode') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(fixture.componentInstance.gameMode).toBe('COMPUTER');
    expect(fixture.componentInstance.isComputerTeamSetup(1)).toBe(true);
    expect(fixture.componentInstance.teamNames).toEqual(['청팀', '컴퓨터']);
    expect(fixture.nativeElement.querySelector('.computer-mode')?.getAttribute('aria-pressed')).toBe('true');
  });

  it('opens tournament creation in server mode from the landing card', () => {
    Object.defineProperty(api, 'mode', { value: 'server' });
    (fixture.nativeElement.querySelector('.tournament-mode') as HTMLButtonElement).click();
    expect(fixture.componentInstance.tournamentManagerOpen).toBe(true);
    expect(navigate).not.toHaveBeenCalled();
  });

  it('switches a local landing visit to server mode and opens tournament creation directly', () => {
    window.history.replaceState({}, '', '/?keep=1');
    fixture.componentInstance.openTournamentMode();
    expect(navigate).toHaveBeenCalledOnce();
    const target = new URL(navigate.mock.calls[0][0]);
    expect(target.searchParams.get('api')).toBe('server');
    expect(target.searchParams.get('tournamentMode')).toBe('create');
    expect(target.searchParams.get('keep')).toBe('1');
  });

  it('restores the direct create selection after switching to server mode', () => {
    Object.defineProperty(api, 'mode', { value: 'server' });
    window.history.replaceState({}, '', '/?api=server&tournamentMode=create');
    fixture.componentInstance.ngOnInit();
    expect(fixture.componentInstance.tournamentManagerOpen).toBe(true);
    fixture.componentInstance.closeTournamentManager();
    expect(new URL(window.location.href).searchParams.has('tournamentMode')).toBe(false);
  });
});

describe('AppComponent online state refresh', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let api: GameApi;

  afterEach(() => {
    fixture?.destroy();
    vi.useRealTimers();
  });

  beforeEach(async () => {
    api = {
      mode: 'server', createGame: vi.fn(), getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  const onlineState = (overrides: Partial<GameState> = {}): GameState => ({
    id: 'shared-game', version: 1, phase: 'PLAYING', currentTeamId: 'team-blue',
    currentParticipant: '민수', pendingResults: [], canThrow: true, turnStage: 'THROW',
    teams: [
      { id: 'team-blue', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0,
        pieces: [{ id: 'blue-1', label: 'A', position: null, finished: false }] },
      { id: 'team-red', name: '홍팀', color: 'red', participants: ['지우'], computerControlled: false, finishedCount: 0,
        pieces: [{ id: 'red-1', label: 'A', position: null, finished: false }] }
    ],
    ...overrides
  });

  it('applies a newer server version on the polling interval', () => {
    vi.useFakeTimers();
    fixture.componentInstance.game = onlineState();
    const latest = onlineState({ version: 2, currentTeamId: 'team-red', currentParticipant: '지우' });
    vi.mocked(api.getGame).mockReturnValue(of(latest));
    (fixture.componentInstance as unknown as { startPolling: () => void }).startPolling();

    vi.advanceTimersByTime(1500);

    expect(api.getGame).toHaveBeenCalledWith('shared-game');
    expect(fixture.componentInstance.game?.version).toBe(2);
    expect(fixture.componentInstance.game?.currentTeamId).toBe('team-red');
  });

  it('loads and highlights move candidates when another device has selected a result', () => {
    vi.useFakeTimers();
    fixture.componentInstance.game = onlineState();
    const latest = onlineState({ version: 2, pendingResults: ['DO'], turnStage: 'MOVE', canThrow: false, selectedResult: 'DO' });
    const candidate = { pieceId: 'blue-1', from: -1, destination: 1, result: 'DO' as const };
    vi.mocked(api.getGame).mockReturnValue(of(latest));
    vi.mocked(api.getMoves).mockReturnValue(of([candidate]));
    (fixture.componentInstance as unknown as { startPolling: () => void }).startPolling();

    vi.advanceTimersByTime(1500);

    expect(api.getMoves).toHaveBeenCalledWith('shared-game', 'DO');
    expect(fixture.componentInstance.selectedResult).toBe('DO');
    expect(fixture.componentInstance.moves).toEqual([candidate]);
  });

  it('refreshes after remote movement invalidates a move-candidate request', () => {
    vi.useFakeTimers();
    fixture.componentInstance.game = onlineState();
    const remoteSelection = onlineState({ version: 2, pendingResults: ['DO'], turnStage: 'MOVE', canThrow: false, selectedResult: 'DO' });
    const latest = onlineState({ version: 3, currentTeamId: 'team-red', currentParticipant: '지우' });
    vi.mocked(api.getGame).mockReturnValueOnce(of(remoteSelection)).mockReturnValueOnce(of(latest));
    vi.mocked(api.getMoves).mockReturnValue(throwError(() => new HttpErrorResponse({ status: 400 })));
    (fixture.componentInstance as unknown as { startPolling: () => void }).startPolling();

    vi.advanceTimersByTime(1500);

    expect(api.getMoves).toHaveBeenCalledWith('shared-game', 'DO');
    expect(fixture.componentInstance.game?.version).toBe(3);
    expect(fixture.componentInstance.game?.currentTeamId).toBe('team-red');
    expect(fixture.componentInstance.moves).toEqual([]);
    expect(fixture.componentInstance.selectedResult).toBeNull();
    expect(fixture.componentInstance.loading).toBe(false);
  });

  it('refreshes the shared game and clears stale move choices after a version conflict', () => {
    const component = fixture.componentInstance;
    component.game = onlineState({ pendingResults: ['DO'], turnStage: 'MOVE', canThrow: false });
    component.moves = [{ pieceId: 'blue-1', from: -1, destination: 1, result: 'DO' }];
    component.selectedResult = 'DO';
    component.chosenMove = component.moves[0];
    component.selectedDeparturePieceId = 'blue-1';
    component.selectedDestination = 1;
    const latest = onlineState({ version: 2, currentTeamId: 'team-red', currentParticipant: '지우' });
    vi.mocked(api.getGame).mockReturnValue(of(latest));

    (component as unknown as { fail: (error: unknown) => void }).fail(new HttpErrorResponse({ status: 409 }));

    expect(api.getGame).toHaveBeenCalledWith('shared-game');
    expect(component.game?.version).toBe(2);
    expect(component.moves).toEqual([]);
    expect(component.selectedResult).toBeNull();
    expect(component.chosenMove).toBeNull();
    expect(component.selectedDestination).toBeNull();
    expect(component.errorMessage).toContain('다른 기기에서 먼저 진행');
  });

  it('applies a remote move and clears this device\'s stale destination choice', () => {
    vi.useFakeTimers();
    fixture.componentInstance.game = onlineState({ pendingResults: ['DO'], turnStage: 'MOVE', canThrow: false, selectedResult: 'DO' });
    fixture.componentInstance.moves = [{ pieceId: 'blue-1', from: -1, destination: 1, result: 'DO' }];
    fixture.componentInstance.selectedResult = 'DO';
    const latest = onlineState({ version: 2, currentTeamId: 'team-red', currentParticipant: '지우' });
    vi.mocked(api.getGame).mockReturnValue(of(latest));
    (fixture.componentInstance as unknown as { startPolling: () => void }).startPolling();

    vi.advanceTimersByTime(1500);

    expect(api.getGame).toHaveBeenCalledWith('shared-game');
    expect(fixture.componentInstance.game?.version).toBe(2);
    expect(fixture.componentInstance.moves).toEqual([]);
    expect(fixture.componentInstance.selectedResult).toBeNull();
  });

  it('stops polling when the component is destroyed', () => {
    vi.useFakeTimers();
    fixture.componentInstance.game = onlineState();
    (fixture.componentInstance as unknown as { startPolling: () => void }).startPolling();
    fixture.destroy();

    vi.advanceTimersByTime(4500);

    expect(api.getGame).not.toHaveBeenCalled();
  });
});

describe('AppComponent tournament challenge game flow', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let gameApi: GameApi;
  let tournamentApi: { consumeRoundOneChallengeResult: ReturnType<typeof vi.fn>; consumeBracketMatchResult: ReturnType<typeof vi.fn>; getPublic: ReturnType<typeof vi.fn>; getParticipantCredentials: ReturnType<typeof vi.fn> };
  const navigation = { assign: vi.fn() };
  const finishedGame: GameState = {
    id: 'public-game-1', phase: 'FINISHED', turnStage: 'FINISHED', currentTeamId: 'T1',
    currentParticipant: '참가자 A', pendingResults: [], canThrow: false, winnerTeamId: 'T1',
    teams: [
      { id: 'T1', name: '참가자 A 팀', color: 'blue', participants: ['참가자 A'], computerControlled: false, finishedCount: 1, pieces: [] },
      { id: 'T2', name: '참가자 B 팀', color: 'red', participants: ['참가자 B'], computerControlled: false, finishedCount: 0, pieces: [] }
    ]
  };
  const consumedResult = { challengeId: 'challenge-1', publicGameId: 'public-game-1', tournamentId: 'cup-1',
    roundNo: 1, winnerRegistrationId: 'registration-a', loserRegistrationId: 'registration-b',
    gameVersion: 12, gameEndedAt: '2026-12-05T10:00:00Z', consumedAt: '2026-12-05T10:00:01Z' };
  const consumedBracketResult: TournamentBracketMatchResultDto = { matchId: 'match-7', publicGameId: 'public-game-1', tournamentId: 'cup-1',
    roundNo: 3, winnerRegistrationId: 'registration-a', loserRegistrationId: 'registration-b',
    gameVersion: 12, gameEndedAt: '2026-12-05T10:00:00Z', consumedAt: '2026-12-05T10:00:01Z' };

  beforeEach(async () => {
    navigation.assign.mockReset();
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentChallenge=challenge-1&tournamentCredential=local-credential');
    gameApi = {
      mode: 'server', createGame: vi.fn(), getGame: vi.fn(() => of(finishedGame)), join: vi.fn(),
      assignDevice: vi.fn(), throw: vi.fn(), selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    tournamentApi = { consumeRoundOneChallengeResult: vi.fn(() => of(consumedResult)), consumeBracketMatchResult: vi.fn(() => of(consumedBracketResult)), getPublic: vi.fn(() => of({ id: 'cup-1', title: '척사대회', status: 'RECRUITING', approvalMode: 'ORGANIZER', capacity: 16, confirmedCount: 4, pendingCount: 0, manuallyClosed: false })), getParticipantCredentials: vi.fn(() => []) };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: gameApi },
        { provide: TournamentApiService, useValue: tournamentApi }, { provide: BROWSER_NAVIGATION, useValue: navigation }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  afterEach(() => {
    window.history.replaceState({}, '', '/');
    TestBed.resetTestingModule();
  });

  it('prioritizes a valid tournament game route and consumes an already-finished game result', () => {
    expect(gameApi.getGame).toHaveBeenCalledWith('public-game-1');
    expect(tournamentApi.consumeRoundOneChallengeResult).toHaveBeenCalledWith('cup-1', 'local-credential', 'challenge-1');
    expect(fixture.nativeElement.textContent).toContain('대회 대진에 결과를 반영했어요');
    expect(fixture.nativeElement.textContent).toContain('대회 화면으로 돌아가기');
    expect(fixture.nativeElement.textContent).not.toContain('ENTRY CLOSED');
    expect(fixture.nativeElement.textContent).not.toContain('참가 신청');
  });

  it('confirms the current participant as ready and exposes the throw button in a tournament challenge game', () => {
    const activeGame: GameState = {
      ...finishedGame,
      phase: 'PLAYING',
      turnStage: 'THROW',
      canThrow: true,
      winnerTeamId: undefined,
      teams: finishedGame.teams.map((team, index) => ({ ...team, ...(index === 0 ? { participantIndex: 0 } : {}) })),
      devices: [{
        deviceId: 'participant-device', label: '참가자 기기', teamId: 'T1', participantIndex: 0,
        isHost: false, isCurrentDevice: true
      }]
    };
    gameApi.getGame = vi.fn(() => of(activeGame));
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentChallenge=challenge-1&tournamentCredential=local-credential');

    fixture.componentInstance.ngOnInit();
    fixture.detectChanges();

    expect(fixture.componentInstance.tournamentGameContextValid).toBe(true);
    expect(fixture.componentInstance.canControlGame).toBe(true);
    expect(fixture.componentInstance.isCurrentParticipantReady).toBe(false);
    const readyButton = [...fixture.nativeElement.querySelectorAll('.ready-prompt button')]
      .find((button: HTMLButtonElement) => button.textContent?.includes('준비됐어요')) as HTMLButtonElement | undefined;
    expect(readyButton).toBeTruthy();
    readyButton!.click();
    fixture.detectChanges();

    expect(fixture.componentInstance.isCurrentParticipantReady).toBe(true);
    expect(fixture.nativeElement.querySelector('.ready-prompt')).toBeNull();
    const throwButton = fixture.nativeElement.querySelector('.throw-stage .throw-button') as HTMLButtonElement | null;
    expect(throwButton).not.toBeNull();
    expect(throwButton!.disabled).toBe(false);
  });

  it('explains when a tournament game is opened on a device assigned to the other participant', () => {
    const activeGame: GameState = {
      ...finishedGame,
      phase: 'PLAYING',
      turnStage: 'THROW',
      canThrow: true,
      winnerTeamId: undefined,
      teams: finishedGame.teams.map((team, index) => ({ ...team, ...(index === 1 ? { participantIndex: 0 } : {}) })),
      devices: [{
        deviceId: 'opponent-device', label: '상대 기기', teamId: 'T2', participantIndex: 0,
        isHost: false, isCurrentDevice: true
      }]
    };
    gameApi.getGame = vi.fn(() => of(activeGame));
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentChallenge=challenge-1&tournamentCredential=local-credential');

    fixture.componentInstance.ngOnInit();
    fixture.detectChanges();

    expect(fixture.componentInstance.canControlGame).toBe(false);
    expect(fixture.nativeElement.querySelector('.ready-prompt button')).toBeNull();
    expect(fixture.nativeElement.querySelector('.ready-device-warning')?.textContent)
      .toContain('현재 차례는');

    fixture.componentInstance.confirmReady();
    expect(fixture.componentInstance.isCurrentParticipantReady).toBe(false);
    expect(fixture.componentInstance.errorMessage).toContain('현재 차례는');
  });

  it('consumes the result when the game becomes finished in a server poll', () => {
    const activeGame: GameState = { ...finishedGame, phase: 'PLAYING', turnStage: 'THROW', version: 4, winnerTeamId: undefined };
    gameApi.getGame = vi.fn().mockReturnValueOnce(of(activeGame)).mockReturnValueOnce(of({ ...finishedGame, version: 5 }));
    tournamentApi.consumeRoundOneChallengeResult.mockClear();
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.tournamentResultError = '';
    fixture.componentInstance.ngOnInit();
    fixture.detectChanges();
    expect(tournamentApi.consumeRoundOneChallengeResult).not.toHaveBeenCalled();

    fixture.componentInstance['pollGameState']();
    expect(tournamentApi.consumeRoundOneChallengeResult).toHaveBeenCalledWith('cup-1', 'local-credential', 'challenge-1');
    const result = fixture.componentInstance['tournamentResult'] as TournamentChallengeResultDto | null;
    expect(result?.publicGameId).toBe('public-game-1');
  });

  it('shows a recoverable error when local participant credentials are missing after a finished game', () => {
    tournamentApi.consumeRoundOneChallengeResult.mockImplementation(() => {
      throw new Error('참가 인증 정보를 찾을 수 없습니다.');
    });
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.tournamentResultError = '';
    fixture.componentInstance['tournamentResultRequestKey'] = null;
    fixture.componentInstance['consumeTournamentResultIfFinished'](finishedGame);
    expect(fixture.componentInstance.tournamentResultLoading).toBe(false);
    expect(fixture.componentInstance.tournamentResultError).toContain('참가 인증 정보를 찾지 못했어요');
    expect(fixture.nativeElement.textContent).toContain('대회 화면으로 돌아가기');
  });

  it('shows result-consumption failure and retries safely, then returns without game context', () => {
    tournamentApi.consumeRoundOneChallengeResult
      .mockReturnValueOnce(throwError(() => new Error('temporary failure')))
      .mockReturnValueOnce(of(consumedResult));
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.tournamentResultError = '';
    fixture.componentInstance.retryTournamentResultConsumption();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('결과 다시 반영');
    (fixture.nativeElement.querySelector('.tournament-result-error button') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(tournamentApi.consumeRoundOneChallengeResult).toHaveBeenCalledTimes(3);
    expect(fixture.nativeElement.textContent).toContain('대회 대진에 결과를 반영했어요');

    fixture.componentInstance.returnToTournament();
    const target = new URL(navigation.assign.mock.calls[0][0] as string);
    expect(target.searchParams.get('tournament')).toBe('cup-1');
    expect(target.searchParams.has('game')).toBe(false);
    expect(target.searchParams.has('tournamentChallenge')).toBe(false);
    expect(target.searchParams.has('tournamentCredential')).toBe(false);
  });

  it('consumes an already-finished bracket result and returns with all bracket context removed', () => {
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentRound=3&tournamentMatch=match-7&tournamentCredential=local-credential');
    tournamentApi.consumeBracketMatchResult.mockReturnValue(of(consumedBracketResult));
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance['tournamentResultRequestKey'] = null;
    fixture.componentInstance.ngOnInit();
    fixture.detectChanges();
    expect(fixture.componentInstance.tournamentGameContextValid).toBe(true);
    expect(tournamentApi.consumeBracketMatchResult).toHaveBeenCalledWith('cup-1', 3, 'match-7', 'local-credential');
    expect(fixture.nativeElement.textContent).toContain('대회 대진에 결과를 반영했어요');
    fixture.componentInstance.returnToTournament();
    const target = new URL(navigation.assign.mock.calls[navigation.assign.mock.calls.length - 1]?.[0] as string);
    expect(target.searchParams.get('tournament')).toBe('cup-1');
    expect(target.searchParams.has('tournamentRound')).toBe(false);
    expect(target.searchParams.has('tournamentMatch')).toBe(false);
    expect(target.searchParams.has('tournamentCredential')).toBe(false);
  });

  it('consumes a bracket result after polling observes the game finish', () => {
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentRound=3&tournamentMatch=match-7&tournamentCredential=local-credential');
    const activeGame: GameState = { ...finishedGame, phase: 'PLAYING', turnStage: 'THROW', version: 4, winnerTeamId: undefined };
    gameApi.getGame = vi.fn().mockReturnValueOnce(of(activeGame)).mockReturnValueOnce(of({ ...finishedGame, version: 5 }));
    tournamentApi.consumeBracketMatchResult.mockReturnValue(of(consumedBracketResult));
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.ngOnInit();
    fixture.componentInstance['pollGameState']();
    expect(tournamentApi.consumeBracketMatchResult).toHaveBeenCalledWith('cup-1', 3, 'match-7', 'local-credential');
  });

  it('shows missing local capability and rejects mixed or incomplete game contexts', () => {
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentRound=3&tournamentMatch=match-7&tournamentCredential=lost-local-id');
    tournamentApi.consumeBracketMatchResult.mockImplementation(() => { throw new Error('missing local capability'); });
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.tournamentResultError = '';
    fixture.componentInstance.ngOnInit();
    expect(fixture.componentInstance.tournamentResultError).toContain('참가 인증 정보를 찾지 못했어요');

    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentChallenge=challenge-1&tournamentRound=3&tournamentMatch=match-7&tournamentCredential=local-credential');
    gameApi.getGame = vi.fn();
    fixture.componentInstance.ngOnInit();
    fixture.detectChanges();
    expect(fixture.componentInstance.tournamentGameContextValid).toBe(false);
    expect(gameApi.getGame).not.toHaveBeenCalled();
    expect(fixture.nativeElement.textContent).toContain('라운드·대진 정보가 없거나 서로 맞지 않아요');

    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentRound=3&tournamentCredential=local-credential');
    fixture.componentInstance.ngOnInit();
    expect(fixture.componentInstance.tournamentGameContextValid).toBe(false);
    expect(gameApi.getGame).not.toHaveBeenCalled();
  });

  it('retries a failed bracket result consumption', () => {
    window.history.replaceState({}, '', '/?api=server&game=public-game-1&tournament=cup-1&tournamentRound=3&tournamentMatch=match-7&tournamentCredential=local-credential');
    tournamentApi.consumeBracketMatchResult.mockReturnValueOnce(throwError(() => new Error('temporary failure')))
      .mockReturnValueOnce(of(consumedBracketResult));
    fixture.componentInstance.tournamentResult = null;
    fixture.componentInstance.tournamentResultError = '';
    fixture.componentInstance.ngOnInit();
    fixture.componentInstance.retryTournamentResultConsumption();
    expect(tournamentApi.consumeBracketMatchResult).toHaveBeenCalledTimes(2);
    expect((fixture.componentInstance.tournamentResult as TournamentBracketMatchResultDto | null)?.matchId).toBe('match-7');
  });
});

describe('AppComponent multi-team board identity', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  const colors = ['blue', 'red', 'green', 'gold'] as const;

  beforeEach(async () => {
    const api: GameApi = {
      mode: 'mock',
      createGame: vi.fn((setup: GameSetup) => {
        return of({
          id: 'color-check', phase: 'PLAYING', currentTeamId: 'team-0', currentParticipant: '참가자 1',
          pendingResults: [], canThrow: true,
          teams: setup.teams.map((team, index) => ({
            id: `team-${index}`, name: team.name, color: colors[index], participants: team.participants, computerControlled: team.computerControlled,
            pieces: [{ id: `piece-${index}`, label: 'A', position: index + 1, finished: false }], finishedCount: 0
          }))
        } as GameState);
      }),
      getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(), selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
  });

  const renderTeamCount = (count: 3 | 4) => {
    fixture.componentInstance.teamNames.splice(0, fixture.componentInstance.teamNames.length, '청팀', '홍팀', '초록팀', '금팀');
    fixture.componentInstance.participants.splice(0, fixture.componentInstance.participants.length, ['민수'], ['지우'], ['나래'], ['도윤']);
    fixture.componentInstance.teamNames.splice(count);
    fixture.componentInstance.participants.splice(count);
    fixture.componentInstance.startGame();
    fixture.detectChanges();
  };

  it('renders three distinct team colors and a legend entry for each team', () => {
    renderTeamCount(3);
    const board = fixture.nativeElement;
    expect(board.querySelector('.piece-blue')).not.toBeNull();
    expect(board.querySelector('.piece-red')).not.toBeNull();
    expect(board.querySelector('.piece-green')).not.toBeNull();
    expect(board.querySelector('.piece-status-team.green-status [aria-label="초록팀 대기 말 0개"]')).not.toBeNull();
    expect(board.querySelector('.piece-status-team.red-status [aria-label="홍팀 대기 말 0개"]')).not.toBeNull();
    expect(board.querySelectorAll('.piece-status-team')).toHaveLength(3);
  });

  it('renders a distinct fourth team color and includes all four teams in the legend', () => {
    renderTeamCount(4);
    const board = fixture.nativeElement;
    expect(board.querySelector('.piece-gold')).not.toBeNull();
    expect(board.querySelector('.piece-status-team.gold-status [aria-label="금팀 대기 말 0개"]')).not.toBeNull();
    expect(board.querySelectorAll('.piece-status-team')).toHaveLength(4);
  });

  it('shows an unambiguous turn marker for each team color', () => {
    renderTeamCount(4);
    const state = structuredClone(fixture.componentInstance.game!);
    const markers = ['청', '홍', '초록', '금'];
    window.history.replaceState({}, '', '/');
    fixture.destroy();
    state.teams.forEach((team, index) => {
      fixture = TestBed.createComponent(AppComponent);
      fixture.componentInstance.game = { ...state, currentTeamId: team.id };
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.turn-marker')?.textContent.trim()).toBe(markers[index]);
      expect(fixture.nativeElement.querySelector('.turn-marker')?.getAttribute('aria-label')).toBe(`${team.name} 표식`);
      fixture.destroy();
    });
  });
});

describe('AppComponent bonus throw selection timing', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let api: GameApi;

  beforeEach(async () => {
    api = {
      mode: 'mock', createGame: vi.fn(), getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
  });

  it('keeps pending results unavailable for selection until the YUT/YUT/GAE bonus chain ends', async () => {
    const initial: GameState = {
      id: 'bonus', phase: 'PLAYING', turnStage: 'THROW', currentTeamId: 'T1', currentParticipant: '민수',
      pendingResults: [], canThrow: true,
      teams: [{ id: 'T1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0,
        pieces: [{ id: 'T1-P1', label: 'A', position: null, finished: false }] }]
    };
    const yut: GameState = { ...initial, turnStage: 'EXTRA_THROW', pendingResults: ['YUT'], lastThrow: 'YUT', canThrow: true };
    const secondYut: GameState = { ...yut, pendingResults: ['YUT', 'YUT'] };
    const finishedChain: GameState = { ...yut, turnStage: 'SELECT_RESULT', pendingResults: ['YUT', 'YUT', 'GAE'], lastThrow: 'GAE', canThrow: false };
    fixture.componentInstance.game = initial;
    api.throw = vi.fn().mockReturnValueOnce(of(yut)).mockReturnValueOnce(of(secondYut)).mockReturnValueOnce(of(finishedChain));
    api.selectResult = vi.fn(() => of({ ...finishedChain, turnStage: 'MOVE' as const }));
    api.getMoves = vi.fn(() => of([{ pieceId: 'T1-P1', destination: 4, result: 'YUT' as const }]));
    fixture.detectChanges();

    fixture.componentInstance.confirmReady();
    fixture.componentInstance.throwSticks();
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelectorAll('.result-chip')).toHaveLength(1);
    expect((fixture.nativeElement.querySelector('.result-chip') as HTMLButtonElement).disabled).toBe(true);
    expect(fixture.nativeElement.textContent).toContain('추가 던지기를 마치면 결과를 고를 수 있어요');
    fixture.componentInstance.chooseResult('YUT');
    expect(api.selectResult).not.toHaveBeenCalled();

    fixture.componentInstance.throwSticks();
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelectorAll('.result-chip')).toHaveLength(2);
    expect(Array.from(fixture.nativeElement.querySelectorAll('.result-chip') as NodeListOf<HTMLButtonElement>).every((button) => button.disabled)).toBe(true);
    fixture.componentInstance.chooseResult('YUT');
    expect(api.selectResult).not.toHaveBeenCalled();

    fixture.componentInstance.throwSticks();
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelectorAll('.result-chip')).toHaveLength(3);
    const yutResult = [...fixture.nativeElement.querySelectorAll('.result-chip')]
      .find((button: HTMLButtonElement) => button.textContent?.includes('윷')) as HTMLButtonElement | undefined;
    expect(yutResult).toBeTruthy();
    api.move = vi.fn(() => of({ ...finishedChain, turnStage: 'SELECT_RESULT' as const }));
    yutResult!.click();
    fixture.detectChanges();
    expect(api.selectResult).toHaveBeenCalledWith('bonus', 'YUT');
    expect(api.move).toHaveBeenCalledWith('bonus', { pieceId: 'T1-P1', destination: 4 });
    expect(fixture.componentInstance.mobileBoardVisible).toBe(false);
  });
});

describe('AppComponent move candidate confirmation', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<AppComponent>>;
  let api: GameApi;

  beforeEach(async () => {
    api = {
      mode: 'mock', createGame: vi.fn(), getGame: vi.fn(), join: vi.fn(), assignDevice: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn()
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [provideZonelessChangeDetection(), { provide: GAME_API, useValue: api }]
    }).compileComponents();
    fixture = TestBed.createComponent(AppComponent);
    const component = fixture.componentInstance;
    component.game = {
      id: 'move-ui', phase: 'PLAYING', turnStage: 'MOVE', currentTeamId: 'T1', currentParticipant: '민수',
      pendingResults: ['GAE', 'DO'], canThrow: false,
      teams: [{ id: 'T1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 0,
        pieces: [
          { id: 'T1-P1', label: 'A', position: 2, finished: false },
          { id: 'T1-P2', label: 'B', position: 2, finished: false },
          { id: 'T1-P3', label: 'C', position: 1, finished: false }
        ] }]
    };
    component.selectedResult = 'GAE';
    component.moves = [
      { pieceId: 'T1-P1', pieceIds: ['T1-P1', 'T1-P2'], pieceCount: 2, from: 2, destination: 4, result: 'GAE', captureCount: 2 },
      { pieceId: 'T1-P3', pieceIds: ['T1-P3'], pieceCount: 1, from: 1, destination: 4, result: 'GAE' }
    ];
  });

  it('highlights a legal board destination and commits immediately on click', async () => {
    const component = fixture.componentInstance;
    const view = fixture.nativeElement as HTMLElement;
    component.moves = [component.moves[0]];
    const moveResponse = new Subject<GameState>();
    api.move = vi.fn(() => moveResponse.asObservable());
    fixture.detectChanges();
    expect(view.querySelector('.pending-summary')?.textContent).toContain('남은 윷 결과 2개');
    const destination = view.querySelector('.board g[role="button"][data-destination="4"]') as SVGGElement;
    expect(destination).toBeTruthy();
    expect(destination.getAttribute('aria-label')).toContain('도착 위치 선택');
    expect(view.querySelectorAll('.board g[role="button"]')).toHaveLength(1);
    destination.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(api.move).toHaveBeenCalledWith('move-ui', { pieceId: 'T1-P1', destination: 4 });
    expect(component.game?.pendingResults).toEqual(['GAE', 'DO']);
    moveResponse.next({ ...component.game!, pendingResults: ['DO'] });
    moveResponse.complete();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(component.game?.pendingResults).toEqual(['DO']);
    expect(component.chosenMove).toBeNull();
  });

  it('commits the highlighted destination with Enter', async () => {
    const component = fixture.componentInstance;
    const view = fixture.nativeElement as HTMLElement;
    component.moves = [component.moves[0]];
    const moveResponse = new Subject<GameState>();
    api.move = vi.fn(() => moveResponse.asObservable());
    fixture.detectChanges();
    const destination = view.querySelector('.board g[role="button"][data-destination="4"]') as SVGGElement;
    expect(destination).toBeTruthy();

    destination.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    expect(api.move).toHaveBeenCalledWith('move-ui', { pieceId: 'T1-P1', destination: 4 });
    expect(component.game?.pendingResults).toEqual(['GAE', 'DO']);
    moveResponse.next({ ...component.game!, pendingResults: ['DO'] });
    moveResponse.complete();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(component.game?.pendingResults).toEqual(['DO']);
    expect(component.chosenMove).toBeNull();
  });

  it('offers only same-destination departure choices and commits selected stacked representative immediately', () => {
    const component = fixture.componentInstance;
    const view = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
    const afterMove: GameState = { ...component.game!, turnStage: 'SELECT_RESULT', pendingResults: ['DO'] };
    api.move = vi.fn(() => of(afterMove));
    (view.querySelector('.board g[role="button"][data-destination="4"]') as SVGGElement)
      .dispatchEvent(new MouseEvent('click', { bubbles: true }));
    fixture.detectChanges();
    expect(view.querySelectorAll('.destination-choice-button')).toHaveLength(2);
    expect(api.move).not.toHaveBeenCalled();
    const stackedOption = Array.from(view.querySelectorAll<HTMLButtonElement>('.destination-choice-button'))
      .find((button) => button.textContent?.includes('개 · A'))!;
    stackedOption.click();
    fixture.detectChanges();
    expect(api.move).toHaveBeenCalledOnce();
    expect(api.move).toHaveBeenCalledWith('move-ui', { pieceId: 'T1-P1', destination: 4 });
    expect(component.game?.pendingResults).toEqual(['DO']);
  });

  it('automatically selects the first candidate when duplicate destinations are all waiting pieces', async () => {
    const component = fixture.componentInstance;
    const view = fixture.nativeElement as HTMLElement;
    component.game!.teams[0].pieces.forEach((piece) => { piece.position = null; });
    component.moves = [
      { pieceId: 'T1-P1', from: -1, destination: 2, result: 'GAE' },
      { pieceId: 'T1-P2', from: -1, destination: 2, result: 'GAE' }
    ];
    const moveResponse = new Subject<GameState>();
    api.move = vi.fn(() => moveResponse.asObservable());
    fixture.detectChanges();
    (view.querySelector('.board g[role="button"][data-destination="2"]') as SVGGElement)
      .dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(api.move).toHaveBeenCalledWith('move-ui', { pieceId: 'T1-P1', destination: 2 });
    expect(component.game?.pendingResults).toEqual(['GAE', 'DO']);
    moveResponse.next({ ...component.game!, pendingResults: ['DO'] });
    moveResponse.complete();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(view.querySelector('.destination-choice')).toBeNull();
    expect(api.move).toHaveBeenCalledWith('move-ui', { pieceId: 'T1-P1', destination: 2 });
    expect(component.game?.pendingResults).toEqual(['DO']);
  });

  it('shows accessible stack counts and separates waiting pieces from finished pieces', () => {
    fixture.destroy();
    fixture = TestBed.createComponent(AppComponent);
    const component = fixture.componentInstance;
    component.game = {
      id: 'board-states', phase: 'PLAYING', turnStage: 'MOVE', currentTeamId: 'T1', currentParticipant: '민수',
      pendingResults: [], teams: [{ id: 'T1', name: '청팀', color: 'blue', participants: ['민수'], computerControlled: false, finishedCount: 1,
        pieces: [
          { id: 'T1-P1', label: 'A', position: 2, finished: false, stackedPieceIds: ['T1-P1', 'T1-P2'] },
          { id: 'T1-P2', label: 'B', position: 2, finished: false, stackedPieceIds: ['T1-P1', 'T1-P2'] },
          { id: 'T1-P3', label: 'C', position: null, finished: false },
          { id: 'T1-P4', label: 'D', position: -2, finished: true }
        ]
      }]
    };
    fixture.detectChanges();
    const view = fixture.nativeElement as HTMLElement;

    const stack = view.querySelector('.piece-blue[aria-label*="묶음"]');
    expect(stack?.getAttribute('aria-label')).toContain('2개 업힌 말 묶음');
    expect(view.querySelector('.stack-count')?.textContent).toBe('2');
    const waiting = view.querySelector('.waiting-bowl[aria-label="청팀 대기 말 1개"]');
    const finished = view.querySelector('.finished-bowl[aria-label="청팀 완주 말 1개"]');
    expect(waiting).not.toBeNull();
    expect(waiting?.querySelector('.bowl-piece')?.getAttribute('aria-label')).toBe('청팀 C 대기 말');
    expect(finished).not.toBeNull();
    expect(finished?.querySelector('.bowl-piece')?.getAttribute('aria-label')).toBe('청팀 D 완주 말');
  });

});
