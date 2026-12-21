import assert from 'node:assert/strict';
import childProcess, { fork, ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, utimesSync, writeFileSync } from 'node:fs';
import { Agent, request } from 'node:http';
import { syncBuiltinESMExports } from 'node:module';
import type { AddressInfo } from 'node:net';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
import { PassThrough } from 'node:stream';
import { after, before, beforeEach, test, type TestContext } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createChatImages } from '../src/chat-images.ts';
import { readConfig } from '../src/config.ts';
import { createApi } from '../src/http.ts';
import { clearReadCache, createOrca, OrcaError } from '../src/orca.ts';
import { createOrcaWrite, OrcaWriteError, type OrcaWrite } from '../src/orca-write.ts';

const orcaBin = fileURLToPath(new URL('./fixtures/orca', import.meta.url));
const token = 'test-token';
const bot = encodeURIComponent('メインBot');
const other = encodeURIComponent('専門Bot');
const chat = '12345678-abcd-1234-abcd-123456789abc';
const unrelatedChat = '00000000-0000-0000-0000-000000000000';
const messages = `/api/bots/${bot}/chats/${chat}/messages`;
const chats = `/api/bots/${bot}/chats`;
const openChat = 'abcdef00-abcd-1234-abcd-123456789abc';
const openMessages = `/api/bots/${other}/chats/${openChat}/messages`;
const answer = `/api/items/${bot}/7/answer`;

let tokenDir: string;
before(() => {
  tokenDir = mkdtempSync(join(tmpdir(), 'orca-bot-remote-api-test-'));
  writeFileSync(join(tokenDir, 'token'), token, { mode: 0o600 });
});
after(() => rmSync(tokenDir, { recursive: true }));
beforeEach(clearReadCache);

function recordOrcaCalls(t: TestContext) {
  const dir = mkdtempSync(join(tokenDir, 'orca-'));
  const bin = join(dir, 'orca');
  copyFileSync(orcaBin, bin);
  writeFileSync(`${bin}.calls`, '');
  t.after(() => rmSync(dir, { recursive: true }));
  return { bin, calls: () => readFileSync(`${bin}.calls`, 'utf8').trim().split('\n') };
}

async function listenApi(t: TestContext, summaryId?: string, bin = orcaBin, requestTimeoutMs?: number,
  // Never reach the developer's real Orca pairing from tests.
  write: OrcaWrite = createOrcaWrite(join(tokenDir, 'missing-device')), chatImages?: ReturnType<typeof createChatImages>) {
  const config = readConfig({
    HOST: '100.113.115.59', TOKEN_FILE: join(tokenDir, 'token'),
    ORCA_BIN: bin, SUMMARY_AUTOMATION_ID: summaryId
  });
  const server = createApi({ ...config, write, chatImages, tasksFile: join(tokenDir, 'missing', 'tasks.json') }, requestTimeoutMs);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => {
    server.close();
    server.closeAllConnections();
    await once(server, 'close');
  });
  return server;
}

async function openApi(t: TestContext, summaryId?: string, bin = orcaBin, requestTimeoutMs?: number) {
  const server = await listenApi(t, summaryId, bin, requestTimeoutMs);
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return async (path: string, status = 200, authorization: string | null = `Bearer ${token}`, method = 'GET') => {
    const response = await fetch(base + path, {
      method, headers: authorization === null ? {} : { Authorization: authorization }
    });
    assert.equal(response.status, status, path);
    assert.equal(response.headers.get('content-type'), 'application/json; charset=utf-8');
    if (status === 405) assert.equal(response.headers.get('allow'), 'GET');
    return response.json();
  };
}

const slowItemCalls = [
  'bot list --json',
  'bot item list --bot=メインBot --all --limit 100 --json',
  'bot item list --bot=メインBot --all --limit 100 --cursor 400:1 --json'
];

test('health は CLI を起動せず認証済み GET にだけ応答する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  assert.deepEqual(await get('/api/health'), { ok: true });
  assert.deepEqual(await get('/api/health', 401, null), { error: 'unauthorized' });
  assert.deepEqual(await get('/api/health', 401, 'Bearer wrong', 'POST'), { error: 'unauthorized' });
  assert.equal((await get('/api/health', 405, `Bearer ${token}`, 'POST')).error, 'bad_request');
  assert.deepEqual(calls(), ['']);
});

function readPids(bin: string) {
  const pids = readFileSync(`${bin}.pids`, 'utf8').trim().split(' ').map(Number);
  assert.equal(pids.length, 2);
  assert.ok(pids.every(pid => Number.isInteger(pid) && pid > 1));
  return pids;
}

async function waitForPids(bin: string) {
  const deadline = performance.now() + 2000;
  while (!existsSync(`${bin}.pids`)) {
    assert.ok(performance.now() < deadline, 'CLI の親と子が起動しませんでした');
    await delay(10);
  }
  return readPids(bin);
}

async function assertProcessesStopped(pids: number[]) {
  for (const pid of pids) {
    const deadline = performance.now() + 500;
    while (true) {
      try {
        process.kill(pid, 0);
      } catch (error) {
        assert.equal((error as NodeJS.ErrnoException).code, 'ESRCH');
        break;
      }
      assert.ok(performance.now() < deadline, `CLI の PID ${pid} が残っています`);
      await delay(10);
    }
  }
}

function isolatedHome(t: TestContext) {
  const testHome = mkdtempSync(join(tokenDir, 'home-'));
  const home = process.env.HOME;
  process.env.HOME = testHome;
  t.after(() => {
    if (home === undefined) delete process.env.HOME;
    else process.env.HOME = home;
  });
  return testHome;
}

test('Bot 一覧は判断待ちの全ページ、ID が一致するマスコット、最新の開いたチャットを返す', async t => {
  const testHome = isolatedHome(t);
  const get = await openApi(t);
  const expected = { bots: [
    { id: 'main', name: 'メインBot', specialty: '総合', paused: false, needsYou: 2,
      avatar: null as string | null, lastActivityAt: 300, lastSaid: '回答', working: false, activeWork: null },
    { id: 'other', name: '専門Bot', specialty: null, paused: true, needsYou: 1,
      avatar: null, lastActivityAt: null, lastSaid: null, working: false, activeWork: null }
  ] };
  assert.deepEqual(await get('/api/bots'), expected);
  for (const [dir, metadata] of [
    ['unrelated-folder', '{"id":"main","avatar":"mascot:A1"}'],
    ['main', '{"id":"other","avatar":"upload:private-path"}'],
    ['broken', '{']
  ]) {
    const path = join(testHome, '.orca', 'bots', dir);
    mkdirSync(path, { recursive: true });
    writeFileSync(join(path, 'bot.json'), metadata);
  }
  expected.bots[0].avatar = 'mascot:A1';
  assert.deepEqual(await get('/api/bots'), expected);
});

test('秘書ボードは認証とメソッドを検査し、アクセスログにはパスだけを記録する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  const log = t.mock.method(console, 'log', () => {});
  assert.deepEqual(await get('/api/board', 401, null), { error: 'unauthorized' });
  assert.deepEqual(await get('/api/board', 401, 'Bearer wrong', 'POST'), { error: 'unauthorized' });
  assert.equal((await get('/api/board?private', 405, undefined, 'POST')).error, 'bad_request');
  assert.match(log.mock.calls.at(-1)!.arguments[0], /^"\/api\/board" 405 \d+ms$/);
  assert.deepEqual(calls(), ['']);
});

test('秘書ボードはボット・稼働中セッション・全ページの優先順タスクを同じ読み取りで返す', async t => {
  const mascotDir = join(isolatedHome(t), '.orca', 'bots', 'main');
  mkdirSync(mascotDir, { recursive: true });
  writeFileSync(join(mascotDir, 'bot.json'), '{"id":"main","avatar":"mascot:A1"}');
  const { bin, calls } = recordOrcaCalls(t);
  const main = { bot: 'メインBot', avatar: 'mascot:A1' };
  const other = { bot: '専門Bot', avatar: null };
  writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [
    { bot: main.bot, agents: [{ state: 'working', taskTitle: '担当\n作業', toolName: 'execute' }] },
    { bot: main.bot, botHome: true, agents: [
      { state: 'running', orcaSessionId: 'new', taskTitle: '予備' },
      { state: 'done', orcaSessionId: 'old' }
    ] },
    { bot: other.bot, botHome: true, agents: [
      { mainAgent: { state: 'working' }, orcaSessionId: 'running', conversationName: '別の会話', toolName: 'read' }
    ] }
  ] }));
  const now = Date.now();
  writeFileSync(bin + '.done-result', JSON.stringify({ items: [
    { uid: 'done-3', number: 3, title: '古い', status: 'done', closedAt: now - 49 * 3600_000, closeNote: '古い結果' },
    { uid: 'done-4', number: 4, title: '終わった', status: 'done', closedAt: now - 1000, closeNote: '**結果**\n- 二行目 `x`', doneMeans: '目標' },
    { uid: 'done-8', number: 8, title: '直近', status: 'done', closedAt: now, doneMeans: '目標だけ', chat: { id: 'chat-8' }, lastEventId: 'e3' },
    { uid: 'done-5', number: 5, title: '記録なし', status: 'done', closedAt: now - 2000, doneMeans: '目標だけ' },
    { uid: 'done-9', number: 9, title: '時刻なし', status: 'done' }
  ] }));
  const get = await openApi(t, undefined, bin);
  const before = Date.now();
  const { updatedAt, bots, sessions, tasks, activity } = await get('/api/board');
  assert.deepEqual(activity.done.rows.map(row => [row.number, row.result, row.chatId]),
    [[8, '最後の コメント', 'chat-8'], [4, '結果 二行目 x', null], [5, null, null]]);
  assert.equal(activity.done.count, 3);
  assert.deepEqual([activity.waiting.count, activity.working.count], [2, 1]);
  assert.equal(activity.done.rows[0].bot, main.bot);
  assert.ok(Number.isSafeInteger(updatedAt) && updatedAt >= before && updatedAt <= Date.now());
  assert.deepEqual(bots, [
    { id: 'main', name: main.bot, avatar: main.avatar, working: true, activeWork: '担当 作業', needsYou: 1, paused: false },
    { id: 'other', name: other.bot, avatar: null, working: true, activeWork: '応答を作成中', needsYou: 1, paused: true }
  ]);
  assert.deepEqual(sessions, [
    { ...main, kind: 'worker', title: '担当 作業', tool: 'execute', chatId: null },
    { ...main, kind: 'chat', title: '会話', tool: null, chatId: 'new' },
    { ...other, kind: 'chat', title: '別の会話', tool: 'read', chatId: 'running' }
  ]);
  assert.deepEqual(tasks, [
    { ...other, number: 2, title: '確認', status: 'needs_you', chatId: null, lastActivityAt: 200, result: null },
    { ...main, number: 7, title: '判断待ち', status: 'needs_you', chatId: 'chat-7', lastActivityAt: 100, result: null },
    { ...main, number: 6, title: '進行中', status: 'in_progress', chatId: null, lastActivityAt: null, result: null },
    { ...main, number: 5, title: '予定', status: 'planned', chatId: null, lastActivityAt: 900, result: null }
  ]);
  assert.deepEqual(calls().filter(call => call.startsWith('bot item')).sort(), [
    'bot item list --bot=メインBot --limit 100 --json', 'bot item list --bot=メインBot --limit 100 --cursor 100:7 --json',
    'bot item list --bot=専門Bot --limit 100 --json', 'bot item list --bot=メインBot --status done --limit 50 --json',
    'bot item list --bot=専門Bot --status done --limit 50 --json', 'bot item show --id=done-5 --json', 'bot item show --id=done-8 --json'
  ].sort());
  clearReadCache();
  writeFileSync(bin + '.fail-chats', '');
  assert.equal((await get('/api/board')).sessions[1].title, '予備');
});

