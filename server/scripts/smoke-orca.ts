import { execFileSync } from 'node:child_process';
import { homedir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import { DEFAULT_ORCA_BIN, readConfig } from '../src/config.ts';
import { readFolders, groupsFor, conversation } from '../src/groups.ts';
import { createOrca } from '../src/orca.ts';
import { readAgentChoices, readDevice, readTabSessionIds, withOrcaDevice } from '../src/orca-write.ts';

const home = homedir();
const launchAgent = join(home, 'Library/LaunchAgents/dev.okumura.orca-bot-remote.plist');
let settings: NodeJS.ProcessEnv | undefined;
try {
  settings = JSON.parse(execFileSync('/usr/bin/plutil', [
    '-extract', 'EnvironmentVariables', 'json', '-o', '-', launchAgent
  ], { encoding: 'utf8', timeout: 3000, stdio: ['ignore', 'pipe', 'pipe'] }));
} catch {
  // Report a fixed diagnostic after the version line. Never print the plist or process output.
}

const requestedBin = settings?.ORCA_BIN ?? DEFAULT_ORCA_BIN;
const orcaBin = isAbsolute(requestedBin) ? requestedBin : DEFAULT_ORCA_BIN;
try {
  const version = execFileSync(orcaBin, ['--version'], {
    env: { HOME: home, PATH: '/usr/bin:/bin' }, encoding: 'utf8', timeout: 5000,
    stdio: ['ignore', 'pipe', 'pipe']
  }).trim();
  if (!/^\d+\.\d+\.\d+(?:[-+][A-Za-z0-9.+-]+)?$/.test(version)) throw new Error();
  console.log(`Orca ${version}`);
} catch {
  console.log('Orca --version NG');
  process.exitCode = 1;
}

async function check<T>(label: string, run: () => T | Promise<T>) {
  try {
    const result = await run();
    console.log(`${label} OK`);
    return result;
  } catch {
    console.log(`${label} NG`);
    process.exitCode = 1;
  }
}

await check('本番設定（LaunchAgent・トークン）', () => {
  if (!settings) throw new Error();
  readConfig(settings);
});

const signal = AbortSignal.timeout(60_000);
const orca = createOrca(orcaBin, undefined, signal, performance.now() + 60_000);
let visible: Set<string> | undefined;
const worktree = await check('CLI（bot list / bot chats / bot item list / worktree ps）', async () => {
  const bots = await orca.listBots(false);
  if (!Array.isArray(bots) || !bots.length ||
      !bots.every(bot => typeof bot?.id === 'string' && bot.id && typeof bot.name === 'string' && bot.name &&
        typeof bot.paused === 'boolean')) throw new Error();
  visible = new Set(bots.map(bot => bot.id));
  const bot = bots[0]!;
  const chats = await orca.listChats(bot);
  const { items } = await orca.readItemPage(bot);
  if (!Array.isArray(chats) || !chats.every(chat => typeof chat?.id === 'string' && typeof chat.home === 'boolean') ||
      !Array.isArray(items) || !items.every(item => typeof item?.uid === 'string' &&
        Number.isSafeInteger(item.number) && typeof item.status === 'string' && item.owner?.botId === bot.id)) throw new Error();
  const worktrees = await orca.activeWorkByBot(true);
  const homeWorktree = Array.from(worktrees.values()).find(work => work.home)?.home;
  if (!homeWorktree) throw new Error();
  return homeWorktree;
});

const pairingLabel = 'ペアリング E2EE（session.tabs.list / bots.agentChoices）';
if (worktree) {
  await check(pairingLabel, () =>
    withOrcaDevice(readDevice(), AbortSignal.any([signal, AbortSignal.timeout(3000)]), async call => {
      await readTabSessionIds(call, worktree);
      await readAgentChoices(call);
    }));
} else {
  console.log(`${pairingLabel} SKIP（CLI 点検失敗）`);
}

await check('利用枠（account list・プロファイル設定）', async () => {
  const quota = await orca.quota(undefined, { strict: true });
  if (!quota.providers.length) throw new Error();
});

if (visible) {
  const ids = visible;
  await check('フォルダ（読取）', () => readFolders(ids));
  await check('グループ（一覧・履歴）', () =>
    withOrcaDevice(readDevice(), AbortSignal.any([signal, AbortSignal.timeout(5000)]), async call => {
      const groups = await groupsFor(call, ids);
      if (groups.length) await conversation(call, ids, groups[0]!.id);
      else console.log('グループ履歴 SKIP（対象なし）');
    }));
} else console.log('フォルダ・グループ SKIP（ボット一覧取得失敗）');

console.log('対象外 SKIP  bots.groups.send / bot item show / bots.session.start / bots.items.owner.comment / orchestration.partyLocation');
