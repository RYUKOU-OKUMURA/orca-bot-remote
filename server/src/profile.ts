import { execFile } from 'node:child_process';
import { stat } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { promisify } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';

async function stamp(path: string) {
  try {
    const s = await stat(path, { bigint: true });
    if (!s.isFile()) throw new Error();
    return [s.dev, s.ino, s.size, s.ctimeNs].join(':');
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return null;
    throw error;
  }
}

// Without sidecars, opening a WAL database normally can create them or fail
// with CANTOPEN. Only accept an immutable read if the main file stayed stable
// and no journal appeared. Live reads always use SQLite's WAL snapshot.
export async function profileQuery(dir: string, sql: string) {
  return readonlyQuery(join(dir, 'profile-state.db'), sql);
}

export async function checkGroupSchema(dir = join(homedir(), 'Library/Application Support/Orca')) {
  // Prepare only. No record is fetched, and the runtime group store is never initialized.
  await readonlyQuery(join(dir, 'orchestration.db'), `
    select id, record from bot_groups order by rowid limit 0;
    select sequence, id, group_id, record from bot_group_messages limit 0;
    select group_id, sidebar_order, latest from bot_group_sidebar limit 0;
    select operation_id, dispatch_id from bot_group_worker_operations order by rowid limit 0;
    select id, group_id, thread_id, operation_id, message_id, after_sequence, reply_order, reply_tie, turn_excerpt
      from bot_group_posted_replies limit 0;`);
}

async function readonlyQuery(path: string, sql: string) {
  const snapshot = () => Promise.all(['', '-wal', '-shm', '-journal'].map(suffix => stamp(path + suffix)));
  const signal = AbortSignal.timeout(2000);
  async function read() {
    for (let attempt = 0; attempt < 3; attempt++) {
      if (attempt) await delay(25, undefined, { signal });
      const [db, wal, shm, journal] = await snapshot();
      if (!db || journal || !!wal !== !!shm) continue;
      const url = pathToFileURL(path);
      url.searchParams.set('mode', 'ro');
      if (!wal) url.searchParams.set('immutable', '1');
      try {
        const { stdout } = await promisify(execFile)('/usr/bin/sqlite3', ['-readonly', url.href, sql],
          { signal, killSignal: 'SIGKILL', env: { HOME: homedir() } });
        const [now, live, shared, rollback] = await snapshot();
        if (now === db && !rollback && (wal ? live && shared : !live && !shared)) return stdout.trim();
      } catch (error) {
        if (attempt === 2 || signal.aborted) throw error;
      }
    }
    throw new Error('プロファイルの状態が変化しました。');
  }
  return Promise.race([read(), new Promise<never>((_, reject) =>
    signal.addEventListener('abort', () => reject(signal.reason), { once: true }))]);
}
