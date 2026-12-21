import { isDeepStrictEqual } from 'node:util';
import { profileQuery } from './profile.ts';
import { uuid, BadInput } from './attachments.ts';
import { profileDir } from './quota.ts';
import { type Call, OrcaWriteError, readDevice, withOrcaDevice } from './orca-write.ts';

type Folder = { id: string; name: string; folded?: boolean; keys: string[] };
type Placement = { id: string; hostId: string; sidebarOrder?: number; createdAt?: number };
type ReplyMode = { kind: 'bot'; botId: string } | { kind: 'all' | 'mentions' };
type Group = Placement & { replyMode: ReplyMode; name: string; revision: number; remoteMembers?: unknown[]; members: { botId: string }[] };
type Turn = { operationId: string; botId: string; botName: string; reply?: string | null; answer?: string; error?: unknown; revoked?: boolean };
type Reply = { order: { after: number; reply: number; tie?: number }; turn: Turn };
type Position = { anchor: number; id: number };
type Message = {
  sequence: number;
  id: string; groupId: string; threadId?: string; text: string; createdAt: number;
  author: { kind: 'owner' | 'bot'; id?: string; name?: string };
  turns: Turn[];
};

type Item = { kind: 'bot' | 'group'; id: string };

export function layout(folders: Folder[], visible: Set<string>, groups: Group[], bots: Placement[], loose?: string[]) {
  // Desktop uses the same host/id key for both kinds. Never guess on an ID collision.
  const available = new Map<string, Item>();
  for (const id of visible) available.set('local/' + id, { kind: 'bot', id });
  const order = new Map(bots.filter(b => b.hostId === 'local' && visible.has(b.id)).map(b => [b.id, b]));
  for (const group of groups) {
    if (visible.has(group.id)) continue;
    available.set('local/' + group.id, { kind: 'group', id: group.id });
    order.set(group.id, group);
  }
  const placed = folders.flatMap(({ id, name, folded = false, keys }) => {
    if (!id || typeof id !== 'string' || typeof name !== 'string' || typeof folded !== 'boolean' ||
        !Array.isArray(keys) || !keys.every(key => typeof key === 'string')) throw new Error();
    const items = keys.flatMap(key => {
      const item = available.get(key);
      available.delete(key);
      return item ? [item] : [];
    });
    const botIds = items.filter(item => item.kind === 'bot').map(item => item.id);
    return items.length ? [{ id, name, folded, items, botIds }] : [];
  });
  const looseItems = [...available.values()].sort((a, b) => {
    const x = order.get(a.id), y = order.get(b.id);
    return (x?.sidebarOrder ?? -1) - (y?.sidebarOrder ?? -1) || (y?.createdAt ?? 0) - (x?.createdAt ?? 0);
  });
  const base = { folders: placed, looseItems };
  // Desktop stores only the suffix beginning with the first interleaved row.
  // Current shared settings omit it. Do not consult the renderer's local storage.
  if (!Array.isArray(loose) || !loose.length || !loose.every(key => typeof key === 'string')) return base;
  const suffix = new Set(loose);
  if (suffix.size !== loose.length) return base;
  const folderRows = placed.map(({ id }) => ({ kind: 'folder' as const, id }));
  const byKey = new Map<string, Item | { kind: 'folder'; id: string }>();
  for (const row of folderRows) byKey.set('folder:' + row.id, row);
  for (const row of looseItems) byKey.set('local/' + row.id, row);
  const topLevel = [
    ...Array.from(byKey, ([key, row]) => suffix.has(key) ? [] : [row]).flat(),
    ...loose.flatMap(key => byKey.get(key) ?? [])
  ];
  return { ...base, topLevel };
}

async function readProfileFolders(dir = profileDir): Promise<Folder[]> {
  const stdout = await profileQuery(dir,
    `select case
       when json_type(payload) = 'object' and json_type(payload, '$.botSidebarFolders') is null then '[]'
       when json_type(payload, '$.botSidebarFolders.folders') = 'array' then json_extract(payload, '$.botSidebarFolders.folders')
     end from profile_state_documents where domain='ui'`);
  return JSON.parse(stdout);
}

export async function readFolders(visible: Set<string>, dir = profileDir) {
  return layout(await readProfileFolders(dir), visible, [], []).folders;
}

function exposed(group: Group, visible: Set<string>) {
  return (group.remoteMembers === undefined || (Array.isArray(group.remoteMembers) && group.remoteMembers.length === 0)) &&
    group.hostId === 'local' && uuid.test(group.id) && typeof group.name === 'string' &&
    Number.isSafeInteger(group.revision) && group.members.length > 0 &&
    group.members.every(member => visible.has(member.botId));
}

