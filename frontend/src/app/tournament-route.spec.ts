import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { NEVER, of } from 'rxjs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AppComponent } from './app.component';
import { GAME_API, GameApi } from './game-api.service';
import { PublicTournamentDto, TournamentApiService } from './tournament-api.service';

describe('tournament public route', () => {
  afterEach(() => {
    window.history.replaceState({}, '', '/');
    TestBed.resetTestingModule();
  });

  it('opens the participant application from a tournament link, including mock mode', async () => {
    window.history.replaceState({}, '', '/?tournament=cup-1');
    const gameApi = {
      mode: 'mock', createGame: vi.fn(), getGame: vi.fn(), join: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn(), assignDevice: vi.fn()
    } satisfies GameApi;
    const tournament: PublicTournamentDto = {
      id: 'cup-1', title: '우리 동네 척사대회', capacity: 8, confirmedCount: 0, pendingCount: 0,
      status: 'RECRUITING', approvalMode: 'ORGANIZER', manuallyClosed: false
    };
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [
        provideZonelessChangeDetection(),
        { provide: GAME_API, useValue: gameApi },
        { provide: TournamentApiService, useValue: { getPublic: vi.fn(() => of(tournament)), getParticipantCredentials: vi.fn(() => []) } }
      ]
    }).compileComponents();
    const fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('우리 동네 척사대회');
    expect(gameApi.getGame).not.toHaveBeenCalled();
  }, 15000);

  it('keeps the existing game invitation query separate from tournament applications', async () => {
    window.history.replaceState({}, '', '/?game=game-7');
    const gameApi = {
      mode: 'server', createGame: vi.fn(), getGame: vi.fn(() => NEVER), join: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn(), assignDevice: vi.fn()
    } satisfies GameApi;
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [
        provideZonelessChangeDetection(),
        { provide: GAME_API, useValue: gameApi },
        { provide: TournamentApiService, useValue: { getPublic: vi.fn(), getParticipantCredentials: vi.fn(() => []) } }
      ]
    }).compileComponents();
    const fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
    expect(gameApi.getGame).toHaveBeenCalledWith('game-7');
    expect(fixture.componentInstance.tournamentId).toBe('');
  });

  it('routes a manager capability link to the manager view, not public registration', async () => {
    window.history.replaceState({}, '', '/?api=server&tournament=cup-1&manage=1');
    const gameApi = {
      mode: 'server', createGame: vi.fn(), getGame: vi.fn(() => NEVER), join: vi.fn(), throw: vi.fn(),
      selectResult: vi.fn(), getMoves: vi.fn(), move: vi.fn(), assignDevice: vi.fn()
    } satisfies GameApi;
    await TestBed.configureTestingModule({
      imports: [AppComponent],
      providers: [
        provideZonelessChangeDetection(),
        { provide: GAME_API, useValue: gameApi },
        { provide: TournamentApiService, useValue: {
          getManagerCapability: vi.fn(() => null), getPublic: vi.fn(), getRegistrations: vi.fn()
        } }
      ]
    }).compileComponents();
    const fixture = TestBed.createComponent(AppComponent);
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('진행자 관리 권한이 없어요');
    expect(fixture.nativeElement.textContent).not.toContain('참가 신청');
    expect(gameApi.getGame).not.toHaveBeenCalled();
  });
});
