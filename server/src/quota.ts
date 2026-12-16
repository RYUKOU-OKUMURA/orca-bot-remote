import { execFile } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';

// label replaces the length-based name ("5時間", "週", "月") when the desktop shows another one: Plan, MCP or the window's own name.
export type QuotaWindow = {
  group: string | null; label: string | null; minutes: number; usedPercent: number; resetsAt: number | null;
};
export type QuotaProvider = { id: string; name: string; plan: string | null; windows: QuotaWindow[] };
export type Quota = { display: 'used' | 'left'; providers: QuotaProvider[] };

type Raw = {
  usedPercent?: unknown; windowMinutes?: unknown; resetsAt?: unknown; group?: unknown; name?: unknown; windowName?: unknown;
};

export const profileDir = join(homedir(), 'Library/Application Support/orca/profiles/local-default');

// Same order as the desktop popup puts them; anything else follows in Orca's order.
const order = ['claude', 'codex', 'antigravity'];
const names: Record<string, string> = {
  claude: 'Claude Code', codex: 'Codex', antigravity: 'Antigravity', cursor: 'Cursor', zcode: 'Z.ai',
  gemini: 'Gemini', 'opencode-go': 'OpenCode Go', kimi: 'Kimi', minimax: 'MiniMax', grok: 'Grok',
  copilot: 'Copilot', muse: 'Muse', deepseek: 'DeepSeek'
};

// Mirrors the desktop's group shortening ("Claude and GPT models" -> "Claude/GPT").
const shortGroup = (group: string) => group.replace(/\s+models$/i, '').replace(/\s+and\s+/gi, '/').trim() || group;

function window(raw: unknown, group: string | null, label: string | null = null, allowUnknownLength = false): QuotaWindow | null {
  const { usedPercent, windowMinutes, resetsAt } = (raw ?? {}) as Raw;
  if (typeof usedPercent !== 'number' || !Number.isFinite(usedPercent) ||
      typeof windowMinutes !== 'number' || !(allowUnknownLength ? windowMinutes >= 0 : windowMinutes > 0)) return null;
  return {
    group, label, minutes: windowMinutes, usedPercent: Math.min(100, Math.max(0, Math.round(usedPercent))),
    resetsAt: typeof resetsAt === 'number' && Number.isFinite(resetsAt) ? resetsAt : null
  };
}

// Same name the desktop shows for a window whose length Orca does not know: the window's own name without "Limit Remaining".
const ownName = (b: Raw) => typeof b.windowName === 'string' ? b.windowName.replace(/\s*limit remaining$/i, '').trim() : '';

function windows(p: Record<string, unknown>): QuotaWindow[] {
  const out: (QuotaWindow | null)[] = [];
  const buckets = Array.isArray(p.buckets) ? p.buckets as Raw[] : [];
  if (buckets.length) {
    for (const b of buckets) {
      const group = typeof b.group === 'string' && b.group ? shortGroup(b.group) : null;
      const name = typeof b.name === 'string' ? b.name : null;
      const own = b.windowMinutes === 0 ? ownName(b) || null : null;
      // A bucket without a group is shown by its own name (Cursor).
      out.push(window(b, group, group ? own : name ?? own, true));
    }
    out.push(window(p.monthly, null, p.provider === 'cursor' ? 'Plan' : null));
    // The weekly row is dropped when a bucket already says the same thing.
    const w = (p.weekly ?? null) as Raw | null;
    if (w && p.provider !== 'copilot' &&
        !buckets.some(b => b.windowMinutes === 10080 && b.usedPercent === w.usedPercent && b.resetsAt === w.resetsAt)) {
      out.push(window(w, null));
    }
  } else {
    out.push(window(p.session, null), window(p.weekly, null), window(p.fableWeekly, 'Fable'),
      window(p.monthly, null, p.provider === 'zcode' ? 'MCP' : null));
  }
  return out.filter((w): w is QuotaWindow => w !== null);
}

const codexSignIn = /sign in|log ?in|log(?:ged)? out|unauthori[sz]ed|authenticat|credential|token/i;

/** Only providers with values (Orca keeps the last ones when a refresh fails) and the active account; nothing about accounts or credentials. */
export function toQuota(rateLimits: unknown, display: Quota['display']): Quota {
  const providers: QuotaProvider[] = [];
  for (const [key, value] of Object.entries((rateLimits ?? {}) as Record<string, unknown>)) {
    const p = value as Record<string, unknown> | null;
    if (!p || typeof p !== 'object' || typeof p.provider !== 'string') continue;
    // A failed refresh keeps Orca's last values with status "error" and the desktop still shows them,
    // except for a Codex that needs signing in again.
    if (p.status !== 'ok' && p.status !== 'error') continue;
    if (p.status === 'error' && p.provider === 'codex' && codexSignIn.test(String(p.error ?? ''))) continue;
    const w = windows(p);
    if (!w.length) continue;
    providers.push({
      id: p.provider, name: names[p.provider] ?? key, plan: typeof p.planType === 'string' ? p.planType : null, windows: w
    });
  }
  const rank = (id: string) => order.includes(id) ? order.indexOf(id) : order.length;
  providers.sort((a, b) => rank(a.id) - rank(b.id));
  return { display, providers };
}

function sqliteDisplay(dir: string): Promise<string> {
  return new Promise((resolve, reject) => {
    // Read-only and bounded: a stuck read must not hold the server. The system sqlite3 also reads the live WAL file.
    execFile('/usr/bin/sqlite3', ['-readonly', `file:${join(dir, 'profile-state.db')}?mode=ro`,
      "select json_extract(payload, '$.usagePercentageDisplay') from profile_state_documents where domain = 'ui'"],
    { timeout: 2000, env: { HOME: homedir() } }, (error, stdout) => {
      if (error) reject(error);
      else resolve(stdout.trim());
    });
  });
}

/**
 * The desktop's "used / left" toggle. Current Orca keeps it in profile-state.db (the .authority file says so);
 * older profiles keep it in orca-data.json. Anything unreadable means the desktop default, used.
 */
export async function readDisplay(dir = profileDir, { strict = false } = {}): Promise<Quota['display']> {
  // Even a stuck file read must not hold the answer.
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error('Orca の利用枠表示設定の読み取りがタイムアウトしました。')), 2500);
    });
    return await Promise.race([readSetting(dir, strict), timeout]);
  } catch (error) {
    if (strict) throw error;
    return 'used';
  } finally {
    clearTimeout(timer);
  }
}

async function readSetting(dir: string, strict: boolean): Promise<Quota['display']> {
  const authority = (await readFile(join(dir, 'profile-state.db.authority'), 'utf8').catch(() => '')).trim();
  // The smoke check requires the current profile store, even when an older JSON file is still present.
  if (strict && authority !== 'sqlite') throw new Error('Orca の SQLite プロファイル設定が見つかりません。');
  const value = authority === 'sqlite' ? await sqliteDisplay(dir)
    : (JSON.parse(await readFile(join(dir, 'orca-data.json'), 'utf8')) as { ui?: { usagePercentageDisplay?: unknown } }).ui?.usagePercentageDisplay;
  if (strict && value !== 'used' && value !== 'remaining' && value !== 'left') {
    throw new Error('Orca の利用枠表示設定の値が無効です。');
  }
  return value === 'remaining' || value === 'left' ? 'left' : 'used';
}
