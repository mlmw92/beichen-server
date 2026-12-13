package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public class LogOrigin {
    public String namespace;
    public String pod;
    public String container;

    boolean empty() {
        return namespace == null && pod == null && container == null;
    }
}
