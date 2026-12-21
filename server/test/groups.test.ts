import { execFileSync } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { conversation, groupPost, layout, groupsFor, readFolders } from '../src/groups.ts';
import { type Call, OrcaWriteError } from '../src/orca-write.ts';
import { BadInput } from '../src/attachments.ts';

const names = new Map([['a', 'A'], ['b', 'B']]);
const visible = new Set(names.keys());
const id = '12345678-abcd-1234-abcd-123456789abc';
const target = { name: 'room', members: [{ id: 'a', name: 'A' }], replyTo: '全員' };
const post = { target, text: 'test', revision: 2, messageId: 'abcdefab-abcd-1234-abcd-123456789abc' };
const group = { replyMode: { kind: 'all' as const }, id, name: 'room', revision: 2, hostId: 'local', members: [{ botId: 'a' }] };

test('フォルダ順と所属順を維持し非公開、別ホスト、重複を除外する', async () => {
  assert.deepEqual(layout([
    { id: '2', name: 'B', keys: ['local/b', 'local/private'] },
    { id: '1', name: 'A', keys: ['local/b', 'other/a', 'local/a'] },
    { id: '3', name: 'C', keys: ['remote/a'] }
  ], visible, [], []).folders.map(f => f.botIds), [['b'], ['a']]);
  await assert.rejects(readFolders(visible, '/dev/null'));
});

test('公開されていないメンバーがいる宛先や別ホストには送らない', async () => {
  const list = (async (method: string) => {
    assert.equal(method, 'bots.groups.list');
    return { groups: [{ ...group, hostId: 'remote' }, { ...group, members: [{ botId: 'private' }] }] };
  }) as Call;
  assert.deepEqual(await groupsFor(list, visible), []);
  await assert.rejects(conversation(list, async () => names, id, post), { code: 'not_found' });
  await assert.rejects(conversation(async () => { throw new OrcaWriteError('write_unavailable'); }, async () => names, id),
    { code: 'write_unavailable' });
});

test('発言と各ターンの返信を展開し内部情報を返さない', async () => {
  const call = (async (method: string) => method === 'bots.groups.list' ? { groups: [group] } : {
    group, replyCursor: 0, hasEarlier: false, messages: [{ sequence: 1, id: 'm', groupId: id, createdAt: 3, text: 'q', author: { kind: 'owner' },
      turns: [{ operationId: 'op', botId: 'a', botName: 'A', reply: 'r', sessionId: 'internal' }] }]
  }) as Call;
  assert.deepEqual(await conversation(call, async () => names, id), { revision: 2, target: { name: 'room', members: [{ id: 'a', name: 'A' }], replyTo: '全員' }, hasEarlier: false, messages: [
    { id: 'm', author: 'あなた', role: 'owner', text: 'q', createdAt: 3 },
    { id: 'reply/op', author: 'A', role: 'bot', text: 'r', createdAt: 3 }
  ] });
});

test('テキスト検証、revision と mutates の伝達、不明時の再送禁止', async () => {
  let sends = 0;
  const call = (async (method: string, params: any, mutates: boolean) => {
    if (method === 'bots.groups.list') return { groups: [group] };
    assert.equal(method, 'bots.groups.send');
    assert.equal(mutates, true);
    assert.equal(params.revision, 2);
    assert.equal(params.messageId, post.messageId);
    assert.equal(params.groupId, id);
    assert.equal(params.text, 'test');
    assert.ok(!('target' in params));
    sends++;
    if (sends === 1) throw new OrcaWriteError('unknown_result');
    if (sends === 2) return {};
    return { message: { id: params.messageId, groupId: id } };
  }) as Call;
  for (const text of [' ', 'x'.repeat(10001)]) assert.throws(() => groupPost({ ...post, text }), BadInput);
  for (let i = 1; i <= 2; i++) {
    await assert.rejects(conversation(call, async () => names, id, post), { code: 'unknown_result' });
    assert.equal(sends, i);
  }
  assert.deepEqual(await conversation(call, async () => names, id, post), { ok: true });
});

test('正常なuiのフォルダ未設定だけ空として扱い、不正なJSONや構造、欠落行は拒否する', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'sidebar-'));
  t.after(() => rmSync(dir, { recursive: true }));
  const sql = (query: string) => execFileSync('/usr/bin/sqlite3', [join(dir, 'profile-state.db'), query]);
  sql('create table profile_state_documents(domain text, payload text)');
  await assert.rejects(readFolders(visible, dir));
  sql("insert into profile_state_documents values ('ui','{}')");
  assert.deepEqual(await readFolders(visible, dir), []);
  for (const payload of ['{', 'null', '[]', '{"botSidebarFolders":{}}', '{"botSidebarFolders":{"folders":"[]"}}']) {
    sql(`update profile_state_documents set payload='${payload}'`);
    await assert.rejects(readFolders(visible, dir));
  }
});

