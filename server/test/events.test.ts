import assert from 'node:assert/strict';
import { EventEmitter, once } from 'node:events';
import type { ServerResponse } from 'node:http';
import { createEvents } from '../src/events.ts';
import type { MemoTask } from '../src/tasks.ts';
import { copyFileSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { get, type IncomingMessage } from 'node:http';
import { createConnection, type AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test, type TestContext } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { tokenDigest } from '../src/config.ts';
import { createApi } from '../src/http.ts';
import { createOrcaWrite } from '../src/orca-write.ts';
import { clearReadCache } from '../src/orca.ts';

const headers = { Authorization: 'Bearer events-test' };
const pollIntervalMs = 60;

async function until(condition: () => boolean) {
  const deadline = performance.now() + 3000;
  while (!condition()) {
    assert.ok(performance.now() < deadline, 'timed out waiting for SSE or fixture CLI');
    await delay(10);
  }
}

async function fixture(t: TestContext, requestTimeoutMs?: number, interval = pollIntervalMs) {
  const dir = mkdtempSync(join(tmpdir(), 'orca-events-'));
  const bin = join(dir, 'orca');
  copyFileSync(new URL('./fixtures/orca', import.meta.url), bin);
  writeFileSync(bin + '.calls', '');
  const tasksFile = join(dir, 'tasks.json');
  const pcTabs = new Map<string, string[]>();
  const tabReads: string[][] = [];
  const write = { ...createOrcaWrite(join(dir, 'missing-device')), async tabs(worktrees: string[]) {
    tabReads.push(worktrees);
    return new Map(worktrees.flatMap(worktree => pcTabs.has(worktree) ? [[worktree, pcTabs.get(worktree)!] as const] : []));
  } };
  const server = createApi({ orcaBin: bin, digest: tokenDigest('events-test'), summaryId: 'daily',
    pollIntervalMs: interval, keepaliveIntervalMs: 20, tasksFile, write }, requestTimeoutMs);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => {
    if (server.listening) {
      const closed = once(server, 'close');
      server.close();
      server.closeAllConnections();
      await closed;
    }
    rmSync(dir, { recursive: true, force: true });
  });
  const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/events`;
  async function connect() {
    const [response] = await once(get(url, { headers }), 'response') as [IncomingMessage];
    assert.equal(response.statusCode, 200);
    const frames: string[] = [];
    let pending = '';
    response.setEncoding('utf8');
    response.on('data', chunk => {
      const parts = (pending + chunk).split('\n\n');
      pending = parts.pop()!;
      frames.push(...parts);
    });
    await until(() => frames.length > 0);
    assert.match(frames[0], /^event: ready\ndata: \{"at":\d+\}$/);
    return { response, frames };
  }
  return { bin, server, url, connect, tasksFile, pcTabs, tabReads, calls: () => readFileSync(bin + '.calls', 'utf8') };
}

test('events authenticates before checking GET and runs no CLI without subscribers', async t => {
  const { url, calls } = await fixture(t);
  for (const options of [{}, { headers: { Authorization: 'Bearer wrong' } }]) {
    const response = await fetch(url, options);
    assert.equal(response.status, 401);
    assert.deepEqual(await response.json(), { error: 'unauthorized' });
  }
  const response = await fetch(url, { headers, method: 'POST' });
  assert.equal(response.status, 405);
  assert.equal(response.headers.get('allow'), 'GET');
  await delay(2 * pollIntervalMs);
  assert.equal(calls(), '');
});

test('ready and ping use SSE framing and outlive the ordinary request deadline', async t => {
  const { connect } = await fixture(t, 1);
  const { response, frames } = await connect();
  assert.equal(response.headers['content-type'], 'text/event-stream; charset=utf-8');
  assert.equal(response.headers['cache-control'], 'no-cache, no-transform');
  assert.equal(response.headers.connection, 'keep-alive');
  assert.equal(response.headers['x-accel-buffering'], 'no');
  await until(() => frames.includes(': ping'));
  assert.ok(frames.slice(1).every(frame => frame === ': ping'));
});

test('a six-bot poll uses at most three CLI slots and a foreground item read can still finish', async t => {
  const { connect, bin, calls, url } = await fixture(t);
  const bots = Array.from({ length: 6 }, (_, i) => ({ id: String(i), name: `bot${i}` }));
  writeFileSync(bin, `#!/bin/sh
printf '+ %s\\n' "$*" >> "$0.calls"
trap 'printf "%s\\n" "- $*" >> "$0.calls"' 0
case "$*" in
  'bot list --json') result='${JSON.stringify({ bots })}' ;;
  'worktree ps --json') result='{"worktrees":[]}' ;;
  *' --all '*) result='{"items":[{"uid":"item","number":7}]}' ;;
  'bot item show --id=item --json') result='{"item":{"number":7,"title":"fixture","owner":{"botId":"0"}}}' ;;
  *)
    while [ ! -f "$0.release" ]; do sleep 0.02; done
    case "$1 $2" in
      'bot item') result='{"items":[]}' ;;
      'bot chats') result='{"chats":[]}' ;;
      'automations runs') result='{"runs":[]}' ;;
      *) exit 1 ;;
    esac ;;
