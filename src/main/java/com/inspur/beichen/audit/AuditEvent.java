package com.inspur.beichen.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;

/** 审计事件实体：一次管理端请求的元数据及哈希链信息（对应状态库 audit_events 表）。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class AuditEvent {
    /** 事件时间。 */
    public Instant time;
    /** 操作人用户名；未认证请求为空串。 */
    public String user = "";
    /** HTTP 方法。 */
    public String method = "";
    /** 请求路径。 */
    public String path = "";
    /** HTTP 响应状态码。 */
    public int status;
    /** 客户端地址。 */
    public String remoteIP = "";
    /** 来源位置（如有）。 */
    public String sourceLocation;
    /** 请求是否成功（status < 400）。 */
    public boolean succeeded;
    /** 请求关联 ID。 */
    public String requestId;
    /** 接口分类（路径第一段）。 */
    public String category;
    /** 动作描述（方法 + 路径）。 */
    public String action;
    /** 请求查询串等详情。 */
    public String detail;
    /** 审计链序号；0 表示未入链（未配置审计密钥）。 */
    public long seq;
    /** 前一条事件哈希。 */
    public String prevHash;
    /** 本条事件 HMAC 哈希。 */
    public String hash;
    /** 签名密钥指纹。 */
    public String keyFp;
}
