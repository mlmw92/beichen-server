package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** K8s 容器日志来源身份：命名空间、Pod、容器。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class LogOrigin {
    /** 命名空间。 */
    public String namespace;
    /** Pod 名。 */
    public String pod;
    /** 容器名。 */
    public String container;

    /** 三个字段均为 null 时视为空身份。 */
    boolean empty() {
        return namespace == null && pod == null && container == null;
    }
}
