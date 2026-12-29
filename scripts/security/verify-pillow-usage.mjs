import { readFileSync, readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const expiry = '2027-01-12T09:00:00Z';
const repo = fileURLToPath(new URL('../../', import.meta.url));

export function checkPillowException(config, requirements, sources, now = new Date()) {
  const lines = config.split(/\r?\n/).map(line => line.trim()).filter(line => line && !line.startsWith('#'));
  if (!lines.length) return;
  if (lines.length !== 4 || lines[0] !== '[[IgnoredVulns]]' ||
      lines[1] !== 'id = "GHSA-rr9w-vmjp-9cg9"' || lines[2] !== 'ignoreUntil = ' + expiry ||
      !/^reason = "[^"]+"$/.test(lines[3])) {
    throw new Error('Only the reviewed Pillow advisory and deadline are allowed');
  }
  if (now >= new Date(expiry)) throw new Error('Pillow exception expired. Upgrade Pillow and remove the exception.');
  for (const [name, content] of requirements) {
    const pins = content.split(/\r?\n/).filter(line => /^\s*pillow\b(?!-)/i.test(line));
    if (pins.length !== 1 || !/^pillow==13\.0\.0(?: \\)?$/i.test(pins[0])) {
      throw new Error(name + ' must pin Pillow 13.0.0 while the exception is active');
    }
  }
  for (const [name, content] of sources) {
    // Cover aliases, qualified imports, literal dynamic imports and the native extension.
    if (/ImageMath|_imagingmath/i.test(content)) {
      throw new Error(name + ' references ImageMath while GHSA-rr9w-vmjp-9cg9 is excepted');
    }
  }
}

export function verifyWorker() {
  const worker = join(repo, 'media-image-worker');
  const read = name => [name, readFileSync(join(worker, name), 'utf8')];
  const sources = ['worker.py', ...readdirSync(join(worker, 'redaction'), { recursive: true })
    .filter(name => name.endsWith('.py')).map(name => join('redaction', name))];
  checkPillowException(readFileSync(join(repo, 'osv-scanner.toml'), 'utf8'),
    ['requirements-runtime.in', 'requirements-runtime.txt'].map(read), sources.map(read));
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) verifyWorker();
