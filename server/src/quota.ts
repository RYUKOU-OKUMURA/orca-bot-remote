import { readFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';

export type QuotaWindow = { group: string | null; minutes: number; usedPercent: number; resetsAt: number | null };
export type QuotaProvider = { id: string; name: string; plan: string | null; windows: QuotaWindow[] };
export type Quota = { display: 'used' | 'left'; providers: QuotaProvider[] };

type Raw = { usedPercent?: unknown; windowMinutes?: unknown; resetsAt?: unknown; group?: unknown; name?: unknown };

export const settingsFile = join(homedir(), 'Library/Application Support/orca/profiles/local-default/orca-data.json');

// Same order as the desktop popup puts them; anything else follows in Orca's order.
const order = ['claude', 'codex', 'antigravity'];
const names: Record<string, string> = {
  claude: 'Claude Code', codex: 'Codex', antigravity: 'Antigravity', cursor: 'Cursor', zcode: 'Z.ai',
  gemini: 'Gemini', 'opencode-go': 'OpenCode Go', kimi: 'Kimi', minimax: 'MiniMax', grok: 'Grok',
  copilot: 'Copilot', muse: 'Muse', deepseek: 'DeepSeek'
};

// Mirrors the desktop's group shortening ("Claude and GPT models" -> "Claude/GPT").
const shortGroup = (group: string) => group.replace(/\s+models$/i, '').replace(/\s+and\s+/gi, '/').trim() || group;

function window(raw: unknown, group: string | null): QuotaWindow | null {
  const { usedPercent, windowMinutes, resetsAt } = (raw ?? {}) as Raw;
  if (typeof usedPercent !== 'number' || !Number.isFinite(usedPercent) ||
      typeof windowMinutes !== 'number' || !(windowMinutes > 0)) return null;
  return {
    group, minutes: windowMinutes, usedPercent: Math.min(100, Math.max(0, Math.round(usedPercent))),
    resetsAt: typeof resetsAt === 'number' && Number.isFinite(resetsAt) ? resetsAt : null
  };
}

function windows(p: Record<string, unknown>): QuotaWindow[] {
  const out: (QuotaWindow | null)[] = [];
  const buckets = Array.isArray(p.buckets) ? p.buckets as Raw[] : [];
  if (buckets.length) {
    for (const b of buckets) {
      const label = typeof b.group === 'string' && b.group ? shortGroup(b.group) : typeof b.name === 'string' ? b.name : null;
      out.push(window(b, label));
    }
    out.push(window(p.monthly, null));
    // The weekly row is dropped when a bucket already says the same thing.
    const w = (p.weekly ?? null) as Raw | null;
    if (w && !buckets.some(b => b.windowMinutes === 10080 && b.usedPercent === w.usedPercent && b.resetsAt === w.resetsAt)) {
      out.push(window(w, null));
    }
  } else {
    out.push(window(p.session, null), window(p.weekly, null), window(p.fableWeekly, 'Fable'), window(p.monthly, null));
  }
  return out.filter((w): w is QuotaWindow => w !== null);
}

/** Only providers Orca reads successfully and the active account; nothing about accounts or credentials. */
export function toQuota(rateLimits: unknown, display: Quota['display']): Quota {
  const providers: QuotaProvider[] = [];
  for (const [key, value] of Object.entries((rateLimits ?? {}) as Record<string, unknown>)) {
    const p = value as Record<string, unknown> | null;
    if (!p || typeof p !== 'object' || p.status !== 'ok' || typeof p.provider !== 'string') continue;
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

/** The desktop's "used / left" toggle; unreadable settings mean the desktop default, used. */
export async function readDisplay(file = settingsFile): Promise<Quota['display']> {
  try {
    const ui = (JSON.parse(await readFile(file, 'utf8')) as { ui?: { usagePercentageDisplay?: unknown } }).ui;
    return ui?.usagePercentageDisplay === 'remaining' || ui?.usagePercentageDisplay === 'left' ? 'left' : 'used';
  } catch {
    return 'used';
  }
}
