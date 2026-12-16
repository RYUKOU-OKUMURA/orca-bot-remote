import { spawn } from 'node:child_process';
import { readdir, readFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { imageBudgetMs, textImageRefs, type ChatImage, type createChatImages } from './chat-images.ts';
import type { OrcaWrite } from './orca-write.ts';
import { readDisplay, toQuota } from './quota.ts';

const maxOutputBytes = 4 * 1024 * 1024;
const activeStops = new Set<() => Promise<void>>();
const maxConcurrentCli = 8;
let occupiedSlots = 0;
const waiting = new Set<(granted: boolean) => void>();
let shuttingDown = false;

let readCache = new Map<string, { value: unknown[]; expires: number }>();
// Concurrent and back-to-back board reads share one result; doneAt is null while the read runs.
let sharedBoards = new Map<string, { promise: Promise<unknown>; doneAt: number | null }>();
const sharedBoardMs = 3_000;
// Last bot comment per item version, so a closed item's text is read once.
const commentCache = new Map<string, string | null>();

export function clearReadCache() {
  readCache = new Map();
  sharedBoards = new Map();
}

export function stopAll() {
  // In-flight requests must not start another CLI while the server is closing.
  shuttingDown = true;
  for (const finish of waiting) finish(false);
  return Promise.all(Array.from(activeStops, stop => stop()));
}

async function withCliSlot<T>(signal: AbortSignal, deadline: number, run: () => Promise<T>): Promise<T> {
  function checkRequest() {
    if (shuttingDown || signal.aborted || performance.now() >= deadline) throw new OrcaError();
  }
  checkRequest();
  if (occupiedSlots < maxConcurrentCli) {
    occupiedSlots++;
  } else {
    await new Promise<void>((resolve, reject) => {
      function finish(granted: boolean) {
        waiting.delete(finish);
        clearTimeout(timer);
        signal.removeEventListener('abort', cancel);
        if (granted) resolve();
        else reject(new OrcaError());
      }
      const cancel = () => finish(false);
      const timer = Number.isFinite(deadline)
        ? setTimeout(cancel, Math.ceil(deadline - performance.now())) : undefined;
      waiting.add(finish);
      signal.addEventListener('abort', cancel, { once: true });
    });
  }
  try {
    // Cancellation may race the handoff from the preceding CLI.
    checkRequest();
    return await run();
  } finally {
    const next = waiting.values().next().value;
    if (next) next(true);
    else occupiedSlots--;
  }
}

export class OrcaError extends Error {
  code: string | undefined;

  constructor(code?: string) {
    super('Orca の読み取りに失敗しました。');
    this.code = code;
  }
}

function parseResult(stdout: string): {
  ok?: boolean;
  result?: object;
  error?: { code?: string };
} {
  try {
    return JSON.parse(stdout) ?? {};
  } catch {
    return {};
  }
}

export type Bot = { id: string; name: string; agent?: string; specialty?: string; paused: boolean };
type Chat = {
  id: string; title?: string; home: boolean; closed?: boolean; lastActivityAt?: number;
  lastAsked?: string; lastSaid?: string;
};
type Worktree = {
  bot?: unknown; botHome?: unknown; displayName?: unknown; worktreeId?: unknown;
  agents: {
    state?: unknown; mainAgent?: { state?: unknown }; orcaSessionId?: unknown;
    taskTitle?: unknown; conversationName?: unknown; toolName?: unknown;
  }[];
};
type WorkLabel = { title: string; tool: string | null };
// home: the bot home worktree, whose tab strip holds the bot's chats on the PC.
type ActiveWork = { chats: Map<string, WorkLabel>; workers: WorkLabel[]; home?: string };
type Message = { kind: 'message'; role: string; text: string; images?: ChatImage[]; id?: string; typed?: boolean };
type Entry = Message | { kind: 'tool'; name: string; state?: string | null };
type Item = {
  uid: string; number: number; title: string; status: string; owner: { botId: string };
  chat?: { id: string }; lastActivityAt?: number; question?: { eventId: string };
  lastEventId?: string; closedAt?: number | null; closeNote?: string | null; doneMeans?: string | null; wait?: { text?: string | null } | null;
};
type Event = {
  id: string; kind?: string; actor?: { kind?: string };
  data: {
    text?: string;
    ask?: { context?: unknown; questions: { prompt?: unknown; options: { label: string; detail?: unknown }[]; recommended?: unknown }[] };
  };
};
type Run = {
  trigger: string; status: string; scheduledFor: number; chatSessionId?: string;
  outputSnapshot?: { content?: string };
};

function validChats(chats: Chat[] | null): chats is Chat[] {
  return Array.isArray(chats) && chats.every(chat =>
    chat && typeof chat === 'object' && !Array.isArray(chat) &&
    (chat.closed == null || typeof chat.closed === 'boolean') &&
    (chat.lastActivityAt == null || Number.isSafeInteger(chat.lastActivityAt)) &&
    (chat.lastSaid == null || typeof chat.lastSaid === 'string')
  );
}

const newestFirst = (a: { lastActivityAt?: number | null }, b: { lastActivityAt?: number | null }) =>
  (b.lastActivityAt ?? -Infinity) - (a.lastActivityAt ?? -Infinity);

const boardStatuses = ['needs_you', 'in_progress', 'waiting', 'planned'];
// Closed items older than this never reach the board; the app picks today out of the rest.
const doneWindowMs = 48 * 3600_000;
const donePageLimit = 5; // ponytail: 250 closed items per bot is enough for 48h; page further if a bot closes more.
export const activityRowCap = { waiting: 10, working: 20, done: 100 };
export const boardSessionLimit = 20;

// Result lines come from Markdown: drop emphasis, code ticks and line-leading heading/bullet marks.
function plain(value: unknown) {
  return typeof value === 'string'
    ? value.replace(/\*\*|__|`/g, '').replace(/^\s*(#+|[-*+]|\d+\.)\s+/gm, '') : value;
}

function label(value: unknown, limit = 80) {
  if (typeof value !== 'string') return '';
  const line = value.replace(/[\s\p{Cc}]+/gu, ' ').trimStart();
  return Array.from(line).slice(0, limit).join('').trimEnd();
}

function activeWorkTitle(work?: ActiveWork) {
  return work?.workers[0]?.title ?? (work?.chats.size ? '応答を作成中' : null);
}

async function readMascots(signal: AbortSignal) {
  const root = join(homedir(), '.orca', 'bots');
  const entries = await readdir(root, { withFileTypes: true }).catch(() => []);
  const avatars = new Map<string, string>();
  for (const entry of entries) {
    signal.throwIfAborted();
    if (!entry.isDirectory()) continue;
    try {
      const { id, avatar } = JSON.parse(await readFile(join(root, entry.name, 'bot.json'), { encoding: 'utf8', signal }));
      if (typeof id === 'string' && typeof avatar === 'string' && /^mascot:[A-Z][0-9]$/.test(avatar)) {
        avatars.set(id, avatar);
      }
    } catch {
      signal.throwIfAborted();
      // Missing or unreadable metadata should not hide a bot from the list.
    }
  }
  return avatars;
}

export function createOrca(orcaBin: string, summaryId: string | undefined, signal: AbortSignal, deadline: number) {
  async function read<T>(...args: string[]): Promise<T> {
    // Optional worktree status gets four seconds including the wait for a CLI slot.
    const statusDeadline = args[0] === 'worktree' && args[1] === 'ps' ? performance.now() + 4_000 : Infinity;
    return withCliSlot(signal, Math.min(deadline, statusDeadline), () => new Promise<T>((resolve, reject) => {
      const child = spawn(orcaBin, [...args, '--json'], {
        env: { HOME: homedir(), PATH: '/usr/bin:/bin' },
        // Give the CLI and its descendants a process group of their own.
        detached: true,
        stdio: ['ignore', 'pipe', 'pipe']
      });
      const output: Buffer[] = [];
      let stdoutBytes = 0;
      let stderrBytes = 0;
      let stopped = false;
      let exited = false;
      const closed = Promise.withResolvers<void>();
      function stop() {
        if (stopped) return closed.promise;
        stopped = true;
        if (!exited && child.pid !== undefined) {
          try {
            process.kill(-child.pid, 'SIGKILL');
          } catch (error) {
            if ((error as NodeJS.ErrnoException).code !== 'ESRCH') child.kill('SIGKILL');
          }
        }
        child.stdout.destroy();
        child.stderr.destroy();
        return closed.promise;
      }

      activeStops.add(stop);
      const timer = setTimeout(stop, Math.min(20_000, Math.ceil(statusDeadline - performance.now())));
      signal.addEventListener('abort', stop, { once: true });
      child.once('exit', () => { exited = true; });
      child.on('error', stop);
      child.stdout.on('error', stop);
      child.stderr.on('error', stop);
      child.stdout.on('data', (chunk: Buffer) => {
        stdoutBytes += chunk.length;
        if (stdoutBytes > maxOutputBytes) return stop();
        output.push(chunk);
      });
      child.stderr.on('data', (chunk: Buffer) => {
        stderrBytes += chunk.length;
        if (stderrBytes > maxOutputBytes) stop();
      });
      child.once('close', code => {
        activeStops.delete(stop);
        clearTimeout(timer);
        signal.removeEventListener('abort', stop);
        closed.resolve();
        if (stopped) return reject(new OrcaError());

        const reply = parseResult(Buffer.concat(output).toString('utf8'));
        if (code !== 0 || reply.ok !== true || !reply.result) {
          reject(new OrcaError(reply.error?.code));
        } else {
          resolve(reply.result as T);
        }
      });
    }));
  }

  async function readList<T>(field: string, ttl: number, valid: (value: T[]) => boolean, matches: (value: T[]) => boolean, ...args: string[]): Promise<T[]> {
    if (shuttingDown || signal.aborted || performance.now() >= deadline) throw new OrcaError();
    const cache = readCache;
    const key = JSON.stringify([orcaBin, ...args]);
    const cached = ttl ? cache.get(key) : undefined;
    if (cached && cached.expires > performance.now() && matches(cached.value as T[])) {
      return cached.value as T[];
    }

    const value = (await read<Record<string, T[]>>(...args))[field];
    if (ttl && Array.isArray(value) && valid(value) && cache === readCache) {
      // Bound the key count and prevent reads started before a POST from refilling the cleared cache.
      if (cache.size >= 256 && !cache.has(key)) cache.delete(cache.keys().next().value!);
      cache.set(key, { value, expires: performance.now() + ttl });
    }
    return value;
  }

  function listBots(cached = true) {
    return readList<Bot>('bots', cached ? 10_000 : 0, bots => bots.every(bot => typeof bot?.id === 'string' && typeof bot.name === 'string'),
      () => true, 'bot', 'list');
  }

  function installedAgents() {
    return readList<{ id: string; name?: string }>('agents', 30_000, agents => agents.every(agent => typeof agent?.id === 'string'),
      () => true, 'agent', 'installed');
  }

  function listChats(bot: Bot) {
    return readList<Chat>('chats', 3_000, validChats, () => true, 'bot', 'chats', `--bot=${bot.name}`);
  }

  async function activeWorkByBot(required = false) {
    const byBot = new Map<string, ActiveWork>();
    const working = (state: unknown) => state === 'working' || state === 'running';
    const valid = (trees: Worktree[]) => trees.every(tree => Array.isArray(tree?.agents) &&
      tree.agents.every(agent => agent && typeof agent === 'object' && !Array.isArray(agent)));
    const worktrees = await readList<Worktree>('worktrees', 3_000, valid, () => true, 'worktree', 'ps').catch(() => null);
    signal.throwIfAborted();
    if (!Array.isArray(worktrees) || !valid(worktrees)) {
      if (required) throw new OrcaError();
      return byBot;
    }
    for (const wt of worktrees) {
      if (typeof wt.bot !== 'string' || !wt.bot) continue;
      let work = byBot.get(wt.bot);
      if (!work) {
        work = { chats: new Map(), workers: [] };
        byBot.set(wt.bot, work);
      }
      if (wt.botHome === true && typeof wt.worktreeId === 'string' && wt.worktreeId) work.home = wt.worktreeId;
      for (const agent of wt.agents) {
        if (!working(agent.state) && !working(agent.mainAgent?.state)) continue;
        const title = label(agent.taskTitle) || label(agent.conversationName);
        const tool = label(agent.toolName) || null;
        if (wt.botHome === true) {
          if (typeof agent.orcaSessionId === 'string' && agent.orcaSessionId) {
            work.chats.set(agent.orcaSessionId, { title: title || '応答を作成中', tool });
          }
        } else {
          work.workers.push({ title: title || label(wt.displayName) || 'ワーカー作業中', tool });
        }
      }
    }
    return byBot;
  }

  function openChats(chats: Chat[]) {
    return chats.filter(chat => !chat.closed).sort(newestFirst);
  }

  async function latestChat(bot: Bot) {
    const chats = await listChats(bot).catch(error => {
      signal.throwIfAborted();
      if (!(error instanceof OrcaError)) throw error;
      return null;
    });
    return validChats(chats) ? openChats(chats)[0] : null;
  }

  async function findChat(bot: Bot, chatId: string, cached: boolean) {
    const matches = (chat: Chat) => chat.id === chatId;
    const chats = await readList<Chat>('chats', cached ? 10_000 : 0, validChats, chats => chats.some(matches),
      'bot', 'chats', `--bot=${bot.name}`, '--all');
    return chats.find(matches);
  }

  function readItemPage(bot: Bot, cursor?: string, ...filters: string[]) {
    return read<{ items: Item[]; nextCursor?: string }>(
      'bot', 'item', 'list', `--bot=${bot.name}`, ...filters, '--limit', '100',
      ...(cursor ? ['--cursor', cursor] : [])
    );
  }

  async function* itemPages(bot: Bot, ...filters: string[]) {
    let cursor: string | undefined;
    do {
      const page = await readItemPage(bot, cursor, ...filters);
      yield page.items;
      cursor = page.nextCursor;
    } while (cursor);
  }

  async function needsYou(bot: Bot) {
    const items: Item[] = [];
    for await (const page of itemPages(bot, '--status', 'needs-you')) items.push(...page);
    return items;
  }

  async function openItems(bot: Bot) {
    const items: Item[] = [];
    for await (const page of itemPages(bot)) items.push(...page.filter(item => boardStatuses.includes(item.status)));
    return items;
  }

  // Closed items come newest change first and can be re-commented after closing, so read until the
  // listing is older than the window, then order by closing time.
  async function recentDone(bot: Bot, now: number) {
    const cutoff = now - doneWindowMs;
    const found: Item[] = [];
    let cursor: string | undefined;
    for (let i = 0; i < donePageLimit; i++) {
      const page: { items: Item[]; nextCursor?: string } = await read(
        'bot', 'item', 'list', `--bot=${bot.name}`, '--status', 'done', '--limit', '50', ...(cursor ? ['--cursor', cursor] : [])
      );
      found.push(...page.items.filter(item => typeof item.closedAt === 'number' && item.closedAt >= cutoff));
      const last = page.items.at(-1);
      if (!page.nextCursor || !last || (last.lastActivityAt ?? last.closedAt ?? 0) < cutoff) break;
      cursor = page.nextCursor;
    }
    return found;
  }

  /** The newest comment a bot wrote on the item, as one line. */
  async function lastBotComment(uid: string, version: string | undefined) {
    const key = `${uid}:${version ?? ''}`;
    if (version && commentCache.has(key)) return commentCache.get(key)!;
    let text: string | null = null;
    let cursor: string | undefined;
    for (let i = 0; i < 5; i++) {
      const page = await read<{ events: Event[]; nextCursor?: string }>(
        'bot', 'item', 'show', `--id=${uid}`, ...(cursor ? ['--after', cursor] : []));
      for (const event of page.events) {
        if (event.kind === 'commented' && event.actor?.kind === 'bot' && typeof event.data.text === 'string') {
          text = label(plain(event.data.text), 100) || text;
        }
      }
      if (!page.nextCursor) break;
      cursor = page.nextCursor;
    }
    if (version) {
      if (commentCache.size >= 500) commentCache.delete(commentCache.keys().next().value!);
      commentCache.set(key, text);
    }
    return text;
  }

  async function itemResult(item: Item) {
    return label(plain(item.closeNote), 100) || (await lastBotComment(item.uid, item.lastEventId).catch(() => null));
  }

  function sessionsFor(bot: Bot, work: ActiveWork | undefined) {
    if (!work) return [];
    const owner = { bot: bot.name };
    return [
      ...work.workers.map(worker => ({ ...owner, kind: 'worker', ...worker, chatId: null })),
      ...Array.from(work.chats).sort(([a], [b]) => a.localeCompare(b)).map(([chatId, chat]) =>
        ({ ...owner, kind: 'chat', ...chat, chatId }))
    ];
  }

  function sessionTitle(session: ReturnType<typeof sessionsFor>[number], chats: Chat[] | null) {
    return label(chats?.find(chat => chat.id === session.chatId)?.title) || session.title;
  }

  async function boardSessions(bots: Bot[], activity: Map<string, ActiveWork>, avatars: Map<string, string>) {
    const sessions = bots.flatMap(bot => sessionsFor(bot, activity.get(bot.name))).slice(0, boardSessionLimit);
    await Promise.all(bots.map(async bot => {
      const active = sessions.filter(session => session.bot === bot.name && session.chatId !== null);
      if (!active.length) return;
      const chats = await listChats(bot).catch(() => null);
      if (!validChats(chats)) return;
      for (const session of active) {
        session.title = sessionTitle(session, chats);
      }
    }));
    const avatarByBot = new Map(bots.map(bot => [bot.name, avatars.get(bot.id) ?? null]));
    return sessions.map(session => ({ ...session, avatar: avatarByBot.get(session.bot) ?? null }));
  }

  async function findItemUid(bot: Bot, number: number) {
    // Orca's item show takes a UID or an unscoped number.
    for await (const page of itemPages(bot, '--all')) {
      const uid = page.find(item => item.number === number)?.uid;
      if (uid) return uid;
    }
    return null;
  }

  async function showItem(bot: Bot, uid: string) {
    const show = (after?: string) => read<{ item: Item; events: Event[]; nextCursor?: string }>(
      'bot', 'item', 'show', `--id=${uid}`, ...(after ? ['--after', after] : [])
    );
    const page = await show();
    return page.item.owner.botId === bot.id ? { page, show } : null;
  }

  async function buildBoard() {
    const bots = await listBots();
    const now = Date.now();
    const [activity, avatars, lists, dones] = await Promise.all([
      activeWorkByBot(), readMascots(signal), Promise.all(bots.map(openItems)),
      // One failed read makes the whole closed list unknown (null), which the app tells apart from none.
      Promise.all(bots.map(bot => recentDone(bot, now))).catch(() => null)
    ]);
    const sessions = await boardSessions(bots, activity, avatars);
    signal.throwIfAborted();
    const tasks = lists.flatMap((items, i) => items.map(item => ({
      bot: bots[i].name, avatar: avatars.get(bots[i].id) ?? null, number: item.number,
      title: label(item.title, 120), status: item.status, chatId: item.chat?.id ?? null,
      lastActivityAt: item.lastActivityAt ?? null, result: label(item.wait?.text, 100) || null
    })));
    tasks.sort((a, b) => boardStatuses.indexOf(a.status) - boardStatuses.indexOf(b.status) || newestFirst(a, b));
    // Counted before the board's 30-row cap; each group then has its own row cap.
    const waiting = tasks.filter(task => task.status === 'needs_you');
    const working = tasks.filter(task => task.status === 'in_progress' || task.status === 'waiting');
    let doneRows: unknown[] | null = null;
    let doneCount = 0;
    if (dones) {
      const closed = dones.flatMap((items, i) => items.map(item => ({ bot: bots[i], item })))
        .sort((a, b) => b.item.closedAt! - a.item.closedAt!);
      doneCount = closed.length;
      doneRows = await Promise.all(closed.slice(0, activityRowCap.done).map(async ({ bot, item }) => ({
        bot: bot.name, avatar: avatars.get(bot.id) ?? null, number: item.number,
        title: label(item.title, 120), chatId: item.chat?.id ?? null, closedAt: item.closedAt!,
        result: await itemResult(item)
      })));
    }
    signal.throwIfAborted();
    return {
      updatedAt: Date.now(),
      bots: bots.map((bot, i) => {
        const activeWork = activeWorkTitle(activity.get(bot.name));
        return { id: bot.id, name: bot.name, avatar: avatars.get(bot.id) ?? null, paused: bot.paused,
          working: activeWork !== null, activeWork, needsYou: lists[i].filter(item => item.status === 'needs_you').length };
      }),
      sessions, tasks: tasks.slice(0, 30),
      activity: {
        waiting: { count: waiting.length, rows: waiting.slice(0, activityRowCap.waiting) },
        working: { count: working.length, rows: working.slice(0, activityRowCap.working) },
        done: doneRows && { count: doneCount, rows: doneRows }
      }
    };
  }

  return {
    listBots,
    listChats,
    readItemPage,
    activeWorkByBot,
    installedAgents,
    findChat,
    async optionsChat(bot: Bot) {
      const chats = openChats(await listChats(bot));
      return chats.find(chat => chat.home) ?? chats[0];
    },
    findItemUid,
    showItem,
    async notificationRows() {
      const bots = await listBots();
      // Two serial reads across the bots leave room for foreground requests even while summary uses a third slot.
      async function readEachBot<T>(readBot: (bot: Bot) => Promise<T>) {
        const results: T[] = [];
        for (const bot of bots) results.push(await readBot(bot));
        return results;
      }
      const activityRequest = activeWorkByBot(true).catch(() => null);
      const chatsRequest = activityRequest.then(activity => activity && readEachBot(async bot => {
        const chats = await listChats(bot).catch(() => null);
        return validChats(chats) ? chats : null;
      }));
      // The newest closed item per bot (read in the same serial pass), so a completion shows up
      // even when no open item changed. One failed read leaves the whole digest unknown.
      let doneFailed = false;
      const [lists, activity, chats] = await Promise.all([readEachBot(async bot => {
        const open = await openItems(bot);
        const page: { items: Item[] } | null = await read<{ items: Item[] }>(
          'bot', 'item', 'list', `--bot=${bot.name}`, '--status', 'done', '--limit', '1').catch(() => null);
        if (!page) doneFailed = true;
        return { open, head: page?.items.map(item => [bot.name, item.number, item.closedAt ?? null, item.lastEventId ?? null]) ?? [] };
      }), activityRequest, chatsRequest]);
      const done = doneFailed ? null : lists.flatMap(list => list.head);
      const openLists = lists.map(list => list.open);
      const waiting = openLists.map(items => items.filter(item => item.status === 'needs_you'));
      return {
        board: openLists.flatMap((items, i) => items.map(item =>
          [bots[i].name, item.number, item.status, item.lastActivityAt ?? null, item.title, item.chat?.id ?? null])),
        items: waiting.flatMap((items, i) => items.map(item =>
          [bots[i].name, item.number, item.status, item.lastActivityAt ?? null])),
        done,
        // Bot home worktrees from the same worktree ps read, so watching tabs adds no CLI call.
        homes: activity && bots.flatMap(bot => {
          const home = activity.get(bot.name)?.home;
          return home ? [[bot.id, home] as const] : [];
        }),
        botDetails: activity && chats && bots.map((bot, i) => {
          const listing = chats[i];
          if (!listing) return [bot.id, null] as const;
          const chat = openChats(listing)[0];
          const work = activity.get(bot.name);
          return [bot.id, {
            row: [bot.id, chat?.lastActivityAt ?? null, chat?.lastSaid ?? null, waiting[i].length,
              activeWorkTitle(work), Array.from(work?.chats.keys() ?? []).sort()],
            sessions: sessionsFor(bot, work).slice(0, boardSessionLimit).map(session =>
              [session.bot, session.chatId, sessionTitle(session, listing)])
          }] as const;
        })
      };
    },
    board() {
      const hit = sharedBoards.get(orcaBin);
      const fresh = hit && (hit.doneAt === null || performance.now() - hit.doneAt < sharedBoardMs);
      const own = () => {
        const promise = buildBoard();
        const entry = { promise, doneAt: null as number | null };
        sharedBoards.set(orcaBin, entry);
        promise.then(() => { entry.doneAt = performance.now(); }, () => {
          if (sharedBoards.get(orcaBin) === entry) sharedBoards.delete(orcaBin);
        });
        return promise;
      };
      // A shared read that was cut short by its own request is retried here.
      return fresh ? (hit.promise as ReturnType<typeof buildBoard>).catch(() => own()) : own();
    },
    async bots() {
      const bots = await listBots();
      const [previews, avatars, activity] = await Promise.all([
        Promise.all(bots.map(bot => Promise.all([needsYou(bot), latestChat(bot)]))),
        readMascots(signal), activeWorkByBot()
      ]);
      signal.throwIfAborted();
      return bots.map((bot, index) => {
        const [items, chat] = previews[index];
        const work = activity.get(bot.name);
        const activeWork = activeWorkTitle(work);
        return {
          id: bot.id, name: bot.name, specialty: bot.specialty ?? null, paused: bot.paused,
          working: activeWork !== null, activeWork,
          needsYou: items.length, avatar: avatars.get(bot.id) ?? null,
          lastActivityAt: chat?.lastActivityAt ?? null, lastSaid: chat?.lastSaid ?? null
        };
      });
    },
    /** [tabs] reads a bot home's PC tabs; undefined (unreadable) keeps every chat in the main list. */
    async chats(bot: Bot, tabs: (worktree: string) => Promise<string[] | undefined>) {
      const [chats, activity] = await Promise.all([listChats(bot), activeWorkByBot()]);
      const work = activity.get(bot.name);
      const open = work?.home ? await tabs(work.home) : undefined;
      signal.throwIfAborted();
      return openChats(chats).map(chat => ({
        id: chat.id, title: chat.title ?? null, home: chat.home, lastActivityAt: chat.lastActivityAt ?? null,
        working: work?.chats.has(chat.id) ?? false,
        // Home is a pinned tab on the PC.
        open: chat.home || (open?.includes(chat.id) ?? true),
        lastAsked: chat.lastAsked ?? null, lastSaid: chat.lastSaid ?? null
      }));
    },
    async messages(
      bot: Bot, chatId: string, limit: number, history: OrcaWrite['history'], images: ReturnType<typeof createChatImages>
    ) {
      if (!await findChat(bot, chatId, true)) return null;

      const [{ state, entries }, activity] = await Promise.all([
        read<{ state?: string; entries: Entry[] }>('agent', 'read', `orca_session_id:${chatId}`, '--limit', String(limit)),
        activeWorkByBot()
      ]);
      const workers: WorkLabel[] = [];
      for (const worker of activity.get(bot.name)?.workers ?? []) {
        if (!workers.some(existing => existing.title === worker.title)) workers.push(worker);
        if (workers.length === 10) break;
      }
      const messages = entries.filter(entry => entry.kind === 'message');
      // The structured history carries what the text does not: image refs, a stable item id and typedBy (typed by the owner).
      const structured = messages.length === 0 ? [] : await history(chatId, messages.length, signal).catch(() => []);
      const overlap = Math.min(messages.length, structured.length);
      const suffix = structured.slice(structured.length - overlap);
      const offset = messages.length - overlap;
      // If Orca changed while the two reads ran, omit refs when their message suffix cannot be matched.
      const matched = suffix.every(({ role, text }, index) =>
        role === messages[offset + index].role && text === messages[offset + index].text);

      const imageBudget = AbortSignal.timeout(imageBudgetMs);
      const imageTimeout = new Promise<ChatImage[]>(resolve => {
        imageBudget.addEventListener('abort', () => resolve([]), { once: true });
      });
      const result: Entry[] = [];
      let index = 0;
      for (const entry of entries) {
        if (entry.kind === 'tool') result.push({ kind: entry.kind, name: entry.name, state: entry.state ?? null });
        if (entry.kind !== 'message') continue;
        const known = matched ? suffix[index - offset] : undefined;
        const refs = known?.refs ?? [];
        index++;
        let found: ChatImage[] = [];
        if (!imageBudget.aborted) {
          try {
            const textRefs = entry.role === 'assistant' ? textImageRefs(entry.text) : [];
            found = await Promise.race([imageTimeout, images.issue(bot.name, chatId, [...textRefs, ...refs], imageBudget)]);
          } catch {
            // Images are optional even when file verification fails.
          }
        }
        result.push({
          kind: entry.kind, role: entry.role, text: entry.text,
          ...(found.length ? { images: found } : {}),
          ...(matched && known?.id ? { id: known.id } : {}),
          ...(matched && known?.typed ? { typed: true } : {})
        });
      }
      return { state: state ?? null, activeWorkers: workers, entries: result };
    },
    async items() {
      const lists = await Promise.all((await listBots()).map(async bot =>
        (await needsYou(bot)).map(item => ({
          bot: bot.name, number: item.number, title: item.title, status: item.status,
          chatId: item.chat?.id ?? null, lastActivityAt: item.lastActivityAt ?? null,
          questionId: item.question?.eventId ?? null
        }))
      ));
      return lists.flat().sort(newestFirst);
    },
    async item(bot: Bot, number: number) {
      const uid = await findItemUid(bot, number);
      const resolved = uid && await showItem(bot, uid);
      if (!resolved) return null;
      const { show } = resolved;
      let { page } = resolved;
      const { item } = page;

      let question: {
        eventId: string; text: string; options: string[]; reason: string | null;
        questions: { prompt: string; options: { label: string; detail: string | null }[]; recommended: number | null }[];
      } | null = null;
      if (item.question) {
        const eventId = item.question.eventId;
        while (true) {
          const event = page.events.find(event => event.id === eventId);
          if (event) {
            if (typeof event.data.text === 'string') {
              const ask = event.data.ask;
              const questions = (ask?.questions ?? []).map(q => ({
                prompt: typeof q.prompt === 'string' ? q.prompt.trim() : '',
                options: q.options.map(option => ({
                  label: option.label, detail: typeof option.detail === 'string' && option.detail.trim() ? option.detail.trim() : null
                })),
                recommended: Number.isInteger(q.recommended) && (q.recommended as number) >= 0 && (q.recommended as number) < q.options.length
                  ? q.recommended as number : null
              }));
              question = {
                eventId,
                text: event.data.text,
                // Flat labels stay for clients that predate the per-question list.
                options: questions.flatMap(q => q.options.map(option => option.label)),
                reason: typeof ask?.context === 'string' && ask.context.trim() ? ask.context.trim() : null,
                questions
              };
            }
            break;
          }
          if (!page.nextCursor) break;
          page = await show(page.nextCursor);
        }
      }
      const result = (item.status === 'done' ? await itemResult(item) : null) || label(item.wait?.text, 100) || null;
      return {
        bot: bot.name, number: item.number, title: item.title, status: item.status,
        chatId: item.chat?.id ?? null, result, question
      };
    },
    async quota(settings?: string, displayOptions?: { strict?: boolean }) {
      const { rateLimits } = await read<{ rateLimits?: unknown }>('account', 'list');
      return toQuota(rateLimits, await readDisplay(settings, displayOptions));
    },
    async summary() {
      if (!summaryId) return null;
      const { runs } = await read<{ runs: Run[] }>('automations', 'runs', '--id', summaryId, '--limit', '20');
      const run = runs.find(run => run.trigger === 'scheduled' && run.status === 'completed');
      if (!run || typeof run.outputSnapshot?.content !== 'string') return null;
      const { automation } = await read<{ automation: { bot?: { botId: string } } }>(
        'automations', 'show', '--id', summaryId
      );
      const botId = automation.bot?.botId;
      if (typeof botId !== 'string' || !botId) throw new OrcaError();
      const bot = (await listBots()).find(bot => bot.id === botId)?.name ?? botId;
      return { bot, runAt: run.scheduledFor, content: run.outputSnapshot.content, chatId: run.chatSessionId ?? null };
    }
  };
}