test('秘書ボードは同名ワーカーを含む20セッションと上位30項目を返し、判断待ちは全件数える', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(bin + '.ps-result', JSON.stringify({ worktrees: [{ bot: 'メインBot', agents:
    Array.from({ length: 25 }, () => ({ state: 'working', taskTitle: '同一作業' })) }] }));
  writeFileSync(bin + '.items-result', JSON.stringify({ items: Array.from({ length: 35 }, (_, i) =>
    ({ number: i + 1, title: '予定の確認', status: 'needs_you', lastActivityAt: i || null })) }));
  const get = await openApi(t, undefined, bin);
  const board = await get('/api/board');
  assert.equal(board.sessions.length, 20);
  assert.equal(board.bots[1].needsYou, 35);
  assert.deepEqual(board.tasks.map(row => row.lastActivityAt), [100, ...Array.from({ length: 29 }, (_, i) => 34 - i)]);
});

test('秘書ボードは worktree ps が失敗してもボットと項目を返す', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  writeFileSync(bin + '.fail-ps', '');
  const get = await openApi(t, undefined, bin);
  const { bots, sessions, tasks } = await get('/api/board');
  assert.deepEqual(bots.map(bot => [bot.working, bot.activeWork, bot.needsYou]), [[false, null, 1], [false, null, 1]]);
  assert.deepEqual(sessions, []);
  assert.equal(tasks.length, 4);
  assert.ok(!calls().some(call => call.startsWith('bot chats')));
});

test('最新のチャットを取得できなくても Bot と判断待ちの件数は返す', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.fail-chats`, '');
  const get = await openApi(t, undefined, bin);
  const { bots: [main] } = await get('/api/bots');
  assert.equal(main.id, 'main');
  assert.equal(main.needsYou, 2);
  assert.equal(main.lastActivityAt, null);
  assert.equal(main.lastSaid, null);
  await get(chats, 502);
});

test('最新チャットの応答形式が不正なら Bot 一覧のプレビューを空にする', async t => {
  const { bin } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  for (const result of [
    {},
    { chats: {} },
    { chats: [null] },
    { chats: [{ id: 'new', home: true, lastActivityAt: '300', lastSaid: '回答' }] },
    { chats: [{ id: 'new', home: true, lastActivityAt: 300, lastSaid: 42 }] }
  ]) {
    writeFileSync(`${bin}.chats-result`, JSON.stringify(result));
    const { bots: [main] } = await get('/api/bots');
    assert.equal(main.id, 'main');
    assert.equal(main.needsYou, 2);
    assert.equal(main.lastActivityAt, null);
    assert.equal(main.lastSaid, null);
  }
  assert.equal((await get(chats)).chats[0].lastSaid, 42);
  writeFileSync(`${bin}.chats-result`, '{}');
  await get(chats, 502);
});

test('安全な整数でない時刻は Bot 一覧のプレビューだけを空にする', async t => {
  const { bin } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  for (const lastActivityAt of [1700000000123.5, 1e20]) {
    const latest = { id: 'new', home: true, lastActivityAt, lastSaid: '回答' };
    writeFileSync(`${bin}.chats-result`, JSON.stringify({ chats: [latest] }));
    const { bots: [main] } = await get('/api/bots');
    assert.equal(main.id, 'main');
    assert.equal(main.lastActivityAt, null);
    assert.equal(main.lastSaid, null);
    const { chats: [chat] } = await get(chats);
    assert.equal(chat.lastActivityAt, lastActivityAt);
    assert.equal(chat.lastSaid, latest.lastSaid);
  }
});

test('チャット一覧は閉じたチャットを除き新しい順で返す', async t => {
  const get = await openApi(t);
  assert.deepEqual(await get(`/api/bots/${bot}/chats`), { chats: [
    { id: 'new', title: '会話', home: true, lastActivityAt: 300, lastAsked: '質問', lastSaid: '回答', working: false, open: true },
    { id: 'old', title: null, home: false, lastActivityAt: 100, lastAsked: null, lastSaid: null, working: false, open: true },
    { id: 'no-time', title: null, home: false, lastActivityAt: null, lastAsked: null, lastSaid: null, working: false, open: true }
  ] });
});

test('閉じたチャットのメッセージとツールも元の順序と契約の項目で返す', async t => {
  const get = await openApi(t);
  assert.deepEqual(await get(messages), { state: 'idle', activeWorkers: [], entries: [
    { kind: 'message', role: 'user', text: '質問' },
    { kind: 'tool', name: 'Read', state: 'done' },
    { kind: 'message', role: 'assistant', text: '回答' },
    { kind: 'tool', name: 'List', state: null }
  ] });
});

type HistoryFixtureMessage = { kind: 'message'; role: string; text: string };

function imageHistoryFixture(t: TestContext, messagesFor?: (path: string) => HistoryFixtureMessage[]) {
  const cache = join(homedir(), '.cache');
  mkdirSync(cache, { recursive: true });
  const dir = mkdtempSync(join(cache, 'orca-chat-images-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const png = Buffer.from('89504e470d0a1a0a', 'hex');
  const path = join(dir, '画像.png');
  const bin = join(dir, 'orca');
  const text = `画像はこちらです\n[image]\n\`${path}\``;
  const entries: (HistoryFixtureMessage | { kind: 'tool'; name: string; state: string })[] = messagesFor?.(path) ?? [
    { kind: 'message', role: 'user', text: '質問' },
    { kind: 'tool', name: 'Read', state: 'done' },
    { kind: 'message', role: 'assistant', text }
  ];
  writeFileSync(path, png);
  writeFileSync(bin, `#!/bin/sh
if [ "$1 $2" = 'agent read' ]; then
  cat <<'JSON'
${JSON.stringify({ ok: true, result: { state: 'idle', entries } })}
JSON
else
  exec "${orcaBin}" "$@"
fi
`, { mode: 0o700 });
  return { png, path, bin, text, entries };
}

test('履歴の項目IDと本人入力の印は、本文が一致した発言にだけ付いて返る', async t => {
  const { bin } = imageHistoryFixture(t, path => [
    { kind: 'message', role: 'user', text: '[Orca: この文言が見えている]' },
    { kind: 'message', role: 'user', text: '──── From: A (status) ────\nSubject: s\n本文' },
    { kind: 'message', role: 'assistant', text: `返事 ${path}` }
  ]);
  const base = (history: () => Promise<{ role: string; text: string; refs: never[]; id?: string; typed?: boolean }[]>) =>
    listenApi(t, undefined, bin, undefined, { ...fakeWrite([]), history });
  const headers = { Authorization: `Bearer ${token}` };
  const matching = await base(async () => [
    { role: 'user', text: '[Orca: この文言が見えている]', refs: [], id: 'orca:1', typed: true },
    { role: 'user', text: '──── From: A (status) ────\nSubject: s\n本文', refs: [], id: 'orca:2' },
    { role: 'assistant', text: 'ずれた', refs: [], id: 'claude:3' }
  ]);
  const url = (server: typeof matching) => `http://127.0.0.1:${(server.address() as AddressInfo).port}${messages}`;
  // The assistant text differs, so the whole read is treated as unmatched and carries no id or mark.
  let { entries } = await (await fetch(url(matching), { headers })).json();
  assert.deepEqual(entries.map((e: { id?: string; typed?: boolean }) => [e.id, e.typed]), [[undefined, undefined], [undefined, undefined], [undefined, undefined]]);
  const text = entries[2].text;
  const aligned = await base(async () => [
    { role: 'user', text: '[Orca: この文言が見えている]', refs: [], id: 'orca:1', typed: true },
    { role: 'user', text: '──── From: A (status) ────\nSubject: s\n本文', refs: [], id: 'orca:2' },
    { role: 'assistant', text, refs: [], id: 'claude:3' }
  ]);
  ({ entries } = await (await fetch(url(aligned), { headers })).json());
  assert.deepEqual(entries.map((e: { id?: string; typed?: boolean }) => [e.id, e.typed]), [['orca:1', true], ['orca:2', undefined], ['claude:3', undefined]]);
});

test('画像の取得は認証と Bot・チャットの一致を要求し、配信直前にファイルを再検査する', async t => {
  const { png, path, bin, text } = imageHistoryFixture(t);
  const server = await listenApi(t, undefined, bin, undefined, {
    ...fakeWrite([]),
    async history() {
      return [
        { role: 'user', text: '質問', refs: [] },
        { role: 'assistant', text, refs: [{ path, alt: '添付' }] }
      ];
    }
  });
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const headers = { Authorization: `Bearer ${token}` };
  const history = await (await fetch(base + messages, { headers })).json();
  assert.equal(history.entries[2].text, text);
  assert.equal(history.entries[0].images, undefined);
  assert.equal(history.entries[1].images, undefined);
  const [image] = history.entries[2].images;
  assert.equal(history.entries[2].images.length, 1);
  assert.equal(image.name, '画像.png');
  assert.equal(image.alt, '添付');
  const imageUrl = messages.replace('/messages', `/images/${image.id}`);
  const response = await fetch(base + imageUrl, { headers });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), 'image/png');
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
  assert.equal(response.headers.get('cache-control'), 'private, max-age=3600');
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), png);
  assert.equal((await fetch(base + imageUrl)).status, 401);
  assert.equal((await fetch(base + imageUrl, { headers, method: 'POST' })).status, 405);
  for (const url of [imageUrl.replace(bot, other), imageUrl.replace(chat, openChat), imageUrl + '0']) {
    assert.equal((await fetch(base + url, { headers })).status, 404);
  }
  writeFileSync(path, '<svg/>');
  assert.equal((await fetch(base + imageUrl, { headers })).status, 404);
  const outside = join(tokenDir, 'outside.png');
  writeFileSync(outside, png);
  rmSync(path);
  symlinkSync(outside, path);
  assert.equal((await fetch(base + imageUrl, { headers })).status, 404);
});

