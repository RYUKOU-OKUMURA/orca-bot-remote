import type { ServerResponse } from 'node:http';
import { boardSessionLimit, createOrca } from './orca.ts';
import type { OrcaWrite } from './orca-write.ts';
import type { MemoTask } from './tasks.ts';

type BotDetails = { row: unknown[]; sessions: unknown[][] };
type Snapshot = {
  items?: string; summary?: number | null; bots?: string; board?: string; done?: string; sessions?: string; memoTasks?: string;
  botDetails?: Map<string, BotDetails>;
  /** Bot ID → its PC tab chat IDs, sorted and joined. */
  tabs?: Map<string, string>;
};

// A different CLI listing order alone is not a change.
function digest(rows: unknown[][]) {
  return rows.map(row => JSON.stringify(row)).sort().join('\n');
}

function event(name: string, data: object) {
  return `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
}

function writeFrame(client: ServerResponse, frame: string) {
  if (!client.write(frame)) client.destroy(); // Bound queued data for a stalled reader.
}

function tabDigest(tabs: Map<string, string>) {
  return digest(Array.from(tabs));
}

function memoDigest(tasks: MemoTask[]) {
  return digest(tasks.map(task => [task.id, task.done, task.title, task.note, task.due, task.bot, task.updatedAt]));
}

export function createEvents(orcaBin: string, summaryId: string | undefined, readTimeoutMs: number,
  listTasks: () => Promise<MemoTask[]>, pollIntervalMs = 10_000, keepaliveIntervalMs = 25_000,
  tabs: OrcaWrite['tabs'] = async () => new Map()) {
  const clients = new Set<ServerResponse>();
  let last: Snapshot = {};
  let check: AbortController | undefined;
  let timer: NodeJS.Timeout | undefined;
  let ping: NodeJS.Timeout | undefined;
  let taskRead = 0;
  let latestTaskRead = 0;

  function stop() {
    clearTimeout(timer);
    clearInterval(ping);
    check?.abort();
    timer = undefined;
    ping = undefined;
    check = undefined;
    last = {};
    latestTaskRead = ++taskRead;
  }

  function broadcast(frame: string) {
    for (const client of clients) writeFrame(client, frame);
  }

  function change(changes: Record<string, boolean>) {
    broadcast(event('change', {
      items: false, summary: false, bots: false, board: false, memoTasks: false, chats: false, ...changes, at: Date.now()
    }));
  }

  async function poll() {
    const controller = new AbortController();
    check = controller;
    const read = ++taskRead;
    const orca = createOrca(orcaBin, summaryId, controller.signal, performance.now() + readTimeoutMs);
    const [[rows, botTabs], summary, memoTasks] = await Promise.all([
      orca.notificationRows().then(async rows => [rows, rows.homes && await tabs(
        rows.homes.map(([, home]) => home), controller.signal
      ).then(byHome => new Map(rows.homes!.flatMap(([id, home]) => {
        const ids = byHome.get(home);
        return ids ? [[id, ids.join('\n')] as const] : [];
      })), () => undefined)] as const).catch(() => [undefined, undefined] as const),
      orca.summary().then(value => value?.runAt ?? null).catch(() => undefined),
      listTasks().then(memoDigest, () => undefined)
    ]);
    if (controller.signal.aborted) return;
    controller.abort(); // Cancel sibling CLI reads left running after a failed page.
    const previous = last;
    const freshTasks = memoTasks !== undefined && read > latestTaskRead;
    if (freshTasks) latestTaskRead = read;
    // An unsuccessful chat read must not replace the last visible data for that bot.
    const botDetails = rows?.botDetails ? new Map(rows.botDetails.flatMap(([id, details]) => {
      const known = details ?? previous.botDetails?.get(id);
      return known ? [[id, known] as const] : [];
    })) : previous.botDetails;
    const knownBots = botDetails && Array.from(botDetails.values());
    // A bot whose tabs could not be read keeps its last tabs.
    const tabSets = botTabs ? new Map([...previous.tabs ?? [], ...botTabs]) : previous.tabs;
    const next: Snapshot = {
      botDetails,
      tabs: tabSets,
      memoTasks: freshTasks ? memoTasks : previous.memoTasks,
      board: rows ? digest(rows.board) : previous.board,
      done: rows?.done ? digest(rows.done) : previous.done,
      sessions: knownBots && JSON.stringify(knownBots.flatMap(bot => bot.sessions).slice(0, boardSessionLimit)),
      items: rows ? digest(rows.items) : previous.items,
      bots: knownBots && digest(knownBots.map(bot => bot.row)),
      summary: summary === undefined ? previous.summary : summary
    };
    const changes = {
      board: previous.board !== undefined && previous.board !== next.board,
      items: previous.items !== undefined && previous.items !== next.items,
      summary: previous.summary !== undefined && previous.summary !== next.summary,
      bots: previous.bots !== undefined && previous.bots !== next.bots,
      memoTasks: previous.memoTasks !== undefined && previous.memoTasks !== next.memoTasks,
      // Only chat lists follow PC tab changes; notifications and widgets ignore this flag.
      chats: previous.tabs !== undefined && tabSets !== undefined && tabDigest(previous.tabs) !== tabDigest(tabSets)
    };
    // A completion alone changes the board's closed list.
    if (previous.done !== undefined && previous.done !== next.done) changes.board = true;
    // The board response carries memoTasks, so clients that only watch board still refresh it.
    if (changes.memoTasks) changes.board = true;
    // Bot changes already refresh the board. Session titles can change independently.
    if (!changes.bots && previous.sessions !== undefined && previous.sessions !== next.sessions) changes.board = true;
    if (changes.items || changes.summary || changes.bots || changes.board || changes.chats) change(changes);
    last = next;
    timer = setTimeout(poll, pollIntervalMs);
  }

  return {
    subscribe(response: ServerResponse) {
      if (clients.size >= 8) return false;
      response.setTimeout(0);
      response.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'X-Accel-Buffering': 'no'
      });
      writeFrame(response, event('ready', { at: Date.now() }));
      if (response.destroyed) return true;
      clients.add(response);
      response.once('close', () => {
        clients.delete(response);
        if (!clients.size) stop();
      });
      if (clients.size === 1) {
        ping = setInterval(broadcast, keepaliveIntervalMs, ': ping\n\n');
        void poll();
      }
      return true;
    },
    // Called after a task write so connected apps refresh without waiting for the next poll.
    async tasksChanged() {
      if (!clients.size || last.memoTasks === undefined) return;
      const read = ++taskRead;
      const memoTasks = await listTasks().then(memoDigest, () => undefined);
      if (memoTasks === undefined || read <= latestTaskRead || last.memoTasks === undefined) return;
      latestTaskRead = read;
      if (memoTasks === last.memoTasks) return;
      last = { ...last, memoTasks };
      change({ board: true, memoTasks: true });
    },
    close() {
      stop();
      for (const client of clients) {
        const socket = client.socket;
        client.end();
        socket?.destroySoon();
      }
    }
  };
}
