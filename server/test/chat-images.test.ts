import assert from 'node:assert/strict';
import { chmod, mkdir, mkdtemp, open, realpath, rm, symlink, truncate, writeFile } from 'node:fs/promises';
import { homedir, tmpdir } from 'node:os';
import { basename, join, relative } from 'node:path';
import { test, type TestContext } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { maxUploadBytes } from '../src/attachments.ts';
import { createChatImages, imageBudgetMs, textImageRefs } from '../src/chat-images.ts';

const png = Buffer.from('89504e470d0a1a0a', 'hex');
const ref = (path: string) => ({ path, alt: null });

async function sandbox(t: TestContext) {
  const dir = await mkdtemp(join(tmpdir(), 'orca-chat-images-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const root = join(dir, 'Downloads');
  await mkdir(root);
  return { dir, root, images: createChatImages([root]) };
}

test('Markdown 画像、file URL のリンク、バッククォート内の画像パスを抽出する', () => {
  const home = homedir();
  const japanese = join(home, 'Downloads', '朝のAIニュース_2026-11-28_サムネイル.jpg');
  const withSpace = join(home, 'Library', 'Application Support', 'スクショ (1).png');
  assert.deepEqual(textImageRefs([
    '![表紙](~/Downloads/%E8%A1%A8%E7%B4%99.png)',
    `![確認画像](<${withSpace}>)`,
    `[確認](${pathToFileURL(withSpace).href} "タイトル")`,
    `![添付](${pathToFileURL(japanese).href})`,
    '`~/Downloads/朝のAIニュース_2026-11-28_サムネイル.jpg`',
    '`/tmp/test.webp`', '![alt](/tmp/test.avif)'
  ].join('\n')), [
    { path: join(home, 'Downloads', '表紙.png'), alt: '表紙' },
    { path: withSpace, alt: '確認画像' },
    { path: withSpace, alt: '確認' },
    { path: japanese, alt: '添付' },
    ref(japanese), ref('/tmp/test.webp'), { path: '/tmp/test.avif', alt: 'alt' }
  ]);
});

test('生パス、相対パス、外部 URL、通常のリンク、SVG、トラバーサルは抽出しない', () => {
  assert.deepEqual(textImageRefs([
    '/tmp/raw.png', '~/Downloads/raw.png', '![相対](image.png)', '[普通](/tmp/image.png)',
    '![外部](https://example.com/image.png)', '![遠隔](file://example.com/tmp/image.png)',
    '`file:///tmp/image.png`', '`~/Downloads/image.svg`',
    '![親](/tmp/x/../image.png)', '![符号化](file:///tmp/x/%2e%2e/image.png)'
  ].join('\n')), []);
});

test('コードフェンス内の画像構文を除き、閉じた後の画像だけ抽出する', () => {
  const lines = [
    '![公開](/tmp/first.png)',
    '   ````md',
    '![例](/tmp/example.png)',
    '[例](file:///tmp/example.jpg)',
    '`/tmp/example.webp`',
    '```',
    '`/tmp/still-fenced.png`',
    '   `````',
    '`/tmp/second.png`',
    '~~~',
    '![例](/tmp/tilde.png)',
    '~~~',
    '[公開](file:///tmp/third.jpg)',
    '```md',
    '![例](/tmp/unclosed.png)'
  ];
  assert.deepEqual(textImageRefs(lines.join('\r\n')), [
    { path: '/tmp/first.png', alt: '公開' }, ref('/tmp/second.png'), { path: '/tmp/third.jpg', alt: '公開' }
  ]);
});

test('開き角括弧が大量に続く本文を100ms未満で処理する', () => {
  for (const text of ['['.repeat(100_000), '!['.repeat(50_000)]) {
    const start = performance.now();
    assert.deepEqual(textImageRefs(text), []);
    const elapsed = performance.now() - start;
    assert.ok(elapsed < 100, `画像抽出に ${elapsed} ms かかった`);
  }
});

test('許可ルートと画像を realpath で解決し、同じファイルをメッセージ内で1件にまとめる', async t => {
  const { dir, root } = await sandbox(t);
  const file = join(root, '画像.png');
  const alias = join(root, 'alias.png');
  const linkRoot = join(dir, 'linked-root');
  await writeFile(file, png);
  await symlink(file, alias);
  await symlink(root, linkRoot);
  const images = createChatImages([linkRoot]);
  const issued = await images.issue('bot', 'chat', [ref(alias), { path: file, alt: '表紙' }]);
  assert.equal(issued.length, 1);
  assert.match(issued[0].id, /^[a-f0-9]{32}$/);
  assert.deepEqual(issued[0], { id: issued[0].id, name: '画像.png', alt: '表紙' });
  assert.equal((await images.issue('bot', 'chat', [ref(file)]))[0].id, issued[0].id);
  assert.notEqual((await images.issue('other', 'chat', [ref(file)]))[0].id, issued[0].id);
  assert.notEqual((await images.issue('bot', 'other', [ref(file)]))[0].id, issued[0].id);
});

test('許可外、同じ接頭辞、親ディレクトリ参照、symlink 脱出を発行時に拒否する', async t => {
  const { dir, root, images } = await sandbox(t);
  const sibling = root + '2';
  await mkdir(sibling);
  const outside = join(dir, 'outside.png');
  const near = join(sibling, 'near.png');
  const inside = join(root, 'inside.png');
  const escape = join(root, 'escape.png');
  await Promise.all([outside, near, inside].map(path => writeFile(path, png)));
  await symlink(outside, escape);
  assert.deepEqual(await images.issue('bot', 'chat', [outside, near, escape, root + '/../Downloads/inside.png'].map(ref)), []);
});

test('SVG、偽装拡張子、ディレクトリ、20 MiB を超える画像を発行しない', async t => {
  const { root, images } = await sandbox(t);
  const svg = join(root, 'vector.svg');
  const wrong = join(root, 'wrong.png');
  const mismatch = join(root, 'mismatch.jpg');
  const directory = join(root, 'folder.png');
  const large = join(root, 'large.png');
  await Promise.all([
    writeFile(svg, '<svg/>'), writeFile(wrong, '<svg/>'), writeFile(mismatch, png),
    mkdir(directory), writeFile(large, png)
  ]);
  await truncate(large, maxUploadBytes);
  assert.equal((await images.issue('bot', 'chat', [ref(large)])).length, 1);
  await truncate(large, maxUploadBytes + 1);
  assert.deepEqual(await images.issue('bot', 'chat', [svg, wrong, mismatch, directory, large].map(ref)), []);
});

test('起動時の確認が止まったフォルダを除外し、外からのシンボリックリンクにも open を呼ばない', async t => {
  const { dir, root } = await sandbox(t);
  const blockedRoot = join(dir, 'blocked');
  await mkdir(blockedRoot);
  const blocked = join(blockedRoot, 'blocked.png');
  const alias = join(root, 'alias.png');
  const healthy = join(root, 'healthy.png');
  await Promise.all([writeFile(blocked, png), writeFile(healthy, png), symlink(blocked, alias)]);
  const resolvedRoot = await realpath(root);
  const check = t.mock.fn((_file, args: string[], _options, callback) => {
    if (args.at(-1) === root) queueMicrotask(() => callback(null, resolvedRoot));
    return { kill };
  });
  const kill = t.mock.fn(() => true);
  const opened = t.mock.fn(open);
  const error = t.mock.method(console, 'error', () => {});
  const images = createChatImages([blockedRoot, root], check, opened);
  const refs = [blocked, alias, healthy].map(ref);
  assert.deepEqual((await images.issue('bot', 'chat', refs)).map(image => image.name), ['healthy.png']);
  assert.deepEqual((await images.issue('bot', 'chat', refs)).map(image => image.name), ['healthy.png']);
  assert.equal(check.mock.callCount(), 2);
  assert.deepEqual(kill.mock.calls.map(call => call.arguments), [['SIGKILL']]);
  assert.equal(error.mock.callCount(), 1);
  assert.ok(String(error.mock.calls[0].arguments[0]).includes(blockedRoot));
  assert.ok(!String(error.mock.calls[0].arguments[0]).includes('blocked.png'));
  assert.deepEqual(opened.mock.calls.map(call => call.arguments[0]), Array(2).fill(await realpath(healthy)));
});

test('起動の同期例外でそのフォルダだけを除外し、期限のタイマーを解除する', async t => {
  const { dir, root } = await sandbox(t);
  const blockedRoot = join(dir, 'blocked');
  const blocked = join(blockedRoot, 'blocked.png');
  const healthy = join(root, 'healthy.png');
  await mkdir(blockedRoot);
  await Promise.all([writeFile(blocked, png), writeFile(healthy, png)]);
  const resolvedRoot = await realpath(root);
  const error = t.mock.method(console, 'error', () => {});
  const images = createChatImages([blockedRoot, root], (_file, args, _options, callback) => {
    if (args.at(-1) === blockedRoot) throw new Error('ENOTDIR');
    callback(null, resolvedRoot);
    return { kill: () => true };
  });
  assert.deepEqual((await images.issue('bot', 'chat', [blocked, healthy].map(ref))).map(image => image.name), ['healthy.png']);
  await delay(imageBudgetMs + 20);
  assert.equal(error.mock.callCount(), 1);
  assert.ok(String(error.mock.calls[0].arguments[0]).includes(blockedRoot));
});

test('確認結果が相対パスまたは改行つきの場合はフォルダを除外する', async t => {
  const { dir, root } = await sandbox(t);
  const newlineRoot = join(dir, 'newline\n');
  const alias = join(dir, 'alias.png');
  const file = join(root, 'relative.png');
  await mkdir(newlineRoot);
  const newlineFile = join(newlineRoot, 'newline.png');
  await Promise.all([writeFile(file, png), writeFile(newlineFile, png), symlink(newlineFile, alias)]);
  const resolvedRoot = await realpath(root);
  const resolvedNewlineRoot = await realpath(newlineRoot);
  const error = t.mock.method(console, 'error', () => {});
  const images = createChatImages([root, newlineRoot], (_file, args, _options, callback) => {
    callback(null, args.at(-1) === root ? relative(process.cwd(), resolvedRoot) : resolvedNewlineRoot);
    return { kill: () => true };
  });
  assert.deepEqual(await images.issue('bot', 'chat', [file, alias].map(ref)), []);
  assert.equal(error.mock.callCount(), 2);
});

test('実際の子プロセスで空の許可フォルダを確認し、存在しないフォルダは静かに除外する', async t => {
  const { dir, root } = await sandbox(t);
  const missing = join(dir, 'missing');
  const ready = join(root, 'ready.png');
  const error = t.mock.method(console, 'error', () => {});
  const images = createChatImages([root, missing]);
  await images.issue('bot', 'chat', [ref(ready)]);
  await mkdir(missing);
  const ignored = join(missing, 'ignored.png');
  await Promise.all([writeFile(ready, png), writeFile(ignored, png)]);
  assert.deepEqual((await images.issue('bot', 'chat', [ignored, ready].map(ref))).map(image => image.name), ['ready.png']);
  assert.equal(error.mock.callCount(), 0);
});

test('1ファイルが読み取り不可でも同じフォルダの画像50枚を一度に発行できる', {
  skip: process.getuid?.() === 0
}, async t => {
  const { root, images } = await sandbox(t);
  const unreadable = join(root, 'unreadable.png');
  const paths = Array.from({ length: 50 }, (_, index) => join(root, `${index}.png`));
  await Promise.all([...paths, unreadable].map(path => writeFile(path, png)));
  await chmod(unreadable, 0o000);
  const issued = await images.issue('bot', 'chat', [unreadable, ...paths].map(ref), AbortSignal.timeout(2000));
  assert.deepEqual(issued.map(image => image.name), paths.map(path => basename(path)));
});