test('混在グループは一覧、履歴、送信で拒否し、一覧後の混入も検出する', async () => {
  const mixed = { ...group, remoteMembers: [{ botId: 'a' }] };
  const list = (async (method: string) => {
    assert.equal(method, 'bots.groups.list');
    return { groups: [mixed] };
  }) as Call;
  assert.deepEqual(await groupsFor(list, visible), []);
  for (const input of [undefined, post]) await assert.rejects(conversation(list, async () => names, id, input), { code: 'not_found' });
  const changed = (async (method: string) => method === 'bots.groups.list' ? { groups: [group] } : { group: mixed }) as Call;
  await assert.rejects(conversation(changed, async () => names, id), { code: 'not_found' });
});

test('画面のrevisionと操作IDを必須にし、古いrevisionを差し替えて送信しない', async () => {
  assert.deepEqual(groupPost(post), post);
  for (const value of [{ text: 'x' }, { ...post, revision: 0 }, { ...post, revision: 1.1 },
    { ...post, messageId: 'bad' }, { ...post, messageId: undefined }, { ...post, extra: 1 }]) {
    assert.throws(() => groupPost(value), BadInput);
  }
  const call = (async (method: string) => {
    assert.equal(method, 'bots.groups.list');
    return { groups: [group] };
  }) as Call;
  await assert.rejects(conversation(call, async () => names, id, { ...post, revision: 1 }), { code: 'conflict' });
});

test('遅延返信は範囲をページ送りし、親と重複せずアンカーと返信順に表示する', async () => {
  const turn = { operationId: 'late', botId: 'a', botName: 'A', reply: 'late' };
  const message = { groupId: id, author: { kind: 'owner' }, createdAt: 1 };
  const after = { anchor: 7, id: 4 };
  let page = 0;
  const call = (async (method: string, params: any) => {
    if (method === 'bots.groups.list') return { groups: [group] };
    assert.equal(method, 'bots.groups.read');
    assert.equal(params.includeReplies, true);
    if (!params.replyRange) return { group, replyCursor: 9, hasEarlier: true, messages: [
      { ...message, sequence: 3, id: '1', text: 'one', turns: [turn] },
      { ...message, sequence: 7, id: '2', text: 'two', turns: [] }
    ] };
    assert.deepEqual(params.replyRange, { first: 3, last: 7, throughId: 9, ...(page && { after }) });
    if (page++ === 0) return { group, nextReply: after, replies: [{ order: { after: 7, reply: 2 }, turn }] };
    return { group, replies: [{ order: { after: 7, reply: 1 }, turn: { ...turn, operationId: 'early', reply: 'early' } }] };
  }) as Call;
  const result = await conversation(call, async () => names, id);
  assert.ok(Array.isArray(result.messages));
  assert.deepEqual(result.messages.map(row => row.text), ['one', 'two', 'early', 'late']);
  assert.equal(page, 2);
});

test('返信範囲の取得中に別ホストのメンバーが加わった場合は履歴を返さない', async () => {
  const call = (async (method: string, params: any) => {
    if (method === 'bots.groups.list') return { groups: [group] };
    if (!params.replyRange) return { group, messages: [{ sequence: 1 }], replyCursor: 1 };
    return { group: { ...group, remoteMembers: [{}] }, replies: [] };
  }) as Call;
  await assert.rejects(conversation(call, async () => names, id), { code: 'not_found' });
});

test('WAL形式で停止中は副ファイルを作らず、稼働中は未チェックポイントの更新を読む', async t => {
  const { DatabaseSync } = await import('node:sqlite');
  const { readdirSync } = await import('node:fs');
  const dir = mkdtempSync(join(tmpdir(), 'profile #'));
  t.after(() => rmSync(dir, { recursive: true }));
  const path = join(dir, 'profile-state.db');
  const db = new DatabaseSync(path);
  db.exec("pragma journal_mode=wal; create table profile_state_documents(domain,payload); insert into profile_state_documents values('ui','{}')");
  db.close();
  assert.deepEqual(await readFolders(visible, dir), []);
  assert.deepEqual(readdirSync(dir), ['profile-state.db']);
  const writer = new DatabaseSync(path);
  try {
    writer.exec(`pragma wal_autocheckpoint=0; update profile_state_documents set payload='{"botSidebarFolders":{"folders":[{"id":"1","name":"A","keys":["local/a"]}]}}'`);
    assert.ok(readdirSync(dir).includes('profile-state.db-wal'));
    assert.deepEqual((await readFolders(visible, dir)).map(f => f.id), ['1']);
  } finally {
    writer.close();
  }
});

