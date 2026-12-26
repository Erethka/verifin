package top.talyra42.verifin.capture

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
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
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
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
 * 顶部灵动岛风格悬浮确认胶囊（带破壳弹性入场、几何变形展开、底部柔光倒计时条、回缩挖孔退场动效）。
 *
 * 硬交互契约：
 * - 只有用户主动点击「✓ 确认」才会触发 [onConfirm]；
 * - 点击「✕」、向上滑动、或倒计时超时都会调用 [onDismiss]，绝不静默写账。
 */
object DynamicIslandOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeRoot: View? = null
    private var activeCard: View? = null
    private var activeWindowManager: WindowManager? = null
    private var autoDismissTask: Runnable? = null
    private var countdownAnimator: ObjectAnimator? = null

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

        fun dpF(value: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        )

        fun roundedBg(
            color: Int,
            radiusDp: Float,
            strokeColor: Int = Color.TRANSPARENT,
            strokeDp: Int = 0,
        ): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color)
                cornerRadius = dpF(radiusDp)
                if (strokeDp > 0) {
                    setStroke(dp(strokeDp), strokeColor)
                }
            }
        }

        fun pulseTap(view: View) {
            view.animate().cancel()
            view.scaleX = 0.92f
            view.scaleY = 0.92f
            view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(OvershootInterpolator(1.4f))
                .start()
        }

        val sourceColor = if (bill.sourceApp == PaymentBillParser.SOURCE_WECHAT) {
            Color.parseColor("#07C160")
        } else {
            Color.parseColor("#1677FF")
        }

        // 外层容器用于承接阴影与弹性动画，不裁切子视图。
        val outer = FrameLayout(context).apply {
            setPadding(dp(12), dp(2), dp(12), dp(12))
            clipChildren = false
            clipToPadding = false
        }

        val cardBg = roundedBg(
            color = Color.parseColor("#F512151C"),
            radiusDp = 28f,
            strokeColor = Color.parseColor("#33FFFFFF"),
            strokeDp = 1,
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dpF(16f)
            setPadding(dp(14), dp(10), dp(10), dp(7))
            clipChildren = true
            clipToPadding = false
        }

        val maxCardWidth = (context.resources.displayMetrics.widthPixels - dp(24))
            .coerceAtMost(dp(396))
        outer.addView(
            card,
            FrameLayout.LayoutParams(
                maxCardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )

        // 紧凑行：渠道圆点 + (商户 / 分类·账户) + 金额 + ✓ + ✕
        val compactRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0f
        }
        card.addView(
            compactRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val badgeDot = TextView(context).apply {
            text = if (bill.sourceApp == PaymentBillParser.SOURCE_WECHAT) "微" else "支"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(sourceColor, 14f)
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
            background = roundedBg(Color.parseColor("#22A96B"), 18f)
        }
        compactRow.addView(confirmPill)

        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#B0B8C5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#24FFFFFF"), 15f)
        }
        compactRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(6) },
        )

        // 展开区（点击信息区平滑几何形变展开）
        val expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(4))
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
        expandedPanel.addView(
            divider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)),
        )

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
        modeRow.addView(
            incomeTab,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) },
        )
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

        // 底部柔光倒计时能量细条（居中向内收缩，提示剩余确认时间）
        val progressTrack = FrameLayout(context).apply {
            setPadding(dp(24), dp(6), dp(28), 0)
        }
        val progressBar = View(context).apply {
            background = roundedBg(
                color = if (bill.sourceApp == PaymentBillParser.SOURCE_WECHAT) {
                    Color.parseColor("#6607C160")
                } else {
                    Color.parseColor("#661677FF")
                },
                radiusDp = 2f,
            )
        }
        progressTrack.addView(
            progressBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(2),
                Gravity.CENTER_HORIZONTAL,
            ),
        )
        card.addView(
            progressTrack,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        fun animateCornerRadius(fromDp: Float, toDp: Float) {
            ValueAnimator.ofFloat(dpF(fromDp), dpF(toDp)).apply {
                duration = 240L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                addUpdateListener { anim ->
                    cardBg.cornerRadius = anim.animatedValue as Float
                }
                start()
            }
        }

        fun styleChip(tv: TextView, label: String, selected: Boolean) {
            tv.text = label
            tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#C7D0DF"))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.setPadding(dp(11), dp(5), dp(11), dp(5))
            tv.background = roundedBg(
                color = if (selected) Color.parseColor("#346EDB") else Color.parseColor("#1FFFFFFF"),
                radiusDp = 14f,
            )
        }

        fun scheduleAutoDismiss(seconds: Int) {
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            countdownAnimator?.cancel()

            progressBar.scaleX = 1f
            countdownAnimator = ObjectAnimator.ofFloat(progressBar, View.SCALE_X, 1f, 0f).apply {
                duration = seconds * 1000L
                interpolator = LinearInterpolator()
                start()
            }

            val task = Runnable {
                if (!finalized) {
                    finalized = true
                    animateCollapseIntoNotch(compactRow) { onDismiss("timeout") }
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
                    pulseTap(chip)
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
                    pulseTap(chip)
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
                pulseTap(expenseTab)
                currentType = "expense"
                selectedCategory = CapturePrefs.suggestCategory(context, currentType, bill.merchant)
                rebuildCategoryChips()
                refreshHeaderTexts()
                scheduleAutoDismiss(durationSec + 10)
            }
        }
        incomeTab.setOnClickListener {
            if (currentType != "income") {
                pulseTap(incomeTab)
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

        // 点击主体区域：灵动岛 Morphing 几何变形展开/收起
        val toggleExpand = View.OnClickListener {
            if (finalized) return@OnClickListener
            val wasExpanded = expanded
            expanded = !expanded
            val morph = AutoTransition().apply {
                duration = 240L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(card, morph)
            expandedPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            animateCornerRadius(if (wasExpanded) 22f else 28f, if (expanded) 22f else 28f)
            refreshHeaderTexts()
            scheduleAutoDismiss(if (expanded) durationSec + 15 else durationSec)
        }
        badgeDot.setOnClickListener(toggleExpand)
        infoColumn.setOnClickListener(toggleExpand)
        amountView.setOnClickListener(toggleExpand)

        // 点击「✓ 确认」：严格手动确认唯一写入入口 + 弹性成功反馈 + 回缩进挖孔
        confirmPill.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            countdownAnimator?.cancel()
            val result = buildConfirmation()
            onConfirm(result)

            val morph = AutoTransition().apply {
                duration = 220L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(card, morph)
            if (expanded) {
                expanded = false
                animateCornerRadius(22f, 28f)
            }
            expandedPanel.visibility = View.GONE
            closeBtn.visibility = View.GONE
            progressBar.scaleX = 1f
            progressBar.background = roundedBg(Color.parseColor("#B322A96B"), 2f)
            confirmPill.text = "✓ 已记账"
            confirmPill.background = roundedBg(Color.parseColor("#1D8E5A"), 18f)
            subtitleView.text = "已写入账本 · ${result.categoryName}"

            // 确认成功轻弹跳
            confirmPill.scaleX = 0.88f
            confirmPill.scaleY = 0.88f
            confirmPill.animate()
                .scaleX(1.06f)
                .scaleY(1.06f)
                .setDuration(150L)
                .withEndAction {
                    confirmPill.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                }
                .start()

            mainHandler.postDelayed({
                animateCollapseIntoNotch(compactRow) {}
            }, 780L)
        }

        // 点击「✕」直接忽略并回缩挖孔
        closeBtn.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            pulseTap(closeBtn)
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            countdownAnimator?.cancel()
            animateCollapseIntoNotch(compactRow) { onDismiss("user_close") }
        }

        // 点击「详情编辑」跳 VeriFin 完整记账页
        editFullBtn.setOnClickListener {
            if (finalized) return@setOnClickListener
            finalized = true
            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
            countdownAnimator?.cancel()
            val result = buildConfirmation()
            animateCollapseIntoNotch(compactRow) { onEdit(result) }
        }

        // 上滑手势快速忽略（带阻尼缩放跟随）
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
                        val clamped = dy.coerceAtLeast(-dp(88).toFloat())
                        card.translationY = clamped
                        val ratio = (abs(clamped) / dp(88).toFloat()).coerceIn(0f, 1f)
                        card.scaleX = 1f - ratio * 0.16f
                        card.alpha = 1f - ratio * 0.35f
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val dy = event.rawY - downY
                        if (dy < -dp(34)) {
                            finalized = true
                            autoDismissTask?.let { mainHandler.removeCallbacks(it) }
                            countdownAnimator?.cancel()
                            animateCollapseIntoNotch(compactRow) { onDismiss("swipe_up") }
                        } else {
                            card.animate()
                                .translationY(0f)
                                .scaleX(1f)
                                .alpha(1f)
                                .setDuration(200L)
                                .setInterpolator(OvershootInterpolator(1.1f))
                                .start()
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
            y = statusBarHeight + dp(6)
        }

        try {
            wm.addView(outer, params)
            activeRoot = outer
            activeCard = card
            activeWindowManager = wm

            // 灵动岛「从挖孔中心破壳弹出」动效
            card.pivotX = maxCardWidth / 2f
            card.pivotY = 0f
            card.translationY = -dpF(24f)
            card.scaleX = 0.24f
            card.scaleY = 0.45f
            card.alpha = 0f
            card.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(380L)
                .setInterpolator(OvershootInterpolator(1.05f))
                .start()

            // 内容稍晚 80ms 淡入，营造灵动岛先展开胶囊、再浮现文字的层次感
            compactRow.animate()
                .alpha(1f)
                .setStartDelay(80L)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()

            // 渠道徽标轻呼吸脉冲
            badgeDot.animate()
                .scaleX(1.14f)
                .scaleY(1.14f)
                .setStartDelay(220L)
                .setDuration(180L)
                .withEndAction {
                    badgeDot.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                .start()

            scheduleAutoDismiss(durationSec)
        } catch (_: Exception) {
            activeRoot = null
            activeCard = null
            activeWindowManager = null
            onDismiss("window_add_failed")
        }
    }

    /**
     * 灵动岛退场：内容先淡出，胶囊向顶部挖孔中心收缩回弹消失。
     */
    private fun animateCollapseIntoNotch(contentRow: View, after: () -> Unit) {
        val card = activeCard
        if (card == null) {
            removeViewImmediate()
            after()
            return
        }
        contentRow.animate()
            .alpha(0f)
            .setDuration(110L)
            .start()
        card.pivotX = card.width / 2f
        card.pivotY = 0f
        card.animate()
            .translationY(-48f)
            .scaleX(0.22f)
            .scaleY(0.42f)
            .alpha(0f)
            .setDuration(230L)
            .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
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
        countdownAnimator?.cancel()
        countdownAnimator = null
        val root = activeRoot
        val wm = activeWindowManager
        activeRoot = null
        activeCard = null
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
