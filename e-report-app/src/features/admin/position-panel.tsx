import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { ActivityIndicator, Text, View } from 'react-native';

import { fetchAdminDepartments, fetchAdminOrgUnits } from '@/api/admin-api';
import { formatApiErrorMessage } from '@/api/http';
import { applyPosition, diagnosePosition, fetchPositions, previewPosition } from '@/api/position-api';
import { AppButton } from '@/ui/app-button';
import { Card } from '@/ui/card';
import { EditModal } from '@/ui/edit-modal';
import { MultiSelectField } from '@/ui/multi-select-field';
import { SearchField } from '@/ui/search-field';
import { SelectField } from '@/ui/select-field';
import { TextField } from '@/ui/text-field';
import { colors } from '@/ui/theme';
import { formatDateTime } from '@/utils/format';
import {
  ACTIONS, KINDS, canUpgrade, choosePosition, currentPositions, filterSources, initialPositionDraft, positionOptions,
  positionRequest, scopeDirectory, scopeLabel,
  type PermissionSource, type PositionDraft, type PositionEdit, type PositionKind, type PositionPreview,
  type PositionRequest, type PositionView,
} from '../../../../shared/position-workflow';
import { DateTimeField } from './authorization-editor';

const expiry = (value: string | null) => value ? `有效至 ${formatDateTime(value)}` : '长期有效';
const label = { color: colors.text, fontWeight: '800' } as const;
const secondary = { color: colors.muted, lineHeight: 20 } as const;
const row = { flexDirection: 'row', flexWrap: 'wrap', gap: 8 } as const;
const listItem = { borderTopWidth: 1, borderTopColor: colors.border, paddingTop: 10, gap: 6 };
const SOURCE_PAGE_SIZE = 10;

function Sources({ sources, onDiagnose }: {
  sources: PermissionSource[];
  onDiagnose?: (permissionName: string) => void;
}) {
  const [term, setTerm] = useState('');
  const [limit, setLimit] = useState(SOURCE_PAGE_SIZE);
  const filtered = filterSources(sources, term);
  return (
    <View style={{ gap: 10 }}>
      <SearchField label="搜索权限来源" value={term} placeholder="权限、来源或范围" resultCount={filtered.length}
        onChangeText={next => { setTerm(next); setLimit(SOURCE_PAGE_SIZE); }} />
      {!filtered.length && <Text style={secondary}>没有匹配的权限来源。</Text>}
      {filtered.slice(0, limit).map((source, index) => (
        <View key={index} style={listItem}>
          <Text style={label}>{source.displayName} · {source.active ? '生效中' : '未生效'}</Text>
          <Text selectable style={secondary}>{source.permissionName}</Text>
          <Text selectable style={secondary}>{source.source} · {scopeLabel(source.scope, source.scopeIds)}</Text>
          <Text style={secondary}>{expiry(source.expiresAt)}</Text>
          {onDiagnose && <AppButton variant="ghost" title="诊断此权限" onPress={() => onDiagnose(source.permissionName)} />}
        </View>
      ))}
      {filtered.length > limit && <AppButton title="显示更多" variant="ghost" onPress={() => setLimit(limit + SOURCE_PAGE_SIZE)} />}
    </View>
  );
}

