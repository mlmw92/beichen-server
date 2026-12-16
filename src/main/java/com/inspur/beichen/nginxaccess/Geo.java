package com.inspur.beichen.nginxaccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * IP 归属地查询器：把 ip2region v4 的原始分段串解析为国家/省份/城市，
 * 国家名规范为中文（世界地图 GeoJSON 名称）、省份去行政后缀（中国地图 GeoJSON 名称）。
 * 底层共享 {@link GeoDb}，覆盖文件替换后所有查询立即使用新库。
 */
public class Geo {

    /** 国家英文名到中文名的映射（对齐世界地图 GeoJSON 的 name 字段）。 */
    private static final Map<String, String> COUNTRY_MAP = Map.ofEntries(
            Map.entry("China", "中国"), Map.entry("United States", "美国"),
            Map.entry("Japan", "日本"), Map.entry("Korea", "韩国"), Map.entry("South Korea", "韩国"),
            Map.entry("North Korea", "朝鲜"), Map.entry("Germany", "德国"), Map.entry("France", "法国"),
            Map.entry("United Kingdom", "英国"), Map.entry("Canada", "加拿大"),
            Map.entry("Australia", "澳大利亚"), Map.entry("India", "印度"), Map.entry("Russia", "俄罗斯"),
            Map.entry("Brazil", "巴西"), Map.entry("Singapore", "新加坡"), Map.entry("Malaysia", "马来西亚"),
            Map.entry("Thailand", "泰国"), Map.entry("Vietnam", "越南"), Map.entry("Indonesia", "印度尼西亚"),
            Map.entry("Philippines", "菲律宾"), Map.entry("Italy", "意大利"), Map.entry("Spain", "西班牙"),
            Map.entry("Netherlands", "荷兰"), Map.entry("Poland", "波兰"), Map.entry("Sweden", "瑞典"),
            Map.entry("Norway", "挪威"), Map.entry("Finland", "芬兰"), Map.entry("Denmark", "丹麦"),
            Map.entry("Switzerland", "瑞士"), Map.entry("Austria", "奥地利"), Map.entry("Belgium", "比利时"),
            Map.entry("Portugal", "葡萄牙"), Map.entry("Turkey", "土耳其"), Map.entry("Egypt", "埃及"),
            Map.entry("South Africa", "南非"), Map.entry("Nigeria", "尼日利亚"), Map.entry("Kenya", "肯尼亚"),
            Map.entry("Saudi Arabia", "沙特阿拉伯"), Map.entry("United Arab Emirates", "阿联酋"),
            Map.entry("Israel", "以色列"), Map.entry("Iran", "伊朗"), Map.entry("Iraq", "伊拉克"),
            Map.entry("Pakistan", "巴基斯坦"), Map.entry("Bangladesh", "孟加拉国"),
            Map.entry("Sri Lanka", "斯里兰卡"), Map.entry("Nepal", "尼泊尔"), Map.entry("Afghanistan", "阿富汗"),
            Map.entry("Kazakhstan", "哈萨克斯坦"), Map.entry("Ukraine", "乌克兰"),
            Map.entry("Belarus", "白俄罗斯"), Map.entry("Romania", "罗马尼亚"),
            Map.entry("Czech Republic", "捷克"), Map.entry("Greece", "希腊"), Map.entry("Ireland", "爱尔兰"),
            Map.entry("New Zealand", "新西兰"), Map.entry("Argentina", "阿根廷"), Map.entry("Chile", "智利"),
            Map.entry("Colombia", "哥伦比亚"), Map.entry("Mexico", "墨西哥"), Map.entry("Venezuela", "委内瑞拉"),
            Map.entry("Peru", "秘鲁"), Map.entry("Mongolia", "蒙古"), Map.entry("Luxembourg", "卢森堡"),
            Map.entry("Qatar", "卡塔尔"), Map.entry("Kuwait", "科威特"), Map.entry("Oman", "阿曼"),
            Map.entry("Bahrain", "巴林"), Map.entry("Jordan", "约旦"), Map.entry("Lebanon", "黎巴嫩"),
            Map.entry("Myanmar", "缅甸"), Map.entry("Cambodia", "柬埔寨"), Map.entry("Laos", "老挝"),
            Map.entry("Bhutan", "不丹"), Map.entry("Maldives", "马尔代夫"), Map.entry("Taiwan", "中国台湾"),
            Map.entry("Hong Kong", "中国香港"), Map.entry("Macau", "中国澳门"),
            Map.entry("Hungary", "匈牙利"), Map.entry("Bulgaria", "保加利亚"),
            Map.entry("Serbia", "塞尔维亚"), Map.entry("Croatia", "克罗地亚"),
            Map.entry("Slovenia", "斯洛文尼亚"), Map.entry("Slovakia", "斯洛伐克"),
            Map.entry("Lithuania", "立陶宛"), Map.entry("Latvia", "拉脱维亚"),
            Map.entry("Estonia", "爱沙尼亚"), Map.entry("Georgia", "格鲁吉亚"),
            Map.entry("Armenia", "亚美尼亚"), Map.entry("Azerbaijan", "阿塞拜疆"),
            Map.entry("Uzbekistan", "乌兹别克斯坦"), Map.entry("Turkmenistan", "土库曼斯坦"),
            Map.entry("Kyrgyzstan", "吉尔吉斯斯坦"), Map.entry("Tajikistan", "塔吉克斯坦"),
            Map.entry("Ethiopia", "埃塞俄比亚"), Map.entry("Tanzania", "坦桑尼亚"),
            Map.entry("Uganda", "乌干达"), Map.entry("Ghana", "加纳"), Map.entry("Morocco", "摩洛哥"),
            Map.entry("Algeria", "阿尔及利亚"), Map.entry("Tunisia", "突尼斯"),
            Map.entry("Libya", "利比亚"), Map.entry("Sudan", "苏丹"), Map.entry("Yemen", "也门"),
            Map.entry("Syria", "叙利亚"), Map.entry("Panama", "巴拿马"), Map.entry("Cuba", "古巴"),
            Map.entry("Ecuador", "厄瓜多尔"), Map.entry("Bolivia", "玻利维亚"),
            Map.entry("Paraguay", "巴拉圭"), Map.entry("Uruguay", "乌拉圭"),
            Map.entry("Costa Rica", "哥斯达黎加"), Map.entry("Guatemala", "危地马拉"),
            Map.entry("Honduras", "洪都拉斯"), Map.entry("El Salvador", "萨尔瓦多"),
            Map.entry("Nicaragua", "尼加拉瓜"), Map.entry("Dominican Republic", "多米尼加"),
            Map.entry("Jamaica", "牙买加"), Map.entry("Iceland", "冰岛"), Map.entry("Malta", "马耳他"),
            Map.entry("Cyprus", "塞浦路斯"), Map.entry("Brunei", "文莱"), Map.entry("Fiji", "斐济"),
            Map.entry("Papua New Guinea", "巴布亚新几内亚"), Map.entry("Mauritius", "毛里求斯"),
            Map.entry("Zimbabwe", "津巴布韦"), Map.entry("Zambia", "赞比亚"),
            Map.entry("Mozambique", "莫桑比克"), Map.entry("Angola", "安哥拉"),
            Map.entry("Cameroon", "喀麦隆"), Map.entry("Senegal", "塞内加尔"),
            Map.entry("Madagascar", "马达加斯加"), Map.entry("Somalia", "索马里"),
            Map.entry("New Caledonia", "新喀里多尼亚"), Map.entry("Puerto Rico", "波多黎各"),
            Map.entry("Greenland", "格陵兰"), Map.entry("Antarctica", "南极洲"),
            Map.entry("Gambia", "冈比亚"), Map.entry("Botswana", "博茨瓦纳"),
            Map.entry("Namibia", "纳米比亚"), Map.entry("Rwanda", "卢旺达"),
            Map.entry("Malawi", "马拉维"), Map.entry("Moldova", "摩尔多瓦"),
            Map.entry("Albania", "阿尔巴尼亚"),
            Map.entry("Bosnia and Herzegovina", "波斯尼亚和黑塞哥维那"),
            Map.entry("North Macedonia", "北马其顿"), Map.entry("Montenegro", "黑山"),
            Map.entry("Seychelles", "塞舌尔"), Map.entry("Fiji Islands", "斐济"),
            Map.entry("Togo", "多哥"), Map.entry("Benin", "贝宁"), Map.entry("Mali", "马里"),
            Map.entry("Niger", "尼日尔"), Map.entry("Burkina Faso", "布基纳法索"),
            Map.entry("Chad", "乍得"), Map.entry("Cote d'Ivoire", "科特迪瓦"),
            Map.entry("Guinea", "几内亚"), Map.entry("Liberia", "利比里亚"),
            Map.entry("Sierra Leone", "塞拉利昂"), Map.entry("Mauritania", "毛里塔尼亚"),
            Map.entry("Gabon", "加蓬"), Map.entry("Congo", "刚果（布）"),
            Map.entry("DR Congo", "刚果（金）"), Map.entry("South Sudan", "南苏丹"),
            Map.entry("Eritrea", "厄立特里亚"), Map.entry("Djibouti", "吉布提"),
            Map.entry("Comoros", "科摩罗"), Map.entry("Swaziland", "斯威士兰"),
            Map.entry("Lesotho", "莱索托"), Map.entry("Timor-Leste", "东帝汶"),
            Map.entry("Palestine", "巴勒斯坦"), Map.entry("Vanuatu", "瓦努阿图"),
            Map.entry("Samoa", "萨摩亚"), Map.entry("Tonga", "汤加"),
            Map.entry("Solomon Islands", "所罗门群岛"), Map.entry("Falkland Islands", "福克兰群岛"),
            Map.entry("Saint Helena", "圣赫勒拿"), Map.entry("French Polynesia", "法属波利尼西亚"),
            Map.entry("American Samoa", "美属萨摩亚"));

