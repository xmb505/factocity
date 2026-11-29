package io.factocity.sim

/**
 * UNIX 式单调计时（秒）。全厂唯一时钟：`simUnix = 0` ⇔ 纪元第 1 年 1 月 1 日 00:00:00。
 *
 * 历法只做展示，不做真实换算：第 N 天（dayIndex）→ `epochLabel 1年1月{N+1}日`。
 */
object Unix {
    const val DAY_SECONDS: Long = 86400L

    fun dayIndex(simUnix: Long): Long = Math.floorDiv(simUnix, DAY_SECONDS)

    fun timeOfDay(simUnix: Long): Int = Math.floorMod(simUnix, DAY_SECONDS).toInt()

    /** `幻想乡 1年1月1日 07:55:00` */
    fun dateStr(epochLabel: String, simUnix: Long): String =
        dateStr(epochLabel, dayIndex(simUnix), timeOfDay(simUnix))

    fun dateStr(epochLabel: String, dayIndex: Long, timeOfDay: Int): String =
        "$epochLabel 1年1月${dayIndex + 1}日 ${clockStr(timeOfDay)}"
}
