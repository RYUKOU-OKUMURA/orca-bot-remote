import { createHmac, randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { open, realpath, stat, type FileHandle } from 'node:fs/promises';
import type { ServerResponse } from 'node:http';
import { homedir } from 'node:os';
import { basename, isAbsolute, join, relative, sep } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { attachmentStore, maxUploadBytes, rasterExtensionType, rasterHeaderType } from './attachments.ts';

export type ImageRef = { path: string; alt: string | null };
export type ChatImage = { id: string; name: string; alt: string | null };
type Registered = { bot: string; chat: string; realPath: string };
type ImageVersion = { realPath: string; mtimeMs: number; size: number };

const key = randomBytes(32);
const maxRegistered = 2_000;
export const imageBudgetMs = 2_000;
const folderBudgetMs = 900;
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

// Abandon the wait without cancelling the underlying filesystem call.
function untilAbort<T>(work: Promise<T>, signal: AbortSignal): Promise<T | null> {
  return new Promise((resolve, reject) => {
    const stop = () => resolve(null);
    if (signal.aborted) stop();
    else signal.addEventListener('abort', stop, { once: true });
    work.then(resolve, reject).finally(() => signal.removeEventListener('abort', stop));
  });
}

type Folder = { path?: string; unavailable?: boolean; pending?: Promise<unknown> };

export function createChatImages(roots = allowedRoots, fs = { open, realpath, stat }) {
  const registered = new Map<string, Registered>();
  const folders: (Folder & { path: string })[] = roots.map(path => ({ path }));
  const aliases: Folder = {};
  const active = new Set<Folder>();

  function disable(folder: Folder, reason: string) {
    folder.unavailable = true;
    console.error(`チャット画像の読み取りを停止しました (${folder.path ?? '許可フォルダ外のパス解決'}) ${reason}`);
  }

  async function access<T>(folder: Folder, budget: AbortSignal, work: (signal: AbortSignal) => Promise<T>) {
    while (!folder.unavailable && !budget.aborted) {
      // Leave a slot in the default four-thread libuv pool for non-image work.
      if (folder.pending || active.size >= 3) {
        const pending = [...active].flatMap(item => item.pending ? [item.pending] : []);
        if (!pending.length) return null;
        await untilAbort(folder.pending ?? Promise.race(pending), budget);
        continue;
      }
      active.add(folder);
      const deadline = AbortSignal.timeout(folderBudgetMs);
      const operation = Promise.resolve().then(() => work(deadline)).catch(error => {
        if (!folder.unavailable && (error?.code === 'EACCES' || error?.code === 'EPERM')) {
          disable(folder, 'アクセス拒否');
        }
        return null;
      }).finally(() => active.delete(folder));
      const pending = untilAbort(operation, deadline).then(result => {
        if (deadline.aborted && !folder.unavailable) disable(folder, '応答期限切れ');
        folder.pending = undefined;
        return result;
      });
      folder.pending = pending;
      return untilAbort(pending, budget);
    }
    return null;
  }

  async function locate(path: string, budget: AbortSignal) {
    if (!rasterExtensionType(path)) return null;
    const source = folders.find(folder => inside(folder.path, path));
    if (source?.unavailable) return null;
    const allowed = await Promise.all(folders.map(async folder => ({
      folder, root: await access(folder, budget, () => fs.realpath(folder.path))
    })));
    const origin = source ?? allowed.find(({ root }) => root && inside(root, path))?.folder ?? aliases;
    const realPath = await access(origin, budget, () => fs.realpath(path));
    if (!realPath) return null;
    const target = allowed.find(({ root }) => root && inside(root, realPath));
    return target ? { folder: target.folder, realPath } : null;
  }

  async function verified(realPath: string, signal: AbortSignal) {
    const expected = rasterExtensionType(realPath);
    if (!expected) return null;
    let file: FileHandle | undefined;
    try {
      file = await fs.open(realPath, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      signal.throwIfAborted();
      const opened = await file.stat();
      signal.throwIfAborted();
      if (!opened.isFile() || opened.size > maxUploadBytes) return null;

      // Check that the descriptor still names the verified file after opening it.
      const current = await fs.stat(realPath);
      signal.throwIfAborted();
      if (current.dev !== opened.dev || current.ino !== opened.ino || await fs.realpath(realPath) !== realPath) return null;
      signal.throwIfAborted();
      const header = Buffer.alloc(12);
      const { bytesRead } = await file.read(header, 0, header.length, 0);
      signal.throwIfAborted();
      const type = rasterHeaderType(header.subarray(0, bytesRead));
      if (!type || (type !== expected && !(type === 'image/heif' && expected === 'image/heic'))) return null;
      const result = { file, realPath, type, mtimeMs: opened.mtimeMs, size: opened.size };
      file = undefined;
      return result;
    } finally {
      await file?.close().catch(() => {});
    }
  }

  return {
    async issue(bot: string, chat: string, refs: ImageRef[], budget = AbortSignal.timeout(imageBudgetMs)): Promise<ChatImage[]> {
      const images = new Map<string, ChatImage>();
      for (const ref of refs) {
        if (budget.aborted) return [];
        const path = localPath(ref.path, false);
        const target = path && await locate(path, budget);
        if (!target) continue;
        const checked = await access(target.folder, budget, async signal => {
          const result = await verified(target.realPath, signal);
          await result?.file.close();
          return result;
        });
        if (!checked || budget.aborted) continue;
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
      const budget = AbortSignal.timeout(imageBudgetMs);
      const target = await locate(entry.realPath, budget);
      if (!target) return false;
      const { folder } = target;
      const checked = await access(folder, budget, async deadline => {
        const result = await verified(target.realPath, deadline);
        if (!budget.aborted) return result;
        await result?.file.close();
        return null;
      });
      if (!checked) return false;
      const { file, size, type, realPath } = checked;
      async function* chunks() {
        let position = 0;
        while (position < size) {
          const buffer = Buffer.alloc(Math.min(size - position, 64 * 1024));
          const read = await access(folder, AbortSignal.timeout(imageBudgetMs),
            () => file.read(buffer, 0, buffer.length, position));
          if (!read?.bytesRead) throw new Error('チャット画像を読み取れませんでした。');
          position += read.bytesRead;
          yield buffer.subarray(0, read.bytesRead);
        }
      }
      try {
        if (realPath !== entry.realPath || id !== imageId(bot, chat, checked) || response.destroyed) return false;
        response.writeHead(200, {
          'Content-Type': type,
          'Content-Length': size,
          'X-Content-Type-Options': 'nosniff',
          'Cache-Control': 'private, max-age=3600'
        });
        await pipeline(Readable.from(chunks()), response);
      } catch {
        response.destroy();
      } finally {
        await file.close().catch(() => {});
      }
      return true;
    }
  };
}
