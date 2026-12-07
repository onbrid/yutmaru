import { spawn } from 'node:child_process';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import net from 'node:net';

const angularUrl = process.env.A12_ANGULAR_URL ?? 'http://127.0.0.1:4200/?api=server';
const apiUrl = process.env.A12_API_URL ?? 'http://127.0.0.1:8080/api/games';
const teamNames = ['A12 청팀', 'A12 홍팀'];
const participants = ['검수자 청', '검수자 홍'];
const maxActions = 600;
const timeoutMs = 240_000;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function chromeCandidates() {
  if (process.env.CHROME_PATH) return [process.env.CHROME_PATH];
  if (process.platform === 'win32') return [
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
  ];
  if (process.platform === 'darwin') return [
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
  ];
  return ['/usr/bin/chromium', '/usr/bin/chromium-browser', '/usr/bin/google-chrome', '/usr/bin/microsoft-edge'];
}

async function findBrowser() {
  const { access } = await import('node:fs/promises');
  for (const candidate of chromeCandidates()) {
    try {
      await access(candidate);
      return candidate;
    } catch { /* try the next installed browser path */ }
  }
  throw new Error('설치된 Chromium/Chrome/Edge를 찾지 못했습니다. CHROME_PATH에 브라우저 실행 파일 경로를 지정하세요.');
}

async function requireServices() {
  for (const [label, url] of [['Angular', angularUrl], ['Spring API', apiUrl]]) {
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(5000) });
      if (label === 'Angular' && !response.ok) throw new Error(`HTTP ${response.status}`);
      if (label === 'Spring API' && response.status >= 500) throw new Error(`HTTP ${response.status}`);
    } catch (error) {
      throw new Error(`${label}에 연결할 수 없습니다 (${url}). 서버를 먼저 실행한 뒤 다시 시도하세요. 원인: ${error.message}`);
    }
  }
}

async function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      server.close((error) => error ? reject(error) : resolve(port));
    });
  });
}

async function waitForDevTools(port, processHandle) {
  const deadline = Date.now() + 20_000;
  let lastError;
  while (Date.now() < deadline) {
    if (processHandle.exitCode !== null) throw new Error(`브라우저가 조기 종료되었습니다 (exit ${processHandle.exitCode}).`);
    try {
      const response = await fetch(`http://127.0.0.1:${port}/json/version`);
      if (response.ok) return await response.json();
    } catch (error) { lastError = error; }
    await sleep(200);
  }
  throw new Error(`브라우저 DevTools 연결이 준비되지 않았습니다: ${lastError?.message ?? 'timeout'}`);
}

class CdpClient {
  nextId = 0;
  pending = new Map();
  constructor(socket) {
    this.socket = socket;
    socket.addEventListener('message', ({ data }) => {
      const message = JSON.parse(data);
      if (!message.id) {
        for (const listener of this.listeners.get(message.method) ?? []) listener(message.params);
        return;
      }
      const pending = this.pending.get(message.id);
      if (!pending) return;
      this.pending.delete(message.id);
      if (message.error) pending.reject(new Error(message.error.message));
      else pending.resolve(message.result);
    });
  }
  send(method, params = {}, sessionId) {
    const id = ++this.nextId;
    const message = { id, method, params };
    if (sessionId) message.sessionId = sessionId;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.socket.send(JSON.stringify(message));
    });
  }
  async close() {
    for (const pending of this.pending.values()) pending.reject(new Error('CDP socket closed'));
    this.pending.clear();
    this.socket.close();
  }
  listeners = new Map();
  on(method, listener) {
    const list = this.listeners.get(method) ?? [];
    list.push(listener);
    this.listeners.set(method, list);
  }
}

async function connectCdp(wsUrl) {
  const socket = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    socket.addEventListener('open', resolve, { once: true });
    socket.addEventListener('error', reject, { once: true });
  });
  return new CdpClient(socket);
}

async function evaluate(cdp, sessionId, expression) {
  const response = await cdp.send('Runtime.evaluate', {
    expression,
    returnByValue: true,
    awaitPromise: true
  }, sessionId);
  if (response.exceptionDetails) {
    throw new Error(response.exceptionDetails.exception?.description ?? response.exceptionDetails.text);
  }
  return response.result.value;
}