function PositionEditor({ userId, edit, view, person, onClose, onApplied }: {
  userId: string;
  person: string;
  edit: PositionEdit;
  view: PositionView;
  onClose: () => void;
  onApplied: (next: PositionView) => void;
}) {
  const { action, assignment } = edit;
  const [draft, setDraft] = useState(() => initialPositionDraft(edit, view));
  const [review, setReview] = useState<{ request: PositionRequest; preview: PositionPreview } | null>(null);
  const [showRanges, setShowRanges] = useState(false);
  const delegated = draft.kind === 'DELEGATION';
  const current = currentPositions(view);
  const options = assignment ? positionOptions(view, delegated) : current.available(delegated);
  const selected = view.options.find(option => option.profileId === draft.profileId);
  const directory = !assignment && scopeDirectory(draft.scope);
  const request = positionRequest(view, edit, draft);
  const patch = (fields: Partial<PositionDraft>) => setDraft(current => ({ ...current, ...fields }));
  const departments = useQuery({
    queryKey: ['admin-departments-for-users'], queryFn: fetchAdminDepartments, enabled: directory === 'departments',
  });
  const orgUnits = useQuery({
    queryKey: ['admin-org-units-for-users'], queryFn: fetchAdminOrgUnits, enabled: directory === 'org-units',
  });
  const lookup = directory === 'departments' ? departments : orgUnits;
  const previewMutation = useMutation({
    mutationFn: async (payload: PositionRequest) => {
      const preview = await previewPosition(userId, payload);
      if (!preview.previewToken) throw new Error('预览未返回确认令牌。');
      return { preview, request: payload };
    },
    onSuccess: setReview,
  });
  const applyMutation = useMutation({
    mutationFn: (confirmed: NonNullable<typeof review>) =>
      applyPosition(userId, confirmed.request, confirmed.preview.previewToken),
    onSuccess: onApplied,
    onError: () => setReview(null),
  });
  const working = previewMutation.isPending || applyMutation.isPending;
  const error = previewMutation.error || applyMutation.error;
  return (
    <EditModal visible title={ACTIONS[action] + (review ? ' · 确认变更' : '')}
      primaryActionLabel={review ? '确认变更' : '预览变更'} onClose={onClose}
      working={working} primaryDisabled={!review && !request}
      onPrimaryAction={() => {
        if (review) applyMutation.mutate(review);
        else if (request) {
          applyMutation.reset();
          previewMutation.mutate(request);
        }
      }}>
      <Text style={label}>{person}</Text>
      {error && <Text selectable style={{ color: colors.danger }}>{formatApiErrorMessage(error, '岗位变更失败，请核对权限和范围后重试。')}</Text>}
      {assignment && (
        <Text style={label}>
          {assignment.displayName} · {KINDS[assignment.kind]} · V{assignment.version}
          {action === 'UPGRADE' && ` → V${selected?.version}`}
        </Text>
      )}
      {review ? (
        <>
          {!assignment && <Text style={label}>{selected?.displayName} · V{selected?.version} · {KINDS[draft.kind]}</Text>}
          <Text selectable style={secondary}>{scopeLabel(draft.scope, draft.scopeIds)} · {expiry(draft.expiresAt)}</Text>
          <Text style={secondary}>变更原因 · {review.request.reason}</Text>
          {review.preview.impacts.map((impact, index) => <Text key={index} style={{ color: colors.warning }}>{impact}</Text>)}
          <AppButton title="返回修改" variant="ghost" disabled={working} onPress={() => setReview(null)} />
          <Text style={label}>预览权限来源（{review.preview.sources.length}）</Text>
          <Sources sources={review.preview.sources} />
        </>
      ) : (
        <View style={{ gap: 12 }} pointerEvents={working ? 'none' : 'auto'}>
          {assignment ? (
            <Text selectable style={secondary}>{scopeLabel(assignment.scope, assignment.scopeIds)} · {expiry(assignment.expiresAt)}</Text>
          ) : (
            <>
              {delegated && <Text style={secondary}>允许该用户向本部门人员分配选定岗位。委派本身不授予该岗位的业务操作权限。</Text>}
              <SelectField label="选择岗位" value={draft.profileId}
                options={[{ label: '请选择', value: '' }, ...options.map(option => ({
                  label: `${option.displayName} · V${option.version}`, value: option.profileId,
                }))]} onChange={id => setDraft(choosePosition(view, draft, id))} />
              {selected && <Text style={secondary}>{selected.permissions.length} 项权限 · {scopeLabel(draft.scope)}</Text>}
              {selected && !delegated && current.primary && <Text style={secondary}>已有主岗位「{current.primary.displayName}」，可增加兼任或临时岗位。</Text>}
              {!delegated && selected && (
                <SelectField label="任职类型" value={draft.kind}
                  options={current.kinds.map(kind => ({ label: KINDS[kind], value: kind }))}
                  onChange={value => patch({ kind: value as PositionKind })} />
              )}
              {!delegated && selected && selected.scopes.length > 1 && (
                <SelectField label="数据范围" value={draft.scope}
                  options={selected.scopes.map(scope => ({ label: scopeLabel(scope), value: scope }))}
                  onChange={scope => patch({ scope, scopeIds: [] })} />
              )}
              {!delegated && !!selected?.ranges?.length && (
                <View style={{ gap: 10 }}>
                  <AppButton title={(showRanges ? '收起' : '高级 · 单独调整范围') + '（已调整 ' +
                    Object.values(draft.actionScopes).filter(Boolean).length + ' 项）'}
                    variant="ghost" onPress={() => setShowRanges(!showRanges)} />
                  {showRanges && selected.ranges.map(item => (
                    <SelectField key={item.permissionName} label={item.displayName}
                      value={draft.actionScopes[item.permissionName] || ''}
                      options={[{ label: '沿用岗位范围', value: '' }, ...item.scopes.map(scope =>
                        ({ label: scopeLabel(scope), value: scope }))]}
                      onChange={value => patch({ actionScopes: { ...draft.actionScopes, [item.permissionName]: value } })} />
                  ))}
                </View>
              )}
              {directory && (lookup.isLoading ? <ActivityIndicator color={colors.primary} /> : lookup.error ? (
                <Text style={{ color: colors.danger }}>{formatApiErrorMessage(lookup.error, '加载范围选项失败，请重新选择。')}</Text>
              ) : (
                <MultiSelectField label={scopeLabel(draft.scope)} allLabel="请选择至少一项" values={draft.scopeIds}
                  options={(lookup.data || []).filter(unit => unit.status === 'ACTIVE').map(unit => ({
                    label: ['orgUnitName' in unit && unit.orgUnitName, unit.name, unit.code].filter(Boolean).join(' · '),
                    value: unit.id,
                  }))} onChange={scopeIds => patch({ scopeIds })} />
              ))}
              <DateTimeField label="有效期至（北京时间）" emptyLabel={draft.kind === 'TEMPORARY' ? '临时岗位必须填写结束时间' : '长期有效'}
                value={draft.expiresAt} onChange={expiresAt => patch({ expiresAt })} />
            </>
          )}
          <TextField label="变更原因" value={draft.reason} required multiline editable={!working}
                     onChangeText={reason => patch({ reason })} />
        </View>
      )}
    </EditModal>
  );
}

