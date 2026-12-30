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
  assert.equal('kind' in request, false);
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

test('普通岗位并列，历史主兼岗保留且不重复分配，任职可单独设置期限', () => {
  const edit = { action: 'ASSIGN' };
  const roles = { ...view, assignments: [
    { profileId: 'a', kind: 'SECONDARY', active: true },
    { profileId: 'b', kind: 'PRIMARY', active: false },
    { profileId: 'worker', kind: 'TEMPORARY', expiresAt: '2020-01-01T00:00:00Z' },
    { profileId: 'worker', kind: 'DELEGATION', active: true },
  ] };
  assert.deepEqual(currentPositions(roles).roles.map(r => r.profileId), ['a', 'b']);
  assert.deepEqual(currentPositions(roles).available(false), [option]);
  assert.deepEqual(currentPositions(roles).available(true), []);
  const draft = choosePosition(roles, initialPositionDraft(edit), 'worker');
  assert.equal('kind' in draft, false);
  draft.reason = '调整';
  draft.expiresAt = '2030-01-01T00:00:00Z';
  const request = positionRequest(roles, edit, draft);
  assert.equal(request.expiresAt, draft.expiresAt);
  assert.equal('kind' in request, false);
  roles.assignments.push({ profileId: 'worker', kind: 'SECONDARY', active: true });
  assert.equal(positionRequest(roles, edit, draft), null);
});
