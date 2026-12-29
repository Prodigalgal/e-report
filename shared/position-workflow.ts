export type PositionAction = 'ASSIGN' | 'UPGRADE' | 'REVOKE' | 'DELEGATE';
export type PositionKind = 'PRIMARY' | 'SECONDARY' | 'TEMPORARY' | 'DELEGATION';

export type PositionAssignment = {
    id: string;
    profileId: string;
    displayName: string;
    version: number;
    kind: PositionKind;
    scope: string;
    scopeIds: string[];
    validFrom: string | null;
    expiresAt: string | null;
    active: boolean;
    canRevoke: boolean;
    upgradeAvailable: boolean;
};

export type PositionOption = {
    profileId: string;
    displayName: string;
    version: number;
    scopes: string[];
    canAssign: boolean;
    canDelegate: boolean;
    permissions: string[];
    ranges: { permissionName: string; displayName: string; scopes: string[] }[];
};

export type PermissionSource = {
    permissionName: string;
    displayName: string;
    source: string;
    scope: string;
    scopeIds: string[];
    expiresAt: string | null;
    active: boolean;
};

export type PositionView = {
    assignments: PositionAssignment[];
    options: PositionOption[];
    sources: PermissionSource[];
    suggestions: string[];
    canAssign: boolean;
    canDelegate: boolean;
};

export type PositionRequest = {
    action: PositionAction;
    assignmentId?: string;
    profileId?: string;
    kind?: PositionKind;
    scope?: string;
    scopeIds?: string[];
    expiresAt?: string | null;
    reason: string;
    expectedVersion?: number;
    previewToken?: string;
    actionScopes?: Record<string, string>;
};

export type PositionPreview = {
    previewToken: string;
    impacts: string[];
    sources: PermissionSource[];
};

export type Diagnosis = { allowed: boolean; reasons: string[] };
export type PositionEdit = { action: PositionAction; assignment?: PositionAssignment };

export const ACTIONS = {
    ASSIGN: '分配岗位', REVOKE: '撤销', UPGRADE: '升级版本', DELEGATE: '委派分配权',
};
export const KINDS = {
    PRIMARY: '主岗位', SECONDARY: '兼任岗位', TEMPORARY: '临时岗位', DELEGATION: '岗位委派',
};
const SCOPES: Record<string, string> = {
    DEFAULT: '按岗位默认范围',
    LEGACY: '原有直接授权范围',
    SELF: '本人',
    DEPARTMENT: '本部门',
    DEPARTMENT_TREE: '本部门及下级部门',
    ORGANIZATION: '本组织',
    ORGANIZATION_TREE: '本组织及下级组织',
    REPORTER: '本人提单',
    REPORTING_DEPARTMENT: '本部门提单',
    RESPONSIBLE_DEPARTMENT: '本部门负责',
    PARTICIPANT: '本人参与',
    COLLABORATION: '可协作工单',
    SPECIFIED_DEPARTMENTS: '指定部门',
    SPECIFIED_ORGANIZATIONS: '指定组织',
};

export function scopeLabel(scope: string, ids: string[] = []): string {
    return [SCOPES[scope] || scope, ...(scope.startsWith('SPECIFIED_') ? ids : [])].join(' · ');
}

export function scopeDirectory(scope: string) {
    if (scope === 'SPECIFIED_DEPARTMENTS') return 'departments';
    if (scope === 'SPECIFIED_ORGANIZATIONS') return 'org-units';
    return null;
}

export function positionOptions(view: PositionView, delegate: boolean) {
    return view.options.filter(option => delegate
        ? view.canDelegate && option.canDelegate
        : view.canAssign && option.canAssign);
}

export function canUpgrade(view: PositionView, assignment: PositionAssignment) {
    return assignment.active && assignment.upgradeAvailable &&
        positionOptions(view, assignment.kind === 'DELEGATION').some(option =>
            option.profileId === assignment.profileId && option.version > assignment.version);
}

export type PositionDraft = {
    profileId: string;
    actionScopes: Record<string, string>;
    kind: PositionKind;
    scope: string;
    scopeIds: string[];
    expiresAt: string | null;
    reason: string;
};

