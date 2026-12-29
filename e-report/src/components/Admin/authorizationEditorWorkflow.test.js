import assert from 'node:assert/strict';
import test from 'node:test';
import {
    canUpgrade, choosePosition, diagnosisQuery, filterSources, initialPositionDraft,
    positionOptions, positionRequest, scopeLabel,
} from '../../../../shared/position-workflow.ts';

import {
    buildAuthorizationDiffRows,
    collectExcludedPermissionNames,
    filterAuthorizationGrants,
    filterPermissionOptions,
    formatAuthorizationDiffValue,
} from './authorizationEditorWorkflow.js';

test('授权编辑器直接展示 Grant 清单并支持权限与状态搜索', () => {
    const grants = [
        { permissionName: 'account:self:view', permissionDisplayName: '个人信息查看', issuerType: 'SYSTEM_SELF_BASELINE', status: 'ACTIVE' },
        { permissionName: 'work-order:view', permissionDisplayName: '工单查看', issuerType: 'USER', status: 'ACTIVE' },
        { permissionName: 'user:view', permissionDisplayName: '用户查看', issuerType: 'USER', status: 'SUSPENDED_UPSTREAM' },
    ];

    assert.deepEqual(filterAuthorizationGrants(grants).map(item => item.permissionName), [
        'account:self:view', 'work-order:view', 'user:view',
    ]);
    assert.deepEqual(filterAuthorizationGrants(grants, '工单').map(item => item.permissionName), ['work-order:view']);
    assert.deepEqual(filterAuthorizationGrants(grants, 'suspended').map(item => item.permissionName), ['user:view']);
});

test('原子权限选择支持名称或编码搜索并限制渲染数量', () => {
    const permissions = Array.from({ length: 60 }, (_, index) => ({
        name: `work-order:test:${index}`,
        displayName: index === 55 ? '验收闭环' : `测试权限${index}`,
    }));

    assert.equal(filterPermissionOptions(permissions).length, 50);
    assert.deepEqual(filterPermissionOptions(permissions, '验收').map(item => item.name), ['work-order:test:55']);
    assert.deepEqual(filterPermissionOptions(permissions, 'test:3').map(item => item.name).slice(0, 2), [
        'work-order:test:3', 'work-order:test:30',
    ]);
});

test('预览将批量操作展开为逐权限 Diff 且调整项只保留变化字段', () => {
    const before = {
        grantId: 'grant-1', parentGrantId: 'parent-1', permissionName: 'work-order:view',
        permissionDisplayName: '工单查看', status: 'ACTIVE', grantOption: false,
        validFrom: null, expiresAt: null,
    };
    const plan = { operations: [{ permissionChanges: [
        { kind: 'ADD', before: null, after: before },
        { kind: 'UPDATE', before, after: { ...before, parentGrantId: 'parent-2', grantOption: true, expiresAt: '2026-08-31T18:00:00' } },
        { kind: 'REMOVE', before, after: null },
    ] }] };

    const rows = buildAuthorizationDiffRows(plan);
    assert.equal(rows.length, 3);
    assert.deepEqual(rows[0].fields.map(field => field.field), ['parentGrantId', 'grantOption', 'status', 'validFrom', 'expiresAt']);
    assert.deepEqual(rows[1].fields.map(field => field.field), ['parentGrantId', 'grantOption', 'expiresAt']);
    assert.deepEqual(rows[2].fields.map(field => field.field), ['parentGrantId', 'grantOption', 'status', 'validFrom', 'expiresAt']);
});

test('空时间按长期授权和立即生效显示', () => {
    assert.equal(formatAuthorizationDiffValue({}, 'validFrom', null), '立即生效');
    assert.equal(formatAuthorizationDiffValue({}, 'expiresAt', null), '长期有效');
});

test('追加时排除现有、暂停及排队的权限，调整时保留原值', () => {
    const grants = [
        { status: 'ACTIVE', permissionName: 'a' },
        { status: 'SUSPENDED_UPSTREAM', permissionName: 'b' },
        { status: 'REVOKED', permissionName: 'c' },
    ];
    const staged = [
        { type: 'GRANT_PERMISSION', permissionName: 'd' },
        { type: 'ADJUST_PERMISSION', permissionName: 'e' },
        { type: 'REVOKE_PERMISSION', permissionName: 'a' },
        { type: 'APPLY_TEMPLATE', clientPermissionNames: ['f', 'a'] },
    ];
    const options = [...'abcdef'].map(name => ({ name, displayName: name }));
    const excluded = collectExcludedPermissionNames(grants, staged);
    assert.deepEqual(filterPermissionOptions(options, '', excluded), [options[2]]);
    assert.deepEqual(filterPermissionOptions(options, 'b', excluded), []);
    assert.deepEqual(filterPermissionOptions(options, '', collectExcludedPermissionNames(grants, staged, grants[0])),
        [options[0], options[2]]);
    assert.equal(filterPermissionOptions(options, '', collectExcludedPermissionNames([], [])).length, 6);
});

