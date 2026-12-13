package com.inspur.beichen.alert;

import java.util.List;

/**
 * 周期静默时段：每周指定星期几的本地时间区间内跳过该规则的评估触发。
 *
 * @param days  生效星期，空表示每天；0=周日, 1=周一, ..., 6=周六
 * @param start 开始时间 "HH:MM"
 * @param end   结束时间 "HH:MM"
 */
public record QuietPeriod(List<Integer> days, String start, String end) {
}
