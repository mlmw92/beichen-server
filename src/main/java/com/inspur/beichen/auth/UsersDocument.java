package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

/** 用户配置文档（namespace=users）：持久化用户列表、自定义角色与资产范围标签键。 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class UsersDocument {
    /** 用户列表。 */
    public List<User> users = new ArrayList<>();
    /** 自定义角色列表（内置角色不持久化，启动时注入）。 */
    public List<Role> roles = new ArrayList<>();
    /** 业务范围标签键，默认 biz。 */
    public String scopeLabelKey;
}
