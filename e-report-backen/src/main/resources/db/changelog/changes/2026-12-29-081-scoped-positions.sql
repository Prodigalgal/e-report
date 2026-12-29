--liquibase formatted sql

--changeset e-report:2026-12-29-081-reporter-h2 dbms:h2
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:network-fault:verification:reporter-approve', '网络故障本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:network-fault:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:network-fault:verification:reporter-reject', '网络故障本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:network-fault:verification:reporter-reject');
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:box-door-open:verification:reporter-approve', '箱门未关本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:box-door-open:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:box-door-open:verification:reporter-reject', '箱门未关本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:box-door-open:verification:reporter-reject');
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:damaged-box-replacement:verification:reporter-approve', '破损箱体更换本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:damaged-box-replacement:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT RANDOM_UUID(), 'work-order:damaged-box-replacement:verification:reporter-reject', '破损箱体更换本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:damaged-box-replacement:verification:reporter-reject');
--rollback SELECT 1;

--changeset e-report:2026-12-29-081-reporter-postgresql dbms:postgresql
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:network-fault:verification:reporter-approve', '网络故障本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:network-fault:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:network-fault:verification:reporter-reject', '网络故障本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:network-fault:verification:reporter-reject');
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:box-door-open:verification:reporter-approve', '箱门未关本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:box-door-open:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:box-door-open:verification:reporter-reject', '箱门未关本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:box-door-open:verification:reporter-reject');
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:damaged-box-replacement:verification:reporter-approve', '破损箱体更换本人提单验收通过', '仅验收本人发起的工单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:damaged-box-replacement:verification:reporter-approve');
INSERT INTO permissions (id, name, display_name, description)
SELECT gen_random_uuid(), 'work-order:damaged-box-replacement:verification:reporter-reject', '破损箱体更换本人提单验收驳回', '仅驳回本人发起的工单回单'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'work-order:damaged-box-replacement:verification:reporter-reject');
--rollback SELECT 1;

--changeset e-report:2026-12-29-081-positions dbms:h2,postgresql
CREATE TABLE position_assignments (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    membership_id UUID NOT NULL REFERENCES users(id),
    org_unit_id UUID NOT NULL,
    department_id UUID,
    profile_id UUID NOT NULL,
    profile_code VARCHAR(100) NOT NULL,
    display_name VARCHAR(120) NOT NULL,
    profile_version INTEGER NOT NULL,
    kind VARCHAR(25) NOT NULL CHECK (kind IN ('PRIMARY','SECONDARY','TEMPORARY','DELEGATION')),
    scope VARCHAR(40) NOT NULL,
    scope_selection VARCHAR(4000) NOT NULL,
    issued_by UUID NOT NULL REFERENCES users(id),
    parent_id UUID REFERENCES position_assignments(id),
    valid_from TIMESTAMP(6) NOT NULL,
    expires_at TIMESTAMP(6),
    reason VARCHAR(500) NOT NULL,
    revoked_at TIMESTAMP(6),
    revoked_by UUID,
    revoke_reason VARCHAR(500),
    CONSTRAINT uk_position_assignment_tenant UNIQUE (tenant_id,id),
    CONSTRAINT ck_position_dates CHECK (expires_at IS NULL OR expires_at > valid_from),
    CONSTRAINT ck_position_temporary CHECK (kind <> 'TEMPORARY' OR expires_at IS NOT NULL),
    CONSTRAINT ck_position_delegate CHECK (kind <> 'DELEGATION' OR parent_id IS NULL),
    CONSTRAINT ck_position_self CHECK (issued_by <> membership_id)
);
CREATE INDEX idx_position_member ON position_assignments(tenant_id,membership_id,revoked_at);
CREATE INDEX idx_position_parent ON position_assignments(tenant_id,parent_id);
CREATE INDEX idx_position_profile ON position_assignments(tenant_id,profile_id,profile_version);
CREATE TABLE position_rules (
    assignment_id UUID NOT NULL REFERENCES position_assignments(id),
    permission_name VARCHAR(100) NOT NULL,
    data_scope VARCHAR(40) NOT NULL,
    source_grant_id UUID NOT NULL REFERENCES permission_grants(id),
    PRIMARY KEY (assignment_id, permission_name)
);
CREATE INDEX idx_position_source ON position_rules(source_grant_id);
--rollback DROP TABLE position_rules;
--rollback DROP TABLE position_assignments;
