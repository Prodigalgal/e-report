import type {
  AuthorizationPermissionChange,
  UserOrganizationMoveStrategy,
} from '@/types/api';

export const ORGANIZATION_MOVE_STRATEGIES: {
  value: UserOrganizationMoveStrategy;
  label: string;
  description: string;
}[] = [
  {
    value: 'REVOKE_ALL',
    label: '撤销全部可撤销授权',
    description: '撤销全部可撤销的直接授权（含因上游失效而暂停的授权）、岗位、委派及其下游任职。系统基线授权由系统继续维护。',
  },
  {
    value: 'KEEP',
    label: '保留全部现有授权',
    description: '保留直接授权，工单范围按新组织树自然重新计算。归属不符的岗位、委派及下游任职暂停，调回后可能恢复。',
  },
];

export const ORGANIZATION_MOVE_STRATEGY_BY_VALUE = Object.fromEntries(
  ORGANIZATION_MOVE_STRATEGIES.map((strategy) => [strategy.value, strategy]),
) as Record<UserOrganizationMoveStrategy, typeof ORGANIZATION_MOVE_STRATEGIES[number]>;

export function authorizationChangeCounts(changes: AuthorizationPermissionChange[] = []) {
  return changes.reduce((counts, change) => ({
    ...counts,
    [change.kind]: counts[change.kind] + 1,
  }), { ADD: 0, UPDATE: 0, REMOVE: 0 });
}
