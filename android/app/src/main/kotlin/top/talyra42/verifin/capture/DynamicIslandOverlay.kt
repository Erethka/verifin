package top.talyra42.verifin.capture

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

data class IslandConfirmation(
    val bill: ParsedPaymentBill,
    val type: String,
    val categoryId: String,
    val categoryName: String,
    val accountId: String,
    val accountName: String,
)

/**
 * 顶部灵动岛风格悬浮确认胶囊。
 *
 * 硬交互契约：
 * - 只有用户主动点击「✓ 确认」/「✓ 确认记账」才会触发 [onConfirm]；
 * - 点击「✕」、向上滑动、或倒计时超时都会调用 [onDismiss]，绝不静默写账。
 */
object DynamicIslandOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeRoot: View? = null
    private var activeWindowManager: WindowManager? = null
    private var autoDismissTask: Runnable? = null

    fun canDrawOverlays(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun show(
        context: Context,
        bill: ParsedPaymentBill,
        durationSec: Int,
        onConfirm: (IslandConfirmation) -> Unit,
        onEdit: (IslandConfirmation) -> Unit,
        onDismiss: (reason: String) -> Unit,
    ): Boolean {
        val app = context.applicationContext
        if (!canDrawOverlays(app)) {
            return false
        }
        mainHandler.post {
            showOnMain(app, bill, durationSec, onConfirm, onEdit, onDismiss)
        }
        return true
    }

    fun dismissCurrent() {
        mainHandler.post {
            removeViewImmediate()
        }
    }

    private fun showOnMain(
        context: Context,
        bill: ParsedPaymentBill,
        durationSec: Int,
        onConfirm: (IslandConfirmation) -> Unit,
        onEdit: (IslandConfirmation) -> Unit,
        onDismiss: (reason: String) -> Unit,
    ) {
        removeViewImmediate()

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        var currentType = bill.type
        var selectedCategory = CapturePrefs.suggestCategory(context, currentType, bill.merchant)
        val allAccounts = CapturePrefs.readAccounts(context)
        var selectedAccount = CapturePrefs.suggestAccount(context, bill.payChannel, bill.sourceApp)
        var expanded = false
        var finalized = false

        fun buildConfirmation() = IslandConfirmation(
            bill = bill,
            type = currentType,
            categoryId = selectedCategory.id,
            categoryName = selectedCategory.name,
            accountId = selectedAccount?.id ?: "",
            accountName = selectedAccount?.name ?: bill.payChannel,
        )

        fun dp(value: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()

        fun roundedBg(color: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color)
                cornerRadius = dp(radiusDp).toFloat()
                if (strokeDp > 0) {
                    setStroke(dp(strokeDp), strokeColor)
                }
            }
        }

        // 外层容器用于承接进出场动画与左右留白。
        val outer = FrameLayout(context).apply {
            setPadding(dp(12), dp(2), dp(12), dp(8))
            clipChildren = false
            clipToPadding = false
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                color = Color.parseColor("#F214171F"),
                radiusDp = 28,
                strokeColor = Color.parseColor("#2BFFFFFF"),
                strokeDp = 1,
            )
            elevation = dp(14).toFloat()
            setPadding(dp(14), dp(10), dp(10), dp(10))
        }

        val maxCardWidth = (context.resources.displayMetrics.widthPixels - dp(24))
            .coerceAtMost(dp(396))
        outer.addView(
            card,
            FrameLayout.LayoutParams(maxCardWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL),
        )

        // 紧凑行：渠道圆点 + (商户 / 分类·账户) + 金额 + ✓ + ✕
        val compactRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        card.addView(
            compactRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val sourceColor = if (bill.sourceApp == PaymentBillParser.SOURCE_WECHAT) {
            Color.parseColor("#07C160")
        } else {
            Color.parseColor("#1677FF")
        }

        val badgeDot = TextView(context).apply {
            text = if (bill.sourceApp == PaymentBillParser.SOURCE_WECHAT) "微" else "支"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(sourceColor, 14)
        }
        compactRow.addView(badgeDot, LinearLayout.LayoutParams(dp(26), dp(26)))

        val infoColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        compactRow.addView(
            infoColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        val merchantView = TextView(context).apply {
            text = bill.merchant
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitleView = TextView(context).apply {
            setTextColor(Color.parseColor("#A8B3C5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoColumn.addView(merchantView)
        infoColumn.addView(subtitleView)

        val amountView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), 0, dp(8), 0)
        }
        compactRow.addView(amountView)

        val confirmPill = TextView(context).apply {
            text = "✓ 确认"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBg(Color.parseColor("#22A96B"), 18)
        }
        compactRow.addView(confirmPill)

        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#B0B8C5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#24FFFFFF"), 15)
        }
        compactRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(6) },
        )

        // 展开区（点击信息区展开：收支切换 + 常用分类 + 扣款账户 + 详情编辑）
        val expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(2))
        }
        card.addView(
            expandedPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#1FFFFFFF"))
        }
        expandedPanel.addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(6))
        }
        expandedPanel.addView(modeRow)

        val expenseTab = TextView(context)
        val incomeTab = TextView(context)
        val editFullBtn = TextView(context).apply {
            text = "详情编辑 ↗"
            setTextColor(Color.parseColor("#7FB0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(4), dp(4))
        }

        modeRow.addView(expenseTab)
        modeRow.addView(incomeTab, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        modeRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        modeRow.addView(editFullBtn)

        val catLabel = TextView(context).apply {
            text = "分类"
            setTextColor(Color.parseColor("#8D98AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(2), 0, dp(4))
        }
        expandedPanel.addView(catLabel)

        val catRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val catScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(catRow)
        }
        expandedPanel.addView(catScroll)

        val accLabel = TextView(context).apply {
            text = "账户"
            setTextColor(Color.parseColor("#8D98AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(8), 0, dp(4))
        }
        val accRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val accScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(accRow)
        }
        if (allAccounts.isNotEmpty()) {
            expandedPanel.addView(accLabel)
            expandedPanel.addView(accScroll)
        }

        fun styleChip(tv: TextView, label: String, selected: Boolean) {
            tv.text = label
            tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#C7D0DF"))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.setPadding(dp(11), dp(5), dp(11), dp(5))
            tv.background = roundedBg(
                color = if (selected) Color.parseColor("#346EDB") else Color.parseColor("#1FFFFFFF"),
                radiusDp = 14,
            )
        }

        fun scheduleAutoDismiss(seconds: Int) {
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                if (!finalized) {
                    finalized = true
                    animateOutAndRemove { onDismiss("timeout") }
                }
            }
            autoDismissTask = task
            mainHandler.postDelayed(task, seconds * 1000L)
        }

        fun refreshHeaderTexts() {
            val accName = selectedAccount?.name ?: bill.payChannel
            val hint = if (expanded) "收起" else "展开改分类"
            subtitleView.text = "${selectedCategory.name} · $accName · $hint"
            amountView.text = PaymentBillParser.formatSignedAmount(currentType, bill.amountCents)
            amountView.setTextColor(
                if (currentType == "income") Color.parseColor("#47D18C") else Color.WHITE,
            )
            styleChip(expenseTab, "支出", currentType == "expense")
            styleChip(incomeTab, "收入", currentType == "income")
        }

        fun rebuildCategoryChips() {
            catRow.removeAllViews()
            val categories = CapturePrefs.readCategories(context, currentType).take(12)
            if (categories.none { it.id == selectedCategory.id } && categories.isNotEmpty()) {
                selectedCategory = categories.first()
            }
            categories.forEachIndexed { idx, item ->
                val chip = TextView(context)
                styleChip(chip, item.name, item.id == selectedCategory.id)
                chip.setOnClickListener {
                    selectedCategory = item
                    rebuildCategoryChips()
                    refreshHeaderTexts()
                    scheduleAutoDismiss(durationSec + 10)
                }
                catRow.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (idx > 0) marginStart = dp(6) },
                )
            }
        }

        fun rebuildAccountChips() {
            accRow.removeAllViews()
            allAccounts.take(10).forEachIndexed { idx, item ->
                val chip = TextView(context)
                styleChip(chip, item.name, item.id == selectedAccount?.id)
                chip.setOnClickListener {
                    selectedAccount = item
                    rebuildAccountChips()
                    refreshHeaderTexts()
                    scheduleAutoDismiss(durationSec + 10)
                }
                accRow.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (idx > 0) marginStart = dp(6) },
                )
            }
        }

        expenseTab.setOnClickListener {
            if (currentType != "expense") {
                currentType = "expense"
                selectedCategory = CapturePrefs.suggestCategory(context, currentType, bill.merchant)
                rebuildCategoryChips()
                refreshHeaderTexts()
                scheduleAutoDismiss(durationSec + 10)
            }
        }
        incomeTab.setOnClickListener {
            if (currentType != "income") {
                currentType = "income"
                selectedCategory = CapturePrefs.suggestCategory(context, currentType, bill.merchant)
                rebuildCategoryChips()
                refreshHeaderTexts()
                scheduleAutoDismiss(durationSec + 10)
            }
        }

        rebuildCategoryChips()
        rebuildAccountChips()
        refreshHeaderTexts()

        // 点击主体区域展开/收起
        val toggleExpand = View.OnClickListener {
            if (finalized) return@OnClickListener
            expanded = !expanded
            expandedPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            card.background = roundedBg(
                color = Color.parseColor("#F514171F"),
                radiusDp = if (expanded) 22 else 28,
                strokeColor = Color.parseColor("#33FFFFFF"),
                strokeDp = 1,
            )
            refreshHeaderTexts()
            scheduleAutoDismiss(if (expanded) durationSec + 15 else durationSec)
        }
        badgeDot.setOnClickListener(toggleExpand)
        infoColumn.setOnClickListener(toggleExpand)
        amountView.setOnClickListener(toggleExpand)

        // 点击「✓ 确认」：严格手动确认唯一写入入口
        confirmPill.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            val result = buildConfirmation()
            onConfirm(result)

            // 展示简短“已记账”正向反馈后收起。
            expandedPanel.visibility = View.GONE
            closeBtn.visibility = View.GONE
            confirmPill.text = "✓ 已记账"
            confirmPill.background = roundedBg(Color.parseColor("#1D8E5A"), 18)
            subtitleView.text = "已写入账本 · ${result.categoryName}"
            mainHandler.postDelayed({ animateOutAndRemove {} }, 750L)
        }

        // 点击「✕」直接忽略
        closeBtn.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            animateOutAndRemove { onDismiss("user_close") }
        }

        // 点击「详情编辑」跳 VeriFin 完整记账页
        editFullBtn.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            val result = buildConfirmation()
            animateOutAndRemove { onEdit(result) }
        }

        // 支持向上滑手势快速忽略
        var downY = 0f
        var dragging = false
        card.setOnTouchListener { _, event ->
            if (finalized) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    if (dy < -dp(12)) {
                        dragging = true
                        card.translationY = dy.coerceAtLeast(-dp(90).toFloat())
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val dy = event.rawY - downY
                        if (dy < -dp(36) && abs(dy) > dp(36)) {
                            finalized = true
                            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
                            animateOutAndRemove { onDismiss("swipe_up") }
                        } else {
                            card.animate().translationY(0f).setDuration(160).start()
                        }
                        dragging = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val statusBarHeight = statusBarHeightPx(context)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeight + dp(8)
        }

        try {
            wm.addView(outer, params)
            activeRoot = outer
            activeWindowManager = wm

            // 灵动岛弹性入场动画
            card.translationY = -dp(64).toFloat()
            card.scaleX = 0.86f
            card.scaleY = 0.86f
            card.alpha = 0f
            card.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(300L)
                .setInterpolator(OvershootInterpolator(0.9f))
                .start()

            scheduleAutoDismiss(durationSec)
        } catch (_: Exception) {
            activeRoot = null
            activeWindowManager = null
            onDismiss("window_add_failed")
        }
    }

    private fun animateOutAndRemove(after: () -> Unit) {
        val root = activeRoot
        if (root == null) {
            after()
            return
        }
        root.animate()
            .translationY(-96f)
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeViewImmediate()
                    after()
                }
            })
            .start()
    }

    private fun removeViewImmediate() {
        autoDismissTask?.let { mainHandler.removeCallbacks(it) }
        autoDismissTask = null
        val root = activeRoot
        val wm = activeWindowManager
        activeRoot = null
        activeWindowManager = null
        if (root != null && wm != null) {
            try {
                wm.removeViewImmediate(root)
            } catch (_: Exception) {
                // View 可能已被系统分离，忽略即可。
            }
        }
    }

    private fun statusBarHeightPx(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 84
    }
}
