package com.inspur.beichen.alert;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条告警的处置状态（认领 / 指派 / 关闭）与协作评论，按 rule|host|instance|startsAt 去重。
 *
 * <p>处置状态只影响「谁在处理」与待处理视图，不改动监控条件的真实 firing 状态。</p>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class AckInfo {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_ACK = "ack";
    public static final String STATUS_CLOSED = "closed";

    public String rule = "";
    public String host = "";
    public String instance = "";
    public long startsAt;

    public String status = STATUS_PENDING;
    public String user = "";
    public String assignee = "";
    public long time;
    public long ackTime;
    public long closeTime;
    public String closeReason = "";
    public List<Comment> comments = new ArrayList<>();

    /** 空状态（旧记录）按「已认领」处理，升级后既有确认记录不会重新冒出来。 */
    public String effectiveStatus() {
        return status == null || status.isEmpty() ? STATUS_ACK : status;
    }

    /** 已认领或已关闭都算已处理；待处理（含重新打开）与无记录返回 false。 */
    public boolean handled() {
        String s = effectiveStatus();
        return STATUS_ACK.equals(s) || STATUS_CLOSED.equals(s);
    }
}