// 未到期但因调动或上级权限暂停的任职仍占用原岗位，须先核对再撤销。
export function currentPositions(view: PositionView, now = Date.now()) {
    const held = (view.assignments || []).filter(row => !row.expiresAt || Date.parse(row.expiresAt) > now);
    const roles = held.filter(row => row.kind !== 'DELEGATION');
    const delegations = held.filter(row => row.kind === 'DELEGATION');
    const primary = roles.find(row => row.kind === 'PRIMARY');
    const available = (delegate: boolean) => positionOptions(view, delegate)
        .filter(option => !(delegate ? delegations : roles).some(row => row.profileId === option.profileId));
    return {
        primary, roles: primary ? [primary, ...roles.filter(row => row !== primary)] : roles,
        delegations, expired: (view.assignments || []).filter(row => !held.includes(row)),
        available, kinds: (primary ? ['SECONDARY', 'TEMPORARY'] : ['PRIMARY', 'SECONDARY', 'TEMPORARY']) as PositionKind[],
    };
}

export function initialPositionDraft({ action, assignment }: PositionEdit, view?: PositionView): PositionDraft {
    return {
        profileId: assignment?.profileId || '',
        actionScopes: {},
        kind: action === 'DELEGATE' ? 'DELEGATION' : assignment?.kind || (view && !currentPositions(view).primary ? 'PRIMARY' : 'SECONDARY'),
        scope: action === 'DELEGATE' ? 'DEPARTMENT' : assignment?.scope || '',
        scopeIds: assignment?.scopeIds || [],
        expiresAt: assignment?.expiresAt || null,
        reason: '',
    };
}

export function choosePosition(view: PositionView, draft: PositionDraft, profileId: string): PositionDraft {
    const option = view.options.find(item => item.profileId === profileId);
    const scope = option?.scopes.includes('DEFAULT') ? 'DEFAULT' : option?.scopes[0] || '';
    return { ...draft, profileId, actionScopes: {}, scopeIds: [], scope: draft.kind === 'DELEGATION' ? 'DEPARTMENT' : scope };
}

// 只有预览通过的原始请求可以加上服务端令牌后提交，避免两次请求间选择值漂移。
export function positionRequest(view: PositionView, edit: PositionEdit, draft: PositionDraft): PositionRequest | null {
    const { action, assignment } = edit;
    const reason = draft.reason.trim();
    if (!reason) return null;
    if (action === 'REVOKE') {
        return assignment?.canRevoke ? { action, reason, assignmentId: assignment.id } : null;
    }
    const option = positionOptions(view, draft.kind === 'DELEGATION').find(item => item.profileId === draft.profileId);
    if (!option) return null;
    const expectedVersion = option.version;
    if (action === 'UPGRADE') {
        return assignment && canUpgrade(view, assignment) && assignment.profileId === option.profileId
            ? { action, reason, assignmentId: assignment.id, expectedVersion } : null;
    }
    const { kind, scope, expiresAt, profileId } = draft;
    const current = currentPositions(view);
    if (!current.available(action === 'DELEGATE').some(item => item.profileId === profileId)) return null;
    if (action === 'DELEGATE') {
        if (kind !== 'DELEGATION') return null;
        return { action, reason, profileId, kind, scope: 'DEPARTMENT', expiresAt, expectedVersion };
    }
    if (kind === 'DELEGATION' || !current.kinds.includes(kind) || !option.scopes.includes(scope) || (kind === 'TEMPORARY' && !expiresAt)) return null;
    const scopeIds = scopeDirectory(scope) ? [...new Set(draft.scopeIds)] : [];
    if (scopeDirectory(scope) && !scopeIds.length) return null;
    const actionScopes = Object.fromEntries(Object.entries(draft.actionScopes).filter(([, value]) => !!value));
    if (!Object.entries(actionScopes).every(([permission, range]) =>
        option.ranges?.some(item => item.permissionName === permission && item.scopes.includes(range)))) return null;
    return { action, reason, profileId, kind, scope, scopeIds, expiresAt, expectedVersion,
        ...(Object.keys(actionScopes).length ? { actionScopes } : {}) };
}

export function filterSources(sources: PermissionSource[], term: string) {
    const query = term.trim().toLowerCase();
    if (!query) return sources;
    return sources.filter(row =>
        [row.displayName, row.permissionName, row.source, scopeLabel(row.scope, row.scopeIds)]
            .some(value => value?.toLowerCase().includes(query)));
}

export function diagnosisQuery(permissionName: string, resourceId: string) {
    const permission = permissionName.trim();
    const id = resourceId.trim();
    return permission.startsWith('work-order:')
        ? { permissionName: permission, workOrderId: id }
        : { permissionName: permission, targetUserId: id };
}
