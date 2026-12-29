import { apiFetch } from '@/api/http';
import type { Diagnosis, PositionPreview, PositionRequest, PositionView } from '../../../shared/position-workflow';
import { diagnosisQuery } from '../../../shared/position-workflow';

function positionsPath(userId: string) {
  return `/admin/users/${userId}/positions`;
}

export function fetchPositions(userId: string) {
  return apiFetch<PositionView>(positionsPath(userId));
}

export function previewPosition(userId: string, request: PositionRequest) {
  return apiFetch<PositionPreview>(positionsPath(userId) + '/preview', {
    method: 'POST',
    body: JSON.stringify(request),
  });
}

export function applyPosition(userId: string, request: PositionRequest, previewToken: string) {
  return apiFetch<PositionView>(positionsPath(userId), {
    method: 'POST',
    body: JSON.stringify({ ...request, previewToken }),
  });
}

export function diagnosePosition(userId: string, permissionName: string, resourceId: string) {
  return apiFetch<Diagnosis>(positionsPath(userId) + '/diagnose', { query: diagnosisQuery(permissionName, resourceId) });
}