test('本文の画像はアシスタントの発言から抽出し、ユーザーの構造化添付も返す', async t => {
  const { bin, path, png, entries } = imageHistoryFixture(t, path => {
    const text = `![画像](${path})\n[画像](${pathToFileURL(path).href})\n\`${path}\``;
    return [
      { kind: 'message', role: 'user', text },
      { kind: 'message', role: 'assistant', text },
      { kind: 'message', role: 'user', text: text + '\n[image]' },
      { kind: 'message', role: 'system', text }
    ];
  });
  const attachment = path.replace('画像.png', '添付.png');
  writeFileSync(attachment, png);
  const availableHistory = entries.filter(entry => entry.kind === 'message').map(({ role, text }) => ({
    role, text, refs: text.includes('[image]') ? [{ path: attachment, alt: 'スクショ' }] : []
  }));
  const server = await listenApi(t, undefined, bin, undefined, {
    ...fakeWrite([]),
    async history() { return availableHistory; }
  });
  const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}${messages}`, {
    headers: { Authorization: `Bearer ${token}` }
  });
  assert.equal(response.status, 200);
  const history = await response.json();
  assert.deepEqual(history.entries.map((entry: { images?: { name: string }[] }) =>
    entry.images?.map(image => image.name)), [undefined, ['画像.png'], ['添付.png'], undefined]);
});

test('画像発行の合計が2秒を超えたら残りの画像を検査せず本文を返す', async t => {
  const { bin, entries } = imageHistoryFixture(t, path => Array.from({ length: 9 }, (_, index) => ({
    kind: 'message', role: 'assistant', text: `\`${path}\` ${index}`
  })));
  let issued = 0;
  const chatImages: ReturnType<typeof createChatImages> = {
    async issue() {
      const attempt = ++issued;
      await delay(300);
      return attempt === 7 ? [{ id: 'too-late', name: '画像.png', alt: null }] : [];
    },
    async download() { return false; }
  };
  const server = await listenApi(t, undefined, bin, undefined, fakeWrite([]), chatImages);
  const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}${messages}`, {
    headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(3000)
  });
  assert.equal(response.status, 200);
  assert.deepEqual((await response.json()).entries, entries);
  assert.ok(issued > 1 && issued < entries.length);
  const issuedAtResponse = issued;
  await delay(330);
  assert.equal(issued, issuedAtResponse);
});

test('64 KiB を超えるチャット画像を元の長さと内容で配信する', async t => {
  const { path, png, bin } = imageHistoryFixture(t);
  const bytes = Buffer.concat([png, Buffer.alloc(64 * 1024 + 1, 0xa5), Buffer.from('end')]);
  writeFileSync(path, bytes);
  const server = await listenApi(t, undefined, bin, undefined, fakeWrite([]));
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const headers = { Authorization: `Bearer ${token}` };
  const history = await fetch(base + messages, { headers });
  assert.equal(history.status, 200);
  const { id } = (await history.json()).entries[2].images[0];
  const response = await fetch(base + messages.replace('/messages', `/images/${id}`), { headers });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-length'), String(bytes.length));
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), bytes);
});

test('画像 ID は更新時刻とサイズで変わり、更新前の ID では取得できない', async t => {
  const { path, png, bin } = imageHistoryFixture(t);
  const server = await listenApi(t, undefined, bin, undefined, fakeWrite([]));
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const headers = { Authorization: `Bearer ${token}` };
  const getId = async () => {
    const response = await fetch(base + messages, { headers });
    assert.equal(response.status, 200);
    return (await response.json()).entries[2].images[0].id;
  };
  const download = (id: string) => fetch(base + messages.replace('/messages', `/images/${id}`), { headers });

  const firstTime = new Date('2026-01-01T00:00:00Z');
  const secondTime = new Date('2026-01-01T00:00:01Z');
  writeFileSync(path, Buffer.concat([png, Buffer.from('a')]));
  utimesSync(path, firstTime, firstTime);
  const first = await getId();
  assert.equal(await getId(), first);

  writeFileSync(path, Buffer.concat([png, Buffer.from('b')]));
  utimesSync(path, secondTime, secondTime);
  assert.equal((await download(first)).status, 404);
  const second = await getId();
  assert.notEqual(second, first);
  assert.equal(await getId(), second);

  const updated = Buffer.concat([png, Buffer.from('bc')]);
  writeFileSync(path, updated);
  utimesSync(path, secondTime, secondTime);
  assert.equal((await download(second)).status, 404);
  const third = await getId();
  assert.notEqual(third, second);
  const response = await download(third);
  assert.equal(response.status, 200);
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), updated);
});

for (const status of ['取得失敗', '照合不一致']) {
  test(`履歴 RPC の${status}でも本文と本文由来の画像を返す`, async t => {
    const { bin, entries, path } = imageHistoryFixture(t);
    let called = false;
    const server = await listenApi(t, undefined, bin, undefined, {
      ...fakeWrite([]),
      async history() {
        called = true;
        if (status === '取得失敗') throw new OrcaWriteError('orca_failed');
        return [{ role: 'assistant', text: '異なる本文\n[image]', refs: [{ path, alt: '別の添付' }] }];
      }
    });
    const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}${messages}`, {
      headers: { Authorization: `Bearer ${token}` }
    });
    assert.equal(response.status, 200);
    const result = await response.json();
    const { images, ...message } = result.entries[2];
    assert.deepEqual([...result.entries.slice(0, 2), message], entries);
    assert.equal(images.length, 1);
    assert.equal(images[0].alt, null);
    assert.ok(called);
  });
}

test('本体チャットと配下ワーカーを Bot ごとに分類し、3つの API が作業状態を共有する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const main = 'メインBot';
  const title = '調査 ' + '📋'.repeat(77);
  const tool = 'CLI ' + '🛠'.repeat(76);
  const worktrees = [
    { bot: main, botHome: true, agents: [
      { state: 'working', orcaSessionId: 'new' }, { state: 'done', orcaSessionId: 'old' }
    ] },
    { bot: '専門Bot', botHome: true, agents: [{ mainAgent: { state: 'running' }, orcaSessionId: 'old' }] },
    { agents: [{ state: 'running', taskTitle: 'Bot 外' }] },
    { bot: main, displayName: '作業場所', agents: [
      { mainAgent: { state: 'working' }, state: 'idle', orcaSessionId: 'no-time',
        taskTitle: '\x00\t', conversationName: ' 調査\r\n　' + '📋'.repeat(90), toolName: ' CLI\x7f\n' + '🛠'.repeat(85) },
      { state: 'running', taskTitle: title + '続き', toolName: '別ツール' },
      { state: 'working', taskTitle: ' 会話 ', conversationName: '第2候補', toolName: '\x00\n' },
      { state: 'done', taskTitle: '完了済み' }, { state: 'running', conversationName: 42, toolName: 7 }
    ] },
    { bot: main, botHome: false, agents: [
      { state: 'running' },
      ...Array.from({ length: 8 }, (_, i) => ({ state: 'working', taskTitle: String(i) }))
    ] }
  ];
  writeFileSync(`${bin}.ps-result`, JSON.stringify({ worktrees }));
  const get = await openApi(t, undefined, bin);
  const { bots } = await get('/api/bots');
  assert.deepEqual(bots.map(b => [b.working, b.activeWork]), [[true, title], [true, '応答を作成中']]);
  assert.deepEqual((await get(chats)).chats.map(c => [c.id, c.working]), [
    ['new', true], ['old', false], ['no-time', false]
  ]);
  assert.deepEqual((await get(messages)).activeWorkers, [
    { title, tool }, { title: '会話', tool: null }, { title: '作業場所', tool: null },
    { title: 'ワーカー作業中', tool: null }, ...Array.from({ length: 6 }, (_, i) => ({ title: String(i), tool: null }))
  ]);
  assert.deepEqual((await get(openMessages)).activeWorkers, []);
  assert.equal(calls().filter(call => call === 'worktree ps --json').length, 1);

  clearReadCache();
  writeFileSync(`${bin}.ps-result`, JSON.stringify({ worktrees: [worktrees[3]] }));
  const workersOnly = await get('/api/bots');
  assert.equal(workersOnly.bots[0].working, true);
  assert.equal(workersOnly.bots[0].activeWork, title);

});

test('open は Bot ホームの PC タブで決め、Home は常に開き、タブを読めなければ全件開く', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  // The bot home has agents running in the background; only the tab strip decides open.
  writeFileSync(`${bin}.ps-result`, JSON.stringify({ worktrees: [{ bot: 'メインBot', botHome: true, worktreeId: 'home-main',
    agents: [{ state: 'working', orcaSessionId: 'old' }, { state: 'done', orcaSessionId: 'no-time' }] }] }));
  const asked: string[][] = [];
  let tabs: string[] | null = ['no-time'];
  const write: OrcaWrite = {
    ...createOrcaWrite(join(tokenDir, 'missing-device')),
    async tabs(worktrees) {
      asked.push(worktrees);
      if (!tabs) throw new OrcaWriteError('orca_failed');
      return new Map(worktrees.map(worktree => [worktree, tabs!]));
    }
  };
  const server = await listenApi(t, undefined, bin, undefined, write);
  const get = async () => (await (await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}${chats}`,
    { headers: { Authorization: `Bearer ${token}` } })).json()).chats.map((c: { id: string; open: boolean }) => [c.id, c.open]);
  assert.deepEqual(await get(), [['new', true], ['old', false], ['no-time', true]]);
  assert.deepEqual(asked, [['home-main']]);
  tabs = null;
  assert.deepEqual(await get(), [['new', true], ['old', true], ['no-time', true]]);
  assert.equal(calls().filter(call => call === 'worktree ps --json').length, 1);
});

test('worktree ps の失敗や不正な形式では、3つの API が 200 で稼働なしを返す', async t => {
  const { bin } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  const mixed = { worktrees: [
    { bot: 'メインBot', agents: [{ state: 'running', taskTitle: '途中の行' }] },
    { bot: 'メインBot', agents: [null] }
  ] };
  for (const result of [null, '{', '{}', '{"worktrees":{}}', JSON.stringify(mixed)]) {
    clearReadCache();
    if (result === null) writeFileSync(`${bin}.fail-ps`, '');
    else writeFileSync(`${bin}.ps-result`, result);
    const { bots } = await get('/api/bots');
    assert.deepEqual(bots.map(b => [b.working, b.activeWork]), [[false, null], [false, null]]);
    assert.equal(bots[0].needsYou, 2);
    const list = await get(chats);
    assert.deepEqual(list.chats.map(c => [c.working, c.open]), [[false, true], [false, true], [false, true]]);
    const history = await get(messages);
    assert.deepEqual(history.activeWorkers, []);
    assert.equal(history.entries.length, 4);
    if (result === null) rmSync(`${bin}.fail-ps`);
  }
});

test('作業状態の取得中にリクエストを中断した場合は空応答に置き換えない', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.fail-ps`, '');
  const controller = new AbortController();
  const orca = createOrca(bin, undefined, controller.signal, Infinity);
  const [main] = await orca.listBots();
  await orca.chats(main); // Prime the chat cache so only worktree ps needs the CLI.
  const pending = orca.chats(main);
  controller.abort();
  await assert.rejects(pending, { name: 'AbortError' });
});

