import React, { useEffect, useState } from 'react';
import {
    Alert, Autocomplete, Box, Button, Chip, CircularProgress, Dialog, DialogActions,
    DialogContent, DialogTitle, Divider, MenuItem, Paper, Stack, TextField, Typography,
} from '@mui/material';

import {
    ACTIONS, KINDS, canUpgrade, choosePosition, diagnosisQuery, filterSources,
    initialPositionDraft, positionOptions, positionRequest, scopeDirectory, scopeLabel,
} from '../../../../shared/position-workflow.ts';
import apiClient from '../../services/apiClient';
import { formatApiErrorMessage } from '../../utils/formatApiErrorMessage';
import { formatDateTime, parseDateTimeInput } from '../../utils/formatDate.js';

const rowProps = { direction: { xs: 'column', sm: 'row' }, spacing: 1, sx: { alignItems: { sm: 'center' } } };
const expiry = value => value ? `有效至 ${formatDateTime(value)}` : '长期有效';

function Sources({ sources, onDiagnose }) {
    const [term, setTerm] = useState('');
    const filtered = filterSources(sources, term);
    return (
        <Stack spacing={1}>
            <TextField size="small" value={term} label="按权限、来源或范围搜索"
                       onChange={event => setTerm(event.target.value)} />
            <Stack divider={<Divider />} sx={{ maxHeight: 320, overflowY: 'auto' }} tabIndex={0}>
                {filtered.length === 0 && <Typography color="text.secondary">没有匹配的权限来源。</Typography>}
                {filtered.map((source, index) => (
                    <Box key={index} sx={{ py: 1, overflowWrap: 'anywhere' }}>
                        <Stack {...rowProps}>
                            <Box sx={{ flex: 1 }}>
                                <Typography variant="body2" fontWeight={700}>
                                    {source.displayName} · {source.permissionName}
                                </Typography>
                                <Typography variant="body2">{source.source} · {scopeLabel(source.scope, source.scopeIds)}</Typography>
                                <Typography variant="caption" color="text.secondary">
                                    {source.active ? '生效中' : '未生效'} · {expiry(source.expiresAt)}
                                </Typography>
                            </Box>
                            {onDiagnose && <Button size="small" onClick={() => onDiagnose(source.permissionName)}>诊断</Button>}
                        </Stack>
                    </Box>
                ))}
            </Stack>
        </Stack>
    );
}

