import { execFile, type ChildProcess, type ExecFileException } from 'node:child_process';
import { createHmac, randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { open, realpath, stat, type FileHandle } from 'node:fs/promises';
import type { ServerResponse } from 'node:http';
import { homedir } from 'node:os';
import { basename, isAbsolute, join, relative, sep } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { attachmentStore, maxUploadBytes, rasterExtensionType, rasterHeaderType } from './attachments.ts';

export type ImageRef = { path: string; alt: string | null };
export type ChatImage = { id: string; name: string; alt: string | null };
type Registered = { bot: string; chat: string; realPath: string };
type ImageVersion = { realPath: string; mtimeMs: number; size: number };

const key = randomBytes(32);
const maxRegistered = 2_000;
export const imageBudgetMs = 2_000;
const home = homedir();
const allowedRoots = [
  attachmentStore(),
  ...['Library/Application Support/orca/chat-scratch', '.orca/bots', '.cache', 'Downloads',
    '.gemini/antigravity-cli/brain', 'Obsidian Vault'].map(dir => join(home, dir))
];

function localPath(value: string, decode: boolean) {
  if (/^file:\/\//i.test(value)) {
    const match = /^file:\/\/(?:localhost)?(\/[^?#]*)$/i.exec(value);
    if (!match) return null;
    value = match[1];
    decode = true;
  }
  if (decode) {
    try { value = decodeURIComponent(value); } catch { return null; }
  }
  if (value.startsWith('~/')) value = home + value.slice(1);
  return isAbsolute(value) && !/\p{Cc}/u.test(value) && !value.split(sep).includes('..') ? value : null;
}

export function textImageRefs(text: string): ImageRef[] {
  const refs: ImageRef[] = [];
  // Match inline code as a unit so a Markdown example inside it cannot become a link.
  const tokens = /(?<![\\`])(`+)([^`\r\n]+)\1(?!`)|(?<!\\)(!?)\[([^\[\]\r\n]{0,1000})\]\((?:<([^>\r\n]+)>|((?:[^()\r\n]|\([^()\r\n]*\))+?))(?:[ \t]+(?:"[^"\r\n]*"|'[^'\r\n]*'))?[ \t]*\)/g;
  let fence: string | undefined;
  for (const line of text.split(/\r\n?|\n/)) {
    const marker = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
    if (fence) {
      if (marker?.[1].startsWith(fence) && !marker[2].trim()) fence = undefined;
      continue;
    }
    if (marker && (marker[1][0] === '~' || !marker[2].includes('`'))) {
      fence = marker[1];
      continue;
    }
    for (const [, ticks, code, image, label, angle, destination] of line.matchAll(tokens)) {
      if (ticks && ticks.length > 2) continue;
      const target = ticks ? code.trim() : (angle ?? destination).trim();
      const fileUrl = /^file:\/\//i.test(target);
      if (ticks ? fileUrl : !image && !fileUrl) continue;
      const literal = ticks ? localPath(target, false) : null;
      const path = literal && rasterExtensionType(literal) ? literal : localPath(target, true);
      if (path && rasterExtensionType(path)) refs.push({ path, alt: ticks ? null : label || null });
    }
  }
  return refs;
}

function imageId(bot: string, chat: string, { realPath, mtimeMs, size }: ImageVersion) {
  return createHmac('sha256', key).update(JSON.stringify([bot, chat, realPath, mtimeMs, size])).digest('hex').slice(0, 32);
}

function inside(root: string, file: string) {
  const path = relative(root, file);
  return path !== '' && path !== '..' && !path.startsWith('..' + sep) && !isAbsolute(path);
}

const probeScript = `
  import { opendir, realpath } from 'node:fs/promises';
  try {
    const path = await realpath(process.argv[1]);
    const folder = await opendir(path);
    try { await folder.read(); } finally { await folder.close(); }
    process.stdout.write(path);
  } catch (error) {
    if (error?.code !== 'ENOENT') process.exitCode = 1;
  }
`;

type RunProbe = (file: string, args: string[], options: { encoding: 'utf8' },
  callback: (error: ExecFileException | null, stdout: string) => void) => Pick<ChildProcess, 'kill'>;

function readableRoot(root: string, runProbe: RunProbe): Promise<string | null> {
  return new Promise(resolve => {
    const exclude = (reason: string) => {
      console.error(`チャット画像の許可フォルダを除外しました (${root}) ${reason}`);
      resolve(null);
    };
    let child: ReturnType<RunProbe>;
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      child.kill('SIGKILL');
      exclude('応答期限切れ');
    }, imageBudgetMs);
    try {
      child = runProbe(process.execPath, ['--input-type=module', '-e', probeScript, '--', root],
        { encoding: 'utf8' }, (error, stdout) => {
          if (timedOut) return;
          clearTimeout(timer);
          if (error) exclude('読み取り失敗');
          else if (!stdout) resolve(null);
          else if (isAbsolute(stdout) && !/\p{Cc}/u.test(stdout)) resolve(stdout);
          else exclude('確認結果のパスが無効');
        });
    } catch {
      clearTimeout(timer);
      exclude('確認プロセスの起動失敗');
    }
  });
}

export function createChatImages(roots = allowedRoots, runProbe: RunProbe = execFile, openFile = open) {
  const registered = new Map<string, Registered>();
  const readableRoots = Promise.all(roots.map(root => readableRoot(root, runProbe)));

  // ponytail: 確認済みフォルダでも個別ファイルが応答しなければスレッドは残り得る。必要になったらファイル読み出しも子プロセスへ。
  async function verified(path: string, allowed: (string | null)[]) {
    if (!rasterExtensionType(path)) return null;
    let file: FileHandle | undefined;
    try {
      const realPath = await realpath(path);
      if (!allowed.some(root => root && inside(root, realPath))) return null;
      const expected = rasterExtensionType(realPath);
      if (!expected) return null;
      file = await openFile(realPath, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      const opened = await file.stat();
      if (!opened.isFile() || opened.size > maxUploadBytes) return null;

      // Check that the descriptor still names the verified file after opening it.
      const current = await stat(realPath);
      if (current.dev !== opened.dev || current.ino !== opened.ino || await realpath(realPath) !== realPath) return null;
      const header = Buffer.alloc(12);
      const { bytesRead } = await file.read(header, 0, header.length, 0);
      const type = rasterHeaderType(header.subarray(0, bytesRead));
      if (!type || (type !== expected && !(type === 'image/heif' && expected === 'image/heic'))) return null;
      const result = { file, realPath, type, mtimeMs: opened.mtimeMs, size: opened.size };
      file = undefined;
      return result;
    } catch {
      return null;
    } finally {
      await file?.close().catch(() => {});
    }
  }

  return {
    async issue(bot: string, chat: string, refs: ImageRef[], signal?: AbortSignal): Promise<ChatImage[]> {
      if (refs.length === 0) return [];
      const allowed = await readableRoots;
      const images = new Map<string, ChatImage>();
      for (const ref of refs) {
        if (signal?.aborted) return [];
        const path = localPath(ref.path, false);
        const checked = path && await verified(path, allowed);
        if (!checked) continue;
        await checked.file.close().catch(() => {});
        if (signal?.aborted) return [];
        const { realPath } = checked;
        const previous = images.get(realPath);
        if (previous) {
          previous.alt ??= ref.alt;
          continue;
        }
        const id = imageId(bot, chat, checked);
        if (!registered.has(id)) {
          registered.set(id, { bot, chat, realPath });
          if (registered.size > maxRegistered) registered.delete(registered.keys().next().value!);
        }
        images.set(realPath, { id, name: basename(realPath), alt: ref.alt });
      }
      return [...images.values()];
    },

    async download(bot: string, chat: string, id: string, response: ServerResponse) {
      const entry = registered.get(id);
      if (!entry || entry.bot !== bot || entry.chat !== chat) return false;
      const checked = await verified(entry.realPath, await readableRoots);
      if (!checked) return false;
      const { file, size, type, realPath } = checked;
      try {
        if (realPath !== entry.realPath || id !== imageId(bot, chat, checked) || response.destroyed) return false;
        response.writeHead(200, {
          'Content-Type': type,
          'Content-Length': size,
          'X-Content-Type-Options': 'nosniff',
          'Cache-Control': 'private, max-age=3600'
        });
        await pipeline(file.createReadStream({ start: 0, end: size - 1, autoClose: false }), response);
      } catch {
        response.destroy();
      } finally {
        await file.close().catch(() => {});
      }
      return true;
    }
  };
}