test('worktree ps がハングしてもリクエストの期限前に3つの API が空の作業状態を返す', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow-ps`, '');
  const get = await openApi(t, undefined, bin, 7_000);
  const [list, rooms, history] = await Promise.all([get('/api/bots'), get(chats), get(messages)]);
  assert.deepEqual(list.bots.map(b => [b.working, b.activeWork]), [[false, null], [false, null]]);
  assert.deepEqual(rooms.chats.map(c => c.working), [false, false, false]);
  assert.deepEqual(history.activeWorkers, []);
  assert.equal(history.entries.length, 4);
});

test('limit は 1〜100 に丸め、整数以外は既定値を使う', async t => {
  const get = await openApi(t);
  for (const limit of ['-10', '0', '1']) {
    assert.deepEqual(await get(`${messages}?limit=${limit}`), {
      state: null, activeWorkers: [], entries: [{ kind: 'message', role: 'assistant', text: '回答' }]
    });
  }
  for (const limit of ['100', '1000', '誤り']) {
    assert.equal((await get(`${messages}?limit=${encodeURIComponent(limit)}`)).entries.length, 4);
  }
});

test('判断待ちは全 Bot を集約して新しい順で返す', async t => {
  const get = await openApi(t);
  assert.deepEqual(await get('/api/items'), { items: [
    { bot: '専門Bot', number: 2, title: '確認', status: 'needs_you', chatId: null, lastActivityAt: 200, questionId: null },
    { bot: 'メインBot', number: 7, title: '判断待ち', status: 'needs_you', chatId: 'chat-7', lastActivityAt: 100, questionId: null },
    { bot: 'メインBot', number: 6, title: 'メモ', status: 'needs_you', chatId: null, lastActivityAt: null, questionId: null }
  ] });
});

test('判断待ちの詳細は現在の質問イベントから本文と選択肢を取る', async t => {
  const get = await openApi(t);
  assert.deepEqual(await get(`/api/items/${bot}/7`), {
    bot: 'メインBot', number: 7, title: '判断待ち', status: 'needs_you', chatId: 'chat-7', result: null,
    question: {
      eventId: 'e51', text: 'どちらにしますか？', options: ['進める', '保留'], reason: '理由です',
      questions: [{
        prompt: 'どちらにしますか？', recommended: 0,
        options: [{ label: '進める', detail: null }, { label: '保留', detail: '追加情報' }]
      }]
    }
  });
  assert.deepEqual(await get(`/api/items/${bot}/1`), {
    bot: 'メインBot', number: 1, title: '完了済み', status: 'done', chatId: null, result: null, question: null
  });
});

test('完了項目の詳細に result が付き、記録が無ければ null', async t => {
  const { bin } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  const item = await get(`/api/items/${bot}/1`);
  assert.equal(item.result, null);
});

test('秘書ボードの1列は30件の上限より前で数え、各グループに独立した行上限をかける', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(bin + '.items-result', JSON.stringify({ items: [
    ...Array.from({ length: 35 }, (_, i) => ({ number: i + 1, title: '確認', status: 'needs_you', lastActivityAt: 1000 + i })),
    { number: 90, title: '進行', status: 'in_progress', lastActivityAt: 1 },
    { number: 91, title: '待機', status: 'waiting', lastActivityAt: 2, wait: { text: '返事待ち' } }
  ] }));
  const get = await openApi(t, undefined, bin);
  const { activity, tasks } = await get('/api/board');
  assert.equal(tasks.length, 30);
  assert.equal(tasks.filter(task => task.status === 'in_progress').length, 0);
  assert.equal(activity.waiting.count, 36); // the main bot's own waiting item is counted too
  assert.equal(activity.waiting.rows.length, 10);
  assert.equal(activity.working.count, 3); // the main bot's own in-progress item is counted too
  assert.deepEqual(activity.working.rows.filter(row => row.number > 80).map(row => [row.number, row.result]), [[90, null], [91, '返事待ち']]);
});

test('完了一覧の取得に失敗しても秘書ボードは返り、完了は取得不能(null)になる', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(bin + '.fail-done', '');
  const get = await openApi(t, undefined, bin);
  const board = await get('/api/board');
  assert.equal(board.activity.done, null);
  assert.equal(board.bots.length, 2);
  assert.equal(board.activity.waiting.count, 2);
});

test('完了項目は更新順のページを取得窓を過ぎるまで読み、完了時刻順に並べる', async t => {
  const { bin } = recordOrcaCalls(t);
  const now = Date.now();
  writeFileSync(bin + '.done-result', JSON.stringify({ nextCursor: 'c1', items: [
    { uid: 'a', number: 1, title: '古いが最近コメント', status: 'done', closedAt: now - 9 * 24 * 3600_000, lastActivityAt: now - 1000, closeNote: '古' }
  ] }));
  writeFileSync(bin + '.done-page2', JSON.stringify({ items: [
    { uid: 'b', number: 2, title: '今日', status: 'done', closedAt: now - 5000, lastActivityAt: now - 5000, closeNote: '新' }
  ] }));
  const get = await openApi(t, undefined, bin);
  const { activity } = await get('/api/board');
  assert.deepEqual(activity.done.rows.map(row => row.number), [2]);
});

test('秘書ボードは短時間の同時・連続要求を1回の読み取りにまとめる', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  await Promise.all([get('/api/board'), get('/api/board')]);
  await get('/api/board');
  assert.equal(calls().filter(call => call === 'bot item list --bot=専門Bot --limit 100 --json').length, 1);
});

async function askQuestion(t: TestContext, ask: unknown) {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(bin + '.ask-result', JSON.stringify({ item: { number: 7 }, events: [
    { id: 'e51', kind: 'commented', data: { text: '全文', ask } }
  ] }));
  const get = await openApi(t, undefined, bin);
  return (await get(`/api/items/${bot}/7`)).question;
}

test('複数の質問は質問ごとに選択肢とおすすめを返し、範囲外のおすすめと文字列でない context は捨てる', async t => {
  const question = await askQuestion(t, {
    context: { not: 'string' },
    questions: [
      { prompt: ' 公開する？ ', options: [{ label: 'はい' }, { label: 'いいえ' }], recommended: 1 },
      { prompt: '通知する？', options: [{ label: 'はい' }], recommended: 5 },
      { options: [{ label: 'x' }], recommended: -1 }
    ]
  });
  assert.equal(question.reason, null);
  assert.deepEqual(question.questions.map((q: { prompt: string; recommended: number | null }) => [q.prompt, q.recommended]),
    [['公開する？', 1], ['通知する？', null], ['', null]]);
  assert.deepEqual(question.options, ['はい', 'いいえ', 'はい', 'x']);
});

test('ask が無い質問は context も質問の配列も持たない', async t => {
  const question = await askQuestion(t, undefined);
  assert.deepEqual(question, { eventId: 'e51', text: '全文', options: [], reason: null, questions: [] });
});

test('まとめは直近の完了済み定期実行を返す', async t => {
  const get = await openApi(t, 'daily');
  assert.deepEqual(await get('/api/summary'), {
    summary: { bot: 'メインBot', runAt: 300, content: '状況まとめ', chatId: 'home' }
  });
});

test('まとめの Bot 名が一覧に無ければ自動化定義の Bot ID を返す', async t => {
  const get = await openApi(t, 'missing-bot');
  assert.deepEqual(await get('/api/summary'), {
    summary: { bot: 'deleted-bot', runAt: 300, content: '状況まとめ', chatId: 'home' }
  });
});

test('未設定または履歴なしならまとめは null', async t => {
  for (const id of [undefined, 'empty']) {
    const get = await openApi(t, id);
    assert.deepEqual(await get('/api/summary'), { summary: null });
  }
});

test('トークン無し・同じ長さの誤り・異なる長さの誤りは 401', async t => {
  const get = await openApi(t);
  for (const auth of [null, 'Bearer test-t0ken', 'Bearer short', `Basic ${token}`]) {
    assert.deepEqual(await get('/api/bots', 401, auth), { error: 'unauthorized' });
  }
});

test('未知のパス・Bot・チャット・項目は 404', async t => {
  const get = await openApi(t);
  for (const path of [
    '/api/unknown', '/api/bots/', '/api/bots/unknown/chats', '/api/bots/%zz/chats',
    `/api/bots/${bot}/chats/not-a-uuid/messages`,
    '/api/items/unknown/7', `/api/items/${other}/7`, `/api/items/${bot}/0`, `/api/items/${bot}/-1`,
    `/api/items/${bot}/7.1`, `/api/items/${bot}/9007199254740992`, `/api/items/${bot}/3`
  ]) {
    const result = await get(path, 404);
    assert.equal(result.error, 'not_found');
    assert.equal(typeof result.message, 'string');
  }
});

test('履歴の旧パス、未知の Bot、別の Bot のチャット、Bot 外のセッションには 404 を返す', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  for (const path of [
    `/api/chats/${chat}/messages`, `/api/bots/unknown/chats/${chat}/messages`,
    `/api/bots/${other}/chats/${chat}/messages`, `/api/bots/${bot}/chats/${unrelatedChat}/messages`
  ]) {
    assert.equal((await get(path, 404)).error, 'not_found');
  }
  assert.deepEqual(calls(), [
    'bot list --json', 'bot chats --bot=専門Bot --all --json',
    'bot chats --bot=メインBot --all --json'
  ]);
});

test('リクエスト全体の期限で実行中の CLI を停止し、残りを呼ばず 502 を返す', { timeout: 5000 }, async t => {
  const { bin, calls } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow`, '');
  const get = await openApi(t, undefined, bin, 1200);
  const started = performance.now();
  assert.deepEqual(await get(`/api/items/${bot}/7`, 502), {
    error: 'orca_failed', message: 'Orca の読み取りが制限時間内に終わりませんでした。'
  });
  const elapsed = performance.now() - started;
  assert.ok(elapsed <= 1700, `期限は1200msですが応答まで${elapsed}msかかりました`);
  await assertProcessesStopped(readPids(bin));
  assert.deepEqual(calls(), slowItemCalls);
});