esac
printf '{"ok":true,"result":%s}\\n' "$result"
`);
  await connect();
  await until(() => calls().includes('+ bot item list'));
  const response = await fetch(new URL('/api/items/bot0/7', url), { headers, signal: AbortSignal.timeout(2000) });
  assert.equal(response.status, 200);
  assert.equal((await response.json()).title, 'fixture');
  writeFileSync(bin + '.release', '');
  await until(() => calls().split('+ automations runs').length > 2);

  const log = calls();
  for (const bot of bots) {
    assert.ok(log.includes(`- bot item list --bot=${bot.name} --limit 100 --json`));
    assert.ok(log.includes(`- bot chats --bot=${bot.name} --json`));
  }
  let active = 0;
  for (const line of log.trimEnd().split('\n')) {
    if (line.includes(' --all ') || line.includes('bot item show')) continue; // Foreground item read.
    active += line.startsWith('+') ? 1 : -1;
    assert.ok(active <= 3, `poll occupied ${active} CLI slots at ${line}`);
  }
});

test('one poller broadcasts only changed fields and retains good values across CLI failures', async t => {
  const { connect, bin, calls, tasksFile } = await fixture(t);
  const first = await connect();
  const second = await connect();
  const polls = () => calls().split('automations runs').length - 1;
  await until(() => polls() >= 3);
  const changes = (frames: string[]) => frames.filter(frame => frame !== ': ping').slice(1);
  let count = 0;
  async function expectChange(items: boolean, summary: boolean, bots: boolean, board = items, memoTasks = false) {
    count++;
    for (const { frames } of [first, second]) {
      await until(() => changes(frames).length >= count);
      const frame = changes(frames)[count - 1];
      assert.match(frame, /^event: change\ndata: /);
      const { at, ...flags } = JSON.parse(frame.split('\ndata: ')[1]);
      assert.ok(Number.isSafeInteger(at));
      assert.deepEqual(flags, { items, summary, bots, board, memoTasks, chats: false });
    }
  }
  assert.equal(changes(first.frames).length, 0);
  assert.equal(changes(second.frames).length, 0);
  assert.equal(calls().split('worktree ps').length - 1, 1);
  writeFileSync(bin + '.items-result', JSON.stringify({ items: [{ number: 2, status: 'needs_you', lastActivityAt: 201 }] }));
  await expectChange(true, false, false);

  writeFileSync(bin + '.fail-chats', '');
  writeFileSync(bin + '.runs-result', 'invalid JSON');
  clearReadCache();
  const before = polls();
  await until(() => polls() >= before + 3);
  assert.equal(changes(first.frames).length, count);
  rmSync(bin + '.fail-chats');
  writeFileSync(bin + '.runs-result', JSON.stringify({ runs: [
    { trigger: 'scheduled', status: 'completed', scheduledFor: 301, outputSnapshot: { content: '更新' } }
  ] }));
  await expectChange(false, true, false);

  writeFileSync(bin + '.chats-result', JSON.stringify({ chats: [{ lastActivityAt: 300, lastSaid: '新しい返答' }] }));
  clearReadCache();
  await expectChange(false, false, true);
  writeFileSync(bin + '.items-result', '{"items":[]}');
  await expectChange(true, false, true);
  for (const [status, title] of [['planned', '準備'], ['in_progress', '準備'], ['in_progress', '実装']]) {
    writeFileSync(bin + '.items-result', JSON.stringify({ items: [{ number: 3, status, title }] }));
    await expectChange(false, false, false, true);
  }
  writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{ bot: 'メインBot', agents: [{ state: 'working' }] }] }));
  clearReadCache();
  await expectChange(false, false, true);
  // A task written by the bot itself is picked up by the poll and also flags board.
  writeFileSync(tasksFile, JSON.stringify({ version: 1, tasks: [{ id: 'a', title: 'Botが追加', done: false, createdAt: 1 }] }));
  await expectChange(false, false, false, true, true);
  // Assigning a bot alone is a change too.
  writeFileSync(tasksFile, JSON.stringify({ version: 1, tasks: [{ id: 'a', title: 'Botが追加', done: false, createdAt: 1, bot: 'メインBot' }] }));
  await expectChange(false, false, false, true, true);
  // A completion alone, with no open item changing, flags board.
  writeFileSync(bin + '.done-result', JSON.stringify({ items: [{ number: 12, closedAt: 5, lastEventId: 'e9' }] }));
  await expectChange(false, false, false, true);
  writeFileSync(tasksFile, '{broken');
  const unchanged = polls();
  await until(() => polls() >= unchanged + 2);
  assert.equal(changes(first.frames).length, count);
  assert.deepEqual(changes(first.frames), changes(second.frames));
});

test('events detect session and title changes while the bot remains working', async t => {
  const { connect, bin, calls } = await fixture(t);
  function setSessions(chatIds: string[], title: string) {
    writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{
      bot: 'メインBot', botHome: true,
      agents: chatIds.map(orcaSessionId => ({ state: 'working', orcaSessionId, taskTitle: title }))
    }] }));
    clearReadCache();
  }
  const polls = () => calls().split('automations runs').length - 1;
  setSessions(['first'], 'Read');
  const { frames } = await connect();
  await until(() => polls() >= 3);
  const changes = () => frames.filter(frame => frame.startsWith('event: change'));
  setSessions(['first', 'second'], 'Read');
  await until(() => changes().length >= 1);
  setSessions(['second', 'first'], 'Read');
  const before = polls();
  await until(() => polls() >= before + 3);
  assert.equal(changes().length, 1);
  setSessions(['first', 'second'], 'Edit');
  await until(() => changes().length >= 2);
  setSessions(['second'], 'Edit');
  await until(() => changes().length >= 3);
  writeFileSync(bin + '.fail-chats', '');
  setSessions(['second'], 'Read');
  const failed = polls();
  await until(() => polls() >= failed + 3);
  assert.equal(changes().length, 3);
  rmSync(bin + '.fail-chats');
  clearReadCache();
  await until(() => changes().length >= 4);
  assert.deepEqual(changes().map(frame => {
    const { bots, board } = JSON.parse(frame.split('\ndata: ')[1]);
    return { bots, board };
  }), [
    { bots: true, board: false }, { bots: false, board: true },
    { bots: true, board: false }, { bots: false, board: true }
  ]);
});

test('events use the board title and order for running chats without another listing', async t => {
  const { connect, bin, calls, url } = await fixture(t);
  function setPs(chatIds: string[], taskTitle: string) {
    writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{
      bot: 'メインBot', botHome: true,
      agents: chatIds.map(id => ({ state: 'working', orcaSessionId: id, taskTitle }))
    }] }));
    clearReadCache();
  }
  function setTitle(title: string) {
    writeFileSync(bin + '.chats-result', JSON.stringify({ chats: [
      { id: 'a', title, lastActivityAt: 1 }, { id: 'b', title: 'fixed', lastActivityAt: 2 }
    ] }));
    clearReadCache();
  }
  setPs(['b', 'a'], 'fallback');
  setTitle('before');
  const { frames } = await connect();
  const polls = () => calls().split('automations runs').length - 1;
  await until(() => polls() >= 3);
  const before = polls();
  setPs(['a', 'b'], 'different fallback');
  await until(() => polls() >= before + 3);
  assert.equal(frames.filter(frame => frame.startsWith('event: change')).length, 0);
  setTitle('after');
  await until(() => frames.some(frame => frame.includes('"board":true')));
  const changes = frames.filter(frame => frame.startsWith('event: change'));
  assert.equal(changes.length, 1);
  assert.match(changes[0], /"bots":false,"board":true/);
  assert.ok(calls().split('bot chats --bot=メインBot --json').length - 1 <= polls());
  setPs(['b', 'a'], 'different fallback');
  const board = await fetch(new URL('/api/board', url), { headers }).then(response => response.json());
  assert.deepEqual(board.sessions.map((session: { chatId: string; title: string }) =>
    [session.chatId, session.title]), [['a', 'after'], ['b', 'fixed']]);
});

test('one failed bot does not erase board titles or hide another bot rename', async t => {
  const { connect, bin, calls } = await fixture(t);
  writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [
    { bot: 'メインBot', botHome: true, agents: [{ state: 'working', orcaSessionId: 'new', taskTitle: 'ps A' }] },
    { bot: '専門Bot', botHome: true, agents: [{ state: 'working', orcaSessionId: 'other', taskTitle: 'ps B' }] },
  ] }));
  function rename(title: string) {
    writeFileSync(bin + '.other-chats-result', JSON.stringify({ chats: [{ id: 'other', title }] }));
    clearReadCache();
  }
  const polls = () => calls().split('automations runs').length - 1;
  rename('before');
  const { frames } = await connect();
  const changes = () => frames.filter(frame => frame.startsWith('event: change'));
  await until(() => polls() >= 3);

  writeFileSync(bin + '.fail-chats', '');
  clearReadCache();
  const failure = polls();
  await until(() => polls() >= failure + 3);
  assert.equal(changes().length, 0, 'failure alone must not replace board titles');

  rename('after');
  await until(() => changes().length === 1);
  assert.match(changes()[0], /"bots":false,"board":true/);
  const renamed = polls();
  await until(() => polls() >= renamed + 3);
  assert.equal(changes().length, 1);

  rmSync(bin + '.fail-chats');
  clearReadCache();
  const recovered = polls();
  await until(() => polls() >= recovered + 3);
  assert.equal(changes().length, 1, 'recovery with the same data must not notify again');
});

test('first and second worker renames affect the bot and board separately', async t => {
  const { connect, bin, calls } = await fixture(t);
  function workers(first: string, second: string) {
    writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{
      bot: 'メインBot', botHome: false,
      agents: [first, second].map(taskTitle => ({ state: 'working', taskTitle }))
    }] }));
    clearReadCache();
  }
  workers('first', 'second');
  const { frames } = await connect();
  await until(() => calls().split('automations runs').length >= 4);
  workers('new first', 'second');
  await until(() => frames.some(frame => frame.includes('"bots":true,"board":false')));
  workers('new first', 'new second');
  await until(() => frames.some(frame => frame.includes('"bots":false,"board":true')));
  assert.equal(frames.filter(frame => frame.startsWith('event: change')).length, 2);
});

test('an in-flight poll cannot roll back an immediate task notification', async t => {
  const { bin } = await fixture(t);
  const polling = Promise.withResolvers<void>();
  const stale = Promise.withResolvers<MemoTask[]>();
  const newerPoll = Promise.withResolvers<void>();
  const hold = Promise.withResolvers<MemoTask[]>();
  let reads = 0;
  const task = { id: 'a', title: 'new', done: false, createdAt: 1 };
  const events = createEvents(bin, undefined, 3000, async () => {
    switch (++reads) {
      case 1: return [];
      case 2: polling.resolve(); return stale.promise;
      case 3: return [task]; // The read following a successful write.
      default: newerPoll.resolve(); return hold.promise;
    }
  }, 20);
  const frames: string[] = [];
  const response = Object.assign(new EventEmitter(), {
    setTimeout() {}, writeHead() {}, end() {}, write(frame: string) { frames.push(frame); return true; }
  });
  t.after(() => { events.close(); hold.resolve([task]); });
  events.subscribe(response as unknown as ServerResponse);
  await polling.promise;
  await events.tasksChanged();
  stale.resolve([]);
  await newerPoll.promise;
  assert.equal(frames.filter(frame => frame.includes('"memoTasks":true')).length, 1);
});

test('a task write notifies connected clients before the next poll', async t => {
  const { connect, server, calls } = await fixture(t, undefined, 60_000);
  const { frames } = await connect();
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  await until(() => calls().includes('automations runs'));
  await delay(200); // Let the first poll record its baseline; the next one is a minute away.
  const response = await fetch(base + '/api/tasks', {
    method: 'POST', headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify({ title: '即時' })
  });
  assert.equal(response.status, 201);
  await until(() => frames.some(frame => frame.startsWith('event: change')));
  const { at, ...flags } = JSON.parse(frames.find(frame => frame.startsWith('event: change'))!.split('\ndata: ')[1]);
  assert.ok(Number.isSafeInteger(at));
  assert.deepEqual(flags, { items: false, summary: false, bots: false, board: true, memoTasks: true, chats: false });
});

test('eight clients share the poller and a disconnected slot can be reused', async t => {
  const { connect, bin, url, calls, server } = await fixture(t);
  writeFileSync(bin + '.slow-ps', '');
  const released = new Promise<void>(resolve => server.once('request', (_, res) => res.once('close', resolve)));
  const first = await connect();
  await Promise.all(Array.from({ length: 7 }, connect));
  const response = await fetch(url, { headers });
  assert.equal(response.status, 503);
  assert.deepEqual(await response.json(), { error: 'too_many_connections',
    message: 'リアルタイム通知の接続数が上限に達しています。' });
  first.response.destroy();
  await released;
  await connect();
  await until(() => existsSync(bin + '.ps-pid'));
  assert.equal(calls().split('automations runs').length - 1, 1);
});

for (const end of ['disconnect', 'server.close'] as const) {
  test(`${end} stops active CLI reads and all further polling`, { timeout: 5000 }, async t => {
    const { connect, bin, server, calls } = await fixture(t);
    writeFileSync(bin + '.slow-ps', '');
    const { response } = await connect();
    await until(() => existsSync(bin + '.ps-pid'));
    const pid = Number(readFileSync(bin + '.ps-pid', 'utf8'));
    const closed = once(response, 'close');
    if (end === 'disconnect') response.destroy();
    else await new Promise<void>(resolve => server.close(() => resolve()));
    await closed;
    await until(() => {
      try { process.kill(pid, 0); return false; }
      catch (error) { return (error as NodeJS.ErrnoException).code === 'ESRCH'; }
    });
    const stopped = calls();
    await delay(3 * pollIntervalMs);
    assert.equal(calls(), stopped);
    if (end === 'disconnect') await new Promise<void>(resolve => server.close(() => resolve()));
  });
}

test('server.close drains SSE to a half-open peer and logs only the route', { timeout: 3000 }, async t => {
  const { server } = await fixture(t);
  const log = t.mock.method(console, 'log', () => {});
  const socket = createConnection({ host: '127.0.0.1', port: (server.address() as AddressInfo).port, allowHalfOpen: true });
  t.after(() => socket.destroy());
  socket.write('GET /api/events?private-query HTTP/1.1\r\nHost: localhost\r\n' +
    `Authorization: ${headers.Authorization}\r\n\r\n`);
  let body = '';
  socket.on('data', chunk => { body += chunk; });
  await until(() => body.includes('event: ready'));
  const ended = once(socket, 'end');
  await new Promise<void>(resolve => server.close(() => resolve()));
  await ended;
  assert.ok(body.endsWith('0\r\n\r\n'));
  assert.equal(log.mock.callCount(), 1);
  assert.match(log.mock.calls[0].arguments[0], /^"\/api\/events" 200 \d+ms$/);
});

test('opening or closing a PC tab alone flags only chats, once, from the existing poll', async t => {
  const { connect, bin, calls, pcTabs, tabReads } = await fixture(t);
  writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{ bot: 'メインBot', botHome: true, worktreeId: 'home', agents: [] }] }));
  pcTabs.set('home', ['a']);
  const { frames } = await connect();
  const polls = () => calls().split('automations runs').length - 1;
  const changes = () => frames.filter(frame => frame.startsWith('event: change'));
  await until(() => polls() >= 3);
  assert.equal(changes().length, 0);
  pcTabs.set('home', ['a', 'b']);
  await until(() => changes().length >= 1);
  const settled = polls();
  await until(() => polls() >= settled + 3);
  assert.equal(changes().length, 1);
  const { at, ...flags } = JSON.parse(changes()[0].split('\ndata: ')[1]);
  assert.ok(Number.isSafeInteger(at));
  assert.deepEqual(flags, { items: false, summary: false, bots: false, board: false, memoTasks: false, chats: true });
  // One batched tab read per poll, for the bot homes only, and no extra CLI command.
  assert.ok(tabReads.length >= 4 && tabReads.every(read => read.length === 1 && read[0] === 'home'));
  assert.ok(!calls().includes('agent list') && !calls().includes('session'));
});