    /** 省份/直辖市/自治区行政后缀（长后缀在前，避免先截断短后缀）。 */
    private static final List<String> PROVINCE_SUFFIXES = List.of(
            "壮族自治区", "维吾尔自治区", "回族自治区", "特别行政区", "自治区", "省", "市");

    /** 底层地理库。 */
    private final GeoDb db;

    /** 使用指定地理库创建查询器。 */
    public Geo(GeoDb db) {
        this.db = db;
    }

    /** 归属地解析结果；无法识别或保留地址时各字段为空串。 */
    public record Location(String country, String countryEn, String province, String city) {
        /** 空归属地。 */
        public static final Location EMPTY = new Location("", "", "", "");
    }

    /**
     * 查询 IP 归属地；查询失败、库未加载或保留地址返回空字段。
     */
    public Location search(String ip) {
        if (db == null || ip == null || ip.isBlank()) {
            return Location.EMPTY;
        }
        String region;
        try {
            region = db.searchRaw(ip);
        } catch (Exception e) {
            return Location.EMPTY;
        }
        return parseRegion(region);
    }

    /**
     * 把 ip2region v4 原始分段串（国家|省份|城市|ISP|国家代码）解析为展示字段。
     * 国家字段为中文时补充英文名 China 便于世界地图匹配。
     */
    public static Location parseRegion(String region) {
        if (region == null || region.isEmpty()) {
            return Location.EMPTY;
        }
        String[] parts = region.split("\\|", -1);
        String country = "";
        String countryEn = "";
        if (parts.length >= 1) {
            country = countryCN(parts[0]);
            if ("中国".equals(parts[0])) {
                countryEn = "China";
            } else if (!country.isEmpty()) {
                countryEn = parts[0] == null ? "" : parts[0].trim();
            }
        }
        String province = "";
        if (parts.length >= 2) {
            province = normProvince(parts[1]);
        }
        // 保留/内网段（如 127.0.0.1 → Reserved|Reserved|Reserved|0|0）视为无效归属地
        if (country.isEmpty() && province.isEmpty()) {
            return Location.EMPTY;
        }
        String city = "";
        if (parts.length >= 3 && parts[2] != null) {
            String rawCity = parts[2].trim();
            if (!rawCity.isEmpty() && !"0".equals(rawCity) && !"Reserved".equalsIgnoreCase(rawCity)) {
                city = rawCity.endsWith("市") && rawCity.length() > 1
                        ? rawCity.substring(0, rawCity.length() - 1) : rawCity;
            }
        }
        return new Location(country, countryEn, province, city);
    }