test('期限タイマーが発火する前でも期限に達したら次の CLI を起動しない', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  let now = 0;
  t.mock.method(performance, 'now', () => now);
  const { signal } = new AbortController();
  const orca = createOrca(bin, undefined, signal, 100);
  const [bot] = await orca.listBots();
  now = 100;
  await assert.rejects(orca.chats(bot), OrcaError);
  assert.deepEqual(calls(), ['bot list --json']);
});

test('個別の CLI の期限でも親と子を停止して 502 を返す', { timeout: 5000 }, async t => {
  const { bin, calls } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow`, '');
  const realSetTimeout = setTimeout;
  t.mock.method(globalThis, 'setTimeout', (callback, ms, ...args) =>
    realSetTimeout(callback, ms === 20_000 ? 1000 : ms, ...args));
  const get = await openApi(t, undefined, bin);
  assert.deepEqual(await get(`/api/items/${bot}/7`, 502), {
    error: 'orca_failed', message: 'Orca の読み取りに失敗しました。'
  });
  await assertProcessesStopped(readPids(bin));
  assert.deepEqual(calls(), slowItemCalls);
});

test('全リクエストで CLI 枠を共有し、待機中の中止・期限切れ・終了を直ちに処理する', { timeout: 5000 }, async t => {
  // Isolate the irreversible stopAll state from the rest of the API tests.
  const { createOrca, OrcaError, stopAll } = await import('../src/orca.ts?queue-test');
  const children: ChildProcess[] = [];
  const spawn = t.mock.method(childProcess, 'spawn', () => {
    const child = Object.assign(new ChildProcess(), { stdout: new PassThrough(), stderr: new PassThrough() });
    children.push(child);
    return child;
  });
  syncBuiltinESMExports();
  t.after(() => {
    spawn.mock.restore();
    syncBuiltinESMExports();
  });
  const read = (controller = new AbortController(), deadline = Infinity) =>
    createOrca(orcaBin, undefined, controller.signal, deadline).listBots();
  const active = Array.from({ length: 8 }, () => read());
  const controller = new AbortController();
  const aborted = assert.rejects(read(controller), OrcaError);
  const expired = assert.rejects(read(undefined, performance.now() + 50), OrcaError);
  const next = read();
  const queuedAtShutdown = assert.rejects(read(), OrcaError);
  controller.abort();
  await Promise.all([aborted, expired]);
  assert.equal(children.length, 8);
  children[0].stdout!.emit('data', Buffer.from('{"ok":true,"result":{"bots":[]}}'));
  children[0].emit('close', 0);
  assert.deepEqual(await active.shift(), []);
  assert.equal(children.length, 9);
  const stopped = stopAll();
  await queuedAtShutdown;
  await assert.rejects(read(), OrcaError);
  for (const child of children.slice(1)) child.emit('close', null);
  await Promise.all([...active, next].map(promise => assert.rejects(promise, OrcaError)));
  await stopped;
  assert.equal(children.length, 9);
});

async function forkServer(t: TestContext, bin: string, extraPreload = '', home?: string) {
  // Run the actual entry point on an ephemeral loopback port without requiring Tailscale.
  const preload = `
    import { Server } from 'node:http';
    const listen = Server.prototype.listen;
    Server.prototype.listen = function () {
      return listen.call(this, 0, '127.0.0.1', () => process.send(this.address().port));
    };
    ${extraPreload}
  `;
  const server = fork(fileURLToPath(new URL('../src/main.ts', import.meta.url)), {
    env: { HOST: '100.113.115.59', TOKEN_FILE: join(tokenDir, 'token'), ORCA_BIN: bin, HOME: home },
    execArgv: ['--import', `data:text/javascript,${encodeURIComponent(preload)}`],
    silent: true
  });
  t.after(() => { server.kill('SIGKILL'); });
  const exited = once(server, 'exit', { signal: t.signal });
  const [port] = await Promise.race([once(server, 'message', { signal: t.signal }), exited]);
  assert.ok(typeof port === 'number' && port > 0, 'サーバーが待ち受けを開始しませんでした');
  return { server, exited, port };
}

test('SIGTERM でアイドルの Keep-Alive を閉じ、強制終了タイマーを待たず終了する', { timeout: 5000 }, async t => {
  const { server, exited, port } = await forkServer(t, orcaBin);
  const agent = new Agent({ keepAlive: true });
  t.after(() => agent.destroy());
  const idle = once(agent, 'free', { signal: t.signal });
  const client = request({
    host: '127.0.0.1', port, path: '/api/health', agent, headers: { Authorization: `Bearer ${token}` }
  }, response => response.resume());
  client.end();
  const [socket] = await idle;
  assert.equal(socket.destroyed, false);
  const closed = once(socket, 'close', { signal: t.signal });
  const started = performance.now();
  assert.ok(server.kill('SIGTERM'));
  await closed;
  assert.deepEqual(await exited, [0, null]);
  assert.ok(performance.now() - started < 1800);
});

test('SIGTERM は SSE と監視 CLI を閉じ、強制終了タイマーを待たず終了する', { timeout: 5000 }, async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow-ps`, '');
  const { server, exited, port } = await forkServer(t, bin);
  const response = await fetch(`http://127.0.0.1:${port}/api/events`, { headers: { Authorization: `Bearer ${token}` } });
  const reader = response.body!.getReader();
  assert.match(new TextDecoder().decode((await reader.read()).value), /^event: ready\n/);
  while (!existsSync(`${bin}.ps-pid`)) await delay(10, undefined, { signal: t.signal });
  const pid = Number(readFileSync(`${bin}.ps-pid`, 'utf8'));
  assert.ok(pid > 1);
  const started = performance.now();
  assert.ok(server.kill('SIGTERM'));
  assert.equal((await reader.read()).done, true);
  assert.deepEqual(await exited, [0, null]);
  assert.ok(performance.now() - started < 1800);
  await assertProcessesStopped([pid]);
});

test('サーバーは SIGTERM で実行中の CLI とその子を停止して終了する', { timeout: 5000 }, async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow`, '');
  const { server, exited, port } = await forkServer(t, bin);
  const client = request({
    host: '127.0.0.1', port, path: `/api/items/${bot}/7`, headers: { Authorization: `Bearer ${token}` }
  }, response => response.resume());
  client.on('error', () => {});
  t.after(() => { client.destroy(); });
  client.end();
  const pids = await waitForPids(bin);
  assert.ok(server.kill('SIGTERM'));
  assert.deepEqual(await exited, [0, null]);
  await assertProcessesStopped(pids);
});

test('SIGTERM は書き込み前後に応じた HTTP エラーを返してから終了する', { timeout: 5000 }, async t => {
  const hostFixture = new URL('./fixtures/orca-protocol/fake-host.ts', import.meta.url).href;
  const preload = `
    import { mkdirSync, writeFileSync } from 'node:fs';
    import { device, installFakeHost, hold } from ${JSON.stringify(hostFixture)};
    const dir = process.env.HOME + '/.config/orca-bot-remote';
    mkdirSync(dir, { recursive: true });
    writeFileSync(dir + '/orca-device.json', JSON.stringify(device), { mode: 0o600 });
    installFakeHost(({ method }) => {
      if (method === 'orchestration.partyLocation') {
        return { result: { location: { kind: 'chat', sessionId: 'successor' } } };
      }
      if (method === 'agentSession.history' && process.env.HOME.endsWith('/unknown_result')) {
        return { result: { ok: true, page: { fence: 1 } } };
      }
      process.send(method);
      return hold;
    });
  `;
  for (const [code, method] of [['orca_failed', 'agentSession.history'], ['unknown_result', 'agentSession.send']]) {
    const { server, exited, port } = await forkServer(t, orcaBin, preload, join(tokenDir, code));
    const waiting = once(server, 'message', { signal: t.signal });
    const response = fetch(`http://127.0.0.1:${port}${openMessages}`, {
      method: 'POST', body: '{"text":"入力"}', signal: t.signal,
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
    });
    const [received] = await Promise.race([waiting, exited]);
    assert.equal(received, method);
    assert.ok(server.kill('SIGTERM'));
    const reply = await response;
    assert.equal(reply.status, 502);
    assert.equal((await reply.json()).error, code);
    assert.deepEqual(await exited, [0, null]);
    await assertProcessesStopped([server.pid!]);
  }
});

test('CLI のリーダーが終了済みなら中止時にグループへシグナルを送らない', async t => {
  const child = Object.assign(new ChildProcess(), { pid: 123, stdout: new PassThrough(), stderr: new PassThrough() });
  const spawn = t.mock.method(childProcess, 'spawn', () => child);
  syncBuiltinESMExports();
  t.after(() => {
    spawn.mock.restore();
    syncBuiltinESMExports();
  });
  const kill = t.mock.method(process, 'kill', () => true);
  const controller = new AbortController();
  const orca = createOrca(orcaBin, undefined, controller.signal, Infinity);
  const result = orca.listBots();
  child.emit('exit', 0, null);
  controller.abort();
  child.emit('close', 0, null);
  await assert.rejects(result, OrcaError);
  assert.equal(kill.mock.callCount(), 0);
  assert.ok(child.stdout.destroyed && child.stderr.destroyed);
});

test('クライアント切断時は CLI を停止し、後続の CLI 起動と応答書き込みを行わない', { timeout: 5000 }, async t => {
  const { bin, calls } = recordOrcaCalls(t);
  writeFileSync(`${bin}.slow`, '');
  const timers = t.mock.method(globalThis, 'setTimeout');
  const realClearTimeout = clearTimeout;
  let cliTimer: ReturnType<typeof setTimeout> | undefined;
  const cliClosed = Promise.withResolvers<void>();
  const cleared = t.mock.method(globalThis, 'clearTimeout', timer => {
    realClearTimeout(timer);
    if (cliTimer && timer === cliTimer) cliClosed.resolve();
  });
  const server = await listenApi(t, undefined, bin, 4990);
  const received = once(server, 'request');
  const client = request({
    host: '127.0.0.1', port: (server.address() as AddressInfo).port,
    path: `/api/items/${bot}/7`, headers: { Authorization: `Bearer ${token}` }
  });
  client.on('error', () => {});
  t.after(() => { client.destroy(); });
  client.end();
  const [, response] = await received;
  const writeHead = t.mock.method(response, 'writeHead');
  const closed = once(response, 'close');
  const pids = await waitForPids(bin);
  const requestTimer = timers.mock.calls.find(({ arguments: [, ms] }) => ms > 4900 && ms <= 4990)?.result;
  cliTimer = timers.mock.calls.findLast(({ arguments: [, ms] }) => ms === 20_000)?.result;
  assert.ok(requestTimer && cliTimer);
  client.destroy();
  await closed;
  assert.ok(cleared.mock.calls.some(({ arguments: [timer] }) => timer === requestTimer));
  await assertProcessesStopped(pids);
  await cliClosed.promise;
  assert.deepEqual(calls(), slowItemCalls);
  assert.equal(writeHead.mock.callCount(), 0);
});