function PositionEditor({ url, edit, view, onClose, onApplied }) {
    const { action, assignment } = edit;
    const [draft, setDraft] = useState(() => initialPositionDraft(edit));
    const [review, setReview] = useState(null);
    const [error, setError] = useState('');
    const [working, setWorking] = useState(false);
    const [directory, setDirectory] = useState(null);
    const [showRanges, setShowRanges] = useState(false);
    const delegated = draft.kind === 'DELEGATION';
    const options = positionOptions(view, delegated);
    const selected = options.find(option => option.profileId === draft.profileId);
    const directoryName = !assignment && scopeDirectory(draft.scope);
    const request = positionRequest(view, edit, draft);
    const patch = fields => setDraft(current => ({ ...current, ...fields }));

    useEffect(() => {
        if (!directoryName) return;
        const controller = new AbortController();
        apiClient.get('/admin/' + directoryName, { signal: controller.signal })
            .then(({ data }) => {
                if (!controller.signal.aborted) setDirectory(data.filter(unit => unit.status === 'ACTIVE'));
            })
            .catch(err => {
                if (!controller.signal.aborted) setError(formatApiErrorMessage(err, '加载范围选项失败，请重新选择。'));
            });
        return () => controller.abort();
    }, [directoryName]);

    const submit = async () => {
        if (working || (!request && !review)) return;
        setWorking(true);
        setError('');
        try {
            if (review) {
                await apiClient.post(url, { ...review.request, previewToken: review.preview.previewToken });
                onApplied();
            } else {
                const { data } = await apiClient.post(url + '/preview', request);
                if (!data.previewToken) throw new Error('预览未返回确认令牌。');
                setReview({ preview: data, request });
            }
        } catch (err) {
            setError(formatApiErrorMessage(err, '岗位变更失败，请核对权限和范围后重试。'));
            setReview(null);
        } finally {
            setWorking(false);
        }
    };

    return (
        <Dialog open fullWidth maxWidth="sm" onClose={working ? undefined : onClose}>
            <DialogTitle>{ACTIONS[action]}{review && ' · 确认变更'}</DialogTitle>
            <DialogContent dividers>
                <Stack spacing={2} sx={{ pt: 0.5, overflowWrap: 'anywhere' }}>
                    {error && <Alert severity="error">{error}</Alert>}
                    {assignment && (
                        <Typography fontWeight={700}>
                            {assignment.displayName} · {KINDS[assignment.kind]} · V{assignment.version}
                            {action === 'UPGRADE' && ` → V${selected.version}`}
                        </Typography>
                    )}
                    {review ? (
                        <>
                            {!assignment && <Typography>{selected.displayName} · V{selected.version} · {KINDS[draft.kind]}</Typography>}
                            <Typography variant="body2">
                                {scopeLabel(draft.scope, draft.scopeIds)} · {expiry(draft.expiresAt)}
                            </Typography>
                            <Typography variant="body2">变更原因 · {review.request.reason}</Typography>
                            {review.preview.impacts.map((impact, index) => <Alert key={index} severity="warning">{impact}</Alert>)}
                            <Typography variant="subtitle2">预览权限来源（{review.preview.sources.length}）</Typography>
                            <Sources sources={review.preview.sources} />
                        </>
                    ) : (
                        <Box component="fieldset" disabled={working} sx={{ m: 0, p: 0, border: 0, minWidth: 0 }}>
                            <Stack spacing={2}>
                                {assignment ? (
                                    <Typography>{scopeLabel(assignment.scope, assignment.scopeIds)} · {expiry(assignment.expiresAt)}</Typography>
                                ) : (
                                    <>
                                        {delegated && <Alert severity="info">允许该用户向本部门人员分配选定岗位。委派本身不授予该岗位的业务操作权限。</Alert>}
                                        <Autocomplete
                                            size="small" options={options} value={selected || null}
                                            getOptionLabel={option => `${option.displayName} · V${option.version}`}
                                            onChange={(_, option) => { setDraft(choosePosition(view, draft, option?.profileId || '')); setError(''); }}
                                            renderInput={params => <TextField {...params} label="岗位" required />}
                                        />
                                        {selected && <Typography variant="body2" color="text.secondary">包含 {selected.permissions.length} 项权限，预览时可核对实际生效范围。</Typography>}
                                        {!delegated && (
                                            <TextField select size="small" label="任职类型" value={draft.kind}
                                                       onChange={event => patch({ kind: event.target.value })}>
                                                {['PRIMARY', 'SECONDARY', 'TEMPORARY'].map(kind => <MenuItem key={kind} value={kind}>{KINDS[kind]}</MenuItem>)}
                                            </TextField>
                                        )}
                                        {!delegated && selected && (
                                            <TextField select size="small" label="数据范围" value={draft.scope}
                                                       onChange={event => {
                                                           setDirectory(null);
                                                           setError('');
                                                           patch({ scope: event.target.value, scopeIds: [] });
                                                       }}>
                                                {selected.scopes.map(scope => <MenuItem key={scope} value={scope}>{scopeLabel(scope)}</MenuItem>)}
                                            </TextField>
                                        )}
                                        {!delegated && !!selected?.ranges?.length && (
                                            <Stack spacing={1}>
                                                <Button size="small" onClick={() => setShowRanges(!showRanges)}>
                                                    {showRanges ? '收起' : '按动作调整范围'}（已调整 {Object.values(draft.actionScopes).filter(Boolean).length} 项）
                                                </Button>
                                                {showRanges && selected.ranges.map(item => (
                                                    <TextField key={item.permissionName} select size="small" label={item.displayName}
                                                        value={draft.actionScopes[item.permissionName] || ''}
                                                        slotProps={{ select: { displayEmpty: true }, inputLabel: { shrink: true } }}
                                                        onChange={event => patch({ actionScopes: {
                                                            ...draft.actionScopes, [item.permissionName]: event.target.value,
                                                        } })}>
                                                        <MenuItem value="">沿用岗位范围</MenuItem>
                                                        {item.scopes.map(scope => <MenuItem key={scope} value={scope}>{scopeLabel(scope)}</MenuItem>)}
                                                    </TextField>
                                                ))}
                                            </Stack>
                                        )}
                                        {directoryName && (
                                            <Autocomplete multiple size="small" options={directory || []}
                                                loading={!directory && !error} noOptionsText="没有可选范围"
                                                value={(directory || []).filter(unit => draft.scopeIds.includes(unit.id))}
                                                getOptionLabel={unit => [unit.orgUnitName, unit.name, unit.code].filter(Boolean).join(' · ')}
                                                onChange={(_, selectedUnits) => patch({ scopeIds: selectedUnits.map(unit => unit.id) })}
                                                renderInput={params => <TextField {...params} label={scopeLabel(draft.scope)} required={!draft.scopeIds.length} />}
                                            />
                                        )}
                                        <TextField label="有效期至（北京时间）" type="datetime-local" size="small"
                                            slotProps={{ inputLabel: { shrink: true } }}
                                            required={draft.kind === 'TEMPORARY'}
                                            value={draft.localExpiry || ''}
                                            onChange={event => patch({ localExpiry: event.target.value, expiresAt: parseDateTimeInput(event.target.value) })}
                                            helperText={draft.kind === 'TEMPORARY' ? '临时岗位必须填写结束时间' : '留空为长期有效'} />
                                    </>
                                )}
                                <TextField label="变更原因" size="small" required multiline minRows={2} value={draft.reason}
                                           onChange={event => patch({ reason: event.target.value })} />
                            </Stack>
                        </Box>
                    )}
                </Stack>
            </DialogContent>
            <DialogActions>
                <Button disabled={working} onClick={onClose}>取消</Button>
                {review && <Button disabled={working} onClick={() => setReview(null)}>返回修改</Button>}
                <Button variant="contained" disabled={working || (!review && !request)} onClick={submit}
                        color={review ? 'warning' : 'primary'}>{review ? '确认应用' : '预览变更'}</Button>
            </DialogActions>
        </Dialog>
    );
}