test('フォルダ内は保存キー順、未所属はBotとグループを混ぜてsidebarOrder順にする', () => {
  const bots = [{ id: 'a', hostId: 'local', sidebarOrder: 4 }, { id: 'b', hostId: 'local', sidebarOrder: 1 }];
  const groups = [{ ...group, sidebarOrder: 2 }];
  const item = { kind: 'group', id };
  const a = { kind: 'bot', id: 'a' }, b = { kind: 'bot', id: 'b' };
  assert.deepEqual(layout([], visible, groups, bots).looseItems, [b, item, a]);
  assert.deepEqual(layout([{ id: 'f', name: 'F', folded: true, keys: ['local/a', 'local/' + id] }],
    visible, groups, bots), {
    folders: [{ id: 'f', name: 'F', folded: true, botIds: ['a'], items: [a, item] }], looseItems: [b]
  });
  assert.deepEqual(layout([{ id: 'f', name: 'F', keys: ['local/' + id] }], visible, groups, bots).folders,
    [{ id: 'f', name: 'F', folded: false, botIds: [], items: [item] }]);
});

test('answerを重複なく補完し、非公開の発言や返信と内部エラーを除いて履歴を保つ', async () => {
  const turn = { botId: 'a', botName: 'A' };
  const base = { groupId: id, createdAt: 1 };
  const messages = [
    { ...base, id: '1', sequence: 1, author: { kind: 'bot', id: 'deleted', name: 'removed' },
      text: 'private', turns: [{ ...turn, operationId: 'hidden', answer: 'private' }] },
    { ...base, id: '2', sequence: 2, author: { kind: 'owner' }, text: 'q', turns: [
      { ...turn, operationId: '1', answer: 'answer' },
      { ...turn, operationId: '2', reply: 'summary: done', answer: 'done' },
      { ...turn, operationId: '3', reply: 'intro', answer: 'body' },
      { ...turn, operationId: '4', botId: 'deleted', answer: 'private' },
      { ...turn, operationId: '5', error: 'internal', reply: 'private' },
      { ...turn, operationId: '6', revoked: true, reply: 'private' },
      { ...turn, operationId: '7', reply: 'NO_REPLY', answer: 'visible' },
      { ...turn, operationId: '8', answer: 'extra' }
    ] }
  ];
  const call = (async (method: string, params: any) => {
    if (method === 'bots.groups.list') return { groups: [group] };
    if (params.replyRange) return { group, replies: [
      { order: { after: 2, reply: 1 }, turn: { ...turn, operationId: 'hidden', answer: 'private' } },
      { order: { after: 2, reply: 2 }, turn: { ...turn, operationId: '8', reply: 'late' } }
    ] };
    return { group, messages, replyCursor: 1, hasEarlier: false };
  }) as Call;
  const result = await conversation(call, async () => names, id);
  assert.ok(Array.isArray(result.messages));
  assert.deepEqual(result.messages.map(row => row.text), ['q', 'answer', 'summary: done', 'intro\n\nbody', 'visible', 'late\n\nextra']);
  assert.doesNotMatch(JSON.stringify(result), /private|removed|internal/);
});