test('在截取 50 个候选前过滤已授权项', () => {
    const options = Array.from({ length: 51 }, (_, n) => ({ name: String(n), displayName: String(n) }));
    const excluded = new Set(options.slice(0, 50).map(option => option.name));
    assert.deepEqual(filterPermissionOptions(options, '', excluded), [options[50]]);
});
const view = {
    canAssign: true,
    canDelegate: true,
    options: [
        { profileId: 'worker', version: 3, canAssign: true, canDelegate: false, scopes: ['DEFAULT', 'SPECIFIED_DEPARTMENTS'] },
        { profileId: 'dispatch', version: 4, canAssign: false, canDelegate: true, scopes: ['ORGANIZATION'] },
    ],
};

test('岗位分配与委派分别检查账号和选项许可，委派范围固定为本部门', () => {
    assert.deepEqual(positionOptions(view, true), [view.options[1]]);
    assert.deepEqual(positionOptions(view, false), [view.options[0]]);
    assert.deepEqual(positionOptions({ ...view, canDelegate: false }, true), []);
    const edit = { action: 'DELEGATE' };
    const draft = choosePosition(view, initialPositionDraft(edit), 'dispatch');
    assert.equal(positionRequest(view, edit, draft), null);
    assert.deepEqual(positionRequest(view, edit, { ...draft, scope: 'ORGANIZATION', scopeIds: ['other'], reason: ' 交接 ' }), {
        action: 'DELEGATE', profileId: 'dispatch', expectedVersion: 4, scope: 'DEPARTMENT',
        kind: 'DELEGATION', expiresAt: null, reason: '交接',
    });
    assert.equal(positionRequest(view, edit, { ...draft, reason: '交接', profileId: 'worker' }), null);
});

test('临时岗位必须到期，指定范围必须非空，切换岗位清空旧对象', () => {
    const edit = { action: 'ASSIGN' };
    const draft = choosePosition(view, { ...initialPositionDraft(edit), reason: '代班', scopeIds: ['stale'] }, 'worker');
    assert.equal(draft.scope, 'DEFAULT');
    assert.deepEqual(draft.scopeIds, []);
    assert.equal(positionRequest(view, edit, { ...draft, kind: 'TEMPORARY' }), null);
    assert.equal(positionRequest(view, edit, { ...draft, scope: 'SPECIFIED_DEPARTMENTS' }), null);
    assert.equal(positionRequest(view, edit, { ...draft, scope: 'ORGANIZATION' }), null);
    const expiresAt = '2027-01-02T04:00:00Z';
    assert.deepEqual(positionRequest(view, edit, {
        ...draft, kind: 'TEMPORARY', expiresAt, scope: 'SPECIFIED_DEPARTMENTS', scopeIds: ['first', 'first', 'second'],
    }), {
        action: 'ASSIGN', profileId: 'worker', expectedVersion: 3, kind: 'TEMPORARY',
        scope: 'SPECIFIED_DEPARTMENTS', scopeIds: ['first', 'second'], expiresAt, reason: '代班',
    });
});

test('升级固定目标版本，撤销不依赖可选岗位但要求记录可撤销', () => {
    const assignment = {
        id: 'one', profileId: 'worker', version: 2, active: true, kind: 'PRIMARY',
        upgradeAvailable: true, canRevoke: true, scope: 'DEFAULT',
    };
    const edit = { action: 'UPGRADE', assignment };
    const draft = { ...initialPositionDraft(edit), reason: '新版' };
    assert.deepEqual(positionRequest(view, edit, draft), {
        action: 'UPGRADE', assignmentId: 'one', expectedVersion: 3, reason: '新版',
    });
    assert.equal(canUpgrade({ ...view, options: [] }, assignment), false);
    assert.equal(canUpgrade(view, { ...assignment, version: 3 }), false);
    assert.equal(canUpgrade(view, { ...assignment, active: false }), false);
    const revoke = { action: 'REVOKE', assignment };
    assert.deepEqual(positionRequest({ ...view, options: [] }, revoke, draft), {
        action: 'REVOKE', assignmentId: 'one', reason: '新版',
    });
    assert.equal(positionRequest(view, { ...revoke, assignment: { ...assignment, canRevoke: false } }, draft), null);
});

test('相同动作的不同范围和来源分别展示，诊断按对象类型选择参数', () => {
    const sources = [
        { permissionName: 'work-order:view', displayName: '工单查看', scope: 'REPORTER', source: '提单员' },
        { permissionName: 'work-order:view', displayName: '工单查看', scope: 'DEPARTMENT', source: '调度员' },
    ];
    assert.equal(filterSources(sources, '工单').length, 2);
    assert.deepEqual(filterSources(sources, '本人提单'), [sources[0]]);
    assert.deepEqual(filterSources(sources, '调度员'), [sources[1]]);
    assert.equal(scopeLabel('SPECIFIED_DEPARTMENTS', ['team']), '指定部门 · team');
    assert.deepEqual(diagnosisQuery(' work-order:view ', ' a '), { permissionName: 'work-order:view', workOrderId: 'a' });
    assert.deepEqual(diagnosisQuery('user:manage:view', 'b'), { permissionName: 'user:manage:view', targetUserId: 'b' });
});