function DiagnosisDialog({ url, initialPermission, onClose }) {
    const [permission, setPermission] = useState(initialPermission);
    const [resourceId, setResourceId] = useState('');
    const [result, setResult] = useState(null);
    const [error, setError] = useState('');
    const [working, setWorking] = useState(false);
    const diagnose = async () => {
        setWorking(true);
        setError('');
        setResult(null);
        try {
            const { data } = await apiClient.get(url + '/diagnose', { params: diagnosisQuery(permission, resourceId) });
            setResult(data);
        } catch (err) {
            setError(formatApiErrorMessage(err, '诊断失败，请核对权限编码和资源标识。'));
        } finally {
            setWorking(false);
        }
    };
    return (
        <Dialog open fullWidth maxWidth="sm" onClose={onClose}>
            <DialogTitle>权限诊断</DialogTitle>
            <DialogContent dividers>
                <Stack spacing={2} sx={{ pt: 0.5 }}>
                    <TextField label="权限编码" size="small" value={permission} disabled={working}
                               onChange={event => { setPermission(event.target.value); setResult(null); setResourceId(''); }} />
                    <TextField label={permission.trim().startsWith('work-order:') ? '工单标识' : '目标用户标识'}
                               size="small" value={resourceId} disabled={working}
                               onChange={event => { setResourceId(event.target.value); setResult(null); }} />
                    {error && <Alert severity="error">{error}</Alert>}
                    {result && (
                        <Alert severity={result.allowed ? 'success' : 'warning'} sx={{ overflowWrap: 'anywhere' }}>
                            <strong>{result.allowed ? '权限判定允许' : '权限判定拒绝'}</strong>
                            {result.reasons.map((reason, index) => <div key={index}>{reason}</div>)}
                        </Alert>
                    )}
                </Stack>
            </DialogContent>
            <DialogActions>
                <Button onClick={onClose}>关闭</Button>
                <Button variant="contained" disabled={working || !permission.trim() || !resourceId.trim()} onClick={diagnose}>检查权限</Button>
            </DialogActions>
        </Dialog>
    );
}

