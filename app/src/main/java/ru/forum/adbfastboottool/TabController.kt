package ru.forum.adbfastboottool

import android.app.Activity
import android.content.res.ColorStateList
import android.view.View
import android.view.animation.AnimationUtils
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

/**
 * Управление переключением вкладок/страниц главного экрана.
 *
 * Вынесено из MainActivity (декомпозиция God-object): это чистая UI-логика,
 * не зависящая от состояния USB/прошивки — только показ/скрытие страниц
 * и подсветка кнопок-табов.
 *
 * Состояние:
 *  - [selectedWindow] — текущая видимая страница (home/fastboot/adb/unlock/settings);
 *  - [commandContext] — контекст для ручного ввода команд (adb/fastboot).
 *    Меняется только при входе в ADB/Fastboot-воркфлоу, не сбрасывается
 *    сервисным экраном settings. Console является persistent Bottom Sheet
 *    и не участвует в маршрутизации страниц.
 */
class TabController(private val activity: Activity) {

    var selectedWindow: String = "home"
        private set

    var commandContext: String = "fastboot"
        private set

    private val pageOrder = listOf("home", "fastboot", "adb", "unlock", "settings")

    /** Страница (контент) для каждого таба. */
    private val pages = mapOf(
        "home" to R.id.pageHome,
        "fastboot" to R.id.containerFastboot,
        "adb" to R.id.containerAdb,
        "unlock" to R.id.pageUnlock,
        "settings" to R.id.pageSettings
    )

    /** Кнопки нижней навигации (5 табов с иконками). */
    private val tabButtons = mapOf(
        "home" to R.id.tabHome,
        "fastboot" to R.id.tabFastboot,
        "adb" to R.id.tabAdb,
        "unlock" to R.id.tabUnlock,
        "settings" to R.id.tabSettings
    )

    /** Переключение на одну из полноразмерных страниц [tab]. */
    fun switchTab(tab: String) {
        require(tab in pages) { "Unknown page: $tab" }
        val targetTab = tab
        val previousIndex = pageOrder.indexOf(selectedWindow)
        val targetIndex = pageOrder.indexOf(targetTab)
        val enterAnimation = if (targetIndex >= previousIndex) {
            R.anim.page_enter_forward
        } else {
            R.anim.page_enter_backward
        }
        selectedWindow = targetTab

        // Контекст команды меняется только при входе в ADB/Fastboot-воркфлоу.
        if (targetTab == "adb" || targetTab == "fastboot") {
            commandContext = targetTab
        }

        pages.forEach { (key, viewId) ->
            val page = activity.findViewById<View>(viewId)
            if (key == targetTab) {
                if (page.visibility != View.VISIBLE) {
                    page.animate().cancel()
                    page.clearAnimation()
                    page.alpha = 1f
                    page.translationX = 0f
                    page.translationY = 0f
                    page.visibility = View.VISIBLE
                    page.startAnimation(AnimationUtils.loadAnimation(activity, enterAnimation))
                }
            } else {
                page.animate().cancel()
                page.clearAnimation()
                page.visibility = View.GONE
                page.alpha = 1f
                page.translationX = 0f
                page.translationY = 0f
            }
        }

        tabButtons.forEach { (key, buttonId) ->
            val button = activity.findViewById<MaterialButton>(buttonId)
            val selected = key == targetTab
            button.isSelected = selected
            button.alpha = 1.0f
            button.setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (selected) R.color.accent else R.color.text_secondary
                )
            )
            button.iconTint = ColorStateList.valueOf(
                ContextCompat.getColor(activity, if (selected) R.color.accent else R.color.text_secondary)
            )
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    activity,
                    if (selected) R.color.bg_elevated else R.color.bg_header
                )
            )
        }
    }

}