const pageSnapshot = `(() => {
  const visible = (element) => !!element && !!element.getClientRects().length && getComputedStyle(element).visibility !== 'hidden';
  const text = (element) => element?.innerText?.trim().replace(/\\s+/g, ' ') ?? '';
  const progress = [...document.querySelectorAll('.progress-team')].filter(visible).map((element) => ({
    name: text(element.querySelector('.progress-label strong')),
    value: text(element.querySelector('.progress-label span'))
  }));
  return {
    url: location.href,
    title: document.title,
    readyState: document.readyState,
    bodyText: text(document.body),
    rootHtmlLength: document.querySelector('ym-root')?.innerHTML.length ?? 0,
    mode: text(document.querySelector('.mode-badge')),
    setup: visible(document.querySelector('.setup-card')),
    inputs: [...document.querySelectorAll('.team-name-input, .participant-input-row input')].map((element) => element.value),
    startButton: (() => { const e = document.querySelector('.start-button'); return visible(e) ? { text: text(e), disabled: e.disabled } : null; })(),
    currentTurn: text(document.querySelector('.turn-copy strong')),
    turnColor: document.querySelector('.turn-banner')?.classList.contains('red-turn') ? 'red' : 'blue',
    readyPrompt: (() => { const e = document.querySelector('.ready-prompt button'); return visible(e) ? { text: text(e), disabled: e.disabled } : null; })(),
    throwButton: (() => { const e = document.querySelector('.throw-button'); return visible(e) ? { text: text(e), disabled: e.disabled } : null; })(),
    teamOrderThrowCount: [...document.querySelectorAll('.order-throws li')].filter(visible).length,
    teamOrderResultVisible: visible(document.querySelector('.team-order-result')),
    teamOrderStartButton: (() => { const e = document.querySelector('.team-order-result button'); return visible(e) ? { text: text(e), disabled: e.disabled } : null; })(),
    extraThrowActive: (() => { const e = document.querySelector('.throw-button'); return visible(e) && !e.disabled && text(e).includes('추가 던지기'); })(),
    results: [...document.querySelectorAll('.result-chip')].filter(visible).map((element) => ({ text: text(element), selected: element.classList.contains('chip-selected') })),
    noMoves: visible(document.querySelector('.no-moves')) ? text(document.querySelector('.no-moves')) : '',
    destinations: [...document.querySelectorAll('.board g[role="button"][data-destination]')].filter(visible).map((element, index) => ({
      index, space: element.getAttribute('data-destination'), label: element.getAttribute('aria-label') ?? '',
      finishes: element.getAttribute('data-finishes') === 'true'
    })),
    destinationChoices: [...document.querySelectorAll('.destination-choice-button')].filter(visible).map((element, index) => ({ index, text: text(element) })),
    destinationChooserVisible: visible(document.querySelector('.destination-choice')),
    error: text(document.querySelector('[role=alert]')),
    winner: visible(document.querySelector('.winner-panel')) ? text(document.querySelector('.winner-panel > strong')) : '',
    winnerPanel: visible(document.querySelector('.winner-panel')),
    heading: text(document.querySelector('.action-head h2')),
    progress
  };
})()`;

async function clickVisible(cdp, sessionId, selector, index = 0) {
  const encodedSelector = JSON.stringify(selector);
  const clicked = await evaluate(cdp, sessionId, `(() => {
    const visible = (e) => !!e && !!e.getClientRects().length && getComputedStyle(e).visibility !== 'hidden';
    const elements = [...document.querySelectorAll(${encodedSelector})].filter(visible);
    const element = elements[${index}];
    if (!element || element.disabled) return false;
    element.click();
    return true;
  })()`);
  if (!clicked) throw new Error(`화면에서 활성화된 컨트롤을 찾지 못했습니다: ${selector} [${index}]`);
}

