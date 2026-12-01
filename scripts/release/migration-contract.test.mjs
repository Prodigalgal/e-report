import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

test('both runtime PostgreSQL and H2 changelogs include the edition and OTA migrations before the business tag', () => {
  for (const root of ['db/changelog/db.changelog-master.yaml', 'db/changelog/postgresql/db.changelog-master.yaml']) {
    const changelog = readFileSync(new URL(`../../e-report-backen/src/main/resources/${root}`, import.meta.url), 'utf8');
    const edition = changelog.indexOf('2026-10-21-075-app-editions.sql');
    const ota = changelog.indexOf('2026-10-21-076-expo-updates.sql');
    const tag = changelog.indexOf('tag: e-report-6.8.0');
    assert.ok(edition > 0 && ota > edition && tag > ota, `${root} must migrate both clients before tagging 6.8.0`);
  }
});

test('both database paths create the email ledger before the 6.9.0 tag', () => {
  for (const root of ['db/changelog/db.changelog-master.yaml', 'db/changelog/postgresql/db.changelog-master.yaml']) {
    const changelog = readFileSync(new URL(`../../e-report-backen/src/main/resources/${root}`, import.meta.url), 'utf8');
    const ledger = changelog.indexOf('2026-10-22-077-email-deliveries.sql');
    assert.ok(ledger > 0 && changelog.indexOf('tag: e-report-6.9.0') > ledger, `${root} must include the email ledger`);
  }
});

test('both database paths normalize email attempt statuses before the 6.9.3 tag', () => {
  for (const root of ['db/changelog/db.changelog-master.yaml', 'db/changelog/postgresql/db.changelog-master.yaml']) {
    const changelog = readFileSync(new URL(`../../e-report-backen/src/main/resources/${root}`, import.meta.url), 'utf8');
    const ledger = changelog.indexOf('2026-10-22-077-email-deliveries.sql');
    const normalization = changelog.indexOf('2026-10-22-078-email-delivery-status.sql');
    assert.ok(normalization > ledger && changelog.indexOf('tag: e-report-6.9.3') > normalization, `${root} must normalize email statuses`);
  }
});

test('both database paths persist recipient checkpoints before the 6.10.0 tag', () => {
  for (const root of ['db/changelog/db.changelog-master.yaml', 'db/changelog/postgresql/db.changelog-master.yaml']) {
    const changelog = readFileSync(new URL(`../../e-report-backen/src/main/resources/${root}`, import.meta.url), 'utf8');
    const checkpoints = changelog.indexOf('2026-10-23-079-mail-delivery-control.sql');
    assert.ok(checkpoints > changelog.indexOf('2026-10-22-078-email-delivery-status.sql')
      && changelog.indexOf('tag: e-report-6.10.0') > checkpoints, `${root} must include mail delivery control`);
    assert.ok(changelog.indexOf('tag: e-report-6.10.1') > changelog.indexOf('tag: e-report-6.10.0'),
      `${root} must expose the corrected candidate migration target`);
    assert.ok(changelog.indexOf('tag: e-report-6.10.2') > changelog.indexOf('tag: e-report-6.10.1'),
      `${root} must expose the runtime security patch migration target`);
  }
});

test('both changelogs preserve the 6.11.0 baseline before migrating session location', () => {
  for (const root of ['db/changelog/db.changelog-master.yaml', 'db/changelog/postgresql/db.changelog-master.yaml']) {
    const changelog = readFileSync(new URL('../../e-report-backen/src/main/resources/' + root, import.meta.url), 'utf8');
    const previousTag = changelog.indexOf('tag: e-report-6.11.0');
    const sessionLocation = changelog.indexOf('2026-11-14-080-session-location.sql');
    const candidateTag = changelog.indexOf('tag: e-report-6.12.1');
    assert.ok(previousTag > 0 && sessionLocation > previousTag && candidateTag > sessionLocation,
      root + ' must apply session location between the 6.11.0 and 6.12.1 tags');
  }
});
