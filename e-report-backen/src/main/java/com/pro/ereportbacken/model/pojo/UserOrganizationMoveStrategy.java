package com.pro.ereportbacken.model.pojo;

public enum UserOrganizationMoveStrategy {
    KEEP(
            "保留全部现有授权",
            "保留直接授权，按新组织树计算范围。归属不符的岗位、委派及其下游任职暂停，调回后可能恢复。"),
    REVOKE_ALL(
            "撤销全部可撤销授权",
            "撤销全部可撤销的直接授权（含因上游失效而暂停的授权）、岗位、委派及其下游任职。系统基线授权由系统继续维护。");

    private final String displayName;
    private final String outcome;

    UserOrganizationMoveStrategy(String displayName, String outcome) {
        this.displayName = displayName;
        this.outcome = outcome;
    }

    public String displayName() {
        return displayName;
    }

    public String outcome() {
        return outcome;
    }
}