test('標準出力と標準エラー出力はそれぞれ4 MiBを超えると 502 を返す', async t => {
  for (const id of ['overflow-stdout', 'overflow-stderr']) {
    const get = await openApi(t, id);
    assert.deepEqual(await get('/api/summary', 502), {
      error: 'orca_failed', message: 'Orca の読み取りに失敗しました。'
    });
  }
});

test('既知パスの GET 以外は 405', async t => {
  const get = await openApi(t);
  assert.equal((await get('/api/bots', 405, undefined, 'POST')).error, 'bad_request');
});

test('アクセスログにはルートテンプレートか固定値を記録する', async t => {
  const log = t.mock.method(console, 'log', () => {});
  const get = await openApi(t);
  await get('/api/path-canary', 401, null);
  await get('/api/path-canary', 404);
  await get(`${messages}?limit=1&secret=query-canary`);
  await get(`/api/items/${bot}/7`, 405, undefined, 'POST');
  const lines = log.mock.calls.map(call => call.arguments[0].replace(/ \d+ms$/, ''));
  assert.deepEqual(lines, [
    '"unauthenticated" 401', '"unknown" 404',
    '"/api/bots/:bot/chats/:chat/messages" 200', '"/api/items/:bot/:number" 405'
  ]);
});

test('Orca CLI の失敗時は CLI の出力をレスポンス本文にもログにも含めず 502 を返す', async t => {
  const log = t.mock.method(console, 'log', () => {});
  const error = t.mock.method(console, 'error', () => {});
  const get = await openApi(t, 'failed');
  assert.deepEqual(await get('/api/summary', 502), {
    error: 'orca_failed', message: 'Orca の読み取りに失敗しました。'
  });
  assert.equal(log.mock.callCount(), 1);
  for (const call of [...log.mock.calls, ...error.mock.calls]) {
    assert.doesNotMatch(call.arguments.map(String).join(' '), /LEAK-CANARY/);
  }
});

function fakeWrite(calls: string[][], failure?: OrcaWriteError['code']): OrcaWrite {
  async function record(method: string, id: string, text: string, ...rest: string[]) {
    calls.push([method, id, text, ...rest]);
    if (failure) throw new OrcaWriteError(failure);
  }
  return {
    ...createOrcaWrite(join(tokenDir, 'missing-device')),
    async start(id, text) {
      await record('start', id, text);
      return openChat;
    },
    send: (id, text) => record('send', id, text),
    answer: (uid, text, _signal, questionId) => record('answer', uid, text, ...(questionId ? [questionId] : []))
  };
}

async function writeApi(t: TestContext, write: OrcaWrite, bin = orcaBin, timeout?: number) {
  const server = await listenApi(t, undefined, bin, timeout, write);
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return (path: string, body: BodyInit | null = '{"text":"進める"}', method = 'POST', contentType = 'application/json', authenticated = true) =>
    fetch(base + path, {
      method, body, headers: {
        'Content-Type': contentType, ...(authenticated ? { Authorization: `Bearer ${token}` } : {})
      }
    });
}

test('書き込みは Bot ID、開いているチャット ID、対象項目の UID で実行する', async t => {
  const calls: string[][] = [];
  const log = t.mock.method(console, 'log', () => {});
  const { bin, calls: cliCalls } = recordOrcaCalls(t);
  const post = await writeApi(t, fakeWrite(calls), bin);
  const created = await post(chats, '{"text":"書き込み本文-canary"}');
  const sent = await post(openMessages, '{"text":"  つづき  "}');
  const answered = await post(answer);
  assert.deepEqual([created.status, sent.status, answered.status], [201, 202, 200]);
  assert.deepEqual(await created.json(), { chatId: openChat });
  assert.deepEqual(await sent.json(), { ok: true });
  assert.deepEqual(await answered.json(), { ok: true });
  assert.deepEqual(calls, [
    ['start', 'main', '書き込み本文-canary'], ['send', openChat, '  つづき  '], ['answer', 'uid-7', '進める']
  ]);
  assert.deepEqual(cliCalls().slice(-4), [
    'bot list --json', 'bot item list --bot=メインBot --all --limit 100 --json',
    'bot item list --bot=メインBot --all --limit 100 --cursor 400:1 --json', 'bot item show --id=uid-7 --json'
  ]);
  assert.deepEqual(log.mock.calls.map(call => call.arguments[0].replace(/ \d+ms$/, '')), [
    '"/api/bots/:bot/chats" 201', '"/api/bots/:bot/chats/:chat/messages" 202', '"/api/items/:bot/:number/answer" 200'
  ]);
});

test('書き込み本文は JSON で、最大 64 KiB、空白を除いて 1〜10000 文字', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls));
  for (const body of [
    'invalid', 'null', '{}', '{"text":1}', '{"text":"  "}', JSON.stringify({ text: '界'.repeat(10_001) }),
    JSON.stringify({ text: 'x', padding: ' '.repeat(64 * 1024) }),
    new Blob([new Uint8Array([123, 0xff, 125])])
  ]) {
    const response = await post(chats, body);
    assert.equal(response.status, 400);
    assert.equal((await response.json()).error, 'bad_request');
  }
  const wrongType = await post(chats, '{"text":"入力"}', 'POST', 'text/plain');
  assert.equal(wrongType.status, 400);
  const text = '😀'.repeat(10_000);
  const prefix = JSON.stringify({ text });
  const response = await post(chats, prefix + ' '.repeat(65536 - Buffer.byteLength(prefix)), 'POST', 'application/json; charset=utf-8');
  assert.equal(response.status, 201);
  assert.deepEqual(calls, [['start', 'main', text]]);
});

test('chunked の本文も 64 KiB を超えた時点で 400 を返す', async t => {
  const calls: string[][] = [];
  const server = await listenApi(t, undefined, orcaBin, undefined, fakeWrite(calls));
  const status = await new Promise<number | undefined>((resolve, reject) => {
    const client = request({
      hostname: '127.0.0.1', port: (server.address() as AddressInfo).port,
      method: 'POST', path: chats, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
    }, response => {
      response.resume();
      resolve(response.statusCode);
    });
    client.on('error', reject);
    client.write(' '.repeat(32768));
    client.write(' '.repeat(32769));
    client.end();
  });
  assert.equal(status, 400);
  assert.deepEqual(calls, []);
});

test('判断待ちへの回答は前後の空白を含めて最大8000 UTF-16コード単位', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls));
  const text = '😀'.repeat(4000);
  const response = await post(answer, JSON.stringify({ text: ` ${text}` }));
  assert.equal(response.status, 400);
  assert.equal((await response.json()).error, 'bad_request');
  assert.equal((await post(answer, JSON.stringify({ text }))).status, 200);
  assert.deepEqual(calls, [['answer', 'uid-7', text]]);
});

test('回答は表示した質問のイベントIDが現在の質問と違えば409で拒否する', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls));
  const stale = await post(answer, JSON.stringify({ text: '進める', questionId: 'e50' }));
  assert.equal(stale.status, 409);
  assert.deepEqual(calls, []);
  assert.equal((await post(answer, JSON.stringify({ text: '進める', questionId: 'e51' }))).status, 200);
  assert.equal((await post(answer, JSON.stringify({ text: '進める', questionId: 5 }))).status, 400);
  assert.deepEqual(calls, [['answer', 'uid-7', '進める', 'e51']]);
});

test('Orca が質問の差し替わりで拒否（item_changed）したら409を返す', async t => {
  const post = await writeApi(t, { ...fakeWrite([]), async answer() { throw new OrcaWriteError('conflict'); } });
  const response = await post(answer, JSON.stringify({ text: '進める', questionId: 'e51' }));
  assert.equal(response.status, 409);
  assert.equal((await response.json()).error, 'conflict');
});

async function waitForAnswerLookups(t: TestContext, cliCalls: () => string[], count: number) {
  while (cliCalls().filter(call => call === slowItemCalls[2]).length < count) {
    await delay(10, undefined, { signal: t.signal });
  }
  await delay(50, undefined, { signal: t.signal });
}

test('同じ UID の同時回答は最初の回答後に状態を読み直して 409 を返す', { timeout: 5000 }, async t => {
  const { bin, calls: cliCalls } = recordOrcaCalls(t);
  const calls: string[][] = [];
  const entered = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  t.after(release.resolve);
  const post = await writeApi(t, {
    ...fakeWrite(calls),
    async answer(uid, text) {
      calls.push(['answer', uid, text]);
      entered.resolve();
      await release.promise;
      writeFileSync(`${bin}.answered`, '');
    }
  }, bin);
  const first = post(answer);
  await entered.promise;
  const second = post(answer, '{"text":"保留"}');
  await waitForAnswerLookups(t, cliCalls, 2);
  assert.equal(cliCalls().filter(call => call === 'bot item show --id=uid-7 --json').length, 1);
  release.resolve();
  const [accepted, conflict] = await Promise.all([first, second]);
  assert.equal(accepted.status, 200);
  assert.equal(conflict.status, 409);
  assert.equal((await conflict.json()).error, 'conflict');
  assert.deepEqual(calls, [['answer', 'uid-7', '進める']]);
});

test('同じ UID の待機中の回答は先行が結果不明なら見送り、確定拒否なら再確認して送る', { timeout: 5000 }, async t => {
  for (const code of ['unknown_result', 'orca_failed'] as const) {
    const { bin, calls: cliCalls } = recordOrcaCalls(t);
    const calls: string[][] = [];
    const entered = Promise.withResolvers<void>();
    const release = Promise.withResolvers<void>();
    t.after(release.resolve);
    const post = await writeApi(t, {
      ...fakeWrite(calls),
      async answer(uid, text) {
        calls.push(['answer', uid, text]);
        if (calls.length === 1) {
          entered.resolve();
          await release.promise;
          throw new OrcaWriteError(code);
        }
      }
    }, bin);

    const first = post(answer);
    await entered.promise;
    const second = post(answer, '{"text":"保留"}');
    await waitForAnswerLookups(t, cliCalls, 2);
    release.resolve();

    const [failed, waiting] = await Promise.all([first, second]);
    assert.equal(failed.status, 502);
    assert.equal((await failed.json()).error, code);
    if (code === 'unknown_result') {
      assert.equal(waiting.status, 502);
      assert.equal((await waiting.json()).error, code);
      assert.deepEqual(calls, [['answer', 'uid-7', '進める']]);
    } else {
      assert.equal(waiting.status, 200);
      assert.deepEqual(calls, [['answer', 'uid-7', '進める'], ['answer', 'uid-7', '保留']]);
    }
    assert.equal(cliCalls().filter(call => call === 'bot item show --id=uid-7 --json').length,
      code === 'unknown_result' ? 1 : 2);
  }
});

