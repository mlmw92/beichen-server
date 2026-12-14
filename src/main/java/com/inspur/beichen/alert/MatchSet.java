package com.inspur.beichen.alert;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 抑制规则的标签匹配条件：精确匹配 + 正则匹配（全部条件同时满足）。
 * 与 Go 版 {@code MatchSet} 字段一致（match / matchRegex）。
 */
public final class MatchSet {

    private final Map<String, String> match;
    private final Map<String, String> matchRegex;
    private final Map<String, Pattern> compiledRegex = new LinkedHashMap<>();

    @JsonCreator
    public MatchSet(@JsonProperty("match") Map<String, String> match,
                    @JsonProperty("matchRegex") Map<String, String> matchRegex) {
        this.match = match == null ? Map.of() : Map.copyOf(match);
        this.matchRegex = matchRegex == null ? Map.of() : Map.copyOf(matchRegex);
        for (Map.Entry<String, String> e : this.matchRegex.entrySet()) {
            try {
                compiledRegex.put(e.getKey(), Pattern.compile(e.getValue()));
            } catch (RuntimeException ex) {
                // 与 Go 版一致：非法正则忽略该条件，而不是让整条规则失效。
            }
        }
    }

    public Map<String, String> match() {
        return match;
    }

    public Map<String, String> getMatch() {
        return match;
    }

    public Map<String, String> matchRegex() {
        return matchRegex;
    }

    public Map<String, String> getMatchRegex() {
        return matchRegex;
    }

    /** 已成功编译的正则（非法表达式被忽略）。 */
    public Map<String, Pattern> compiledRegex() {
        return compiledRegex;
    }

    public boolean matches(Map<String, String> labels) {
        for (Map.Entry<String, String> e : match.entrySet()) {
            if (!e.getValue().equals(labels.get(e.getKey()))) {
                return false;
            }
        }
        for (Map.Entry<String, Pattern> e : compiledRegex.entrySet()) {
            String value = labels.get(e.getKey());
            if (value == null || !e.getValue().matcher(value).find()) {
                return false;
            }
        }
        return true;
    }
}
