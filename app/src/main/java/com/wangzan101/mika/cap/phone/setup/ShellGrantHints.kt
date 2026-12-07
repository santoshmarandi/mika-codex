package com.wangzan101.mika.cap.phone.setup

import android.os.Build
import androidx.annotation.StringRes
import com.wangzan101.mika.R
import java.util.Locale

/**
 * 经调试连接授权限、改系统设置失败时附的一句「去哪里改」。不少系统在「开发者选项」里另有一个安全开关,
 * 关着(或开着)时 shell 身份授不了权限、写不了设置,或者重启后把授过的权限收回。
 * 按厂商、品牌(Build.MANUFACTURER / Build.BRAND)查下面这张表,认得的点名那个开关;认不出的给通用提示。
 * 续加品牌:往 [table] 里加一行,文案加到各语言的 strings_recovery.xml。
 */
object ShellGrantHints {
    private data class Entry(val names: Set<String>, @StringRes val hint: Int)

    private val table = listOf(
        // ColorOS / OxygenOS / realme UI:开发者选项里的「禁止权限监控」
        Entry(setOf("oppo", "oneplus", "realme"), R.string.rec_hint_oplus),
        // MIUI / HyperOS:开发者选项里的「USB 调试(安全设置)」
        Entry(setOf("xiaomi", "redmi", "poco"), R.string.rec_hint_xiaomi),
    )

    @StringRes
    fun hintFor(manufacturer: String? = Build.MANUFACTURER, brand: String? = Build.BRAND): Int {
        val names = listOfNotNull(manufacturer, brand).map { it.trim().lowercase(Locale.ROOT) }
        return table.firstOrNull { e -> names.any { it in e.names } }?.hint ?: R.string.rec_hint_generic
    }
}