async function fillVisibleInput(cdp, sessionId, selector, value, index = 0) {
  const selectorLiteral = JSON.stringify(selector);
  const valueLiteral = JSON.stringify(value);
  const filled = await evaluate(cdp, sessionId, `(() => {
    const element = [...document.querySelectorAll(${selectorLiteral})][${index}];
    if (!element || !element.getClientRects().length || element.disabled) return false;
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    setter.call(element, ${valueLiteral});
    element.dispatchEvent(new Event('input', { bubbles: true }));
    element.dispatchEvent(new Event('change', { bubbles: true }));
    return element.value === ${valueLiteral};
  })()`);
  if (!filled) throw new Error(`화면에서 입력란을 찾거나 값을 설정하지 못했습니다: ${selector}`);
}

async function waitFor(cdp, sessionId, predicate, label, duration = 8000) {
  const deadline = Date.now() + duration;
  let latest;
  while (Date.now() < deadline) {
    latest = await evaluate(cdp, sessionId, pageSnapshot);
    if (predicate(latest)) return latest;
    await sleep(150);
  }
  throw new Error(`${label} 대기 시간이 초과되었습니다. 마지막 화면 상태: ${JSON.stringify(latest)}`);
}

async function main() {
  await requireServices();
  const browserPath = await findBrowser();
  const port = await freePort();
  const profile = await mkdtemp(join(tmpdir(), 'yutmaru-a12-chrome-'));
  let browser;
  let browserStderr = '';
  let browserError;
  let cdp;
  try {
    browser = spawn(browserPath, [
      '--headless=new', '--disable-gpu', '--disable-dev-shm-usage', '--disable-extensions',
      '--renderer-process-limit=2', '--no-sandbox', '--no-first-run', '--no-default-browser-check', '--disable-background-networking',
      '--disable-component-update', '--disable-features=Translate', '--disable-sync',
      '--remote-allow-origins=*', `--remote-debugging-port=${port}`,
      `--user-data-dir=${profile}`, 'about:blank'
    ], { stdio: ['ignore', 'ignore', 'pipe'], windowsHide: true });
    browser.stderr.setEncoding('utf8');
    browser.stderr.on('data', (chunk) => { browserStderr = (browserStderr + chunk).slice(-4000); });
    browser.once('error', (error) => { browserError = error; });
    let version;
    try { version = await waitForDevTools(port, browser); }
    catch (error) { throw new Error(`${browserError ? `브라우저 실행 실패: ${browserError.message}` : error.message}${browserStderr ? ` Browser stderr: ${browserStderr.trim()}` : ''}`); }
    try { cdp = await connectCdp(version.webSocketDebuggerUrl); }
    catch (error) { throw new Error(`브라우저 DevTools WebSocket 연결 실패 (${version.webSocketDebuggerUrl}): ${error.message}${browserStderr ? ` Browser stderr: ${browserStderr.trim()}` : ''}`); }
    const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
    await cdp.send('Page.enable', {}, sessionId);
    await cdp.send('Runtime.enable', {}, sessionId);
    await cdp.send('Network.enable', {}, sessionId);
    const apiRequests = new Map();
    const browserEvents = [];
    cdp.on('Runtime.exceptionThrown', ({ exceptionDetails }) => browserEvents.push(`exception: ${exceptionDetails.exception?.description ?? exceptionDetails.text}`));
    cdp.on('Runtime.consoleAPICalled', ({ type, args }) => browserEvents.push(`console.${type}: ${args.map((arg) => arg.value ?? arg.description ?? '').join(' ')}`));
    cdp.on('Network.loadingFailed', ({ requestId, errorText, canceled }) => {
      const request = apiRequests.get(requestId);
      if (request) request.error = errorText;
      browserEvents.push(`network failed: ${errorText}${canceled ? ' (canceled)' : ''}`);
    });
    cdp.on('Network.responseReceived', ({ requestId, response }) => {
      if (response.status >= 400) browserEvents.push(`HTTP ${response.status}: ${response.url}`);
    });
    cdp.on('Network.requestWillBeSent', ({ requestId, request }) => {
      if (request.url.includes('/api/games')) apiRequests.set(requestId, { url: request.url, method: request.method, status: 'pending', loadingFinished: false });
    });
    cdp.on('Network.responseReceived', ({ requestId, response }) => {
      const request = apiRequests.get(requestId);
      if (request) request.status = response.status;
    });
    cdp.on('Network.loadingFailed', ({ requestId, errorText }) => {
      const request = apiRequests.get(requestId);
      if (request) request.error = errorText;
    });
    cdp.on('Network.loadingFinished', ({ requestId }) => {
      const request = apiRequests.get(requestId);
      if (request) request.loadingFinished = true;
    });
    await cdp.send('Page.navigate', { url: angularUrl }, sessionId);
    let loaded;
    try { loaded = await waitFor(cdp, sessionId, (state) => state.setup && state.mode.includes('서버 연결'), 'Angular 서버 모드 화면', 30_000); }
    catch (error) {
      const state = await evaluate(cdp, sessionId, pageSnapshot);
      throw new Error(`${error.message}; browser events: ${JSON.stringify(browserEvents.slice(-20))}; requests: ${JSON.stringify([...apiRequests.values()])}; stderr: ${browserStderr.trim()}; details: ${JSON.stringify(state)}`);
    }
    if (!loaded.url.includes('api=server')) throw new Error(`화면이 서버 모드 URL에서 열리지 않았습니다: ${loaded.url}`);

    await fillVisibleInput(cdp, sessionId, '#team-name-0', teamNames[0]);
    await fillVisibleInput(cdp, sessionId, '#team-name-1', teamNames[1]);
    await fillVisibleInput(cdp, sessionId, '.participant-input-row input', participants[0], 0);
    await fillVisibleInput(cdp, sessionId, '.participant-input-row input', participants[1], 1);
    await clickVisible(cdp, sessionId, '.segmented button');
    const setup = await evaluate(cdp, sessionId, `(() => ({
      names: [...document.querySelectorAll('.team-name-input')].map((input) => input.value),
      pieceCount: document.querySelector('.segmented button[aria-pressed="true"]')?.innerText.trim()
    }))()`);
    if (JSON.stringify(setup.names) !== JSON.stringify(teamNames) || !setup.pieceCount.startsWith('2')) {
      throw new Error(`두 팀/말 2개 설정 확인에 실패했습니다: ${JSON.stringify(setup)}`);
    }
    await clickVisible(cdp, sessionId, '.start-button');
    let gameBoard;
    try { gameBoard = await waitFor(cdp, sessionId, (state) => !state.setup && (!!state.throwButton || !!state.error), '서버 경기판', 30_000); }
    catch (error) {
      const state = await evaluate(cdp, sessionId, pageSnapshot);
      throw new Error(`${error.message}; browser events: ${JSON.stringify(browserEvents.slice(-20))}; browser API requests: ${JSON.stringify([...apiRequests.values()])}; setup form: ${JSON.stringify(state)}`);
    }
    if (gameBoard.error) throw new Error(`경기 생성 요청 실패: ${gameBoard.error}`);
    if (gameBoard.setup) throw new Error(`경기 시작 컨트롤 입력 후에도 설정 화면에 머물렀습니다: ${JSON.stringify({ ...gameBoard, setup })}`);

    const movesPerDestinationByTeam = [new Map(), new Map()];
    let actions = 0;
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline && actions < maxActions) {
      let state = await evaluate(cdp, sessionId, pageSnapshot);
      if (state.error) throw new Error(`게임 화면 오류: ${state.error}`);
      if (state.winnerPanel) {
        const expected = state.progress.find((team) => team.name === state.winner);
        if (state.heading !== '경기 종료' || !teamNames.includes(state.winner)) {
          throw new Error(`FINISHED 승자 화면이 예상과 다릅니다: ${JSON.stringify(state)}`);
        }
        if (!expected || !expected.value.startsWith('2 / 2')) {
          throw new Error(`승리 팀 완주 진행률이 2 / 2가 아닙니다: ${JSON.stringify(state.progress)}`);
        }
        if (state.progress.length !== 2 || teamNames.some((name) => !state.progress.some((team) => team.name === name))) {
          throw new Error(`두 팀 진행률이 모두 렌더링되지 않았습니다: ${JSON.stringify(state.progress)}`);
        }
        console.log(`PASS A12 browser E2E: ${state.winner} 승리, FINISHED 패널 표시, 승리 팀 2/2 완주, 두 팀 진행률 표시`);
        console.log(`Actions: ${actions}; Browser: ${version.Browser}; URL: ${state.url}`);
        return;
      }
      if (state.noMoves) throw new Error(`선택한 결과에 화면상 이동 후보가 없습니다: ${state.noMoves}`);

      if (state.teamOrderResultVisible && state.teamOrderStartButton) {
        await clickVisible(cdp, sessionId, '.team-order-result button');
        actions++;
        await waitFor(cdp, sessionId, (next) => !!next.error || !next.teamOrderResultVisible, '순서 정하기 결과 확인 후 본경기 시작', 3000);
        continue;
      }

      if (state.readyPrompt) {
        await clickVisible(cdp, sessionId, '.ready-prompt button');
        actions++;
        await waitFor(cdp, sessionId, (next) => !!next.error || (!!next.throwButton && !next.throwButton.disabled), '준비 확인 후 던지기 활성화', 3000);
        continue;
      }

      if (state.destinations.length) {
        const teamIndex = state.turnColor === 'red' ? 1 : 0;
        const counts = movesPerDestinationByTeam[teamIndex];
        const previous = state;
        const choseDeparture = state.destinationChooserVisible && state.destinationChoices.length > 0;
        if (choseDeparture) {
          const options = state.destinationChoices.map((choice) => ({ ...choice, count: counts.get(choice.text) ?? 0 }));
          const selected = options.sort((a, b) => a.count - b.count || a.index - b.index)[0];
          await clickVisible(cdp, sessionId, '.destination-choice-button', selected.index);
          counts.set(selected.text, selected.count + 1);
        } else {
          const options = state.destinations.map((destination) => ({ ...destination, count: counts.get(destination.label) ?? 0 }));
          const selected = options.find((destination) => destination.finishes)
            ?? options.sort((a, b) => a.count - b.count || a.index - b.index)[0];
          await clickVisible(cdp, sessionId, `.board g[role="button"][data-destination="${selected.space}"]`);
          counts.set(selected.label, selected.count + 1);
        }
        actions++;
        await waitFor(cdp, sessionId, (next) =>
          !!next.error || next.winnerPanel !== previous.winnerPanel || (choseDeparture
            ? !next.destinationChooserVisible : next.destinationChooserVisible || next.destinations.length === 0),
        '보드 목적지 클릭 후 API 이동 반영', 10_000);
        continue;
      }

      if (state.results.length) {
        const selectedIndex = state.results.findIndex((result) => result.selected);
        if (selectedIndex < 0) {
          await clickVisible(cdp, sessionId, '.result-chip', 0);
          actions++;
          await waitFor(cdp, sessionId, (next) => next.destinations.length > 0 || !!next.noMoves || !!next.error, '결과 보드 목적지 강조', 10_000);
        } else {
          await sleep(100);
        }
        continue;
      }

      if (state.throwButton && !state.throwButton.disabled) {
        const previous = state;
        await clickVisible(cdp, sessionId, '.throw-button');
        actions++;
        await waitFor(cdp, sessionId, (next) =>
          next.results.length > 0 ||
          next.teamOrderThrowCount !== previous.teamOrderThrowCount ||
          next.teamOrderResultVisible !== previous.teamOrderResultVisible ||
          (next.extraThrowActive && (!previous.extraThrowActive || previous.throwButton?.disabled || previous.throwButton?.text.includes('결과 확인 중')) ) ||
          !!next.error,
        '던지기 결과', 10_000);
        continue;
      }

      await sleep(100);
    }
    const finalState = await evaluate(cdp, sessionId, pageSnapshot);
    throw new Error(`완주 전 실행 한도에 도달했습니다 (actions=${actions}): ${JSON.stringify(finalState)}`);
  } finally {
    if (cdp) await cdp.close().catch(() => {});
    if (browser && browser.exitCode === null) {
      browser.kill();
      await Promise.race([new Promise((resolve) => browser.once('exit', resolve)), sleep(3000)]);
    }
    await rm(profile, { recursive: true, force: true }).catch(() => {});
  }
}

main().catch((error) => {
  console.error(`FAIL A12 browser E2E: ${error.message}`);
  console.error('Prerequisites: Spring API on port 8080 and Angular dev server on port 4200 (?api=server).');
  process.exitCode = 1;
});
