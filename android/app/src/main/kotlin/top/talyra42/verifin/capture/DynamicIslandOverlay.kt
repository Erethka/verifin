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
 * 顶部灵动岛风格悬浮确认胶囊栈（支持多笔账单顺次向下叠堆，新账单继承顶位，旧账单平滑下移不丢失）。
 *
 * 硬交互契约：
 * - 只有用户主动点击某张胶囊的「✓ 确认」才会触发该笔的 [onConfirm]；
 * - 点击「✕」、向上滑动、或单张倒计时超时只会收起该张胶囊并触发 [onDismiss]，绝不静默写账。
 */
object DynamicIslandOverlay {
    private const val MAX_STACK_ITEMS = 3

    private class PillSlot(
        val wrapper: FrameLayout,
        val card: LinearLayout,
        val compactRow: View,
        val collapseExpand: () -> Unit,
        val cancelTimers: () -> Unit,
        val onDismiss: (String) -> Unit,
        var finalized: Boolean = false,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostRoot: FrameLayout? = null
    private var stackContainer: LinearLayout? = null
    private var activeWindowManager: WindowManager? = null
    private val activeSlots = mutableListOf<PillSlot>()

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
            clearAllImmediate()
        }
    }

    private fun ensureHostAttached(context: Context): LinearLayout? {
        stackContainer?.let { return it }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null

        fun dp(value: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()

        val root = FrameLayout(context).apply {
            setPadding(dp(12), dp(2), dp(12), dp(12))
            clipChildren = false
            clipToPadding = false
        }

        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        root.addView(
            stack,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeightPx(context) + dp(6)
        }

        return try {
            wm.addView(root, params)
            hostRoot = root
            stackContainer = stack
            activeWindowManager = wm
            stack
        } catch (_: Exception) {
            hostRoot = null
            stackContainer = null
            activeWindowManager = null
            null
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
        val stack = ensureHostAttached(context)
        if (stack == null) {
            onDismiss("window_add_failed")
            return
        }

        // 若已有展开的旧胶囊，新账单进来时先收起旧胶囊展开态，保证叠堆整齐不挡屏。
        activeSlots.forEach { it.collapseExpand() }

        // 超过最大叠堆数（3）时移除最底部（最旧）那一张。
        while (activeSlots.size >= MAX_STACK_ITEMS) {
            val oldest = activeSlots.removeAt(activeSlots.lastIndex)
            oldest.cancelTimers()
            if (!oldest.finalized) {
                oldest.finalized = true
                oldest.onDismiss("stack_overflow")
            }
            stack.removeView(oldest.wrapper)
        }

        // 平滑过渡：现有旧胶囊顺次下移，新胶囊继承最顶部位置！
        if (activeSlots.isNotEmpty()) {
            val shiftTransition = AutoTransition().apply {
                duration = 260L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(stack, shiftTransition)
        }

        val slot = buildPillSlot(context, bill, durationSec, onConfirm, onEdit, onDismiss)
        activeSlots.add(0, slot)
        stack.addView(slot.wrapper, 0)
        refreshStackDepthAppearance(context, animateTop = false)

        // 顶部新胶囊执行灵动岛「挖孔破壳弹出」动效
        val maxCardWidth = (context.resources.displayMetrics.widthPixels - dp(context, 24))
            .coerceAtMost(dp(context, 396))
        slot.card.pivotX = maxCardWidth / 2f
        slot.card.pivotY = 0f
        slot.card.translationY = -dpF(context, 24f)
        slot.card.scaleX = 0.24f
        slot.card.scaleY = 0.45f
        slot.card.alpha = 0f
        slot.card.animate()
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(380L)
            .setInterpolator(OvershootInterpolator(1.05f))
            .start()

        slot.compactRow.animate()
            .alpha(1f)
            .setStartDelay(80L)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun buildPillSlot(
        context: Context,
        bill: ParsedPaymentBill,
        durationSec: Int,
        onConfirm: (IslandConfirmation) -> Unit,
        onEdit: (IslandConfirmation) -> Unit,
        onDismiss: (reason: String) -> Unit,
    ): PillSlot {
        var currentType = bill.type
        var selectedCategory = CapturePrefs.suggestCategory(context, currentType, bill.merchant)
        val allAccounts = CapturePrefs.readAccounts(context)
        var selectedAccount = CapturePrefs.suggestAccount(context, bill.payChannel, bill.sourceApp)
        var expanded = false

        var dismissTask: Runnable? = null
        var countdownAnimator: ObjectAnimator? = null
        lateinit var slotRef: PillSlot

        fun buildConfirmation() = IslandConfirmation(
            bill = bill,
            type = currentType,
            categoryId = selectedCategory.id,
            categoryName = selectedCategory.name,
            accountId = selectedAccount?.id ?: "",
            accountName = selectedAccount?.name ?: bill.payChannel,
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
                cornerRadius = dpF(context, radiusDp)
                if (strokeDp > 0) {
                    setStroke(dp(context, strokeDp), strokeColor)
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

        val wrapper = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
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
            elevation = dpF(context, 14f)
            setPadding(dp(context, 14), dp(context, 10), dp(context, 10), dp(context, 7))
            clipChildren = true
            clipToPadding = false
        }

        val maxCardWidth = (context.resources.displayMetrics.widthPixels - dp(context, 24))
            .coerceAtMost(dp(context, 396))
        wrapper.addView(
            card,
            FrameLayout.LayoutParams(
                maxCardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )

        // 紧凑行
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
        compactRow.addView(badgeDot, LinearLayout.LayoutParams(dp(context, 26), dp(context, 26)))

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

        val infoColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 10), 0, dp(context, 8), 0)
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
            setPadding(dp(context, 2), 0, dp(context, 8), 0)
        }
        compactRow.addView(amountView)

        val confirmPill = TextView(context).apply {
            text = "✓ 确认"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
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
            LinearLayout.LayoutParams(dp(context, 28), dp(context, 28)).apply {
                marginStart = dp(context, 6)
            },
        )

        // 展开区
        val expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(context, 10), 0, dp(context, 4))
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
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 1)),
        )

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 10), 0, dp(context, 6))
        }
        expandedPanel.addView(modeRow)

        val expenseTab = TextView(context)
        val incomeTab = TextView(context)
        val editFullBtn = TextView(context).apply {
            text = "详情编辑 ↗"
            setTextColor(Color.parseColor("#7FB0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(context, 8), dp(context, 4), dp(context, 4), dp(context, 4))
        }

        modeRow.addView(expenseTab)
        modeRow.addView(
            incomeTab,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 6) },
        )
        modeRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        modeRow.addView(editFullBtn)

        val catLabel = TextView(context).apply {
            text = "分类"
            setTextColor(Color.parseColor("#8D98AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(context, 2), 0, dp(context, 4))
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
            setPadding(0, dp(context, 8), 0, dp(context, 4))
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

        // 底部柔光倒计时细条
        val progressTrack = FrameLayout(context).apply {
            setPadding(dp(context, 24), dp(context, 6), dp(context, 28), 0)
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
                dp(context, 2),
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
            ValueAnimator.ofFloat(dpF(context, fromDp), dpF(context, toDp)).apply {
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
            tv.setPadding(dp(context, 11), dp(context, 5), dp(context, 11), dp(context, 5))
            tv.background = roundedBg(
                color = if (selected) Color.parseColor("#346EDB") else Color.parseColor("#1FFFFFFF"),
                radiusDp = 14f,
            )
        }

        fun cancelTimers() {
            dismissTask?.let { mainHandler.removeCallbacks(it) }
            dismissTask = null
            countdownAnimator?.cancel()
            countdownAnimator = null
        }

        fun scheduleAutoDismiss(seconds: Int) {
            cancelTimers()
            progressBar.scaleX = 1f
            countdownAnimator = ObjectAnimator.ofFloat(progressBar, View.SCALE_X, 1f, 0f).apply {
                duration = seconds * 1000L
                interpolator = LinearInterpolator()
                start()
            }
            val task = Runnable {
                if (!slotRef.finalized) {
                    slotRef.finalized = true
                    animateRemoveSlot(context, slotRef) { onDismiss("timeout") }
                }
            }
            dismissTask = task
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

        fun collapseIfExpanded() {
            if (!expanded) return
            expanded = false
            val morph = AutoTransition().apply {
                duration = 200L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(card, morph)
            expandedPanel.visibility = View.GONE
            animateCornerRadius(22f, 28f)
            refreshHeaderTexts()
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
                    ).apply { if (idx > 0) marginStart = dp(context, 6) },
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
                    ).apply { if (idx > 0) marginStart = dp(context, 6) },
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

        // 点击主体展开/收起（展开本张时自动收起叠堆里其它胶囊）
        val toggleExpand = View.OnClickListener {
            if (slotRef.finalized) return@OnClickListener
            val wasExpanded = expanded
            if (!wasExpanded) {
                activeSlots.forEach { other ->
                    if (other !== slotRef) other.collapseExpand()
                }
            }
            expanded = !expanded
            val morph = AutoTransition().apply {
                duration = 240L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(stackContainer ?: card, morph)
            expandedPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            animateCornerRadius(if (wasExpanded) 22f else 28f, if (expanded) 22f else 28f)
            refreshHeaderTexts()
            scheduleAutoDismiss(if (expanded) durationSec + 15 else durationSec)
        }
        badgeDot.setOnClickListener(toggleExpand)
        infoColumn.setOnClickListener(toggleExpand)
        amountView.setOnClickListener(toggleExpand)

        // 点击「✓ 确认」：唯一写入账本入口
        confirmPill.setOnClickListener {
            if (slotRef.finalized) return@setOnClickListener
            slotRef.finalized = true
            cancelTimers()
            val result = buildConfirmation()
            onConfirm(result)

            val morph = AutoTransition().apply {
                duration = 220L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            }
            TransitionManager.beginDelayedTransition(stackContainer ?: card, morph)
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
                animateRemoveSlot(context, slotRef) {}
            }, 780L)
        }

        // 点击「✕」忽略单张
        closeBtn.setOnClickListener {
            if (slotRef.finalized) return@setOnClickListener
            slotRef.finalized = true
            pulseTap(closeBtn)
            cancelTimers()
            animateRemoveSlot(context, slotRef) { onDismiss("user_close") }
        }

        // 点击「详情编辑」跳 VeriFin 完整记账页
        editFullBtn.setOnClickListener {
            if (slotRef.finalized) return@setOnClickListener
            slotRef.finalized = true
            cancelTimers()
            val result = buildConfirmation()
            animateRemoveSlot(context, slotRef) { onEdit(result) }
        }

        // 上滑忽略单张
        var downY = 0f
        var dragging = false
        card.setOnTouchListener { _, event ->
            if (slotRef.finalized) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    if (dy < -dp(context, 12)) {
                        dragging = true
                        val clamped = dy.coerceAtLeast(-dp(context, 88).toFloat())
                        card.translationY = clamped
                        val ratio = (abs(clamped) / dp(context, 88).toFloat()).coerceIn(0f, 1f)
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
                        if (dy < -dp(context, 34)) {
                            slotRef.finalized = true
                            cancelTimers()
                            animateRemoveSlot(context, slotRef) { onDismiss("swipe_up") }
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

        slotRef = PillSlot(
            wrapper = wrapper,
            card = card,
            compactRow = compactRow,
            collapseExpand = ::collapseIfExpanded,
            cancelTimers = ::cancelTimers,
            onDismiss = onDismiss,
        )
        scheduleAutoDismiss(durationSec)
        return slotRef
    }

    /**
     * 更新叠堆中各张胶囊的间距与层次感：最新那张在顶部（100% 尺寸与透明度），
     * 顺次向下挪动的旧胶囊留 8dp 间距并略作层次区分。
     */
    private fun refreshStackDepthAppearance(context: Context, animateTop: Boolean = true) {
        activeSlots.forEachIndexed { index, slot ->
            val lp = slot.wrapper.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            lp.topMargin = if (index == 0) 0 else dp(context, 8)
            slot.wrapper.layoutParams = lp

            val targetScale = when (index) {
                0 -> 1f
                1 -> 0.97f
                else -> 0.94f
            }
            val targetAlpha = when (index) {
                0 -> 1f
                1 -> 0.94f
                else -> 0.88f
            }
            if (index > 0) {
                slot.card.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .alpha(targetAlpha)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else if (animateTop && !slot.finalized) {
                slot.card.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun animateRemoveSlot(context: Context, slot: PillSlot, after: () -> Unit) {
        slot.compactRow.animate()
            .alpha(0f)
            .setDuration(110L)
            .start()
        slot.card.pivotX = slot.card.width / 2f
        slot.card.pivotY = 0f
        slot.card.animate()
            .translationY(-42f)
            .scaleX(0.24f)
            .scaleY(0.42f)
            .alpha(0f)
            .setDuration(210L)
            .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeSlotImmediate(context, slot)
                    after()
                }
            })
            .start()
    }

    private fun removeSlotImmediate(context: Context, slot: PillSlot) {
        slot.cancelTimers()
        val stack = stackContainer
        activeSlots.remove(slot)
        if (stack != null && slot.wrapper.parent == stack) {
            if (activeSlots.isNotEmpty()) {
                val shift = AutoTransition().apply {
                    duration = 220L
                    interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                }
                TransitionManager.beginDelayedTransition(stack, shift)
            }
            stack.removeView(slot.wrapper)
        }
        if (activeSlots.isEmpty()) {
            detachHostImmediate()
        } else {
            refreshStackDepthAppearance(context)
        }
    }

    private fun clearAllImmediate() {
        val copy = activeSlots.toList()
        activeSlots.clear()
        copy.forEach { it.cancelTimers() }
        stackContainer?.removeAllViews()
        detachHostImmediate()
    }

    private fun detachHostImmediate() {
        val root = hostRoot
        val wm = activeWindowManager
        hostRoot = null
        stackContainer = null
        activeWindowManager = null
        if (root != null && wm != null) {
            try {
                wm.removeViewImmediate(root)
            } catch (_: Exception) {
                // View 可能已被系统分离，忽略即可。
            }
        }
    }

    private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()

    private fun dpF(context: Context, value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        context.resources.displayMetrics,
    )

    private fun statusBarHeightPx(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 84
    }
}
