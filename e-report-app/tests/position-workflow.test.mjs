import test from 'node:test';
import assert from 'node:assert/strict';
import {
  currentPositions, choosePosition, initialPositionDraft, positionRequest, canUpgrade, diagnosisQuery,
} from '../../shared/position-workflow.ts';

const option = { profileId: 'worker', version: 2, canAssign: true, canDelegate: true,
  scopes: ['DEFAULT', 'SPECIFIED_DEPARTMENTS'], ranges: [{ permissionName: 'view', scopes: ['SELF'] }] };
const view = { canAssign: true, canDelegate: true, options: [option] };

test('任命仅提交服务端可选的范围，切换岗位清除之前的动作覆盖', () => {
  const edit = { action: 'ASSIGN' };
  const draft = choosePosition(view, initialPositionDraft(edit), 'worker');
  draft.reason = '轮岗';
  draft.scope = 'SPECIFIED_DEPARTMENTS';
  assert.equal(positionRequest(view, edit, draft), null);
  draft.scopeIds = ['one', 'one'];
  draft.actionScopes = { view: 'ORGANIZATION' };
  assert.equal(positionRequest(view, edit, draft), null);
  draft.actionScopes = { view: 'SELF' };
  const request = positionRequest(view, edit, draft);
  assert.deepEqual(request.scopeIds, ['one']);
  assert.equal(request.expectedVersion, 2);
  assert.deepEqual(choosePosition(view, draft, 'worker').actionScopes, {});
  assert.equal(positionRequest(view, edit, { ...draft, kind: 'TEMPORARY' }), null);
});

test('委派固定部门，禁用项和下架版本均不参与任职', () => {
  const edit = { action: 'DELEGATE' };
  const draft = choosePosition(view, initialPositionDraft(edit), 'worker');
  draft.reason = '班组负责人';
  assert.equal(positionRequest(view, edit, draft).scope, 'DEPARTMENT');
  assert.equal(positionRequest({ ...view, canDelegate: false }, edit, draft), null);
  const current = { active: true, version: 1, upgradeAvailable: true, profileId: 'worker' };
  assert.equal(canUpgrade(view, current), true);
  assert.equal(canUpgrade({ ...view, options: [] }, current), false);
  assert.equal(diagnosisQuery('work-order:network-fault:view', 'order').workOrderId, 'order');
  assert.equal(diagnosisQuery('user:manage:view', 'user').targetUserId, 'user');
});

test('首岗默认主岗，已有主岗时只能兼任或临时，已登记岗位不重复选择', () => {
  const edit = { action: 'ASSIGN' };
  assert.equal(initialPositionDraft(edit, view).kind, 'PRIMARY');
  const roles = { ...view, assignments: [
    { profileId: 'manager', kind: 'PRIMARY', active: false },
    { profileId: 'worker', kind: 'TEMPORARY', expiresAt: '2020-01-01T00:00:00Z' },
    { profileId: 'worker', kind: 'DELEGATION', active: true },
  ] };
  assert.equal(initialPositionDraft(edit, roles).kind, 'SECONDARY');
  assert.deepEqual(currentPositions(roles).kinds, ['SECONDARY', 'TEMPORARY']);
  assert.deepEqual(currentPositions(roles).available(false), [option]);
  assert.deepEqual(currentPositions(roles).available(true), []);
  const draft = choosePosition(roles, initialPositionDraft(edit, roles), 'worker');
  draft.reason = '调整';
  assert.equal(positionRequest(roles, edit, { ...draft, kind: 'PRIMARY' }), null);
  roles.assignments.push({ profileId: 'worker', kind: 'SECONDARY', active: true });
  assert.equal(positionRequest(roles, edit, draft), null);
});
