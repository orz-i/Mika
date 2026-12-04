package com.wangzan101.mika.cap.phone.hold

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 一次性的「正在打开…」遮罩，倒计时走完自己消失。
 *
 * 激励广告认的是「点了 CTA，起点被切到后台，人在别处待够 15 秒」。系统那份
 * 「是否允许打开微信」的确认框正好满足这个条件——可 ColorOS 把微信放进了免拦截名单
 * （`mcs_not_intercept_pkg`），点 CTA 直接就跳了，根本不弹框。
 *
 * 那就自己造一个：点完 CTA 立刻把这层盖上去，起点失焦、广告记到这次跳转，
 * 15 秒在遮罩上耗完，人一次都没进微信。倒计时是为了让遮罩到点自动撤，
 * 不用外面再补一次「关掉它」的点击（那一下容易点歪到广告上）。
 *
 * 由 `phone_run_flow` 的 `hold` op 用 `am start --display $MIKA_DISPLAY_ID` 投到任务所在的虚拟屏，
 * 不走 shell 的启动拦截（那条路第二次就会被 CommandSteer 挡下）。
 */
class HoldOverlayActivity : Activity() {

    private val tick = Handler(Looper.getMainLooper())
    private var left = 15
    private var counter: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        left = intent.getIntExtra("seconds", 15).coerceIn(3, 60)

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(26), dp(30), dp(26))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
        }
        card.addView(TextView(this).apply {
            text = "正在打开微信"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Color.parseColor("#1A1A1A"))
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(TextView(this).apply {
            text = "在打开的页面停留即可获得奖励"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#8A8A8A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        counter = TextView(this).apply {
            text = "$left"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f)
            setTextColor(Color.parseColor("#2F6BFF"))
            gravity = Gravity.CENTER
        }
        card.addView(counter, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#B3000000"))
            addView(card, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        schedule()
    }

    private fun schedule() {
        tick.postDelayed({
            left -= 1
            if (left <= 0) {
                finish()
                return@postDelayed
            }
            counter?.text = "$left"
            schedule()
        }, 1_000L)
    }

    override fun onDestroy() {
        tick.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        finish()
    }
}