export default function PositionPanel({ userId, editable, onApplied }) {
    const url = `/admin/users/${userId}/positions`;
    const [view, setView] = useState(null);
    const [error, setError] = useState('');
    const [attempt, setAttempt] = useState(0);
    const [edit, setEdit] = useState(null);
    const [showSources, setShowSources] = useState(false);
    const [diagnose, setDiagnose] = useState(null);

    useEffect(() => {
        const controller = new AbortController();
        apiClient.get(url, { signal: controller.signal }).then(({ data }) => {
            if (!controller.signal.aborted) setView(data);
        }).catch(err => {
            if (!controller.signal.aborted) setError(formatApiErrorMessage(err, '加载岗位与数据范围失败。'));
        });
        return () => controller.abort();
    }, [url, attempt]);

    if (error) return (
        <Alert severity="error" sx={{ mb: 1.5 }} action={
            <Button onClick={() => { setError(''); setAttempt(attempt + 1); }}>重试</Button>
        }>{error}</Alert>
    );
    if (!view) return <CircularProgress size={20} aria-label="加载岗位" />;
    return (
        <Paper variant="outlined" sx={{ p: 2, mb: 1.5 }}>
            <Stack spacing={1.5}>
                <Stack {...rowProps}>
                    <Typography variant="h6" sx={{ fontWeight: 700, flex: 1 }}>岗位与管理范围</Typography>
                    <Stack direction="row" spacing={1} useFlexGap sx={{ flexWrap: 'wrap' }}>
                        <Button size="small" onClick={() => setDiagnose('')}>权限诊断</Button>
                        {editable && positionOptions(view, true).length > 0 &&
                            <Button size="small" variant="outlined" onClick={() => setEdit({ action: 'DELEGATE' })}>添加委派</Button>}
                        {editable && positionOptions(view, false).length > 0 &&
                            <Button size="small" variant="contained" onClick={() => setEdit({ action: 'ASSIGN' })}>添加岗位</Button>}
                    </Stack>
                </Stack>
                {view.assignments.length === 0 && <Typography color="text.secondary">暂无岗位任职或委派。直接授权单独保留。</Typography>}
                <Stack divider={<Divider />}>
                    {view.assignments.map(assignment => (
                        <Box key={assignment.id} sx={{ py: 1, overflowWrap: 'anywhere' }}>
                            <Stack {...rowProps}>
                                <Chip size="small" label={KINDS[assignment.kind]} sx={{ alignSelf: { xs: 'flex-start', sm: 'center' } }} />
                                <Box sx={{ flex: 1 }}>
                                    <Typography variant="body2" fontWeight={700}>
                                        {assignment.displayName} · V{assignment.version}{!assignment.active && ' · 未生效'}
                                    </Typography>
                                    <Typography variant="body2" color="text.secondary">
                                        {scopeLabel(assignment.scope, assignment.scopeIds)} · {expiry(assignment.expiresAt)}
                                    </Typography>
                                </Box>
                                {editable && canUpgrade(view, assignment) &&
                                    <Button size="small" onClick={() => setEdit({ action: 'UPGRADE', assignment })}>升级版本</Button>}
                                {editable && assignment.canRevoke &&
                                    <Button size="small" color="error" onClick={() => setEdit({ action: 'REVOKE', assignment })}>撤销</Button>}
                            </Stack>
                        </Box>
                    ))}
                </Stack>
                {view.suggestions.length > 0 && <Alert severity="info">{view.suggestions.join(' · ')}</Alert>}
                <Button sx={{ alignSelf: 'flex-start' }} onClick={() => setShowSources(!showSources)} aria-expanded={showSources}>
                    {showSources ? '收起权限来源' : `查看权限来源与范围（${view.sources.length}）`}
                </Button>
                {showSources && <Sources sources={view.sources} onDiagnose={setDiagnose} />}
            </Stack>
            {edit && <PositionEditor url={url} edit={edit} view={view} onClose={() => setEdit(null)} onApplied={onApplied} />}
            {diagnose !== null && <DiagnosisDialog url={url} initialPermission={diagnose} onClose={() => setDiagnose(null)} />}
        </Paper>
    );
}