test('朝の点検ではグループRPCを呼ばず、DBの必須テーブルと列のみを検査する', async t => {
  const { checkGroupSchema } = await import('../src/profile.ts');
  const { readFileSync, readdirSync } = await import('node:fs');
  const script = readFileSync(new URL('../scripts/smoke-orca.ts', import.meta.url), 'utf8');
  assert.doesNotMatch(script.split("console.log('対象外 SKIP")[0], /groupsFor|conversation\(|bots\.groups\./);
  const dir = mkdtempSync(join(tmpdir(), 'group-schema-'));
  t.after(() => rmSync(dir, { recursive: true }));
  await assert.rejects(checkGroupSchema(dir));
  assert.deepEqual(readdirSync(dir), []);
  const db = join(dir, 'orchestration.db');
  execFileSync('/usr/bin/sqlite3', [db, `
    create table bot_groups(id, record);
    create table bot_group_messages(sequence, id, group_id, record);
    create table bot_group_sidebar(group_id, sidebar_order, latest);
    create table bot_group_worker_operations(operation_id, dispatch_id);
    create table bot_group_posted_replies(id, group_id, thread_id, operation_id, message_id, after_sequence,
      reply_order, reply_tie, turn_excerpt);`]);
  await checkGroupSchema(dir);
  for (const [table, columns] of Object.entries({
    bot_group_sidebar: ['latest'],
    bot_group_worker_operations: ['operation_id', 'dispatch_id'],
    bot_group_posted_replies: ['id', 'group_id', 'thread_id', 'operation_id', 'message_id', 'after_sequence',
      'reply_order', 'reply_tie', 'turn_excerpt']
  })) {
    for (const column of columns) {
      execFileSync('/usr/bin/sqlite3', [db, `alter table ${table} rename column ${column} to missing`]);
      await assert.rejects(checkGroupSchema(dir), `${table}.${column}`);
      execFileSync('/usr/bin/sqlite3', [db, `alter table ${table} rename column missing to ${column}`]);
    }
  }
});

test('表示用宛先は一覧と異なる場合も履歴と同じ版を使い、非メンバーの名前を返さない', async () => {
  const read = (replyMode: object) => conversation((async (method: string) => {
    if (method === 'bots.groups.list') return { groups: [group] };
    return { group: { ...group, revision: 3, name: 'updated', members: [{ botId: 'b', sessionId: 'private' }], replyMode },
      messages: [], hasEarlier: false, replyCursor: 0 };
  }) as Call, async () => names, id);
  for (const [mode, replyTo] of [[{ kind: 'bot', botId: 'b' }, 'B'], [{ kind: 'all' }, '全員'],
    [{ kind: 'mentions' }, 'メンションされたBotのみ']] as const) {
    assert.deepEqual(await read(mode), { revision: 3, messages: [], hasEarlier: false,
      target: { name: 'updated', members: [{ id: 'b', name: 'B' }], replyTo } });
  }
  await assert.rejects(read({ kind: 'bot', botId: 'a' }), { code: 'conflict' });
  await assert.rejects(read({ kind: 'unknown' }), { code: 'conflict' });
});

test('専用設定にlooseがあれば公開対象だけをフォルダ間に配置し、未提供時は従来順を保つ', () => {
  const folders = [{ id: 'first', name: 'F', keys: ['local/a'] }, { id: 'last', name: 'L', keys: ['local/b'] }];
  const result = layout(folders, visible, [group], [], ['local/hidden', 'local/' + id, 'folder:last', 'local/a']);
  assert.ok('topLevel' in result);
  assert.deepEqual(result.topLevel, [
    { kind: 'folder', id: 'first' }, { kind: 'group', id }, { kind: 'folder', id: 'last' }
  ]);
  for (const loose of [undefined, [], ['folder:last', 'folder:last']]) {
    const base = layout(folders, visible, [group], [], loose);
    assert.ok(!('topLevel' in base));
    assert.deepEqual(base.looseItems, [{ kind: 'group', id }]);
  }
});

test('宛先の欠落や不正な形式を拒否し、同一revisionでも名前交換や返信先変更を送信前に止める', async () => {
  for (const invalid of [undefined, null, {}, { ...target, members: [] }, { ...target, members: [{}] },
    { ...target, replyTo: '' }, { ...target, extra: true }]) {
    assert.throws(() => groupPost({ ...post, target: invalid }), BadInput);
  }
  const members = [...target.members, { id: 'b', name: 'B' }];
  const room = { ...group, members: members.map(m => ({ botId: m.id })) };
  const trace: string[] = [];
  const call = (async (method: string) => {
    trace.push(method);
    assert.equal(method, 'bots.groups.list');
    return { groups: [room] };
  }) as Call;
  for (const shown of [{ ...target, members }, { ...target, members, name: 'old' },
    { ...target, members, replyTo: 'B' }, target]) {
    trace.length = 0;
    const load = async () => {
      trace.push('fresh');
      return shown.members === members && shown.name === 'room' && shown.replyTo === '全員'
        ? new Map([['a', 'B'], ['b', 'A']]) : names;
    };
    await assert.rejects(conversation(call, load, id, { ...post, target: shown }), { code: 'conflict' });
    assert.deepEqual(trace, ['bots.groups.list', 'fresh']);
  }
});
