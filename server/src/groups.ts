import { execFile } from 'node:child_process';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { uuid, BadInput } from './attachments.ts';
import { profileDir } from './quota.ts';
import { type Call, OrcaWriteError, readDevice, withOrcaDevice } from './orca-write.ts';

type Folder = { id: string; name: string; keys: string[] };
type Group = { id: string; name: string; revision: number; hostId: string; remoteMembers?: unknown[]; members: { botId: string }[] };
type Turn = { operationId: string; botId: string; botName: string; reply?: string | null; revoked?: boolean };
type Reply = { order: { after: number; reply: number; tie?: number }; turn: Turn };
type Position = { anchor: number; id: number };
type Message = {
  sequence: number;
  id: string; groupId: string; threadId?: string; text: string; createdAt: number;
  author: { kind: 'owner' | 'bot'; id?: string; name?: string };
  turns: Turn[];
};

export function foldersFor(folders: Folder[], visible: Set<string>) {
  const used = new Set<string>();
  return folders.flatMap(({ id, name, keys }) => {
    if (!id || typeof id !== 'string' || typeof name !== 'string' || !Array.isArray(keys)) throw new Error();
    const botIds = keys.flatMap(key => {
      if (!key.startsWith('local/')) return [];
      const bot = key.slice(6);
      if (!visible.has(bot) || used.has(bot)) return [];
      used.add(bot);
      return [bot];
    });
    return botIds.length ? [{ id, name, botIds }] : [];
  });
}

export async function readFolders(visible: Set<string>, dir = profileDir) {
  const { stdout } = await promisify(execFile)('/usr/bin/sqlite3', [
    '-readonly', `file:${join(dir, 'profile-state.db')}?mode=ro`,
    `select case
       when json_type(payload) = 'object' and json_type(payload, '$.botSidebarFolders') is null then '[]'
       when json_type(payload, '$.botSidebarFolders.folders') = 'array' then json_extract(payload, '$.botSidebarFolders.folders')
     end from profile_state_documents where domain='ui'`
  ], { timeout: 2000, env: { HOME: homedir() } });
  return foldersFor(JSON.parse(stdout), visible);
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

export function groupPost(body: Record<string, unknown>) {
  const { text, revision, messageId } = body;
  if (Object.keys(body).some(k => !['text', 'revision', 'messageId'].includes(k)) ||
      typeof text !== 'string' || !text.trim() || text.length > 10000 ||
      typeof revision !== 'number' || !Number.isSafeInteger(revision) || revision < 1 ||
      typeof messageId !== 'string' || !uuid.test(messageId)) throw new BadInput();
  return { text, revision, messageId };
}

export async function conversation(call: Call, visible: Set<string>, groupId: string, post?: ReturnType<typeof groupPost>) {
  const group = (await groupsFor(call, visible)).find(g => g.id === groupId);
  if (!group) throw new OrcaWriteError('not_found');
  if (post) {
    const { text, revision, messageId } = post;
    if (revision !== group.revision) throw new OrcaWriteError('conflict');
    const result = await call<{ message: Message }>('bots.groups.send',
      { groupId, revision, messageId, text }, true);
    if (result?.message?.id !== messageId || result.message.groupId !== groupId) throw new OrcaWriteError('unknown_result');
    return { ok: true };
  }
  const data = await call<{ group: Group; messages: Message[]; hasEarlier: boolean; replyCursor: number }>(
    'bots.groups.read', { groupId, includeReplies: true });
  if (data.group.id !== groupId || !exposed(data.group, visible)) throw new OrcaWriteError('not_found');
  const replies = await orderedReplies(call, data.group, visible, data.messages, data.replyCursor);
  const posted = new Set(replies.map(r => r.turn.operationId));
  let cursor = 0;
  const messages = data.messages.flatMap(m => {
    if (m.groupId !== groupId || m.threadId || typeof m.text !== 'string' || typeof m.id !== 'string' ||
        !Number.isFinite(m.createdAt)) throw new Error();
    const owner = m.author.kind === 'owner';
    if (!owner && (m.author.kind !== 'bot' || !visible.has(m.author.id!) || typeof m.author.name !== 'string')) throw new Error();
    const rows = [{ id: m.id, role: m.author.kind, author: owner ? 'あなた' : m.author.name!, text: m.text, createdAt: m.createdAt }];
    function append(turn: Turn) {
      if (!turn.reply || turn.revoked) return;
      if (!visible.has(turn.botId) || typeof turn.botName !== 'string' || typeof turn.reply !== 'string' ||
          typeof turn.operationId !== 'string') throw new Error();
      rows.push({ id: 'reply/' + turn.operationId, role: 'bot', author: turn.botName, text: turn.reply, createdAt: m.createdAt });
    }
    for (const turn of m.turns) if (!posted.has(turn.operationId)) append(turn);
    while (cursor < replies.length && replies[cursor].order.after === m.sequence) append(replies[cursor++].turn);
    return rows;
  });
  return { revision: data.group.revision, messages, hasEarlier: data.hasEarlier };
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
  const [folders, groups] = await Promise.all([
    readFolders(visible, dir).catch(() => null),
    withOrcaDeviceSafe(AbortSignal.any([signal, AbortSignal.timeout(4000)]), call => groupsFor(call, visible)).catch(() => null)
  ]);
  return { folders: folders ?? [], foldersAvailable: folders !== null,
    groups: groups?.map(({ id, name }) => ({ id, name })) ?? [], groupsAvailable: groups !== null };
}

// Include synchronous device configuration failures in the rejected promise.
export async function withOrcaDeviceSafe<T>(signal: AbortSignal, run: (call: Call) => Promise<T>) {
  return withOrcaDevice(readDevice(), signal, run);
}
