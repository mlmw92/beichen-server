package com.inspur.beichen.upgrade;

/** SemVer 校验与比较，语义与英招 Go 版 upgrade/version.go 一致。 */
final class UpgradeVersion {

    record SemanticVersion(int major, int minor, int patch, String pre) {
    }

    private UpgradeVersion() {
    }

    static SemanticVersion parseSemanticVersion(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.startsWith("v")) {
            v = v.substring(1);
        }
        if (v.isEmpty()) {
            throw new UpgradeException("版本号不能为空");
        }
        int plus = v.indexOf('+');
        if (plus >= 0) {
            v = v.substring(0, plus);
        }
        String corePart = v;
        String pre = "";
        int dash = v.indexOf('-');
        if (dash >= 0) {
            corePart = v.substring(0, dash);
            pre = v.substring(dash + 1);
        }
        String[] core = corePart.split("\\.", -1);
        if (core.length != 3) {
            throw new UpgradeException("版本号 \"" + raw + "\" 不是合法 SemVer");
        }
        int[] vals = new int[3];
        for (int i = 0; i < 3; i++) {
            try {
                vals[i] = Integer.parseInt(core[i]);
            } catch (NumberFormatException e) {
                throw new UpgradeException("版本号 \"" + raw + "\" 不是合法 SemVer");
            }
            if (vals[i] < 0) {
                throw new UpgradeException("版本号 \"" + raw + "\" 不是合法 SemVer");
            }
        }
        if (dash >= 0) {
            if (pre.isEmpty()) {
                throw new UpgradeException("版本号 \"" + raw + "\" 不是合法 SemVer");
            }
            for (String seg : pre.split("\\.", -1)) {
                if (seg.isEmpty()) {
                    throw new UpgradeException("版本号 \"" + raw + "\" 的预发布段含非法字符");
                }
                for (int i = 0; i < seg.length(); i++) {
                    char c = seg.charAt(i);
                    boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                            || (c >= 'A' && c <= 'Z') || c == '-';
                    if (!ok) {
                        throw new UpgradeException("版本号 \"" + raw + "\" 的预发布段含非法字符");
                    }
                }
            }
        }
        return new SemanticVersion(vals[0], vals[1], vals[2], pre);
    }

    static int compareSemanticVersion(SemanticVersion a, SemanticVersion b) {
        if (a.major != b.major) {
            return a.major < b.major ? -1 : 1;
        }
        if (a.minor != b.minor) {
            return a.minor < b.minor ? -1 : 1;
        }
        if (a.patch != b.patch) {
            return a.patch < b.patch ? -1 : 1;
        }
        if (a.pre.equals(b.pre)) {
            return 0;
        }
        if (a.pre.isEmpty()) {
            return 1;
        }
        if (b.pre.isEmpty()) {
            return -1;
        }
        return a.pre.compareTo(b.pre);
    }

    /** 校验普通升级目标版本与最低兼容版本；dev/空当前版本只校验目标格式。 */
    static void validateVersionForUpload(String current, String target, String previousMin) {
        SemanticVersion t = parseSemanticVersion(target);
        if (current == null || current.isEmpty() || "dev".equals(current)) {
            return;
        }
        SemanticVersion cur;
        try {
            cur = parseSemanticVersion(current);
        } catch (UpgradeException e) {
            throw new UpgradeException("当前版本无效: " + e.getMessage());
        }
        if (previousMin != null && !previousMin.isEmpty()) {
            SemanticVersion min;
            try {
                min = parseSemanticVersion(previousMin);
            } catch (UpgradeException e) {
                throw new UpgradeException("最低兼容版本无效: " + e.getMessage());
            }
            if (compareSemanticVersion(cur, min) < 0) {
                throw new UpgradeException("当前版本 " + current + " 低于升级包要求的最低版本 " + previousMin);
            }
        }
        if (compareSemanticVersion(t, cur) <= 0) {
            throw new UpgradeException("目标版本 " + target + " 必须高于当前版本 " + current
                    + "；降级请使用回退功能");
        }
    }
}