function DiagnosisDialog({ userId, initialPermission, onClose }: {
  userId: string; initialPermission: string; onClose: () => void;
}) {
  const [permission, setPermission] = useState(initialPermission);
  const [resourceId, setResourceId] = useState('');
  const diagnosis = useMutation({
    mutationFn: () => diagnosePosition(userId, permission, resourceId),
  });
  return (
    <EditModal visible title="权限诊断" primaryActionLabel="检查权限" secondaryActionLabel="关闭"
      working={diagnosis.isPending} primaryDisabled={!permission.trim() || !resourceId.trim()}
      onClose={onClose} onPrimaryAction={() => diagnosis.mutate()}>
      <TextField label="权限编码" value={permission} editable={!diagnosis.isPending} autoCapitalize="none"
        onChangeText={value => { setPermission(value); setResourceId(''); diagnosis.reset(); }} />
      <TextField label={permission.trim().startsWith('work-order:') ? '工单标识' : '目标用户标识'} value={resourceId}
        autoCapitalize="none" editable={!diagnosis.isPending} onChangeText={value => { setResourceId(value); diagnosis.reset(); }} />
      {diagnosis.error && <Text selectable style={{ color: colors.danger }}>
        {formatApiErrorMessage(diagnosis.error, '诊断失败，请核对权限编码和资源标识。')}
      </Text>}
      {diagnosis.data && (
        <>
          <Text style={{ ...label, color: diagnosis.data.allowed ? colors.success : colors.warning }}>
            {diagnosis.data.allowed ? '权限判定允许' : '权限判定拒绝'}
          </Text>
          {diagnosis.data.reasons.map((reason, index) => <Text selectable key={index} style={secondary}>{reason}</Text>)}
        </>
      )}
    </EditModal>
  );
}