test('同じ UID の待機中に期限切れの回答は先に 502 を返し、後続の順序を保つ', { timeout: 5000 }, async t => {
  const { bin, calls: cliCalls } = recordOrcaCalls(t);
  const calls: string[][] = [];
  const entered = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  t.after(release.resolve);
  const post = await writeApi(t, {
    ...fakeWrite(calls),
    async answer(uid, text) {
      calls.push(['answer', uid, text]);
      if (calls.length === 1) {
        entered.resolve();
        await release.promise;
        throw new OrcaWriteError('orca_failed');
      }
    }
  }, bin, 1200);

  const first = post(answer);
  await entered.promise;
  const expired = await post(answer, '{"text":"期限切れ"}');
  assert.equal(expired.status, 502);
  assert.equal((await expired.json()).error, 'orca_failed');
  const third = post(answer, '{"text":"保留"}');
  await waitForAnswerLookups(t, cliCalls, 3);
  assert.equal(cliCalls().filter(call => call === 'bot item show --id=uid-7 --json').length, 1);
  release.resolve();

  const [failed, accepted] = await Promise.all([first, third]);
  assert.equal(failed.status, 502);
  assert.equal(accepted.status, 200);
  assert.deepEqual(calls, [['answer', 'uid-7', '進める'], ['answer', 'uid-7', '保留']]);
});

test('書き込みも認証を先に確認し、未知の対象、閉じたチャット、回答済み項目を拒否する', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls));
  assert.equal((await post(chats, null, 'POST', 'application/json', false)).status, 401);
  for (const path of ['/api/bots/unknown/chats', messages.replace(bot, other), `/api/items/${other}/7/answer`,
    `/api/items/${bot}/0/answer`]) {
    const response = await post(path);
    assert.equal(response.status, 404);
    assert.equal((await response.json()).error, 'not_found');
  }
  for (const path of [messages, `/api/items/${bot}/1/answer`]) {
    const response = await post(path);
    assert.equal(response.status, 409);
    assert.equal((await response.json()).error, 'conflict');
  }
  assert.deepEqual(calls, []);
});

test('書き込みを追加したルートの 405 は使用できるメソッドを返す', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls));
  for (const [path, method, allow] of [
    [answer, 'GET', 'POST'], [chats, 'PATCH', 'GET, POST'], [openMessages, 'PUT', 'GET, POST'],
    ['/api/summary', 'POST', 'GET']
  ]) {
    const response = await post(path, null, method);
    assert.equal(response.status, 405);
    assert.equal(response.headers.get('allow'), allow);
  }
  assert.deepEqual(calls, []);
});

test('ペアリング資格情報がない環境でも読み取れ、書き込みは 503', async t => {
  const post = await writeApi(t, createOrcaWrite(join(tokenDir, 'missing-device')));
  assert.equal((await post(chats, null, 'GET')).status, 200);
  const response = await post(chats);
  assert.equal(response.status, 503);
  assert.deepEqual(await response.json(), {
    error: 'write_unavailable', message: 'Mac mini の書き込み設定が済んでいません。'
  });
});

test('書き込みの拒否と送信結果が不明な場合を区別して再送しない', async t => {
  for (const code of ['orca_failed', 'unknown_result'] as const) {
    const calls: string[][] = [];
    const post = await writeApi(t, fakeWrite(calls, code));
    const response = await post(openMessages);
    assert.equal(response.status, 502);
    const body = await response.json();
    assert.equal(body.error, code);
    if (code === 'unknown_result') {
      assert.equal(body.message, '送れたか確認できませんでした。会話を更新して確かめてください。');
    }
    assert.deepEqual(calls, [['send', openChat, '進める']]);
  }
});

test('書き込み前に Orca から項目の消失が返ると HTTP 404 を返す', async t => {
  const calls: string[][] = [];
  const post = await writeApi(t, fakeWrite(calls, 'not_found'));
  const response = await post(answer);
  assert.equal(response.status, 404);
  assert.equal((await response.json()).error, 'not_found');
  assert.deepEqual(calls, [['answer', 'uid-7', '進める']]);
});

test('HTTP の期限で送信後の結果不明を読み取りタイムアウトに置き換えない', async t => {
  const calls: string[][] = [];
  const write: OrcaWrite = {
    ...fakeWrite(calls),
    async start(id, text, signal) {
      calls.push(['start', id, text]);
      if (!signal.aborted) await once(signal, 'abort');
      throw new OrcaWriteError('unknown_result');
    }
  };
  const post = await writeApi(t, write, orcaBin, 250);
  const response = await post(chats);
  assert.equal(response.status, 502);
  assert.equal((await response.json()).error, 'unknown_result');
  assert.deepEqual(calls, [['start', 'main', '進める']]);
});

