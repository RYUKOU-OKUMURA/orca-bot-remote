import { execFile } from 'node:child_process';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { uuid, BadInput } from './attachments.ts';
import { profileDir } from './quota.ts';
import { type Call, OrcaWriteError, readDevice, withOrcaDevice } from './orca-write.ts';

type Folder = { id: string; name: string; keys: string[] };
type Group = { id: string; name: string; revision: number; hostId: string; remoteMembers?: unknown[]; members: { botId: string }[] };
type Message = {
  id: string; groupId: string; threadId?: string; text: string; createdAt: number;
  author: { kind: 'owner' | 'bot'; id?: string; name?: string };
  turns: { botId: string; botName: string; reply: string | null }[];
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
  const data = await call<{ group: Group; messages: Message[]; hasEarlier: boolean }>('bots.groups.read', { groupId });
  if (data.group.id !== groupId || !exposed(data.group, visible)) throw new OrcaWriteError('not_found');
  const messages = data.messages.flatMap(m => {
    if (m.groupId !== groupId || m.threadId || typeof m.text !== 'string' || typeof m.id !== 'string' ||
        !Number.isFinite(m.createdAt)) throw new Error();
    const owner = m.author.kind === 'owner';
    if (!owner && (m.author.kind !== 'bot' || !visible.has(m.author.id!) || typeof m.author.name !== 'string')) throw new Error();
    const rows = [{ id: m.id, role: m.author.kind, author: owner ? 'あなた' : m.author.name!, text: m.text, createdAt: m.createdAt }];
    m.turns.forEach((turn, index) => {
      if (!turn.reply) return;
      if (!visible.has(turn.botId) || typeof turn.botName !== 'string' || typeof turn.reply !== 'string') throw new Error();
      // Replies belong to the parent turn. The RPC gives no separate wall-clock timestamp.
      rows.push({ id: m.id + '/' + index, role: 'bot', author: turn.botName, text: turn.reply, createdAt: m.createdAt });
    });
    return rows;
  });
  return { revision: data.group.revision, messages, hasEarlier: data.hasEarlier };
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