    /**
     * 返回「国家 省份 城市」的紧凑展示串；省份与国家重复、城市与省份重复时去重，
     * 查询失败或内网/保留地址返回空串。
     */
    public String compactLocation(String ip) {
        Location loc = search(ip);
        List<String> parts = new ArrayList<>();
        if (!loc.country().isEmpty()) {
            parts.add(loc.country());
        }
        if (!loc.province().isEmpty() && !loc.province().equals(loc.country())) {
            parts.add(loc.province());
        }
        if (!loc.city().isEmpty() && !loc.city().equals(loc.province())) {
            parts.add(loc.city());
        }
        return String.join(" ", parts);
    }

    /** 将国家名规范为中文；保留/内网段返回空串。 */
    static String countryCN(String name) {
        String s = name == null ? "" : name.trim();
        if (s.isEmpty() || "0".equals(s) || "Reserved".equalsIgnoreCase(s)) {
            return "";
        }
        String cn = COUNTRY_MAP.get(s);
        return cn == null ? s : cn;
    }

    /** 将省份规范为中文简称（去行政后缀）；保留/内网段返回空串。 */
    static String normProvince(String value) {
        String s = value == null ? "" : value.trim();
        if (s.isEmpty() || "0".equals(s) || "Reserved".equalsIgnoreCase(s)) {
            return "";
        }
        for (String suffix : PROVINCE_SUFFIXES) {
            if (s.endsWith(suffix)) {
                return s.substring(0, s.length() - suffix.length());
            }
        }
        return s;
    }
}
