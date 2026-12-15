package com.inspur.beichen.lang;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** 校验用户输入的正则：拒绝 RE2 不支持的回溯/反向引用语法。 */
public final class RegexValidator {

    /** RE2 不支持的前瞻/后顾/原子组等语法片段。 */
    private static final String[] UNSUPPORTED = {"(?=", "(?!", "(?<=", "(?<!", "(?>", "\\1", "\\2", "\\3"};
    /** 反向引用（\1-\9）检测。 */
    private static final java.util.regex.Pattern BACKREF =
            java.util.regex.Pattern.compile("\\\\[1-9]");

    /** 工具类，禁止实例化。 */
    private RegexValidator() {
    }

    /**
     * 校验并编译正则：拒绝空串、超长、RE2 不支持的语法及反向引用，非法时抛出 IllegalArgumentException。
     */
    public static Pattern compile(String regex, int maxLen) {
        if (regex == null || regex.isEmpty()) {
            throw new IllegalArgumentException("正则不能为空");
        }
        if (regex.length() > maxLen) {
            throw new IllegalArgumentException("正则过长（上限 " + maxLen + " 字符）");
        }
        for (String bad : UNSUPPORTED) {
            if (regex.contains(bad)) {
                throw new IllegalArgumentException("正则包含 RE2 不支持的语法: " + bad);
            }
        }
        if (BACKREF.matcher(regex).find()) {
            throw new IllegalArgumentException("正则包含 RE2 不支持的反向引用");
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("正则非法：" + e.getDescription());
        }
    }
}
