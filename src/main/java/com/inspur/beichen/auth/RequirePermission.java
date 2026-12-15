package com.inspur.beichen.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 声明接口所需权限点；可标注在方法或 Controller 类上，方法级优先。 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequirePermission {
    /** 所需权限点 key，对应 PermissionCatalog 中的定义。 */
    String value();
}