export async function groupsFor(call: Call, visible: Set<string>) {
  const { groups } = await call<{ groups: Group[] }>('bots.groups.list');
  return groups.filter(group => exposed(group, visible));
}

function validTarget(value: unknown): value is ReturnType<typeof targetFor> {
  if (!value || typeof value !== 'object' || Object.keys(value).length !== 3) return false;
  const { name, members, replyTo } = value as Record<string, unknown>;
  const label = (s: unknown) => typeof s === 'string' && !!s.trim();
  return label(name) && label(replyTo) && Array.isArray(members) && members.length > 0 &&
    members.every(m => m && Object.keys(m).length === 2 && label(m.id) && label(m.name));
}

export function groupPost(body: Record<string, unknown>) {
  const { text, revision, messageId, target } = body;
  if (Object.keys(body).some(k => !['text', 'revision', 'messageId', 'target'].includes(k)) ||
      typeof text !== 'string' || !text.trim() || text.length > 10000 ||
      typeof revision !== 'number' || !Number.isSafeInteger(revision) || revision < 1 ||
      typeof messageId !== 'string' || !uuid.test(messageId) || !validTarget(target)) throw new BadInput();
  return { text, revision, messageId, target };
}

// Desktop appends a separate answer only when the reply does not contain it
// as a complete phrase. Never serialize the provider error or private turns.
function turnText(turn: Turn) {
  const clean = (value: unknown) => typeof value === 'string' && !/^[\s*_`]*NO_REPLY[\s*_`]*$/u.test(value) ? value.trim() : '';
  const reply = clean(turn.reply), answer = clean(turn.answer);
  if (!answer || !reply) return reply || answer;
  const word = /[\p{L}\p{N}]/u;
  for (let i = reply.indexOf(answer); i !== -1; i = reply.indexOf(answer, i + 1)) {
    if (!word.test(reply[i - 1] ?? '') && !word.test(reply[i + answer.length] ?? '')) return reply;
  }
  return reply + '\n\n' + answer;
}

function targetFor(group: Group, names: Map<string, string>) {
  const members = group.members.map(({ botId: id }) => {
    const name = names.get(id);
    if (!name?.trim()) throw new OrcaWriteError('not_found');
    return { id, name };
  });
  const mode = group.replyMode;
  const replyTo = mode?.kind === 'all' ? '全員' : mode?.kind === 'mentions' ? 'メンションされたBotのみ'
    : mode?.kind === 'bot' ? members.find(m => m.id === mode.botId)?.name : undefined;
  if (!replyTo) throw new OrcaWriteError('conflict');
  return { name: group.name, members, replyTo };
}