test('Keep-Alive は 65 秒を通知する', async t => {
  const server = await listenApi(t);
  const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}/api/health`,
    { headers: { Authorization: `Bearer ${token}` } });
  assert.equal(response.headers.get('keep-alive'), 'timeout=65');
  await response.json();
});

test('Bot、チャット、作業状態はそれぞれの期限内だけ CLI 結果を再利用する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  let now = 0;
  t.mock.method(performance, 'now', () => now);
  const get = await openApi(t, undefined, bin);
  await get(chats);
  await get(chats);
  now = 3_000;
  await get(chats);
  now = 10_000;
  await get(chats);
  const list = 'bot list --json';
  const chatList = 'bot chats --bot=メインBot --json';
  const ps = 'worktree ps --json';
  assert.deepEqual(calls().filter(call => call !== ps), [list, chatList, chatList, list, chatList]);
  assert.equal(calls().filter(call => call === ps).length, 3);
});

test('所属キャッシュの外れは直ちに読み直し、履歴自体は毎回取得する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  await get(messages);
  await get(messages);
  await get(`/api/bots/${bot}/chats/${unrelatedChat}/messages`, 404);
  assert.equal(calls().filter(call => call.includes('--all')).length, 2);
  assert.equal(calls().filter(call => call.startsWith('agent read ')).length, 2);
});

test('POST は Bot とチャットの所属を毎回確認し、成功・失敗の両方で読み取りキャッシュを消す', async t => {
  for (const failure of [undefined, 'orca_failed'] as const) {
    const { bin, calls } = recordOrcaCalls(t);
    const call = await writeApi(t, fakeWrite([], failure), bin);
    const botLookups = () => calls().filter(call => call === 'bot list --json').length;
    assert.equal((await call(openMessages, null, 'GET')).status, 200);
    assert.equal(botLookups(), 1);
    assert.equal((await call(openMessages)).status, failure ? 502 : 202);
    assert.equal(botLookups(), 2);
    assert.equal((await call(openMessages, null, 'GET')).status, 200);
    assert.equal(botLookups(), 3);
    assert.equal(calls().filter(call => call.startsWith('bot chats ') && call.includes('--all')).length, 3);
  }
});

test('失敗したチャット一覧をキャッシュしない', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  writeFileSync(`${bin}.fail-chats`, '');
  const get = await openApi(t, undefined, bin);
  await get(chats, 502);
  rmSync(`${bin}.fail-chats`);
  await get(chats);
  assert.equal(calls().filter(call => call === 'bot chats --bot=メインBot --json').length, 2);
});

test('新規チャットの model と effort は検証してから start に渡す', async t => {
  const choices: unknown[] = [];
  const write: OrcaWrite = {
    ...createOrcaWrite(join(tokenDir, 'missing-device')),
    async start(_id, _text, _signal, _uploads, choice) {
      choices.push(choice);
      return openChat;
    }
  };
  const post = await writeApi(t, write);
  for (const extra of [{ model: '' }, { model: '  ' }, { model: 1 }, { effort: 'a\nb' }, { model: 'x'.repeat(513) }]) {
    const response = await post(chats, JSON.stringify({ text: '進める', ...extra }));
    assert.equal(response.status, 400, JSON.stringify(extra));
    assert.equal((await response.json()).error, 'bad_request');
  }
  for (const extra of [{}, { model: null, effort: null }, { model: 'claude-fable-5-2', effort: 'max' }, { effort: 'low' }]) {
    assert.equal((await post(chats, JSON.stringify({ text: '進める', ...extra }))).status, 201);
  }
  assert.deepEqual(choices, [
    { agent: undefined, model: undefined, effort: undefined }, { agent: undefined, model: undefined, effort: undefined },
    { agent: undefined, model: 'claude-fable-5-2', effort: 'max' }, { agent: undefined, model: undefined, effort: 'low' }
  ]);
});

test('新規チャットの agent は選べるエージェントか確かめてから start に渡す', async t => {
  const choices: unknown[] = [];
  const write: OrcaWrite = {
    ...createOrcaWrite(join(tokenDir, 'missing-device')),
    agentChoices: async () => ['claude', 'codex', 'grok'],
    async start(_id, _text, _signal, _uploads, choice) {
      choices.push(choice);
      return openChat;
    }
  };
  const post = await writeApi(t, write);
  // grok is offered by Orca but not installed here; droid is installed but not offered for bots.
  for (const agent of ['', ' ', 1, 'a\nb', 'x'.repeat(129), 'grok', 'droid', 'unknown']) {
    const response = await post(chats, JSON.stringify({ text: '進める', agent }));
    assert.equal(response.status, 400, JSON.stringify(agent));
    assert.equal((await response.json()).error, 'bad_request');
  }
  assert.deepEqual(choices, []);
  for (const extra of [{ agent: null }, { agent: 'codex' }, { agent: 'claude', model: 'claude-opus-5-5', effort: 'high' }]) {
    assert.equal((await post(chats, JSON.stringify({ text: '進める', ...extra }))).status, 201);
  }
  assert.deepEqual(choices, [
    { agent: undefined, model: undefined, effort: undefined },
    { agent: 'codex', model: undefined, effort: undefined },
    { agent: 'claude', model: 'claude-opus-5-5', effort: 'high' }
  ]);
});

test('Bot のエージェントとモデル選択肢を返し、モデルが取れなければ Home チャットか空で返す', async t => {
  const asked: string[] = [];
  let failure: OrcaWriteError['code'] | undefined;
  let choicesFailure: OrcaWriteError['code'] | undefined;
  let catalogs: Record<string, object> = {};
  const write: OrcaWrite = {
    ...createOrcaWrite(join(tokenDir, 'missing-device')),
    async agentChoices() {
      if (choicesFailure) throw new OrcaWriteError(choicesFailure);
      return ['claude', 'codex', 'hermes', 'grok'];
    },
    async modelCatalog(agent) {
      asked.push('catalog:' + agent);
      if (!catalogs[agent]) throw new OrcaWriteError('orca_failed');
      return catalogs[agent];
    },
    async options(chatId) {
      asked.push(chatId);
      if (failure) throw new OrcaWriteError(failure);
      return { current: { model: '' }, models: [
        { id: '', label: 'placeholder', efforts: [] },
        { id: 'm1', label: 'Model 1', isDefault: true, efforts: [{ value: 'high', label: 'High' }, { value: '', label: '' }] },
        { id: 'm2', label: '', efforts: [] }
      ] };
    }
  };
  const server = await listenApi(t, undefined, orcaBin, undefined, write);
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const get = async (path: string, status = 200) => {
    const response = await fetch(base + path, { headers: { Authorization: `Bearer ${token}` } });
    assert.equal(response.status, status, path);
    return response.json();
  };
  // メインBot runs codex; grok is not installed and droid is not offered for bots.
  const agents = [
    { id: 'codex', label: 'Codex', isDefault: true },
    { id: 'claude', label: 'Claude', isDefault: false },
    { id: 'hermes', label: 'Hermes', isDefault: false }
  ];
  const head = { agents, agent: 'codex', defaultAgent: 'codex' };
  const empty = { models: [], defaultModel: null, defaultEffort: null };
  choicesFailure = 'write_unavailable';
  assert.equal((await get(`/api/bots/${bot}/options`, 503)).error, 'write_unavailable');
  choicesFailure = undefined;
  failure = 'write_unavailable';
  assert.equal((await get(`/api/bots/${bot}/options`, 503)).error, 'write_unavailable');
  failure = 'not_found';
  assert.deepEqual(await get(`/api/bots/${bot}/options`), { ...head, ...empty });
  failure = 'orca_failed';
  assert.deepEqual(await get(`/api/bots/${bot}/options`), { ...head, ...empty });
  choicesFailure = 'orca_failed'; // Only the bot's own agent is offered.
  assert.deepEqual(await get(`/api/bots/${bot}/options`), { ...head, agents: agents.slice(0, 1), ...empty });
  choicesFailure = undefined;
  failure = undefined;
  const expected = {
    ...head,
    models: [
      { id: 'm1', label: 'Model 1', isDefault: true, efforts: [{ value: 'high', label: 'High' }] },
      { id: 'm2', label: 'm2', isDefault: false, efforts: [] }
    ],
    defaultModel: 'm1', defaultEffort: null
  };
  assert.deepEqual(await get(`/api/bots/${bot}/options`), expected);
  assert.deepEqual(await get(`/api/bots/${bot}/options`), expected); // Cached.
  assert.deepEqual(asked, Array(5).fill(['catalog:codex', 'new']).flat());

  const efforts = [{ value: 'low', label: 'Low' }, { value: 'high', label: 'High' }];
  catalogs = {
    claude: { origin: 'probe', models: [
      { id: 'claude-opus-5-5', resolvedModel: 'claude-opus-5-5', label: 'Opus 5.5', isDefault: true, efforts, declaredDefaultEffort: 'high' },
      { id: 'claude-sonnet-5-5', resolvedModel: 'claude-sonnet-5-5', label: 'Sonnet 5.5', isDefault: false, efforts },
      { id: 'opus', resolvedModel: 'claude-opus-5-5', label: 'Opus 5.5', isDefault: false, efforts },
      { id: 'sonnet', resolvedModel: 'claude-sonnet-5-5', label: 'Sonnet 5.5', isDefault: false, efforts }
    ] },
    hermes: { origin: 'unknown' }
  };
  assert.deepEqual(await get(`/api/bots/${bot}/options?agent=claude`), {
    ...head, agent: 'claude',
    models: [
      { id: 'claude-opus-5-5', label: 'Opus 5.5', isDefault: true, efforts },
      { id: 'claude-sonnet-5-5', label: 'Sonnet 5.5', isDefault: false, efforts }
    ],
    defaultModel: 'claude-opus-5-5', defaultEffort: 'high'
  });
  asked.length = 0;
  // A non-default agent without a catalog is still selectable, without models and without a chat fallback.
  assert.deepEqual(await get(`/api/bots/${bot}/options?agent=hermes`), { ...head, agent: 'hermes', ...empty });
  assert.deepEqual(asked, ['catalog:hermes']);
  for (const agent of ['', '%20', '%0A', 'x'.repeat(129), 'grok', 'droid', 'unknown']) {
    assert.equal((await get(`/api/bots/${bot}/options?agent=${agent}`, 400)).error, 'bad_request', agent);
  }
  choicesFailure = 'orca_failed';
  assert.equal((await get(`/api/bots/${bot}/options?agent=hermes`, 400)).error, 'bad_request');
  choicesFailure = undefined;

  assert.deepEqual(await get(`/api/bots/${other}/options`), {
    agents: [agents[1], { ...agents[0], isDefault: false }, agents[2]],
    agent: null, defaultAgent: null, ...empty
  }); // No agent recorded and no open chats.
  assert.equal((await get('/api/bots/unknown/options', 404)).error, 'not_found');
  const wrong = await fetch(base + `/api/bots/${bot}/options`, { method: 'POST', headers: { Authorization: `Bearer ${token}` } });
  assert.equal(wrong.status, 405);
  assert.equal(wrong.headers.get('allow'), 'GET');
});

test('quota は ok の提供元だけを表示に要る値で返し、設定の使用/残りに従う', async t => {
  const dir = mkdtempSync(join(tokenDir, 'quota-'));
  const settingsFile = join(dir, 'orca-data.json');
  const profileDir = dir;
  writeFileSync(settingsFile, JSON.stringify({ ui: { usagePercentageDisplay: 'remaining' } }));
  const server = createApi({
    ...readConfig({ HOST: '100.113.115.59', TOKEN_FILE: join(tokenDir, 'token'), ORCA_BIN: orcaBin }),
    write: createOrcaWrite(join(tokenDir, 'missing-device')), profileDir
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => { server.close(); server.closeAllConnections(); await once(server, 'close'); });
  const get = (path: string, status = 200) => fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}${path}`, {
    headers: { Authorization: `Bearer ${token}` }
  }).then(async r => { assert.equal(r.status, status); return r.json(); });

  const body = await get('/api/quota');
  assert.equal(JSON.stringify(body).includes('LEAK-CANARY'), false);
  assert.deepEqual(body, {
    display: 'left',
    providers: [
      { id: 'claude', name: 'Claude Code', plan: 'max_5x', windows: [
        { group: null, label: null, minutes: 300, usedPercent: 36, resetsAt: 1 },
        { group: null, label: null, minutes: 10080, usedPercent: 28, resetsAt: 2 },
        { group: 'Fable', label: null, minutes: 10080, usedPercent: 5, resetsAt: 2 }
      ] },
      { id: 'codex', name: 'Codex', plan: null, windows: [{ group: null, label: null, minutes: 10080, usedPercent: 25, resetsAt: 3 }] },
      // The weekly row repeats the Gemini bucket, so only the buckets remain; a bucket of unknown length keeps its own name.
      { id: 'antigravity', name: 'Antigravity', plan: null, windows: [
        { group: 'Gemini', label: null, minutes: 10080, usedPercent: 93, resetsAt: 7 },
        { group: 'Claude/GPT', label: null, minutes: 300, usedPercent: 0, resetsAt: null },
        { group: 'Gemini', label: 'Daily', minutes: 0, usedPercent: 95, resetsAt: null }
      ] },
      { id: 'cursor', name: 'Cursor', plan: null, windows: [
        { group: null, label: 'Cursor Models', minutes: 43200, usedPercent: 0, resetsAt: 9 },
        { group: null, label: 'Plan', minutes: 43200, usedPercent: 0, resetsAt: 9 }
      ] },
      { id: 'zcode', name: 'Z.ai', plan: null, windows: [{ group: null, label: 'MCP', minutes: 43200, usedPercent: 4, resetsAt: 8 }] },
      // Orca keeps the last values when a refresh fails, and so does the desktop.
      { id: 'opencode-go', name: 'OpenCode Go', plan: null, windows: [{ group: null, label: null, minutes: 10080, usedPercent: 60, resetsAt: 6 }] }
    ]
  });
  writeFileSync(settingsFile, 'not json');
  assert.equal((await get('/api/quota')).display, 'used');
});

test('quota は Orca の取得に失敗すると 502 を返す', async t => {
  const { bin } = recordOrcaCalls(t);
  writeFileSync(`${bin}.fail-account`, '');
  const get = await openApi(t, undefined, bin);
  assert.equal((await get('/api/quota', 502)).error, 'orca_failed');
});

test('quota の使用/残りは SQLite が正本のプロファイルではそちらを読む', async t => {
  const dir = mkdtempSync(join(tokenDir, 'profile-'));
  writeFileSync(join(dir, 'orca-data.json'), JSON.stringify({ ui: { usagePercentageDisplay: 'used' } }));
  writeFileSync(join(dir, 'profile-state.db.authority'), 'sqlite\n');
  const db = join(dir, 'profile-state.db');
  const sql = (value: string) => childProcess.execFileSync('/usr/bin/sqlite3', [db,
    `create table if not exists profile_state_documents (domain text primary key, payload text);
     replace into profile_state_documents values ('ui', '${JSON.stringify({ usagePercentageDisplay: value })}');`]);
  sql('remaining');
  const { readDisplay } = await import('../src/quota.ts');
  assert.equal(await readDisplay(dir), 'left');
  sql('used');
  assert.equal(await readDisplay(dir), 'used');
  rmSync(db);
  assert.equal(await readDisplay(dir), 'used');
});

test('サイドバー・グループにも認証が必要で、不正な宛先と添付は RPC 前に拒否する', async t => {
  const { bin, calls } = recordOrcaCalls(t);
  const get = await openApi(t, undefined, bin);
  await get('/api/sidebar', 401, null);
  await get('/api/sidebar', 405, 'Bearer test-token', 'POST');
  await get('/api/groups/' + chat + '/messages', 401, null);
  await get('/api/groups/not-valid/messages', 404);
  const post = await writeApi(t, fakeWrite([]), bin);
  assert.equal((await post('/api/groups/' + chat + '/messages', JSON.stringify({ text: 'hello', attachments: [] }))).status, 400);
  assert.deepEqual(calls().filter(Boolean), []);
});