export function PositionPanel({ userId, person, editable, onApplied }: {
  userId: string;
  person: string;
  editable: boolean;
  onApplied: () => void;
}) {
  const queryClient = useQueryClient();
  const queryKey = ['admin-user-positions', userId];
  const [edit, setEdit] = useState<PositionEdit | null>(null);
  const [showExpired, setShowExpired] = useState(false);
  const [showSources, setShowSources] = useState(false);
  const [diagnose, setDiagnose] = useState<string | null>(null);
  const positions = useQuery({ queryKey, queryFn: () => fetchPositions(userId) });
  const view = positions.data;
  if (positions.isLoading) return <ActivityIndicator color={colors.primary} />;
  if (positions.error || !view) return (
    <Card>
      <Text style={{ color: colors.danger }}>{formatApiErrorMessage(positions.error, '加载岗位与数据范围失败。')}</Text>
      <AppButton title="重试" onPress={() => positions.refetch()} variant="ghost" />
    </Card>
  );
  const current = currentPositions(view);
  const rows = [...current.roles, ...current.delegations, ...(showExpired ? current.expired : [])];
  return (
    <Card style={{ gap: 10 }}>
      <Text style={{ ...label, fontSize: 18 }}>岗位与管理范围</Text>
      <Text style={secondary}>生效岗位 {current.roles.filter(r => r.active).length} · 有效委派 {current.delegations.filter(r => r.active).length}</Text>
      <View style={row}>
        {editable && !!current.available(false).length &&
          <AppButton title={current.roles.length ? '添加岗位' : '分配岗位'} onPress={() => setEdit({ action: 'ASSIGN' })} />}
        {editable && !!current.available(true).length &&
          <AppButton title="委派分配权" variant="secondary" onPress={() => setEdit({ action: 'DELEGATE' })} />}
        <AppButton title="权限诊断" variant="ghost" onPress={() => setDiagnose('')} />
      </View>
      {editable && current.available(true).length > 0 && (
        <Text style={secondary}>分配岗位让本人办理业务。委派分配权只允许给本部门其他成员安排指定岗位。</Text>
      )}
      {!current.roles.length && <Text style={secondary}>尚未分配岗位。</Text>}
      {rows.map(assignment => (
        <View key={assignment.id} style={listItem}>
          <Text style={label}>{assignment.displayName} · {KINDS[assignment.kind]} · V{assignment.version}{current.expired.includes(assignment) ? ' · 已到期' : !assignment.active && ' · 已暂停'}</Text>
          <Text selectable style={secondary}>{scopeLabel(assignment.scope, assignment.scopeIds)} · {expiry(assignment.expiresAt)}</Text>
          <View style={row}>
            {editable && canUpgrade(view, assignment) &&
              <AppButton title="升级版本" variant="secondary" onPress={() => setEdit({ action: 'UPGRADE', assignment })} />}
            {editable && assignment.canRevoke && !current.expired.includes(assignment) &&
              <AppButton title="撤销" variant="danger" onPress={() => setEdit({ action: 'REVOKE', assignment })} />}
          </View>
        </View>
      ))}
      {!!current.expired.length && <AppButton title={showExpired ? '收起到期记录' : `查看到期记录（${current.expired.length}）`}
        variant="ghost" onPress={() => setShowExpired(!showExpired)} />}
      {!!view.suggestions.length && <Text style={secondary}>{view.suggestions.join(' · ')}</Text>}
      <AppButton title={showSources ? '收起权限来源' : `查看权限来源与范围（${view.sources.length}）`}
        variant="ghost" onPress={() => setShowSources(!showSources)} />
      {showSources && <Sources sources={view.sources} onDiagnose={setDiagnose} />}
      {edit && <PositionEditor userId={userId} view={view} person={person} edit={edit} onClose={() => setEdit(null)}
        onApplied={next => {
          setEdit(null);
          queryClient.setQueryData(queryKey, next);
          onApplied();
        }} />}
      {diagnose !== null && <DiagnosisDialog userId={userId} initialPermission={diagnose} onClose={() => setDiagnose(null)} />}
    </Card>
  );
}