export async function conversation(call: Call, loadNames: () => Promise<Map<string, string>>, groupId: string, post?: ReturnType<typeof groupPost>) {
  const { groups } = await call<{ groups: Group[] }>('bots.groups.list');
  const group = groups.find(g => g.id === groupId);
  // Orca fences the room revision, but resolves mentions by live bot names.
  // Refresh names last and send without another await after comparing the target.
  const names = await loadNames();
  const visible = new Set(names.keys());
  if (!group || !exposed(group, visible)) throw new OrcaWriteError('not_found');
  if (post) {
    const { text, revision, messageId } = post;
    if (revision !== group.revision || !isDeepStrictEqual(post.target, targetFor(group, names))) {
      throw new OrcaWriteError('conflict');
    }
    const result = await call<{ message: Message }>('bots.groups.send',
      { groupId, revision, messageId, text }, true);
    if (result?.message?.id !== messageId || result.message.groupId !== groupId) throw new OrcaWriteError('unknown_result');
    return { ok: true };
  }
  const data = await call<{ group: Group; messages: Message[]; hasEarlier: boolean; replyCursor: number }>(
    'bots.groups.read', { groupId, includeReplies: true });
  if (data.group.id !== groupId || !exposed(data.group, visible)) throw new OrcaWriteError('not_found');
  const target = targetFor(data.group, names);
  const replies = await orderedReplies(call, data.group, visible, data.messages, data.replyCursor);
  const posted = new Set(replies.map(r => r.turn.operationId));
  const inline = new Map(data.messages.flatMap(m => m.turns.map(turn => [turn.operationId, turn] as const)));
  const publicAuthor = (m: Message) => m.author.kind === 'owner' ||
    (m.author.kind === 'bot' && visible.has(m.author.id!) && typeof m.author.name === 'string');
  const hidden = new Set(data.messages.flatMap(m => m.turns.filter(t =>
    !publicAuthor(m) || t.revoked || t.error != null || !visible.has(t.botId)).map(t => t.operationId)));
  let cursor = 0;
  const messages = data.messages.flatMap(m => {
    if (m.groupId !== groupId || m.threadId || typeof m.text !== 'string' || typeof m.id !== 'string' ||
        !Number.isFinite(m.createdAt)) throw new Error();
    const owner = m.author.kind === 'owner';
    const rows = publicAuthor(m)
      ? [{ id: m.id, role: m.author.kind, author: owner ? 'あなた' : m.author.name!, text: m.text, createdAt: m.createdAt }]
      : [];
    function append(turn: Turn) {
      if (turn.revoked || turn.error != null || !visible.has(turn.botId) || hidden.has(turn.operationId) ||
          typeof turn.botName !== 'string' || typeof turn.operationId !== 'string') return;
      const original = inline.get(turn.operationId);
      const text = original && original.botId === turn.botId
        ? turnText({ ...turn, reply: turn.reply ?? original.reply, answer: turn.answer ?? original.answer })
        : turnText(turn);
      if (text) rows.push({ id: 'reply/' + turn.operationId, role: 'bot', author: turn.botName, text, createdAt: m.createdAt });
    }
    for (const turn of m.turns) if (!posted.has(turn.operationId)) append(turn);
    while (cursor < replies.length && replies[cursor].order.after === m.sequence) append(replies[cursor++].turn);
    return rows;
  });
  return { revision: data.group.revision, target, messages, hasEarlier: data.hasEarlier };
}

// Posted replies may belong to a message outside this page. Fetch their anchors against
// the same snapshot, then merge by operation ID so inline copies never appear twice.
async function orderedReplies(call: Call, group: Group, visible: Set<string>, messages: Message[], throughId: number) {
  const replies: Reply[] = [];
  if (!messages.length || throughId === 0) return replies;
  if (!Number.isSafeInteger(throughId) || throughId < 0) throw new Error();
  const first = messages[0].sequence, last = messages.at(-1)!.sequence;
  const anchors = new Set(messages.map(m => m.sequence));
  let after: Position | undefined;
  for (let page = 0; page < 16; page++) {
    const result = await call<{ group: Group; replies: Reply[]; nextReply?: Position }>('bots.groups.read', {
      groupId: group.id, includeReplies: true, replyRange: { first, last, throughId, ...(after && { after }) }
    });
    if (result.group.id !== group.id || !exposed(result.group, visible) || result.group.revision !== group.revision) {
      throw new OrcaWriteError('not_found');
    }
    for (const reply of result.replies) {
      if (!anchors.has(reply.order.after) || !Number.isFinite(reply.order.reply)) throw new Error();
      replies.push(reply);
    }
    if (!result.nextReply) return replies.sort((a, b) => a.order.after - b.order.after ||
      a.order.reply - b.order.reply || (a.order.tie ?? 0) - (b.order.tie ?? 0));
    after = result.nextReply;
  }
  throw new Error();
}

export async function sidebar(visible: Set<string>, signal: AbortSignal, dir?: string) {
  const budget = AbortSignal.any([signal, AbortSignal.timeout(4000)]);
  const [listing, groups] = await Promise.all([
    withOrcaDeviceSafe(budget, call => call<{ bots: Placement[]; botSidebarFolders?: { folders: Folder[]; loose?: string[] } }>('bots.list'))
      .catch(() => null),
    withOrcaDeviceSafe(budget, call => groupsFor(call, visible)).catch(() => null)
  ]);
  const bots = Array.isArray(listing?.bots) ? listing.bots : [];
  const rows = groups ?? [];
  const summary = { groups: rows.map(({ id, name }) => ({ id, name })), groupsAvailable: groups !== null };
  try {
    const folders = listing?.botSidebarFolders?.folders ?? await readProfileFolders(dir);
    return { ...summary, ...layout(folders, visible, rows, bots, listing?.botSidebarFolders?.loose), foldersAvailable: true };
  } catch {
    return { ...summary, ...layout([], visible, rows, bots), foldersAvailable: false };
  }
}

// Include synchronous device configuration failures in the rejected promise.
export async function withOrcaDeviceSafe<T>(signal: AbortSignal, run: (call: Call) => Promise<T>) {
  return withOrcaDevice(readDevice(), signal, run);
}
