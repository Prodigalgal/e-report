--liquibase formatted sql

--changeset e-report:2026-12-30-082-transfer-status
ALTER TABLE work_order_organization_transfers ADD COLUMN previous_status_code VARCHAR(40);
--rollback ALTER TABLE work_order_organization_transfers DROP COLUMN previous_status_code;

--changeset e-report:2026-12-30-082-transfer-adopt dbms:h2,mysql,mariadb
-- Only adopt current requests. Stale or pending-verification requests remain revocable.
UPDATE work_order_organization_transfers t
SET previous_status_code = (SELECT f.status_code FROM fault_reports f
    WHERE f.tenant_id = t.tenant_id AND f.id = t.work_order_id),
    expected_work_order_version = expected_work_order_version + 1
WHERE t.status = 'PENDING' AND EXISTS (
    SELECT 1 FROM fault_reports f WHERE f.tenant_id = t.tenant_id AND f.id = t.work_order_id
    AND f.owner_org_id = t.source_org_unit_id AND f.version = t.expected_work_order_version
    AND f.status_code IN ('SUBMITTED', 'IN_PROGRESS', 'ON_HOLD'));
UPDATE fault_reports f SET status_code = 'PENDING_TRANSFER', status = '调拨待接收', version = version + 1
WHERE EXISTS (SELECT 1 FROM work_order_organization_transfers t
    WHERE t.tenant_id = f.tenant_id AND t.work_order_id = f.id AND t.status = 'PENDING'
    AND t.previous_status_code IS NOT NULL);
--rollback UPDATE fault_reports f SET status_code = (SELECT t.previous_status_code FROM work_order_organization_transfers t WHERE t.tenant_id = f.tenant_id AND t.work_order_id = f.id AND t.status = 'PENDING'), version = version + 1 WHERE f.status_code = 'PENDING_TRANSFER';
--rollback UPDATE fault_reports SET status = CASE status_code WHEN 'SUBMITTED' THEN '待处理' WHEN 'IN_PROGRESS' THEN '处理中' WHEN 'ON_HOLD' THEN '已挂起' END WHERE status = '调拨待接收';
--rollback UPDATE work_order_organization_transfers t SET expected_work_order_version = (SELECT f.version FROM fault_reports f WHERE f.tenant_id = t.tenant_id AND f.id = t.work_order_id) WHERE t.status = 'PENDING' AND t.previous_status_code IS NOT NULL;

--changeset e-report:2026-12-30-082-transfer-adopt-pg dbms:postgresql splitStatements:false
DO $transfer$
DECLARE
    tenant uuid;
BEGIN
    FOR tenant IN SELECT id FROM tenants LOOP
        PERFORM set_config('app.tenant_id', tenant::text, true);
        UPDATE work_order_organization_transfers t
        SET previous_status_code = f.status_code, expected_work_order_version = f.version + 1
        FROM fault_reports f
        WHERE t.tenant_id = tenant AND t.status = 'PENDING'
          AND f.tenant_id = tenant AND f.id = t.work_order_id
          AND f.owner_org_id = t.source_org_unit_id AND f.version = t.expected_work_order_version
          AND f.status_code IN ('SUBMITTED', 'IN_PROGRESS', 'ON_HOLD');
        UPDATE fault_reports f SET status_code = 'PENDING_TRANSFER', status = '调拨待接收', version = f.version + 1
        FROM work_order_organization_transfers t
        WHERE f.tenant_id = tenant AND t.tenant_id = tenant AND t.work_order_id = f.id
          AND t.status = 'PENDING' AND t.previous_status_code IS NOT NULL;
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END
$transfer$;
--rollback DO $restore$ DECLARE tenant uuid; BEGIN FOR tenant IN SELECT id FROM tenants LOOP PERFORM set_config('app.tenant_id', tenant::text, true);
--rollback UPDATE fault_reports f SET status_code = t.previous_status_code, status = CASE t.previous_status_code WHEN 'SUBMITTED' THEN '待处理' WHEN 'IN_PROGRESS' THEN '处理中' WHEN 'ON_HOLD' THEN '已挂起' END, version = f.version + 1 FROM work_order_organization_transfers t WHERE f.tenant_id = tenant AND t.tenant_id = tenant AND t.work_order_id = f.id AND t.status = 'PENDING' AND f.status_code = 'PENDING_TRANSFER';
--rollback UPDATE work_order_organization_transfers t SET expected_work_order_version = f.version FROM fault_reports f WHERE f.tenant_id = tenant AND t.tenant_id = tenant AND t.work_order_id = f.id AND t.status = 'PENDING' AND t.previous_status_code IS NOT NULL;
--rollback END LOOP; PERFORM set_config('app.tenant_id', '', true); END $restore$;
