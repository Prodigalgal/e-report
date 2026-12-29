import assert from 'node:assert/strict';
import test from 'node:test';
import { checkPillowException, verifyWorker } from '../verify-pillow-usage.mjs';

const config = '[[IgnoredVulns]]\nid = "GHSA-rr9w-vmjp-9cg9"\nignoreUntil = 2027-01-12T09:00:00Z\nreason = "worker"';
const check = (source, policy = config, version = '13.0.0', date = '2026-12-29') =>
  checkPillowException(policy, [['runtime', 'pillow==' + version]], [['worker.py', source]], new Date(date));

test('published worker is compatible with the current OSV policy', verifyWorker);
test('reject ImageMath references including aliases and dynamic import literals', () => {
  check('from PIL import Image, ImageFile');
  for (const source of ['from PIL import ImageMath as m', 'import PIL.ImageMath',
    'from PIL import _imagingmath', 'import_module("PIL.ImageMath")']) {
    assert.throws(() => check(source), /references ImageMath/);
  }
});
test('the worker exception cannot grow or renew automatically', () => {
  assert.throws(() => check('', config + '\n' + config), /Only/);
  assert.throws(() => check('', config.replace('01-12', '01-13')), /Only/);
  assert.throws(() => check('', config, '12.0.0'), /must pin/);
  assert.throws(() => check('', config, '13.0.0', '2027-01-12T09:00:00Z'), /expired/);
  check('', '# no exceptions', '13.0.1', '2027-01-13');
});
