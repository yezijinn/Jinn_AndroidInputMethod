package com.jinn.inputmethod

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * 精灵输入法。
 *
 * 双模式：
 *  - 语音模式：麦克风 + 最小编辑键（长按说话 / 短按连续录音，实时推给服务端识别）
 *  - 键盘模式：26 键拼音键盘（全拼 / 自然码双拼），候选上屏
 *
 * 两种模式通过键盘上的「键盘 / 语音」键互相切换，互不干扰。
 */
class JinnIme : InputMethodService() {

    private enum class Mode { NONE, HOLD, TOGGLE }

    /** 当前键盘模式 */
    private enum class KeyboardMode { VOICE, PINYIN }

    private val ui = Handler(Looper.getMainLooper())



    /** 息屏接收器：锁屏即视为空闲，可安全做 21~34s 的后台重活 */
    private var screenOffReceiver: BroadcastReceiver? = null

    /**
     * 响铃模式接收器：静音 / 仅震动切换时把键反馈的闸门缓存刷新一遍。
     *
     * 为什么需要它：按键路径不查 IPC，响铃模式是缓存值；而用音量键调静音不需要离开键盘界面，
     * 只在弹键盘时刷新的话，键盘显示期间切静音、按键音会照旧出声，直到下一次弹键盘才收口。
     * 去系统设置里改也发这条广播，两条路径一并覆盖。
     */
    private var ringerModeReceiver: BroadcastReceiver? = null

    /** 键盘收起后的空闲检查（见 [maybeLoadOptionalDict]） */
    private val optionalIdleCheck = Runnable { maybeLoadOptionalDict("键盘收起后闲置") }

    /**
     * 兜底装载的到点闸门（见 [runOptionalFallback]）。
     *
     * 为什么不直接把 [maybeLoadOptionalDict] 塞进 `postDelayed`：这条定时器从**进程创建**起算，
     * 到点时用户可能正开着键盘打字；而可选包首次装载实测 21~34s 的后台解析（1.14M 词条）。
     * 另两条触发（息屏 / 键盘收起 20s）本身就是空闲信号，只有这条兜底没有 —— 它会在
     * 「用户一直开着键盘连续输入」这条路径上，把重活直接砸进前台按键。
     */
    private val optionalFallbackCheck = Runnable { runOptionalFallback() }

    /**
     * 兜底装载已顺延的次数（上限见 [OPTIONAL_FALLBACK_MAX_DEFERRALS]）。
     *
     * **刻意不归零**，安全的前提是 [optionalFallbackCheck] 一次性：全类只在 `onCreate` 排一次，
     * 其余重排都在 [runOptionalFallback] 的顺延分支里 ⇒ 每个服务实例最多触发 4 次，
     * 饱和之后不会再有下一次，归零反而多一个「能不能被绕过」的面。
     * ⚠ 若将来改成每会话重排（`onStartInputView` 再排一次），饱和的计数会让闸门永久失效、
     * 静默回落到旧行为（到点就装）；那时必须在每轮首次排程处一并归零 ——
     * `PowerResidencyTest` 不钉排程处数，钉的就是「多处排程必须有配对归零」这条配对关系。
     */
    private var optionalFallbackDeferrals = 0

    private lateinit var prefs: Prefs

    /**
     * 上次创建键盘视图时生效的深浅色（null = 还没有键盘视图）。
     *
     * `onStartInputView` 用它判断主题是否被改过（设置页改了模式、或定时模式跨过切换点）：
     * 只有决策结果变了才重建键盘，常规弹出路径零额外开销。
     *
     * ⚠ **不要**为了「统一」把它换成 `ThemeManager.paletteIsDark(this)`：页面能用那个是因为
     * 页面的 Context 被 `attachBaseContext` 换过、`Resources` 里就是它画出来的那一档；
     * 而 IME 是 Service，它的 Context 没有被换（键盘视图是拿 `themeCtx` 现造的）⇒ 在 IME 里读
     * `paletteIsDark` 得到的是系统深浅，与「视图用的是哪一档」是两件事。
     * （页面对应的字段确实被删了，那是因为页面场景下两者等价 —— 见
     * `ThemeManager.recreateIfPaletteStale` 的 KDoc，2026-10-02 L-476。）
     */
    private var appliedThemeDark: Boolean? = null

    /**
     * 符号布局变更被「未上屏输入」延后，等待下次弹键盘（onStartInputView）时补重建。
     * 见 [rebuildInputViewForSymbolLayout]；换肤/符号重建共用的 [recreateKeyboardView] 会清掉它。
     */
    private var pendingSymbolLayoutRebuild = false

    /**
     * 换肤请求被录音延后：录音中重建视图会整只换掉 MicButton 与其上的长按态，
     * 这一段录音随之丢失（新视图不知道有手指按着）。等本段录音收尾再补重建。
     * 见 [applyThemeIfNeeded] 与 [stopRecording]；[recreateKeyboardView] 会清掉它。
     */
    private var pendingThemeWhileRecording = false

    /**
     * 本次会话的「敏感输入框不学习」判定（由 [onStartInput] 与 [onStartInputView]
     * 各按 EditorInfo 算一次）。
     *
     * 抑制标记本体是**视图上的字段**（`PinyinKeyboardView.suppressLearning`，声明处默认 false），
     * 而视图重建（换肤 / 符号布局变更）会整只换掉它 ⇒ 重建后必须重放这个值，
     * 否则本会话余下时间在密码框里选候选会被学进词频（BUG.md L-96）。
     */
    private var suppressLearningForSession = false

    /** 本会话是否为密码框：密码框硬件键直通宿主，不进入投屏硬件拼音。 */
    private var blocksHardwareInputForSession = false

    /**
     * 键盘视图创建时用的主题覆盖 Context（见 [ThemeManager.themedContext]）。
     *
     * 服务自身的 `getColor()` 走的是系统配置：强制亮白/暗黑时，服务里直接取色会拿到另一套色板
     * （状态点曾因此用错主题的 dot 色）。凡在服务层取色的地方，一律用这个 Context，未创建时退回自身。
     */
    private var keyboardThemeCtx: Context? = null
    /**
     * 语音组件。仅在「语音输入」开关为开时才实例化（见 [ensureVoiceReady]）。
     * 开关关闭时两者恒为 null，语音功能完全沉寂，不占用任何语音相关内存，
     * 因此所有使用点都必须走空安全（`?.`）。
     *
     * 类型是接口 [SpeechClient]：后端按 `prefs.voiceBackend` 选（自建 CapsWriter / 讯飞在线），
     * 录音、状态条、结果落字的调用点完全一致。
     */
    private var asr: SpeechClient? = null
    private var recorder: MicRecorder? = null

    /** 剪贴板控制器：监听系统剪贴板 → 按策略加密保存历史（普通模式核心） */
    private var clipboardController: ClipboardController? = null

    private var micButton: MicButton? = null
    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    private var hintLabel: TextView? = null

    private var pinyinKeyboard: PinyinKeyboardView? = null

    /**
     * 硬件键盘取管的独立输入内核：不依赖完整输入面板是否已创建 / 测量。
     * TIM / QQ / 桌面等场景系统不弹完整面板，软键盘视图可能为 null，
     * 中文拼音输入全部走本内核（[JinnIme.onKeyDown] 直接委托）。
     */
    private val hwCore = HardwareInputCore()

    /**
     * 硬件路径的会话级中/英覆盖态（null = 跟随既有判据，不持久写偏好）。
     * Shift+Space 只在硬件输入激活时翻转本字段；不写 [Prefs.keyboardEnglish]，
     * 以免污染软键盘初始态与配置备份。会话边界一律清回 null。
     */
    private var hwEnglishOverride: Boolean? = null

    /** 硬件候选悬浮条（IME candidates 窗口，setCandidatesViewShown 控制显隐） */
    private var hwCandidateBar: HardwareCandidateBar? = null

    /** 硬件候选条当前是否显示（避免重复 setCandidatesViewShown） */
    private var hwCandidateShown = false

    /**
     * 本视图在 [onCreateInputView] 里那次 `configure` 用的输入方案（null = 本视图没套过）。
     *
     * 首弹的调用顺序是「建视图（内部已 configure 一遍）→ onStartInputView」，而后者原先无条件
     * 再 configure 一次：同一棵刚建好的树、同一套参数，整树重套白付一遍（实测一次 8~22ms，
     * 真机分段计时）。这里记下建视图那次用的方案，让紧随其后的会话开始**跳过重复**：
     * 只认「方案相同」，设置页改过双拼方案就照旧重套。
     * 会话结束（[onFinishInputView]）与窗口隐藏都会清掉它，避免「建视图时键盘不可见」
     * 之类的时序下把一次真实的会话边界 configure 也吞掉。
     */
    private var createConfiguredScheme: ShuangpinScheme? = null
    /** 配置变更重建视图时若重放了未上屏拼音，供紧随其后的 onStartInputView(restarting=true) 跳过一次清空 */
    private var replayedComposingInCreate: Boolean = false

    /**
     * 语音键盘树与拼音键盘树（MEM-06）。
     *
     * 语音那棵是**按需创建**的：`voiceView == null` 表示「语音关闭或默认拼音模式，从未需要过它」。
     * 拼音那棵每次建视图都在，保存引用是为了让 [applyKeyboardMode] 不再依赖容器里的下标
     * （下标法在语音树缺失时会把拼音树当成 voice 处理）。
     */
    private var voiceView: View? = null
    private var pinyinView: View? = null

    /**
     * 语音面板上次套透明度的档位与目标视图（MEM-31）。
     *
     * [applyTransparencyToVoicePanel] 每次弹键盘都会被调到，而它要走一遍整棵语音树并重建 7 个
     * drawable（麦克风底盘 + 6 个编辑键）；档位没变、视图也没重建时这趟活是白做的。
     * 视图实例变化（换肤 / 改外观会重建树）或档位变化时照旧重涂。
     */
    private var voiceTransparencyPercent = -1
    private var voiceTransparencyTarget: View? = null

    /** 当前键盘模式。默认拼音，语音默认禁用，不能以语音键盘起步 */
    private var keyboardMode = KeyboardMode.PINYIN
    private var keyboardContainer: FrameLayout? = null

    /**
     * 弹键盘路径的两个时刻（纳秒，只在 debug 构建里写；release 恒为 0）。
     *
     * 用途只有一个：在 [onWindowShown] 里算出「建视图 → 窗口显示」与「焦点进入 → 窗口显示」
     * 两条端到端耗时，与各分段（见 PerfSpan）对齐。release 包不写也不读，功能不依赖它们。
     */
    private var viewCreateAtNanos = 0L
    private var startInputViewAtNanos = 0L

    // ── 悬浮键盘（2026-10-23） ──
    //
    // 两种形态共用一个窗口：**普通**（底部全宽，历史行为）/ 悬浮（浮层 + 把手 + 等比缩放）。
    // 开关关闭或当前包不在绑定列表时，下面这些字段一个都不参与分支 —— 这是「默认关闭时行为与
    // 历史完全一致」的落点。

    /** 窗口根：悬浮时它装「把手 + 内容容器」；普通形态下与历史逐像素等价（把手 GONE 不占高） */
    private var floatingWrapper: FrameLayout? = null

    /** 全屏透明舞台：悬浮态时铺满可用区，floatingWrapper 用 leftMargin/topMargin 定位（规避 ROM 改写 lp.gravity） */
    private var floatingStage: FrameLayout? = null

    /** 拖动把手（仅悬浮时可见；独立一条，不与按键 / 长按 / 横滑候选栏抢手势） */
    private var floatingHandle: View? = null

    /** 本次输入会话是否悬浮（每次 onStartInputView 重算） */
    private var floatingActive = false

    /** 本次会话的宿主包名（「回到底部」按它记豁免） */
    private var floatingPackage: String? = null

    /**
     * 「回到底部」豁免的包：只在当前使用的应用里有效，离开该应用即作废。
     *
     * 用户按一次「回到底部」=「这个 APP 现在别浮」，但配置里仍绑着它。若允许马上再浮，下一次
     * 弹键盘又飘起来，那个按钮等于没按 —— 所以在同一个应用里一直不浮。
     * 但不能跨应用长期记住（否则绑定明明还在、键盘再也不浮，用户只能重启输入法）：
     * 换到别的应用时由 [resolveFloatingState] 清空；设置页改动（开关 / 绑定）也会调
     * [clearFloatingDockOverrides] 清空。
     */
    private val floatingDocked = mutableSetOf<String>()

    /**
     * 窗口参数当前是否处于浮层形态。
     *
     * 关闭态据此决定「要不要还原」：从没悬浮过就不碰窗口 —— 默认关闭的要求是与历史
     * 逐像素一致，而每会话多做一次 `updateViewLayout` 就是一次多余的重排（本模块历史上
     * 踩过面板反复 relayout 的坑）。
     */
    private var floatingApplied = false

    /** 当前生效的悬浮几何（左上角 + 宽 / 高百分比） */
    private var floatingGeometry: FloatingKeyboard.Geometry? = null

    /** 把手右端的「回到底部」（拖动监听与把手共用，需要按身份分流抬手动作） */
    private var floatingDockView: View? = null

    /** 容器的自然尺寸与缩放后的窗口尺寸（拖动夹取要用） */
    private var floatingNaturalW = 0
    private var floatingNaturalH = 0
    private var floatingLastPortrait = true
    private var floatingWinW = 0
    private var floatingWinH = 0

    /** 拖动 / 长按的起点快照 */
    private var floatingDragRawX = 0f
    private var floatingDragRawY = 0f
    private var floatingDragOrigin: FloatingKeyboard.Geometry? = null

    /**
     * 本次手势里最后一次**由拖动自己**写进去的几何。
     *
     * 与 [floatingGeometry] 不一致 ⇒ 中途有人改了几何（长按换档 / 配置变更 / 「回到底部」）。
     * 这时不能只换基线：换档那一刻手指往往已经落到新窗口之外，框架把局部坐标夹到窗边、
     * `raw` 也随之失真（[FloatingKeyboard.cornerBaselineStale]），拿它续算会把窗口甩到屏底。
     * 所以整手作废：[floatingGestureStale]。
     */
    private var floatingDragApplied: FloatingKeyboard.Geometry? = null

    /**
     * 这一手已经作废（按住期间几何被外部改写）：后续 MOVE 一律不响应，抬手也不落盘。
     * 用户重新按一次即可 —— 那时窗口、手指与坐标三者又是同一套基准。
     */
    private var floatingGestureStale = false
    private var floatingTouchSlop = 0
    private var floatingDragMoved = false
    private val floatingLongPress = Runnable { cycleFloatingScale() }

    /** 这次手势里换档计时器是否还挂着（位移越过半个 touchSlop 就撤，见 [onFloatingHandleTouch]） */
    private var floatingLongPressArmed = false

    /** 把手按下点（屏幕坐标）：只服务「撤换档计时器」这一条判据，不参与位移计算 */
    private var floatingHandleDownX = 0f
    private var floatingHandleDownY = 0f

    /** 普通形态的窗口参数快照（首次改窗口前抓取；恢复时只回写这五项） */
    private var defaultGravity = Int.MIN_VALUE
    private var defaultWidth = 0
    private var defaultHeight = 0
    private var defaultX = 0
    private var defaultY = 0

    /**
     * 换档时把「中心不动」算出的几何交给 [applyFloatingWindow] 覆盖默认 / 存档位置。
     *
     * 只在 [cycleFloatingScale] 内部非空（换档 → 完整套用 → 立刻置空），不是跨会话状态。
     */
    private var floatingResizeOverride: FloatingKeyboard.Geometry? = null

    // ── 四角拖拽缩放（2026-10-23） ──

    /** 四角把手（顺序同 [FloatingKeyboard.Corner]；非悬浮态一律 GONE） */
    private var floatingCorners: List<View> = emptyList()

    /**
     * 内容高里**不随拉伸变**的部分与可伸缩块的自然高（px）。
     *
     * 拉伸只能压在可伸缩块上（字母行 + 底排）：候选栏高度由字号派生、与拉伸无关，
     * 把它也乘进去的话「拉一点就不动了」（见 [FloatingKeyboard.stretchFactorFor]）。
     */
    private var floatingStretchChromePx = 0
    private var floatingStretchBlockPx = 0

    /** 剪贴板页点击记录时若连接无效，暂存待粘贴文本，编辑框聚焦后自动粘贴 */
    private var pendingPasteText: String? = null
    /**
     * [pendingPasteText] 的暂存时刻。
     *
     * 暂存文本只在短时间内有效（[PENDING_PASTE_TTL_MS]）：用户点完剪贴板条目后
     * 若很久才切回输入框，或中途换了别的输入框，过期的暂存文本会被静默丢弃，
     * 否则一次 onStartInputView 就会把旧内容粘到完全无关的位置。
     */
    private var pendingPasteAt = 0L

    /**
     * [pendingPasteText] 的目标输入框标识（[pendingPasteFieldKey] 的格式）。
     *
     * 时效窗口（10s）远长于「切到另一个 App 的输入框」所需时间，只靠时间约束
     * 会把上一段剪贴板内容粘进无关的输入框甚至无关应用。暂存时锁定当时的输入框，
     * 提交前比对 [onStartInputView] 传来的 EditorInfo，不一致即丢弃。
     */
    private var pendingPasteFieldKey: String? = null

    /**
     * 是否在等最终识别结果（松手后、服务端回 final 之前）。
     *
     * 服务端丢任务或卡住时不会触发任何回调，状态条会永远停在「识别中…」；
     * 由 [recognizeTimeout] 兜底，连接断开时（[renderLink]）也立即复位。
     */
    private var awaitingResult = false

    /**
     * 发起本次听写时所在应用的包名。
     *
     * 松手后服务端还要 1~3 秒才回结果，这期间用户可能切到别的应用；
     * 结果落到新应用是隐私问题，与暂存粘贴同一条口径做归属比对。
     * 只比包名不比 fieldId：部分宿主的 fieldId 不稳定，按它比会误丢正常结果。
     */
    private var voiceResultPackage: String? = null

    /**
     * 状态条上一次写下的**失败原因**。
     *
     * `SpeechClient` 只对外暴露 `state`，不保存 `detail`；而 `onStartInputView` 每次聚焦都用
     * `renderLink(state, null)` 重绘（[renderLink]）。没有这一份，401 / 超时 / 服务端 `code≠0`
     * 的具体原因会被「未连接」换掉，且再也取不回来。`ONLINE` / `CONNECTING` 时清空。
     */
    private var lastLinkDetail: String? = null

    /** 上一次画到状态灯上的颜色资源：同值不重设 `backgroundTintList`（省一次新建与重绘） */
    private var lastStatusColor: Int = 0

    /**
     * 松手后等最终结果的兜底：超时即复位状态条，不让「识别中…」永驻。
     *
     * 到点就是**这一段已经放弃**，只复位状态条不够 —— 客户端的采纳闸门（`acceptingTask`）还开着，
     * 61 秒后才回的那条 final 仍会 `commitText` 上屏，而此刻用户早已把「识别中」读成「没成」，
     * 多半已经在别的输入框里打字了。所以对在线后端连任务一起作废：
     *  - `cancelTask()` 只关闸门、不发多余报文（`endTask` 早发过收尾包，在线各家都不会再发一帧）；
     *  - 归属快照一并清掉，避免它滞留到下一段（跨应用校验的基准该由新一段自己建立）。
     *
     * 自建 CapsWriter 不作废，只复位提示，理由见下面的注释：它的单次时长上限是 180 秒，
     * 弱 NAS 上识别超过 60 秒属正常量级，作废等于白扔一段听写；闸门留着，晚到的正文照常落字，
     * 归属快照也必须一起留着 —— 否则 `handleResult` 的跨应用校验失去基准（`origin` 为空时
     * 判据直接放行），那才是真的把正文写进陌生应用。
     */
    private val recognizeTimeout = Runnable {
        if (!awaitingResult) return@Runnable
        awaitingResult = false
        // 判据用与 autoStopDelayMs 同一个 isOnline：一台后端只该有一套时长口径。
        if (VoiceBackend.isOnline(prefs.voiceBackend)) {
            voiceResultPackage = null
            asr?.cancelTask()
        }
        Diagnostics.w(TAG, "识别超时: ${RECOGNIZE_TIMEOUT_MS}ms 内未收到最终结果，复位状态条")
        setHint(getString(R.string.hint_not_connected))
    }

    /**
     * 硬件键盘接管：输入法自己消费的按键配对表（对应 KEY_UP 一并吞掉，不留给宿主）。
     * 集合语义与清空边界见 [HardwareKeyTracker]。
     */
    private val consumedKeys = HardwareKeyTracker()

    /** 登记一次由输入法直接消费的按下（与 [onKeyUp] 配对）。 */
    private fun consumeKeyDown(keyCode: Int) {
        consumedKeys.onConsumedDown(keyCode)
    }

    /** 硬件键盘接管：首次真正生效时的提示（进程内只弹一次） */
    private var hardwareKeyboardHintShown = false

    /**
     * 硬件接管模式的缓存值。onConfigurationChanged 要在 floatingActive 早退之前比较新旧值，
     * 重判键盘插拔 / 旋转导致的 configuration.keyboard 变化，避免切换后仍弹完整面板或候选条卡住。
     * 初值 false；onStartInput 首次同步真值。
     */
    private var hwModeActiveCached = false

    /**
     * 投屏注入键虚拟硬件会话：scrcpy SDK 注入模式没有物理键盘
     * （`configuration.keyboard == KEYBOARD_NOKEYS`），但字母键仍走 [HardwareInputCore]，
     * 候选条经独立 candidates 通道显示，不弹完整软面板。
     *
     * 仅在注入活动期间为 true；物理模式（[hwModeActive]）不置此标志。
     * 生命周期边界、空闲恢复软键盘、开关关闭与超时时复位。
     */
    private var injectedHwActive = false

    /** 最近一次注入键动作时间（uptime，用于判断软键盘显示请求是否还在输入节律内） */
    private var injectedLastActionAt = 0L

    /** 注入会话空闲超时：提交残留原文、作废会话并收起候选窗 */
    private val injectedHwIdleTimeout = Runnable { onInjectedHwIdleTimeout() }

    // ── 在线翻译（BYOK，2026-09-30 起） ──

    /** 翻译请求代际：新会话 / 新请求都递增，回调只认最新一代（旧结果直接丢弃） */
    private var translateGeneration = 0

    /** 是否有在途翻译请求（防连点；键盘侧「翻译」按钮同步置灰） */
    private var translateInFlight = false

    /**
     * 在途翻译的**网络请求句柄**（2026-10-03，L-494）。
     *
     * 此前「取消翻译」只复位状态与代际，请求仍在网上跑完（大模型可达 300s）并照常计费；
     * 取消后 `translateInFlight` 也变回 false ⇒ 闸门重开，用户回来再点就有两个请求同时在途。
     * 代际闸门保留作二道网（已完成的回调仍会被代际判据丢弃），这里补的是「真的别发了」。
     */
    private var translateCall: okhttp3.Call? = null

    /**
     * 翻译的时间窗统一用单调时钟（毫秒）。
     *
     * 冷却 / 去重 / 看门狗判的都是「距某刻多久」：`System.currentTimeMillis()` 是墙钟，系统时间
     * 回拨时差值为负 ⇒ 3s 冷却变成长期不可用，前跳则让 30s 去重与 3s 冷却瞬时失效（连点即连付）。
     * 这些字段只在进程内存活，`elapsedRealtime()` 的 0 值哨兵与原来一致。
     */
    private fun monotonicMs(): Long = android.os.SystemClock.elapsedRealtime()

    private var translateStartedAtMs = 0L
    private var translateProviderName = ""

    /** 本次动作 id（translate / polish / …）：日志用（2026-10-09） */
    private var translateActionName = ""

    /**
     * 本次请求的**生效目标语言**（不是枚举名）：由 [effectiveTargetLabel] 给（BUG.md L-787）。
     *
     * OpenAI 兼容路径真正生效的是自由文本 `Prefs.openAiTargetLanguage`，枚举
     * `TranslationLanguage`（`Prefs.translateTarget`）对它只是不相干的字段 ⇒ 原先写 `target.name` 时，
     * 日志里的 `target=` 恒为枚举名（`ENGLISH`），
     * 与真实目标不符、无条件误导排障。
     */
    private var translateTargetName = ""
    private var translateTraceId = ""

    /**
     * 上一次**成功落地**的翻译请求指纹与时刻（2026-10-03，L-628 / L-655 / L-656）。
     *
     * 译文追加后光标停在插入文本末尾，而默认档取「光标前本行」⇒ 用户不再输入就再点一次时，
     * 取到的正是刚刚写入的译文 —— 结果是二次付费 + 回译污染正文（用户自己看不出发生了什么）。
     *
     * ⚠ 记的是指纹（[translateRepeatKey]）而不是裸原文：服务方 / 目标语言 / 原文范围 /
     * 是否选区都是用户可改的，换了其中任何一项都算另一次请求 —— 只比原文会把合法的
     * 第二次付费请求误拦成「刚刚翻译过」（2026-10-03，L-655）。
     *
     * ⚠ 只在译文真正写进输入框之后才记（2026-10-03，L-656）：原先记账排在
     * `appendTranslation` 之前，而那一步有十余条拒绝出口（宿主变敏感框 / 选区变化 / 输入已变化 /
     * 落点确认不了 / 提交被 InputFilter 丢弃…）⇒ 用户一个字都没拿到，30s 内重试却被自己的
     * 去重挡回去，提示与事实相反。
     */
    private var lastSentKey = ""
    private var lastSentAtMs = 0L

    /**
     * 上一次**真正写进输入框**的实发串与时刻（BUG.md L-1308 的结果侧指纹）。
     *
     * 请求指纹（[lastSentKey]）把原文算进键里，而落地后光标停在译文末尾 —— 默认档再点一次取到的
     * 正是刚写入的译文，两次的键必然不同，拦不住，于是又发一次付费请求、正文多一段回译。
     * 这条不看请求，只看「取到的片段是不是上次写进去的那串」。记的是实发串而不是模型返回的
     * 原文：逐行模式会拼装、补标点，只有实发串与下次读到的内容逐字同形。
     *
     * ⚠ 与 [lastSentKey] / [lastSentAtMs] 一样，写点在 `ui.post` 的回调里、读点在按键回调里，
     * 四个字段都只在主线程读写（跨线程可见性不构成问题）—— 别在别处读写它们。
     */
    private var lastCommittedText = ""
    private var lastCommittedAtMs = 0L

    /**
     * 上一次**失败**的时刻（2026-10-03，L-627 / L-657）。
     *
     * 失败后闸门立即重开，而超时 / 断连 / 落地失败 / 用户取消这几种情形里，
     * 服务端可能已经处理并计费 —— 用户连点 N 次就是 N 次付费，界面只留下一串相同 toast。
     * 冷却期内点击只提示、不发送。
     *
     * ⚠ 四条路径必须统一走 [markTranslateFailed]（2026-10-03，L-657）：原先只有
     * 「回调返回 Fail」这一条记账，于是注释与文案承诺的四种情形里，用户主动取消 / 看门狗超时 /
     * 提交阶段失败这三条都不记账 —— 恰恰是最容易连点的三种。
     */
    private var lastFailAtMs = 0L

    /**
     * 记一次「这次请求可能已经计费」（[lastFailAtMs] 的**唯一**写点）。
     *
     * 收敛成一个函数的原因不是好看：分散写点会漏，而漏掉的后果是静默二次计费，
     * 用户无从察觉（L-627 / L-657 都栽在同一处）。
     *
     * @param reason 进日志的原因短语，便于在诊断包里分辨是哪条路径。
     */
    private fun markTranslateFailed(reason: String) {
        lastFailAtMs = monotonicMs()
        Diagnostics.i(
            TAG,
            "[$translateTraceId] 翻译: 记一次失败（进入冷却 ${failCooldownMs}ms）: $reason" +
                " provider=$translateProviderName action=$translateActionName target=$translateTargetName",
        )
    }

    // ⚠ 这两个是**实例字段**而不是 `const val`（Kotlin 的 `const` 只允许 top-level / object /
    // companion）：它们只是窗口值，非编译期常量，放这里不影响任何东西。
    /** 同一段文本的重复点击窗口（毫秒）：窗口内只提示、不重发 */
    private val repeatGuardMs = 30_000L

    /** 失败后的冷却窗口（毫秒）：这些失败里服务端可能已计费，窗口内只提示、不重发 */
    private val failCooldownMs = 3_000L

    /**
     * 翻译看门狗（2026-10-01，L-217）。
     *
     * OkHttp 在调用 `onResponse` **之前**就把 `signalledCallback` 置位 ⇒ 回调内部抛出的异常
     * 不会回落到 `onFailure`（只被平台记一条 INFO）。少了这道兜底，`translateInFlight`
     * 会永久为真、按钮永远显示「翻译中」，唯一复位路径只剩会话边界。
     */
    private val translateWatchdog = Runnable {
        // 只在**确实还在途**时收尾：定时器可能是上一次请求留下的（正常路径都会撤，万一漏撤，
        // 这里也不能误伤后来者 —— 收尾会作废代际，2026-10-01 复审 L-229）
        if (translateInFlight) {
            // 带上下文（2026-10-03，L-617）：原先只有一句无信息量的话 —— 诊断包里无法回答
            // 「是哪一家、卡了多久、同一会话第几次」。同一会话翻译多次时，日志里只会重复同一句。
            Diagnostics.w(
                TAG,
                "[$translateTraceId] 翻译: 看门狗超时，强制收尾（回调未到达）" +
                    " provider=$translateProviderName target=$translateTargetName " +
                    "已等${monotonicMs() - translateStartedAtMs}ms",
            )
            // 请求已出网 ⇒ 可能已计费：不记账的话，用户看门狗一过就能立刻再点一次（= 二次付费），
            // 而他等的是 5 分半钟、什么也没看到（2026-10-03 修复 L-657 / L-660：原先这里只收尾，
            // 既不提示也不记账，按钮「自己好了」，用户完全无从判断发生了什么）。
            markTranslateFailed("看门狗超时")
            toast(TEXT_TRANSLATE_TIMEOUT)
            finishTranslate()
        }
    }

    /**
     * 结束一次翻译会话：撤看门狗 + 复位按钮态 + **作废代际**（2026-10-01 复审 L-229/L-231）。
     *
     * 四个入口（看门狗超时 / 会话边界取消 / 回调到达 / 请求发起失败）必须共用这一套收尾：
     * 少了「作废代际」，看门狗复位之后到达的旧回调仍会被当成当前代际，把译文插进已经变化过的
     * 输入框；少了「撤看门狗」，正常完成的请求会白挂一个定时器到 330s（虽然被
     * `if (translateInFlight)` 守卫兜住，但那是巧合不是设计）。
     */
    private fun finishTranslate() {
        ui.removeCallbacks(translateWatchdog)
        translateGeneration++
        // 真取消网络请求（2026-10-03，L-494）：取消后正是「闸门重开 + 旧请求仍在跑」的窗口，
        // 不 cancel 就等于用户回来再点会同时挂两个请求（旧那笔白付）。`cancel()` 对已结束的 Call
        // 是无害的（OkHttp 文档口径），所以这里不必区分状态。
        translateCall?.cancel()
        translateCall = null
        if (translateInFlight) {
            translateInFlight = false
            pinyinKeyboard?.setTranslating(false)
        }
    }

    /** 音频焦点：录音期间持有，避免被来电/其他 App 抢占麦克风 */
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var focusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        ui.post {
            // 焦点被抢占（来电/其他应用播音）：停止当前录音，避免冲突与串音
            if (change == AudioManager.AUDIOFOCUS_LOSS ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            ) {
                if (mode != Mode.NONE) stopRecording(commit = false)
            }
        }
    }

    /** 网络恢复时主动重连，覆盖 WiFi↔热点切换导致 IP 变化的场景 */
    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var mode = Mode.NONE

    /** 连续录音中再次按下：抬手即结束 */
    private var stopOnUp = false

    /** 长按已触发过（可能因未连接而没真正录起来），抬手就不要再当短按处理 */
    private var holdAttempted = false

    private var cancelArmed = false
    private var downY = 0f
    private var cancelSlidePx = 0f

    private val startHoldRunnable = Runnable {
        holdAttempted = true
        startRecording(Mode.HOLD)
    }

    /**
     * 单次听写的兜底收尾（防止用户忘了关 / 超过服务端上限）。
     *
     * 只由 [startRecording] 按后端与手势模式排程：自建后端只有 TOGGLE 排（服务端可长跑），
     * 在线后端 TOGGLE 与 HOLD 都排（按 [XF_MAX_TASK_MS] 58s 保守截断）。故这里只判「还在录」，
     * 不再区分 TOGGLE / HOLD —— 判 mode 会把 HOLD 到点的那次收尾静默吃掉。
     */
    private val autoStopRunnable = Runnable {
        if (mode != Mode.NONE) stopRecording(commit = true)
    }

    // ── 生命周期 ──

    /**
     * 「分辨率」取值器：真实屏幕物理尺寸（宽×高像素），点击时才调。
     *
     * 不用 `DynamicSymbols` 里的 `Resources.getSystem()` 默认值：它在真机上按**应用区域**报
     * （PACM00 实测 1080×2200，比物理 1080×2280 少 80px 系统栏）。捕获 applicationContext
     * 是为了不牵住 Service 实例；`getRealMetrics` 在新版本标记废弃但仍可用，故显式压制告警。
     */
    private fun screenSizeProvider(): () -> String {
        val ctx = applicationContext
        return {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            "${dm.widthPixels}×${dm.heightPixels}"
        }
    }

    override fun onCreate() {
        super.onCreate()
        Diagnostics.init(this)
        // 半透明键盘：IME 窗口的默认格式是 OPAQUE(-1)/TRANSPARENT(-2)，合成器按「不透明窗口」
        // 处理，键面的 alpha 只会与窗口内部底色混合、透不出后面的应用（真机症状：改透明度毫无变化）。
        // 必须在窗口首次显示前把它改成 TRANSLUCENT(-3)，窗口才具备真正的 alpha 通道。
        // 窗口动画一并在这里清零（0 = 无动画）：IME 窗口的 wanim 来自框架主题
        // （@android:style/Animation.InputMethod = windowEnter/Exit 型资源，整窗自底部滑入），
        // 而清单里的 <service android:theme> 是死路：Service 不是 themed context，框架从不把该
        // 属性套上去；InputMethodService.onCreate 还会 setTheme(Resources.selectSystemTheme(...))
        // 再定一次主题。故只能改窗口本身 —— InputMethodService 自己从不写这个字段，不会回填。
        // 本机 API 32 上 IME 弹收已改由 insets 动画驱动（InsetsSourceProvider$ControlAdapter），
        // 这一行看不出收益；保留它是给 minSdk 26 覆盖的 API 26–29（那一段弹收仍走窗口动画）。
        // 26–29 未实测。
        runCatching {
            val w = window?.window
            Diagnostics.i(TAG, "IME 窗口: 初始 fmt=${w?.attributes?.format} wanim=${w?.attributes?.windowAnimations}")
            w?.setFormat(PixelFormat.TRANSLUCENT)
            w?.setWindowAnimations(0)
            Diagnostics.i(
                TAG,
                "IME 窗口: 已请求 TRANSLUCENT + 0 帧, fmt=${w?.attributes?.format} " +
                    "wanim=${w?.attributes?.windowAnimations}",
            )
        }.onFailure { Diagnostics.w(TAG, "IME 窗口格式/动画设置失败: ${it.message}") }
        prefs = Prefs(this)
        // 敲击反馈引擎（音效 + 震动）：进程级单例，attach 幂等 —— 系统重建 IME 会再次 onCreate，
        // 重复挂载必须无害（否则会多出一份 SoundPool，旧的永不释放）
        KeyFeedback.attach(this)
        KeyFeedback.refresh(prefs)
        instance = WeakReference(this)
        // 「变量」组的「分辨率」：交给 IME 提供真实屏幕尺寸（见 screenSizeProvider）
        DynamicSymbols.screenSize = screenSizeProvider()
        cancelSlidePx = CANCEL_SLIDE_DP * resources.displayMetrics.density
        // 按设置页配置的默认模式初始化键盘（语音 / 26键中文 / 26键英文）
        keyboardMode = when {
            // 语音关闭时一律进拼音键盘，绝不进语音面板
            !prefs.voiceInputEnabled -> KeyboardMode.PINYIN
            prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_CN ||
                prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_EN -> KeyboardMode.PINYIN
            else -> KeyboardMode.VOICE
        }
        Diagnostics.i(TAG, "onCreate: IME 服务创建（默认模式=$keyboardMode）")
        maybeRunClipboardImageGc()

        // 可选词库包的三种「空闲」触发（见 maybeLoadOptionalDict）：
        // 息屏（用户锁屏）：最可靠的空闲信号
        screenOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    maybeLoadOptionalDict("息屏")
                }
            }
        }.also {
            runCatching {
                registerReceiver(it, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }.onFailure { e ->
                // 注册失败不影响功能：还有键盘收起与兜底两条路
                Diagnostics.w(TAG, "息屏接收器注册失败: ${e.message}")
            }
        }
        // 响铃模式变化（静音 / 仅震动 / 恢复）：把键反馈的闸门缓存刷新一遍。
        // 这条广播覆盖「键盘显示期间用音量键调静音」这条不改界面就改变模式的路径。
        ringerModeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.RINGER_MODE_CHANGED_ACTION) {
                    KeyFeedback.refreshSystemGates(this@JinnIme)
                }
            }
        }.also {
            runCatching {
                registerReceiver(it, IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION))
            }.onFailure { e ->
                // 注册失败不影响功能：弹键盘时仍会刷新一次，只是新鲜度降到会话粒度
                Diagnostics.w(TAG, "响铃模式接收器注册失败: ${e.message}")
            }
        }
        // 兜底：用户一直开着键盘打字，既不息屏也不收起，也要保证最终加载
        // （到点先看一眼前台，见 [runOptionalFallback] —— 正是「一直开着键盘」这条路径）
        ui.postDelayed(optionalFallbackCheck, OPTIONAL_FALLBACK_DELAY_MS)
        // 双拼键位表预热：8 套表按需构建（实测单套首次使用约 1~1.7ms，8 套合计约 9ms）；而键盘视图是在
        // onCreateInputView（首次弹出）里创建的，若在那里同步建表会拖慢首次弹出。
        // 故这里用独立守护线程预热（不占用 BackgroundIo，那是剪贴板 DB 的单线程队列，
        // 不该被 CPU 预热阻塞）。失败也不影响功能：首次访问会按需同步构建。
        Thread({
            // 后台优先级：此刻词库正在加载、用户可能已在打字，预热不该与之抢 CPU
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val costMs = runCatching { Shuangpin.warmUpAll() }.getOrDefault(-1L)
            Diagnostics.i(TAG, "双拼键位表预热完成: ${SHUANGPIN_TABLES.size} 套 / ${costMs}ms")
        }, "jinn-shuangpin-warmup").apply { isDaemon = true }.start()

        // 语音关闭时不创建任何语音组件：不 new AsrClient/MicRecorder，也不发起 WebSocket 连接。
        ensureVoiceReady()

        // 预加载拼音词库（约 1MB 文本，后台线程避免主线程卡顿）
        // 线程名照本文件既有写法（MEM-33）：诊断行头的 [Thread-n] 无法对应功能，命名后才可检索
        Thread({
            // 后台优先级（BUG.md L-1154）：索引解压是启动期最重的 CPU 活（16MB 定值缓冲 + 结尾整份拷贝，
            // 见 L-1142），而它跑在默认优先级上，用户点开输入框后前台按键要跟它抢 CPU ——
            // 与可选包线程、双拼预热线程同一个写法
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            // 偏好文件预热（MEM-16）：`getSharedPreferences` 首次调用要同步解析整份 XML，
            // 此前它可能落在按键、候选或弹键盘路径的第一次读取上（磁盘慢时就是一次主线程卡顿）。
            // 这里只读一次，进程内缓存，之后所有读取都命中内存。
            runCatching {
                Prefs(this)
                ClipboardPrefs.of(this)
            }.onFailure { Diagnostics.w(TAG, "偏好预热失败: ${it.message}") }
            val start = System.currentTimeMillis()
            // 必须兜住异常：本线程是裸 Thread，load() 内部也没有 try/catch。
            // 一旦基础包解压失败（APK 安装不完整、存储故障等），异常会直接穿透到线程外，
            // 线程静默死亡：loaded 永远为 false -> 打字没有任何候选，
            // 而且「加载完成」「内存采样」这些日志全都执行不到，排查时毫无线索。
            runCatching {
                Diagnostics.i(TAG, "onCreate: 开始预加载拼音词库")
                PinyinEngine.load(this)
            }.onSuccess {
                Diagnostics.i(TAG, "onCreate: 词库加载完成，耗时 ${System.currentTimeMillis() - start}ms")
                // 索引都就绪（映射复用，实测约 0.05s）或只差自定义词库（几十条，重建也是毫秒级）时
                // 跳过空闲等待立刻装载：快捷补充 / 导入刚写完包、进程随即重启，用户下一件事就是打字
                // —— 而三条空闲触发要等息屏、收起键盘，或兜底的 3 分钟（OPTIONAL_FALLBACK_DELAY_MS）。
                // 官方大包需要重建时才值得推迟（首次构建 4~14s，压在首屏就是「刚开机很卡」）；
                // 卡片文案「以后启动都是瞬间就绪 不用等待」正是这条规则的承诺（BUG.md L-888 / L-892）
                runCatching {
                    // 立刻装的范围按包给：官方大包待重建不该拖住别的包（BUG.md L-893），
                    // 而它自己仍等息屏 / 收键盘 / 兜底，别和前台输入抢 CPU
                    val targets = PinyinEngine.immediateLoadTargets(this)
                    if (targets.isNotEmpty()) {
                        Diagnostics.i(TAG, "可选词库可立即装载（${targets.size} 个）：跳过空闲等待")
                        maybeLoadOptionalDict("索引就绪或只差自定义词库", targets)
                    }
                }.onFailure { Diagnostics.w(TAG, "可选词库就绪检查失败: ${it.message}") }
            }.onFailure {
                Diagnostics.e(TAG, "onCreate: 词库加载失败，候选将不可用: ${it.message}", it)
            }

            // 可选词库包（分类词库页下载的那些，可达 1.14M 词条、实测解析 21~34s）不再定时加载：
            // 原来固定「基础包就绪后 5 秒」开始，而那正是用户开始打字的时间点，重活抢 CPU/内存带宽
            // → 冷启动后「很卡」。改为等空闲信号（见 maybeLoadOptionalDict）。
            Diagnostics.i(TAG, "可选词库: 已改为空闲时加载（息屏 / 键盘收起后 / 兜底超时）")
        }, "jinn-pinyin-preload").apply { isDaemon = true }.start()

        // 剪贴板历史：启用时监听系统剪贴板，按策略加密保存
        syncClipboardController()

        // 监听网络恢复：WiFi↔热点切换导致 IP 变化时主动重连
        registerNetwork()

    }

    /** 通过当前 InputConnection 粘贴文本（无效连接不崩溃）。返回是否成功提交。 */
    private fun pasteClipboardText(text: String): Boolean {
        // 采集侧的单条上限只拦新写入：库里可能有上限生效前留下的旧行（见 ClipboardStore.MAX_ITEM_BYTES
        // 的说明），那种量级直接 commitText 会让宿主卡住或提交失败 —— 在这里按同一上限拒收
        if (ClipboardStore.exceedsItemLimit(text, ClipboardPrefs.of(this).effectiveMaxItemBytes().toInt())) {
            Diagnostics.w(
                TAG,
                "粘贴: 单条超过 ${ClipboardPrefs.of(this).effectiveMaxItemBytes()} 字节上限，已跳过 len=${text.length}",
            )
            toast("内容过大，未粘贴")
            return false
        }
        // L-1474：单条字节闸挡不住「无断点长串」——≤268,435B 的 256KB 单行过闸后
        // commitText 交给宿主，最优断行把宿主与 IME 一起拖到 LMK 被杀。判据按「最长
        // 不可断片段」而非总字节：中文长文（逐字可断）/ 英文段落（词间空格）不受影响。
        // 必须排在 val connection 之前：pendingPasteText 唯一赋值点在下方（连接为空分支），
        // 过不了这道闸的串不会被暂存，flushPendingPaste 的裸 commitText 因此必已过闸。
        // 复用 toast() helper 与既有提示字面量，不新增任何用户可见中文。
        if (ClipboardStore.exceedsUnbreakableRun(text)) {
            Diagnostics.w(
                TAG,
                "粘贴: 最长不可断片段超过 ${ClipboardStore.PASTE_MAX_UNBREAKABLE_RUN_BYTES} 字节，已跳过 len=${text.length}",
            )
            toast("内容过大，未粘贴")
            return false
        }
        val connection = currentInputConnection
        if (connection == null) {
            // 剪贴板面板在前台时 IME 可能无有效连接：暂存，并主动唤起键盘，
            // 触发 onStartInputView → flushPendingPaste 自动提交。
            // 此处未真正提交，返回 false（剪贴板面板不关闭，用户可等待或返回）。
            Diagnostics.w(TAG, "粘贴: 当前无有效 InputConnection，暂存并唤起键盘")
            pendingPasteText = text
            // 单调时钟：墙钟回拨会让 age 变负、10s 时效闸永不触发（与翻译冷却同口径）
            pendingPasteAt = android.os.SystemClock.elapsedRealtime()
            // 锁定目标输入框：暂存只在「同一个输入框重新聚焦」时提交
            pendingPasteFieldKey = pendingPasteFieldKey(getCurrentInputEditorInfo())
            // 双端静默的修复：面板只拿到 false、IME 原先也没有任何反馈。
            // 不承诺落地（10s TTL 与会话边界都可能丢弃），只说明当前状态。
            toast("已暂存，正在等待输入框")
            // 不能只等 onStartInputView：autoShowKeyboard=false 时连唤起都不发，
            // 没有任何窗口/焦点事件会再派发 ⇒ 有界重投是唯一能落地的通道。
            schedulePasteRetry()
            // 自动唤起键盘关闭时不主动 requestShowSelf（即使调用了也会被
            // onShowInputRequested 拒绝并再次触发隐藏逻辑，这里直接不发起）。
            if (!prefs.autoShowKeyboard) {
                Diagnostics.i(TAG, "自动唤起键盘：关闭，暂存粘贴文本但不唤起 IME")
                return false
            }
            // requestShowSelf 是 API 28 才有的方法（minSdk 26）：低版本直接跳过，
            // 否则会抛 NoSuchMethodError，虽被 runCatching 兜住不崩溃，
            // 但功能静默失效且空 onFailure 违反「绝不静默吞异常」的底线。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { requestShowSelf(0) }.onFailure {
                    Diagnostics.w(TAG, "requestShowSelf 失败: ${it.message}")
                }
            } else {
                Diagnostics.i(TAG, "API < 28，不支持 requestShowSelf，跳过主动唤起")
            }
            return false
        }
        val ok = runCatching { connection.commitText(text, 1) }.getOrDefault(false)
        Diagnostics.i(TAG, "粘贴: len=${text.length} success=$ok")
        // 直接提交成功后必须消费同一份暂存票据，否则后续 onStartInputView 的 flush
        // 会把同一条再提交一次（用户看到「一次点击粘出两份」）。
        if (ok) clearPendingPaste("已直接提交", onlyIfText = text)
        // 失败提示统一由 IME 出：面板只拿到 true/false，分不清「连接为空 → 已暂存、重聚焦时
        // 自动提交」与「真提交失败」，在那里弹提示会与上面的「内容过大」叠成两条、也会冤枉暂存态
        if (!ok) {
            toast("粘贴失败")
        }
        return ok
    }

    /**
     * 内嵌剪贴板面板点击记录：直接用当前 InputConnection 粘贴。
     * 与 [pasteClipboardText] 同逻辑（连接失效时同样会暂存，等重聚焦再补投）。
     */
    private fun pasteClipboardTextInternal(text: String): Boolean {
        // 同 L-716：剪贴板面板里点条目同样改宿主文本
        if (translateInFlight) cancelTranslate(notify = true)
        return pasteClipboardText(text)
    }

    // ── 方向控制 + 文字拖选状态机 ──

    /** 拖选模式是否激活 */
    @Volatile
    private var selectionActive = false

    /** 拖选起始锚点（进入拖选时固定，绝不变），-1 表示未设置 */
    private var selectionAnchor = -1

    /** 拖选焦点（方向键控制的对象，独立于 Android 的 selectionStart/End） */
    private var selectionFocus = -1

    /**
     * 我们请求设置过的选区（`InputConnection.setSelection`，保留最近几次）。
     *
     * 只用于在 [onUpdateSelection] 里区分「这次变化是我们自己造的」与「宿主改的」，后者必须让拖选状态失效。
     * 用队列而不是单个值：回调可能**乱序投递**（见 [SelectionExpectations] 的 KDoc），
     * 单值会被后一次的回调消费掉、让前一次的回调被误判成外部变化。
     */
    private val selectionExpectations = SelectionExpectations()

    /**
     * 执行方向控制动作（通过当前 InputConnection）。
     *
     * 拖选状态机（关闭 ↔ 激活，唯一状态量是 [selectionActive]；键盘侧靠
     * [PinyinKeyboardView.setSelectionActive] 同步那半个状态）：
     *  - 点击中心 ●：未激活 → 固定当前光标为 Anchor 并激活；已激活 → 清除选区、
     *    退出拖选、光标停在 Focus 位置（不跳回 Anchor）
     *  - 激活时方向键/行首/行末：只移动 Focus，Anchor 固定不变，
     *    选区 = setSelection(min(Anchor,Focus), max(Anchor,Focus))
     *  - 到开头 / 到末尾：光标跳到全文两端（拖选激活时只搬 Focus）。
     *    复制 / 粘贴不在这里 —— 功能面板各有一个入口，方向面板腾出两格做全文跳转。
     */
    private fun executeDirection(action: PinyinKeyboardView.DirectionAction) {
        when (action) {
            PinyinKeyboardView.DirectionAction.TOGGLE_SELECTION -> toggleSelection()
            PinyinKeyboardView.DirectionAction.UP,
            PinyinKeyboardView.DirectionAction.DOWN,
            PinyinKeyboardView.DirectionAction.LEFT,
            PinyinKeyboardView.DirectionAction.RIGHT,
            PinyinKeyboardView.DirectionAction.LINE_START,
            PinyinKeyboardView.DirectionAction.LINE_END,
            PinyinKeyboardView.DirectionAction.DOC_START,
            PinyinKeyboardView.DirectionAction.DOC_END -> moveOrExtend(action)
        }
    }

    /**
     * 清空拖选状态（IME 侧 + 同步键盘侧）：复位 Anchor/Focus、清期望值、同步键盘侧图标。
     *
     * 所有退出拖选的路径共用这里：拖选状态机内的无效/失败分支、剪贴板面板与拖选模式关闭回调、
     * 宿主改动选区、会话边界。状态量分散在 IME 与键盘两侧，漏清任一侧会留下错位选区或错误图标。
     */
    private fun clearSelectionState() {
        selectionActive = false
        selectionAnchor = -1
        selectionFocus = -1
        selectionExpectations.clear()
        pinyinKeyboard?.setSelectionActive(false)
    }

    /**
     * 请求宿主移动光标 / 选区。
     *
     * `setSelection` 是**同步 Binder 调用**：连接在请求期间失效（宿主进程死亡、编辑器重建）会抛
     * DeadObjectException，未捕获时会从提交路径一路冒到主线程把 IME 进程带走（2026-10-01 复审 L-238）。
     * 失败与「宿主没接受」同路处理 —— 调用方（[moveCursorByOffset]）本来就要复核结果。
     */
    private fun applySelection(
        connection: android.view.inputmethod.InputConnection,
        start: Int,
        end: Int,
    ): Boolean {
        // 必须在 setSelection 之前登记期望：同进程或快响应宿主会在 setSelection 返回前同步触发
        // onUpdateSelection，晚登记会被误判成「宿主改动选区」并在按下第一下方向键时立刻退出拖选。
        selectionExpectations.note(start, end)
        val ok = runCatching { connection.setSelection(start, end) }
            .onFailure { Diagnostics.w(TAG, "选区/光标移动调用失败 ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (!ok) selectionExpectations.dropLast(start, end)
        return ok
    }

    /** 中心 ●/◉ 开关：切换拖选模式 */
    private fun toggleSelection() {
        val connection = currentInputConnection ?: return
        if (!selectionActive) {
            // 激活：固定当前光标位置为 Anchor，Focus 初始等于 Anchor
            val sel = currentSelectionRange(connection) ?: return
            selectionActive = true
            selectionAnchor = sel.start
            selectionFocus = sel.end
            Diagnostics.i(TAG, "拖选激活: Anchor=$selectionAnchor Focus=$selectionFocus")
        } else {
            // 结束拖选模式，但保留当前选区高亮不塌缩回光标
            selectionActive = false
            selectionAnchor = -1
            selectionFocus = -1
            selectionExpectations.clear()
            Diagnostics.i(TAG, "拖选结束: 保持当前选区")
        }
        pinyinKeyboard?.setSelectionActive(selectionActive)
    }

    /** 方向键 / 行首 / 行末：拖选激活时移动 Focus，否则普通光标移动 */
    private fun moveOrExtend(action: PinyinKeyboardView.DirectionAction) {
        val connection = currentInputConnection ?: return
        if (selectionActive) {
            extendSelection(connection, action)
        } else {
            moveCursor(connection, action)
        }
    }

    /**
     * 「到开头 / 到末尾」的目标绝对下标；其余动作返回 null。
     *
     * 不能按 [moveCursor] 那套「窗口内相对下标」算：长文档下 `range.text` 只是光标附近的窗口，
     * 全文两端常常落在窗口之外，`toWindowOffset` 会判为「不在窗口内」而放弃本次操作。
     *
     * 「到末尾」要先知道光标之后还有多少字 —— 这里给 [DOC_JUMP_MAX_CHARS] 设了上限：
     * 无上限的 `getTextAfterCursor` 在长文档下是一次跨进程大事务，会卡住主线程。超过上限的
     * 超长文本（十几万字以上）里这一键会停在上限处，与真正的末尾有差距。
     */
    private fun absoluteDocTarget(
        connection: android.view.inputmethod.InputConnection,
        action: PinyinKeyboardView.DirectionAction,
        range: SelectionRange,
    ): Int? = when (action) {
        PinyinKeyboardView.DirectionAction.DOC_START -> 0
        PinyinKeyboardView.DirectionAction.DOC_END -> {
            val after = runCatching { connection.getTextAfterCursor(DOC_JUMP_MAX_CHARS, 0) }.getOrNull()
            if (after == null) {
                Diagnostics.w(TAG, "到末尾: 读不到光标之后的文本")
                null
            } else {
                // 超长文档里「到末尾」只能读到上限（L-1108）：界面无法再给可见反馈，
                // 至少留一条 W，用户报「复制不全」时能从诊断包里认出是这个上限
                if (after.length >= DOC_JUMP_MAX_CHARS) {
                    Diagnostics.w(TAG, "到末尾: 文档尾部超过单次读取上限 $DOC_JUMP_MAX_CHARS 字符，停在可确认的位置")
                }
                range.end + after.length
            }
        }
        else -> null
    }

    /**
     * 普通光标模式：只通过 InputConnection.setSelection 移动文本光标。
     *
     * 绝不发送 DPAD / MOVE_HOME / MOVE_END KeyEvent，那些会触发
     * 目标 APP 的 View Focus Navigation（按钮/输入框/控件获得焦点）。
     * 正确行为：读取当前光标位置，计算新位置，setSelection 更新光标，
     * View Focus 保持不变。
     */
    private fun moveCursor(connection: android.view.inputmethod.InputConnection, action: PinyinKeyboardView.DirectionAction) {
        val range = currentSelectionRange(connection) ?: return
        // 「到开头 / 到末尾」是全文端点，可能落在文本窗口之外（见 [absoluteDocTarget]）：
        // 先按绝对下标处理掉，其余动作才走下面那套窗口内相对下标
        val jump = absoluteDocTarget(connection, action, range)
        if (jump != null) {
            if (applySelection(connection, jump, jump)) {
                Diagnostics.i(TAG, "光标移动: 全文端点 → $jump")
            } else {
                Diagnostics.w(TAG, "光标移动: 宿主未接受（目标 $jump）")
            }
            return
        }
        // 全程按窗口内下标算，最后再加回 startOffset 交给宿主：selectionStart/End 是全文
        // 绝对下标，而 range.text 可能只是光标附近的窗口（见 [currentSelectionRange]）。
        val cursor = range.start - range.startOffset
        if (action == PinyinKeyboardView.DirectionAction.LINE_START ||
            action == PinyinKeyboardView.DirectionAction.LINE_END
        ) {
            val anchorAbs = if (action == PinyinKeyboardView.DirectionAction.LINE_START) range.start else range.end
            val anchorRel = (anchorAbs - range.startOffset).coerceIn(0, range.textLength)
            val newPos = resolveLineBoundary(connection, action, anchorAbs, anchorRel, range)
            if (newPos != anchorAbs) {
                if (applySelection(connection, newPos, newPos)) {
                    Diagnostics.i(TAG, "光标移动: 行端点 $anchorAbs → $newPos（offset=${range.startOffset}）")
                } else {
                    Diagnostics.w(TAG, "光标移动: 宿主未接受（目标 $newPos）")
                }
            }
            return
        }
        val newRel = when (action) {
            // 与拖选同一套口径（L-120）：左右必须按**码点**走。此前这里另抄了一份 `±1`，
            // 遇 emoji（代理对）会停在字符中间，光标处输入就把一个 emoji 撕成两半。
            PinyinKeyboardView.DirectionAction.LEFT -> TextSelection.stepByCodePoint(range.text, cursor, -1)
            PinyinKeyboardView.DirectionAction.RIGHT -> TextSelection.stepByCodePoint(range.text, cursor, +1)
            PinyinKeyboardView.DirectionAction.UP -> TextSelection.moveLine(range.text, cursor, up = true)
            PinyinKeyboardView.DirectionAction.DOWN -> TextSelection.moveLine(range.text, cursor, up = false)
            else -> cursor
        }
        if (newRel != cursor) {
            val newPos = newRel + range.startOffset
            // 按返回值决定说什么：宿主没接受还报「光标移动」就是假日志（2026-10-01，L-242）
            if (applySelection(connection, newPos, newPos)) {
                Diagnostics.i(TAG, "光标移动: 窗口内 $cursor → $newRel（offset=${range.startOffset}）")
            } else {
                Diagnostics.w(TAG, "光标移动: 宿主未接受（目标 $newPos）")
            }
        }
    }

    /**
     * 计算行首/行末绝对下标：短文档及换行落在窗口内时零额外 IPC；
     * 命中窗口边缘时补读光标前/后文本以定位真实行端点（受 [DOC_JUMP_MAX_CHARS] 保护）。
     */
    private fun resolveLineBoundary(
        connection: android.view.inputmethod.InputConnection,
        action: PinyinKeyboardView.DirectionAction,
        cursorAbs: Int,
        windowRel: Int,
        range: SelectionRange,
    ): Int = when (action) {
        PinyinKeyboardView.DirectionAction.LINE_START -> {
            val rel = TextSelection.lineStart(range.text, windowRel)
            if (rel > 0 || range.startOffset <= 0) {
                rel + range.startOffset
            } else {
                val before = runCatching { connection.getTextBeforeCursor(DOC_JUMP_MAX_CHARS, 0) }.getOrNull()
                if (before == null) {
                    Diagnostics.w(TAG, "行首: 读不到光标之前的文本，停在窗口起点")
                    range.startOffset
                } else {
                    if (before.length >= DOC_JUMP_MAX_CHARS && before.lastIndexOf('\n') < 0) {
                        Diagnostics.w(TAG, "行首: 当前行前方超过单次读取上限 $DOC_JUMP_MAX_CHARS 字符，停在可确认的位置")
                    }
                    TextSelection.lineStartFromBefore(cursorAbs, before)
                }
            }
        }
        PinyinKeyboardView.DirectionAction.LINE_END -> {
            val rel = TextSelection.lineEnd(range.text, windowRel)
            if (rel < range.textLength) {
                rel + range.startOffset
            } else {
                val after = runCatching { connection.getTextAfterCursor(DOC_JUMP_MAX_CHARS, 0) }.getOrNull()
                if (after == null) {
                    Diagnostics.w(TAG, "行末: 读不到光标之后的文本，停在窗口末尾")
                    rel + range.startOffset
                } else {
                    if (after.length >= DOC_JUMP_MAX_CHARS && after.indexOf('\n') < 0) {
                        Diagnostics.w(TAG, "行末: 当前行后方超过单次读取上限 $DOC_JUMP_MAX_CHARS 字符，停在可确认的位置")
                    }
                    TextSelection.lineEndFromAfter(cursorAbs, after)
                }
            }
        }
        else -> cursorAbs
    }

    /**
     * 拖选扩展：只移动 Focus，Anchor 固定不变。
     * 选区始终 = setSelection(min(Anchor,Focus), max(Anchor,Focus))，
     * 不依赖 Android 当前的 selectionStart/End（避免归一化导致 Anchor/Focus 漂移）。
     * 行首/行末把 Focus 跳到行首/行末；上/下按行移动并保持列位置。
     */
    private fun extendSelection(connection: android.view.inputmethod.InputConnection, action: PinyinKeyboardView.DirectionAction) {
        val range = currentSelectionRange(connection) ?: return
        // Anchor/Focus 必须都已建立：任一为负（键盘侧在 IME 未记 Anchor 时置了拖选态）
        // 会让下面的归一化算出负下标，而宿主 Editable 收到越界的 setSelection 会抛异常。
        if (selectionAnchor < 0 || selectionFocus < 0) {
            Diagnostics.w(TAG, "拖选扩展: Anchor/Focus 无效（$selectionAnchor/$selectionFocus），退出拖选")
            clearSelectionState()
            return
        }
        // 「到开头 / 到末尾」同样走绝对下标：Focus 搬到全文两端，Anchor 不动（见 [absoluteDocTarget]）
        val jump = absoluteDocTarget(connection, action, range)
        if (jump != null) {
            selectionFocus = jump
            val (jumpStart, jumpEnd) = TextSelection.normalizedSelection(selectionAnchor, selectionFocus)
            if (applySelection(connection, jumpStart, jumpEnd)) {
                Diagnostics.i(TAG, "拖选扩展: 全文端点 → Focus=$jump 选区[$jumpStart,$jumpEnd]")
            } else {
                Diagnostics.w(TAG, "拖选扩展: 宿主未接受（选区[$jumpStart,$jumpEnd]），退出拖选")
                clearSelectionState()
            }
            return
        }
        // 与 [moveCursor] 同一套坐标：端点先换算到窗口内，算完再加回 startOffset
        val focusRel = TextSelection.toWindowOffset(selectionFocus, range.startOffset, range.textLength)
        val anchorRel = TextSelection.toWindowOffset(selectionAnchor, range.startOffset, range.textLength)
        if (focusRel == null || anchorRel == null) {
            Diagnostics.w(TAG, "拖选端点不在当前文本窗口内（offset=${range.startOffset}），退出拖选")
            clearSelectionState()
            return
        }
        val textRange = TextSelection.Range(anchorRel, focusRel, range.textLength, range.text)
        val newFocusRel = TextSelection.nextFocus(textRange, focusRel, action)
        selectionFocus = when {
            action == PinyinKeyboardView.DirectionAction.LINE_START &&
                newFocusRel == 0 && range.startOffset > 0 && selectionFocus <= selectionAnchor ->
                resolveLineBoundary(connection, action, selectionFocus, focusRel, range)
            action == PinyinKeyboardView.DirectionAction.LINE_END &&
                newFocusRel == range.textLength && selectionFocus >= selectionAnchor ->
                resolveLineBoundary(connection, action, selectionFocus, focusRel, range)
            else -> newFocusRel + range.startOffset
        }
        // Anchor 固定，Focus 可移动：选区两端取 min/max
        val (start, end) = TextSelection.normalizedSelection(selectionAnchor, selectionFocus)
        if (applySelection(connection, start, end)) {
            Diagnostics.i(TAG, "拖选扩展: Anchor=${selectionAnchor} Focus=$selectionFocus → 选区[$start,$end]")
        } else {
            // 宿主没接受就别再维持拖选状态：Anchor 与实际选区已经脱钩（2026-10-01，L-242）
            Diagnostics.w(TAG, "拖选扩展: 宿主未接受（选区[$start,$end]），退出拖选")
            clearSelectionState()
        }
    }

    /**
     * 读取当前选区范围（未选中时 start == end == 光标位置）。
     *
     * 两类下标必须分清：`selectionStart/End` 是全文绝对下标，而 `text` 在长文档下可能
     * 只是光标附近的一段窗口（`startOffset` 是它在全文里的起点）。端点落在窗口之外时无从
     * 计算，返回 null 让调用方放弃本次操作。旧实现直接拿绝对下标去索引窗口文本，
     * 行移动 / 行首行末会算出无关位置，甚至把光标挪到「窗口长度」那个绝对下标上。
     */
    private fun currentSelectionRange(connection: android.view.inputmethod.InputConnection): SelectionRange? {
        // 同步 Binder 调用可能抛（与 readTextBeforeCursor 同源，2026-09-30）：这里是编辑键
        // （全选 / 复制 / 拖选）与「译文提交前的选区检查」的公共入口，异常未捕获会崩 IME 进程。
        // null 有**多种成因**（2026-10-01 复审 L-230）：宿主不支持 `getExtractedText`、
        // 大文档下抛事务异常、选区下标未知（负值）或落在文本窗口之外。
        // 「无选区」是 start == end，不是 null。调用方必须区分对待 ——
        // 编辑键（全选 / 复制）按「无选区」处理无碍，译文提交绝不能（fail-closed）。
        val extracted = runCatching {
            // 与读取路径同口径设 hintMaxChars（2026-10-01，L-263）：空构造意味着不限长，
            // 长文档下每次选区探测都会让宿主回包整篇窗口、落在主线程；事务过大时抛异常被吞成
            // null，又会落进「按无选区放行」那条路。这里只要位置，给个明确上限即可。
            connection.getExtractedText(
                android.view.inputmethod.ExtractedTextRequest().apply {
                    hintMaxChars = TranslationText.MAX_READ_CHARS
                },
                0,
            )
        }.getOrNull() ?: return null
        if (extracted.selectionStart < 0 || extracted.selectionEnd < 0) return null
        val start = extracted.selectionStart.coerceAtLeast(0)
        val end = extracted.selectionEnd.coerceAtLeast(start)
        val text = extracted.text?.toString().orEmpty()
        val startOffset = extracted.startOffset.coerceAtLeast(0)
        if (TextSelection.toWindowOffset(start, startOffset, text.length) == null ||
            TextSelection.toWindowOffset(end, startOffset, text.length) == null
        ) {
            Diagnostics.w(
                TAG,
                "光标/选区不在当前文本窗口内（offset=$startOffset len=${text.length} sel=[$start,$end]），跳过本次操作",
            )
            return null
        }
        return SelectionRange(start, end, text.length, text, startOffset)
    }

    /**
     * 「选区已经读过」的标记（2026-10-01，L-325）。
     *
     * 光用 `SelectionRange?` 表达不了「读过、结论是无法确定」—— 传 null 会被 `?:` 当成「没读过」而重读
     * 一次，而 `currentSelectionRange` 恒返回 null 的宿主（WebView 类）**每次**都是这个结果，
     * 正是 L-315 最想省下读取的那一类。包一层就能把两种含义分开。
     */
    private class SelectionProbe(val range: SelectionRange?)

    private enum class AppendCheck { OK, SELECTION_PRESENT, HOST_UNREADABLE }

    /**
     * 「此刻能否安全追加译文」的判据。
     *
     * 与 [currentSelectionRange] 的差别在取不到精确选区时怎么取舍：那个函数只有
     * `getExtractedText` 一条路径，而 WebView 类宿主（Via / 系统浏览器内核的搜索框）对它恒返回
     * null —— 据此整体拒绝会让翻译在这些宿主上**完全不生效**，用户看到的只是「点了没反应」。
     *
     * 判据分两层：
     * - `getExtractedText` 成功 ⇒ 以它的 start/end 为准（最准）；start != end 即有选区；
     * - 取不到 ⇒ 用 `getSelectedText` 问「有没有选中内容」：非空 = 有选区（拒绝追加），
     *    明确为空 = 放行，抛异常 = 问不出来（[AppendCheck.HOST_UNREADABLE]，不给结论）。
     *
     * 放宽的代价由提交路径兜住：[appendTranslation] 仍逐字比对请求时刻的原文，用户在请求期间
     * 选择内容会改变 `getTextBeforeCursor` 的读数并失配，结果被丢弃而不是覆盖选中文本。
     */
    private fun canAppendTranslation(
        connection: android.view.inputmethod.InputConnection,
        known: SelectionProbe? = null,
    ): AppendCheck {
        // [known] 由调用方传入时直接用 —— 同一次点击里 `readSelectedText` 刚读过同一份事实，
        // 再读一遍等于白付一次整窗口的 `getExtractedText`（最多 10 万字符，2026-10-01 修复 L-315）。
        // ⚠ 判的必须是 `known` **本身**、不是 `known?.range`（2026-10-01，L-325）：后者在
        // 「读过、但结论是无法确定」时会退化成「没读过」又去读一次 —— 恰好是 WebView 类宿主。
        val range = if (known != null) known.range else currentSelectionRange(connection)
        if (range != null) {
            return if (range.start == range.end) AppendCheck.OK else AppendCheck.SELECTION_PRESENT
        }
        val selected = runCatching { connection.getSelectedText(0)?.toString() }.getOrElse {
            // **抛异常 ≠ 没有选区**（2026-10-01，L-262）：宿主没实现该 API、或文档过大导致
            // 事务异常，都会走到这里。此前一律放行，于是「宿主有实时选区但两个 API 都不报」时，
            // 提交前的原文比对会通过（选区全程没动），`commitText` 按替换语义删掉用户选中的文本。
            // 现在按危险处理 —— 只有明确返回空才算「确实没有选中内容」。
            Diagnostics.w(TAG, "翻译: getSelectedText 抛异常，无法确认选区，拒绝追加")
            return AppendCheck.HOST_UNREADABLE
        }
        // ⚠ `null` **不能**当成「问不出来」（2026-10-03 纠正当日早先的一处过度保守）：
        // `getSelectedText` 的官方契约是「返回选中文本；没有选区时返回 null」，而走到这里的
        // 都是「拿不到精确选区」的宿主（WebView 类）—— 按本段的注释，这类宿主每次翻译都会走到这里。
        // 若把 null 判成不可确认，它们上面的默认档（appendOffset = 0）会被 100% 拒绝：
        // 那是把「可用」改成「不可用」。真正的危险面（有选区 + appendOffset > 0）在发请求前
        // 已被 ②.b 的闸拒掉，这里只需按「无选区」放行 —— 提交前仍有逐字比对兜底。
        if (selected != null && selected.isNotEmpty()) {
            Diagnostics.w(TAG, "翻译: 宿主不提供精确选区，但 getSelectedText 报有选中内容，拒绝追加")
            return AppendCheck.SELECTION_PRESENT
        }
        if (selected == null) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "翻译: getSelectedText 返回 null（官方契约 = 无选区），按「无选区」放行")
        }
        // 正常路径（WebView 类宿主每次翻译都会走到这里），用 V 级，别把诊断包的 W 段占满
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "翻译: 宿主不提供精确选区，按「无选区」放行（提交时仍逐字比对原文）")
        return AppendCheck.OK
    }

    /**
     * 读当前选中的文本。
     *
     * 三态：**null** = 宿主读不到（调用方按「读不到」处理）；空串 = 确实没有选中内容；
     * 非空 = 选中的那一段。
     *
     * 精确选区可用时直接从窗口文本里切 —— `getSelectedText` 在部分宿主上只对 URI / 富文本有实现，
     * 拿它当唯一来源会对普通文本框漏判；两者都取不到才返回 null。
     */
    private fun readSelectedText(
        connection: android.view.inputmethod.InputConnection,
        known: SelectionProbe? = null,
    ): String? {
        val range = if (known != null) known.range else currentSelectionRange(connection)
        if (range != null) {
            if (range.start >= range.end) return ""
            val s = TextSelection.toWindowOffset(range.start, range.startOffset, range.text.length)
                ?: return null
            val e = TextSelection.toWindowOffset(range.end, range.startOffset, range.text.length)
                ?: return null
            return range.text.substring(s, e.coerceIn(s, range.text.length))
        }
        return runCatching { connection.getSelectedText(0)?.toString() ?: "" }.getOrNull()
    }

    /**
     * 搜索态的「作用于宿主」面板动作一律拒绝（纵深防御）。
     *
     * 主守卫在 `PinyinKeyboardView.renderFunctionPanel`：搜索态候选栏只渲染「退出搜索」，
     * 全选/复制/方向/粘贴都不出现。这里再挡一道，保证任何将来新增的调用路径
     * （无障碍、外部触发、新的面板入口）都不会让它们落到宿主输入框上 ，
     * 搜索态下 26 键只作用于搜索框，面板动作必须一致。
     */
    private fun rejectedBySearchPanel(action: String): Boolean {
        if (pinyinKeyboard?.isSearchActive() != true) return false
        Diagnostics.w(TAG, "搜索态下忽略「$action」（避免作用于宿主输入框）")
        return true
    }

    /** 复制选中文字到系统剪贴板（保持选区与拖选模式） */
    private fun copySelection() {
        val connection = currentInputConnection ?: return
        // 选区来源与翻译链路同源：currentSelectionRange 主路径 + getSelectedText 兜底。
        // 只读 currentSelectionRange 时，WebView 类宿主（Via / 系统浏览器内核的搜索框）
        // 对它恒返回 null ⇒ 有选区也复制不到，与「同一选区能翻译」形成不对称。
        // 三态：null = 读不到/越界，"" = 无选中；两者一律早退。
        // ⚠ 空串也必须早退：写空串进剪贴板会清空用户剪贴板，比不复制更糟。
        val sel = readSelectedText(connection)
        if (sel.isNullOrEmpty()) {
            Diagnostics.w(TAG, "复制: 无选中文字")
            return
        }
        // 与粘贴链路同款的单条上限闸（2026-10-02，L-406）：这是编辑键里**唯一**写系统剪贴板的
        // 地方，此前既无尺寸闸也无兜底 —— 选中整篇长文时 `setPrimaryClip` 会把整段塞进 Binder
        // 事务（宿主与监听器还要各读一遍），超限即抛异常、直接崩 IME 进程。
        if (ClipboardStore.exceedsItemLimit(sel, ClipboardPrefs.of(this).effectiveMaxItemBytes().toInt())) {
            Diagnostics.w(TAG, "复制: 选区超过单条上限，未复制 len=${sel.length}")
            toast(TEXT_COPY_TOO_LONG)
            return
        }
        val clip = android.content.ClipData.newPlainText("jinn_selection", sel)
        // 密码框 / 声明「不要个性化学习」的框：照常复制，但给剪贴板打敏感标记 ——
        // 否则口令明文进系统剪贴板预览，并被 ClipboardController 的监听落进历史。
        // 按复制这一刻的 EditorInfo 现跑（会话缓存可能滞后，口径同 startTranslate）。
        val field = currentInputEditorInfo
        val sensitive = InputFieldPrivacy.marksCopySensitive(field?.inputType, field?.imeOptions ?: 0)
        if (sensitive) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(InputFieldPrivacy.CLIP_EXTRA_IS_SENSITIVE, true)
            }
        }
        runCatching { clipboardManager.setPrimaryClip(clip) }
            .onFailure {
                Diagnostics.w(TAG, "复制失败: ${it.javaClass.simpleName}")
                // 用户按了「复制」不能毫无反应（2026-10-02，L-439）：与「超长」那条提示同款，
                // 与粘贴侧的分层提示口径一致
                toast(TEXT_COPY_FAILED)
            }
        // 不再手动入库：setPrimaryClip 会触发 ClipboardController 的剪贴板监听，
        // 由它统一保存。此前这里也写一次库，导致同一条内容 upsert 两次，
        // 且手动传入的 sourceAppName（「本输入法」）会被监听路径按包名推断的值覆盖。
        // 统一入口后，分类逻辑只存在于 ClipboardStore.save 一处。
        Diagnostics.i(TAG, "复制: 选中 ${sel.length} 字 敏感=$sensitive（保持选区与拖选模式）")
    }

    /**
     * 粘贴（功能面板「粘贴」键）：有选区替换，无选区在光标处插入。
     *
     * 内容优先取剪贴板历史的最新一条（需求：历史非空就必须粘出最新一条，
     * 不许「点了粘贴没反应」；例外只有两种，且都必须有提示 —— 历史为空、最新一条是图片而
     * 当前输入框收不了图）。系统剪贴板只在历史为空时兜底（关掉采集 / 历史刚被清空）。
     *
     * 查询与解密在后台线程，提交回到主线程，最终一律经 [pasteClipboardText] 收口
     * （单条上限闸 + `runCatching` 包 `commitText`）。
     */
    private fun pasteClipboard() {
        // 同 L-716：粘贴改宿主文本 ⇒ 在途译文必然作废（面板条目粘贴走 pasteClipboardTextInternal）
        if (translateInFlight) cancelTranslate(notify = true)
        val tid = Diagnostics.traceId("PASTE")
        // 发起时刻锁定目标输入框与查询代际：查库在后台，回投时 currentInputConnection 可能已指向别的框
        val fieldKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
        val gen = ++pasteGeneration
        BackgroundIo.run {
            // 最新在前；图片行与文本行在同一序列里，解密失败的行由 readItem 跳过。
            // 一次最多扫 HISTORY_PASTE_SCAN 行：正常情况头一行就是可读的最新条。
            val queried = runCatching {
                val db = ClipboardDb.get(this)
                db.count() to db.recentPageAfter(null, HISTORY_PASTE_SCAN).items.firstOrNull()
            }
            ui.post {
                // 代际闸必须覆盖**全部**分支：原先只放在「有内容可提交」那一支里，
                // 历史为空时连点两次会各走一次 pasteSystemClipboard ⇒ 粘出两份。
                if (gen != pasteGeneration) {
                    Diagnostics.i(TAG, "[$tid] 粘贴: 已有更新的查询，丢弃本次结果")
                    return@post
                }
                queried.onSuccess { (total, latest) ->
                    // 身份闸覆盖全部「可能提交内容」的分支（含历史为空走系统剪贴板兜底），
                    // 但查询失败分支不需要它 —— 那条只弹提示，不涉及把内容写进哪个框。
                    val now = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
                    if (fieldKey != null && now != null && fieldKey != now) {
                        Diagnostics.w(TAG, "[$tid] 粘贴: 输入框已切换，丢弃本次结果")
                        toast(TEXT_PASTE_FIELD_CHANGED)
                        return@onSuccess
                    }
                    when {
                        latest != null -> {
                            Diagnostics.i(
                                TAG,
                                "[$tid] 粘贴: 取历史最新一条 id=${latest.id} 图片=${latest.image != null}",
                            )
                            // 宿主收不了图时 pasteClipboardImage 会走系统剪贴板兜底并提示（有反馈，不算无反应）
                            if (latest.image != null) pasteClipboardImage(latest)
                            else pasteClipboardText(latest.content)
                        }
                        // 历史为空：系统剪贴板里可能还有别的应用刚复制的内容（采集关闭时只有这一条路）
                        total <= 0 -> pasteSystemClipboard(tid)
                        // 有行但一条都读不出（密钥失效 / 数据损坏）：如实说，别让用户以为键坏了
                        else -> {
                            Diagnostics.w(TAG, "[$tid] 粘贴: 历史有 $total 行但没有可读条目")
                            toast(TEXT_PASTE_HISTORY_UNREADABLE)
                        }
                    }
                }.onFailure { e ->
                    // 查询失败不能静默（否则就是「点了没反应」）：说清原因，让用户能重试
                    Diagnostics.e(TAG, "[$tid] 粘贴: 读取剪贴板历史失败", e)
                    toast(TEXT_PASTE_HISTORY_FAILED)
                }
            }
        }
    }

    /**
     * 系统剪贴板兜底通道（历史为空时的唯一路径）。
     *
     * 内容来自**系统剪贴板**（别的应用复制过来的整篇文档可能几 MB），必须与剪贴板面板
     * 走同一条实现：单条上限闸 + `runCatching` 包住 `commitText`。裸提交会撞 Binder
     * 事务上限抛 `TransactionTooLargeException`（本项目 2026-09-16 已在同类链路上实测过），
     * 未捕获时直接崩掉整个 IME 进程。
     */
    private fun pasteSystemClipboard(tid: String) {
        val clip = clipboardManager.primaryClip
        // 0 条目守卫不能省：`ClipData(label, mimeTypes, emptyArray())` 是合法构造（部分应用与
        // 厂商定制会写出来），`getItemAt(0)` 会抛 IndexOutOfBoundsException，而这里不在任何
        // runCatching 内 —— 异常落在主线程点击回调上会崩掉整个 IME 进程。
        // 与 ClipboardController.extractAndSave 的守卫同一口径。
        if ((clip?.itemCount ?: 0) == 0) {
            Diagnostics.w(TAG, "[$tid] 粘贴: 剪贴板无条目（itemCount=0）")
            toast(TEXT_PASTE_HISTORY_EMPTY)
            return
        }
        // 与采集侧**共用**取文入口：URI 档带字节预算 + MIME 三态判定 + 失败日志（BUG.md L-177 / L-178）。
        // 并且必须带时间预算：粘贴要在主线程上拿到正文（`commitText` 要用当前 InputConnection），
        // 字节预算管不住「慢 provider」——一次 IPC 读 256KB 也能拖出 ANR。
        val result = ClipboardStore.itemTextResult(
            clip!!.getItemAt(0),
            this,
            deadlineNanos = System.nanoTime() + ClipboardStore.PASTE_READ_BUDGET_MS * 1_000_000L,
        )
        // 失败**分层**给提示（BUG.md L-183）：先前四种失败都落进「剪贴板为空」，
        // 用户按了没反应、日志还说「空」；「内容过大，未粘贴」这句原先由 pasteClipboardText 弹出，
        // 但读入即止之后那一步已经到不了 —— 必须在这里补回来。
        val text = when (result) {
            is ClipboardStore.ItemText.Ok -> result.text
            ClipboardStore.ItemText.TooLarge -> {
                Diagnostics.w(TAG, "[$tid] 粘贴: 单条超过 ${ClipboardPrefs.of(this).effectiveMaxItemBytes()} 字节上限，读入即止")
                toast("内容过大，未粘贴")
                return
            }
            ClipboardStore.ItemText.NotTextual -> {
                Diagnostics.w(TAG, "[$tid] 粘贴: 剪贴板不是文本内容（未读流或解码像二进制）")
                toast("剪贴板不是文本内容")
                return
            }
            ClipboardStore.ItemText.TimedOut -> {
                Diagnostics.w(TAG, "[$tid] 粘贴: 读取剪贴板超时（预算 ${ClipboardStore.PASTE_READ_BUDGET_MS}ms）")
                toast("读取剪贴板超时")
                return
            }
            ClipboardStore.ItemText.Failed -> {
                Diagnostics.w(TAG, "[$tid] 粘贴: 读不到剪贴板内容（打不开流或读失败）")
                toast("读不到剪贴板内容")
                return
            }
        }
        if (text.isEmpty()) {
            Diagnostics.w(TAG, "[$tid] 粘贴: 剪贴板为空")
            toast(TEXT_PASTE_HISTORY_EMPTY)
            return
        }
        pasteClipboardText(text)
    }

    /** 提示（粘贴失败的几种原因要让人看见；文案在代码里下发，与文件内既有 Toast 写法一致） */
    private fun toast(msg: String) {
        // 包一层：窗口切换瞬间弹 toast，个别 ROM 会抛 BadTokenException。取消 / 超时提示
        // 挂到了 6 处生命周期回调与看门狗路径上（原先只有粘贴失败等少数几处），不包的话异常会
        // 冒到主线程 —— 而其中一处正在 `finishTranslate()` 之前，会把按钮态与在途标志一起带歪
        // （2026-10-03，L-686；同文件另一处 Toast 早已这样包）。
        runCatching { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show() }
            .onFailure { Diagnostics.w(TAG, "toast 失败: ${it.javaClass.simpleName}") }
    }

    /**
     * `getExtractedText` 的结果。
     *
     * 两类下标：`start`/`end` 是全文绝对下标（宿主给的就是这个），而 `text` 可能只是
     * 光标附近的一段窗口、`startOffset` 是它在全文里的起点，拿 `text` 算行移动前必须
     * 先减 `startOffset`，算完再加回去（见 [moveCursor] / [extendSelection]）。
     * `textLength` 是窗口长度（窗口内的上界），不是全文长度。
     */
    private data class SelectionRange(
        val start: Int,
        val end: Int,
        val textLength: Int,
        val text: String,
        val startOffset: Int,
    )

    /** 系统剪贴板 */
    private val clipboardManager by lazy {
        getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    }

    /**
     * 本会话宿主是否声明可接收图片（视图重建后重放用，判据见 [applyHostImageCapability]）。
     *
     * 与 [suppressLearningForSession] 同款理由：能力标记在视图上是字段，而视图重建
     * （换肤 / 反馈开关 / 符号布局变更）会换掉整棵树 ⇒ 必须由 IME 侧重放，否则「图库」
     * 键会在重建后的本会话剩余时间里消失（L-998）。
     */
    private var hostImageCapableForSession = false

    /** 本次输入会话里宿主声明的具体图片类型（[GalleryInsert.acceptsMime] 用；未声明/不支持为 null） */
    private var hostImageMimeTypes: Array<String>? = null

    /**
     * 功能面板「粘贴」的查询代际：只认最后一次点击的后台结果。
     *
     * 连点时旧结果不能补投（会粘出两份），IME 销毁后回投的任务也必须作废；[onDestroy] 递增一次。
     */
    @Volatile
    private var pasteGeneration = 0

    /**
     * 图库快贴：按宿主声明决定键盘上「图库」入口的显隐。
     *
     * `EditorInfo.contentMimeTypes` 里声明了图片类型（以 `image/` 开头，或全通配）才显示入口 —— 实测这是
     * **必要**条件：QQ / TIM / 抖音评论 / QQ 邮箱 / Obsidian 声明为空且拒收，露入口只会白点；
     * 声明了也未必可用（DeepSeek、闲鱼会「假成功」），但那种情况用户没有损失、只是没反应。
     * 声明逐输入框变化（微信进聊天页时先出现一个不声明的框），所以每次输入会话都要重判。
     */
    private fun applyHostImageCapability(info: EditorInfo?) {
        val mimes = info?.let { androidx.core.view.inputmethod.EditorInfoCompat.getContentMimeTypes(it) }
        // 声明列表本身要留到提交时刻：只压成一个布尔就丢了「宿主到底收哪几种」，
        // 图上不去时既说不清原因也给不出提示（BUG.md L-1058）
        val capable = GalleryInsert.canHostAccept(mimes)
        hostImageMimeTypes = if (capable) mimes else null
        hostImageCapableForSession = capable
        pinyinKeyboard?.setHostImageCapable(capable)
    }

    /**
     * 落待插入图片：选图页（[GalleryPickActivity]）先复制进 cache；键盘面板只回 URI，由本文件经
     * [GalleryInsert] 复制进 cache，两者都排进队列，回到本会话时**按顺序全部**提交给宿主（L-1041：连点两张不再丢一张）。
     *
     * 时机与 [flushPendingPaste] 同款：从选图页回来必定新起一次输入会话，在
     * `onStartInputView` 调用即可；面板点图那条路另有一次即时调用。无连接时直接丢弃 ——
     * 入口已按声明显隐，这里是兜底，且队里每一张都带 60s 有效期，过期图片不会插到无关输入框。
     */
    private fun flushPendingGalleryImage() {
        // 一次 flush 要把队列里排着的每一张都落下去（L-1041）：桥改成队列后，连点两张的第二下
        // 那次 `ui.post` 可能落在队已排空之后，只靠单次取用仍会漏掉一张
        var expiredNotified = false
        while (true) {
            val picked = when (val take = GalleryInsert.takePending()) {
                GalleryInsert.TakeResult.None -> return
                GalleryInsert.TakeResult.Expired -> {
                    // 过期此前不留任何痕迹，诊断包里分不清「没选图」与「选了但过期」（L-1014）
                    Diagnostics.w(TAG, "图库快贴：待插入图片已过期，丢弃")
                    // 界面同样要有一句：选完图停了 60s 再回来，什么都不提示会被当成「选图没生效」。
                    // 复用既有「图片已失效」，一次 flush 只提示一次（连丢几张别刷屏）。
                    if (!expiredNotified) {
                        expiredNotified = true
                        toast(TEXT_GALLERY_GONE)
                    }
                    // 队首过期只代表这一张该丢：继续看下一张，别把后面那张也一起咽掉
                    continue
                }
                is GalleryInsert.TakeResult.Ready -> take.picked
            }
            // 选图期间前台可能被切换：输入框换了就不插。标识取包名 / fieldId / inputType / imeOptions
            // 四项静态属性（见 [GalleryInsert.galleryFieldKeyOf]）—— hint 参与过标识，但它随输入状态变、
            // 会把同一个输入框误判成换了框，已移除；会话级因此仍分不出（取舍见 L-1013）。
            // 图落到别的应用或别的会话都不只是「插错地方」：落在收到即发出的宿主（Telegram 类）等于替用户把图发了出去。
            // 任一侧取不到标识时放行，不因缺信息丢掉用户的一次选择。
            val current = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
            if (picked.hostKey != null && current != null && picked.hostKey != current) {
                Diagnostics.w(TAG, "图库快贴：输入框已变更（发起=${picked.hostKey} 当前=$current），丢弃待插入图片")
                // 同批剩下的几张也属于那个旧输入框：一并丢掉，免得它们等下一次 flush 落到新框里
                val dropped = GalleryInsert.clearPending()
                // 这一张也从未提交给宿主：不留明文（上面 clearPending 只清队列里剩下的）
                picked.file.delete()
                if (dropped > 0) Diagnostics.w(TAG, "图库快贴：同批剩余 $dropped 张一并丢弃")
                // ⚠ 这行与上一行是**并列**关系（不在 `if (dropped > 0)` 里）：字段变了就要告诉用户一句，
                // 与「同批丢了几张」无关。原先缩进少一级，读起来像挂在上面那个单行 if 下面
                // （lint 报 Suspicious indentation，2026-10-22 只调整缩进，逻辑一字未动）
                toast(TEXT_GALLERY_FIELD_CHANGED)
                return
            }
            // 类型不在宿主声明里的（宿主只收 png 却选了 WebP）不必等它拒收：直接说清原因，
            // 否则图上不去而界面零反馈、诊断包只剩一行「未接受」（BUG.md L-1058）
            if (!GalleryInsert.acceptsMime(hostImageMimeTypes, picked.mime)) {
                Diagnostics.w(TAG, "图库快贴：宿主未声明本图类型（${picked.mime}），不提交")
                picked.file.delete()
                toast(TEXT_IMAGE_REJECTED)
                continue
            }
            when (GalleryInsert.commit(this, picked.file, picked.mime)) {
                GalleryInsert.InsertResult.Submitted -> Diagnostics.i(TAG, "图库快贴：已提交")
                GalleryInsert.InsertResult.FileMissing -> {
                    Diagnostics.w(TAG, "图库快贴：待插入图片已失效")
                    toast(TEXT_GALLERY_GONE)
                }
                // 无连接说明输入会话已结束、宿主拒收多半意味着入口本不该出现：都不弹提示，免得变成噪音
                GalleryInsert.InsertResult.NoConnection -> {
                    Diagnostics.w(TAG, "图库快贴：无输入连接，丢弃待插入图片")
                    picked.file.delete()
                    // 队列里剩下的属于同一个已结束的会话：一并丢掉，别留到下次 flush 落到别的框
                    GalleryInsert.clearPending()
                    return
                }
                GalleryInsert.InsertResult.Rejected -> {
                    Diagnostics.i(TAG, "图库快贴：宿主未接受本次提交")
                    // ⚠ 这里不删文件：`commitContent` 的返回值不可信（有「返回 true 却毫无效果」
                    // 的宿主，也有异步读取 URI 的宿主），立即删会让对方读到裂图。
                    // 交给 cache 的张数上限 / 超时淘汰（[GalleryInsert.trimCache]）回收。
                }
                // 本地 URI 构造失败：与宿主拒收分开，沿用「图片已失效」提示（BUG.md L-1074）
                GalleryInsert.InsertResult.UriFailed -> {
                    Diagnostics.w(TAG, "图库快贴：图片 URI 构造失败")
                    picked.file.delete()
                    toast(TEXT_GALLERY_GONE)
                }
            }
        }
    }

    /**
     * 剪贴板图片上屏（面板网格点图）。
     *
     * 判据顺序：宿主**未声明**图片能力 ⇒ 不白调 `commitContent`（声明为必要条件的实测结论见
     * [GalleryInsert] 类注释），直接回退写系统剪贴板；声明了则解密 → 落 cache
     * （[GalleryInsert.stageForInsert]）→ `commitContent`。
     *
     * 全链路异步（解密 + 写盘是 IO），返回 true = 已受理（面板收起），结果用 Toast 反馈 ——
     * 与图库快贴同口径：`commitContent` 的返回值不可信，不作「宿主真收下了」的判据。
     */
    private fun pasteClipboardImage(item: ClipboardDb.Item): Boolean {
        if (item.image == null) return false
        // 宿主能力只在主线程读一次：原先放在后台线程读，换框时的写入会与之撞上
        val types = hostImageMimeTypes
        // 发起时刻锁定目标输入框（口径同 pasteClipboard / flushPendingGalleryImage）：解密 + 落盘是
        // 长活，回投时 currentInputConnection 可能已指向别的框 —— 图落进收到即发的宿主等于替用户发了出去。
        // 上面的 types 也只对这个框成立，换了框它就是旧声明。
        val fieldKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
        BackgroundIo.runLong {
            val bytes = ClipboardImageExport.readOriginal(this, item)
            if (bytes == null) {
                ui.post { toast(TEXT_IMAGE_UNAVAILABLE) }
                return@runLong
            }
            // 交付的类型与出库三动作（保存 / 转移 / 复制）同源（BUG.md L-1303）：原先这里直接信
            // 记录类型，记录不准时 cache 文件名扩展名与 ClipDescription 都与实际字节不符 ——
            // 严格按声明解析的宿主会打不开，而全链路没有任何提示
            val mime = ClipboardImageExport.mimeOf(item, bytes)
            // 类型不符不该等到被拒：宿主只收 png 时这张 WebP 走同一条回退通道，
            // 比「提交被拒后图上不去且零反馈」体感一致（BUG.md L-1058）
            val capable =
                GalleryInsert.canHostAccept(types) && GalleryInsert.acceptsMime(types, mime)
            if (!capable) {
                // 回退：宿主不支持 commitContent（纯文本 / 部分 WebView）或不收本类型 ⇒ 走剪贴板兜底通道。
                // 先回主线程比对输入框再进兜底：兜底在入口取「投递时的框」，原先从这里（后台线程）直接调，
                // 取到的已是解密之后的框 —— 期间换了框，图照样会被代粘贴进新框。
                ui.post {
                    if (galleryFieldChanged(fieldKey)) {
                        Diagnostics.w(TAG, "粘贴图片: 输入框已切换，不走剪贴板兜底")
                        toast(TEXT_GALLERY_FIELD_CHANGED)
                        return@post
                    }
                    fallbackToClipboard(item, bytes)
                }
                return@runLong
            }
            val file = GalleryInsert.stageForInsert(this, bytes, mime) ?: run {
                ui.post { toast(TEXT_IMAGE_UNAVAILABLE) }
                return@runLong
            }
            ui.post {
                if (galleryFieldChanged(fieldKey)) {
                    Diagnostics.w(TAG, "粘贴图片: 输入框已切换，丢弃本次提交")
                    // 从未交给宿主：不留明文暂存件
                    file.delete()
                    toast(TEXT_GALLERY_FIELD_CHANGED)
                    return@post
                }
                when (GalleryInsert.commit(this, file, mime)) {
                    GalleryInsert.InsertResult.Submitted -> Diagnostics.i(TAG, "粘贴图片: 已提交")
                    GalleryInsert.InsertResult.FileMissing -> toast(TEXT_IMAGE_UNAVAILABLE)
                    GalleryInsert.InsertResult.NoConnection -> Diagnostics.w(TAG, "粘贴图片: 无输入连接")
                    GalleryInsert.InsertResult.UriFailed -> {
                        // 与 Rejected 同等待遇：拆出本态是为了把「本地构造失败」
                        // 与「宿主拒收」分开留痕，不是要取消兜底 —— fallbackToClipboard 会经
                        // stageForInsert 重新落一份文件再取 URI，路径类失败本可成功。
                        Diagnostics.w(TAG, "粘贴图片: URI 构造失败，退回剪贴板")
                        fallbackToClipboard(item, bytes)
                    }
                    GalleryInsert.InsertResult.Rejected -> {
                        // 宿主声明支持却拒收（部分 WebView / 自绘输入框）也要给出口：只报
                        // 「未接受图片」会让人面对「点了没反应」，而系统级粘贴往往是通的
                        Diagnostics.w(TAG, "粘贴图片: 宿主拒收，退回剪贴板")
                        fallbackToClipboard(item, bytes)
                    }
                }
            }
        }
        return true
    }

    /** 发起时锁定的输入框（[GalleryInsert.galleryFieldKeyOf]）此刻是否已换掉；主线程调用 */
    private fun galleryFieldChanged(origin: String?): Boolean =
        !GalleryInsert.sameField(origin, GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo))

    /**
     * 图片上屏的兜底通道：写系统剪贴板，并替宿主触发一次粘贴动作。
     *
     * 宿主对「粘贴」的处理就是读系统剪贴板，刚写进去的图片能一步上屏 —— 对只认系统级粘贴的宿主
     * （豆包实测如此），这是唯一能真正把图片送进去的路径，`commitContent` 它们不认。
     * 两条路都给出口：`performContextMenuAction` 的返回值多数宿主恒为 true（不表示真粘贴了），
     * 所以提示照发，让用户知道还可以长按。
     */
    private fun fallbackToClipboard(item: ClipboardDb.Item, bytes: ByteArray) {
        // 写盘必须在后台：`copyToSystemClipboard` → `GalleryInsert.stageForInsert` 会把整张原图
        // （≤20MB）落进 cache 并顺带裁剪目录。两条调用来源（宿主拒收 / URI 构造失败）都在 `ui.post`
        // 里，同步做就是主线程 IO；搬进长活池后它也回到与选图/点图同一条串行线程，裁剪不再乱序。
        // 但「替宿主粘贴」用的是投递时刻的输入框：写盘期间用户可能已经切走，
        // 回来时 currentInputConnection 指向别的框，这一下就把图粘进不相干的地方（同类：L-1005）。
        val fieldKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
        BackgroundIo.runLong {
            val ok = ClipboardImageExport.copyToSystemClipboard(this, item, bytes)
            ui.post {
                if (ok) {
                    val now = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
                    val sameField = fieldKey == null || fieldKey == now
                    if (sameField) {
                        currentInputConnection?.let { connection ->
                            runCatching { connection.performContextMenuAction(android.R.id.paste) }
                        }
                    } else {
                        Diagnostics.i(TAG, "fallbackToClipboard: 输入框已切换，只写剪贴板不代粘贴")
                    }
                }
                toast(if (ok) TEXT_IMAGE_COPIED else TEXT_IMAGE_COPY_FAILED)
            }
        }
    }

    /**
     * 面板长按的三个图片动作（复制 / 保存 / 转移到图库目录）：全异步，结果 Toast。
     *
     * 三个动作都要先解密原图（在长活池里做，不占短活队列）；「转移到图库目录」只有写成功
     * 才删历史（写失败却删历史是不可恢复的数据丢失）。
     */
    private fun handleClipboardImageAction(item: ClipboardDb.Item, action: ClipboardImageAction): Boolean {
        if (item.image == null) return false
        Diagnostics.i(TAG, "剪贴板图片动作: $action id=${item.id}")
        BackgroundIo.runLong {
            val bytes = ClipboardImageExport.readOriginal(this, item)
            if (bytes == null) {
                ui.post { toast(TEXT_IMAGE_UNAVAILABLE) }
                return@runLong
            }
            when (action) {
                ClipboardImageAction.Copy -> {
                    val ok = ClipboardImageExport.copyToSystemClipboard(this, item, bytes)
                    ui.post { toast(if (ok) TEXT_IMAGE_COPIED_PLAIN else TEXT_IMAGE_COPY_FAILED) }
                }
                ClipboardImageAction.Save -> {
                    val ok = ClipboardImageExport.saveToAlbum(this, item, bytes)
                    ui.post { toast(if (ok) TEXT_IMAGE_SAVED else TEXT_IMAGE_SAVE_FAILED) }
                }
                ClipboardImageAction.MoveToGallery -> {
                    when (val r = ClipboardImageExport.moveToGalleryFolder(this, item, bytes)) {
                        ClipboardImageExport.MoveResult.Ok -> {
                            // 写成功才删历史（行 + 自己的两个文件由 deleteFor 精准删除，不留孤儿）
                            val db = ClipboardDb.get(this)
                            db.delete(item.id)
                            ClipboardImageFiles.deleteFor(this, item.contentHash)
                            ui.post { toast(TEXT_IMAGE_MOVED) }
                        }
                        ClipboardImageExport.MoveResult.NeedBinding ->
                            ui.post { toast(TEXT_IMAGE_NEED_BIND) }
                        ClipboardImageExport.MoveResult.Denied ->
                            ui.post { toast(TEXT_IMAGE_MOVE_DENIED) }
                        ClipboardImageExport.MoveResult.Failed ->
                            ui.post { toast(TEXT_IMAGE_MOVE_FAILED) }
                    }
                }
            }
        }
        return true
    }

    /**
     * 打开系统选图页（[GalleryPickActivity]），选中的图片由 [flushPendingGalleryImage] 落进输入框。
     *
     * IME 是 Service，启动 Activity 必须带 `FLAG_ACTIVITY_NEW_TASK`（同 [openSettings]）。
     * 选图期间键盘让位给系统选择器，回来时 `onStartInputView` 重来一遍 —— 那正是提交通道。
     */
    private fun openGalleryPicker() {
        // 带上发起**输入框**的标识（图库专用宽口径，见 [GalleryInsert.galleryFieldKeyOf]）：
        // 选图期间前台可能被切换，哪怕同一个应用里换个会话也是另一个输入框，回来时靠它核对
        val hostKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
        val intent = Intent(this, GalleryPickActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(GalleryInsert.EXTRA_HOST_KEY, hostKey)
        runCatching { startActivity(intent) }
            .onFailure { Diagnostics.w(TAG, "打开选图页失败: ${it.message}") }
    }

    /**
     * 剪贴板图片的启动 GC（一次性，低优先级线程）。
     *
     * 两件事：删「有行无文件」的死行（换机恢复 / 手动清理留下的壳）、删孤儿文件
     * （删行入口分散且还在增，集中 GC 兜底，见 [ClipboardImageFiles]）。
     * 与 [ClipboardController.reclassifyIfNeeded] 同款：独立线程 + 降优先级，不与词库加载抢 CPU。
     */
    private fun maybeRunClipboardImageGc() {
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runCatching {
                val db = ClipboardDb.get(this)
                ClipboardImageFiles.deleteMissingRows(this, db)
                ClipboardImageFiles.gc(this, db)
            }.onFailure { Diagnostics.w(TAG, "剪贴板图片启动 GC 失败: ${it.javaClass.simpleName}") }
        }.apply { name = "jinn-clipimage-gc"; isDaemon = true }.start()
    }

    private fun syncClipboardController() {
        if (ClipboardPrefs.of(this).enabled) {
            if (clipboardController == null) {
                clipboardController = ClipboardController(this).also { it.start() }
            }
        } else {
            clipboardController?.stop()
            clipboardController = null
        }
    }

    /**
     * 半透明键盘的最后一层：系统导航栏（SystemUI 的 NavigationBar0 铺在屏幕最底、盖在键盘之上）。
     *
     * 它不属于键盘视图树，底色由「提供系统栏颜色的窗口」给出，键盘可见时这个窗口就是 IME 窗口。
     * 真机实证：同一张纯黑页面上，键盘收起时屏幕最底纯黑，弹出后变成一条固定的浅色实心带，
     * 且不随键盘透明度滑块变化（键盘里的铺底面早已全部带 alpha）。
     * IME 窗口继承应用主题的 `android:navigationBarColor`（不透明 `app_bg`），键盘窗口本身铺满到屏幕底，
     * 因此把它改透明后，透出的正是键盘背板。
     *
     * 每次 [onStartInputView] 都要设一遍：框架显示窗口时会用主题属性重写窗口参数。
     */
    private fun applyNavBarTransparency(ctxOverride: Context? = null) {
        val w = window?.window ?: return
        val ctx = ctxOverride ?: pinyinKeyboard?.context ?: ThemeManager.themedContext(this, prefs)
        val isDark = ThemeManager.paletteIsDark(ctx)
        val sinkBottom = prefs.ignoreSystemInsets && !floatingActive
        val skin = ThemeManager.keyboardSkin(prefs, isDark)
        val basePlate = skin.plate ?: ctx.getColor(R.color.kb_bg)
        val navColor = if (floatingActive || sinkBottom) {
            Color.TRANSPARENT
        } else {
            val percent = prefs.keyTransparencyPercent
            val plateAlpha = KeyTransparency.plateAlpha(percent)
            if (plateAlpha <= 0f) {
                Color.TRANSPARENT
            } else {
                KeyTransparency.withAlpha(basePlate, plateAlpha)
            }
        }
        w.navigationBarColor = navColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            w.navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 系统默认给非不透明导航栏叠一层对比度纱罩，会把透明/半透明底压灰，关掉
            w.isNavigationBarContrastEnforced = false
        }
        val iconRefColor = if (sinkBottom) basePlate else navColor
        val isLightBg = if (Color.alpha(iconRefColor) == 0) {
            !isDark
        } else {
            val lum = 0.299 * Color.red(iconRefColor) + 0.587 * Color.green(iconRefColor) + 0.114 * Color.blue(iconRefColor)
            lum > 140.0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(!sinkBottom)
            if (sinkBottom) {
                w.decorView.setOnApplyWindowInsetsListener { v, insets ->
                    val stripped = android.view.WindowInsets.Builder(insets)
                        .setInsets(android.view.WindowInsets.Type.navigationBars(), android.graphics.Insets.NONE)
                        .setInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars(), android.graphics.Insets.NONE)
                        .build()
                    v.onApplyWindowInsets(stripped)
                }
            } else {
                w.decorView.setOnApplyWindowInsetsListener(null)
            }
            w.decorView.requestApplyInsets()
            w.insetsController?.setSystemBarsAppearance(
                if (isLightBg) android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        } else {
            @Suppress("DEPRECATION")
            val decor = w.decorView
            @Suppress("DEPRECATION")
            var vis = decor.systemUiVisibility
            @Suppress("DEPRECATION")
            vis = if (sinkBottom) {
                vis or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            } else {
                vis and (View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE).inv()
            }
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = if (isLightBg) {
                vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                vis and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
        }
        hwCandidateBar?.let { applyHardwareCandidateNavInsets(it) }
        Diagnostics.i(
            TAG,
            "导航栏: sinkBottom=$sinkBottom navigationBarColor=${String.format(java.util.Locale.US, "#%08X", w.navigationBarColor)} lightIcons=$isLightBg",
        )
    }

    /**
     * 硬件键盘取管的独立候选悬浮条。
     *
     * 只在 `setCandidatesViewShown(true)` 时显示这一小块（无编辑区 / 不抢焦点 / 不顶起宿主），
     * 不依赖完整 [PinyinKeyboardView]。软键盘正常模式下本视图永不显示。
     */
    override fun onCreateCandidatesView(): View? {
        val existing = hwCandidateBar
        if (existing != null) {
            // 配置变化（键盘接入 / 旋转）时框架 initViews 会整体换掉根布局，
            // mViewsCreated 复位后再次 prepareWindow 会复用本实例；旧框架容器仍持有它，
            // 不先摘除会在 setCandidatesView → addView 时抛「child already has a parent」。
            // 只能在框架回调里摘：常态刷新 updateHardwareCandidates 也会调 ensure，
            // 那里若摘掉旧父容器，setCandidatesViewShown(true) 已显示时不会重挂，候选条会消失。
            (existing.parent as? ViewGroup)?.removeView(existing)
        }
        return ensureHardwareCandidateBar()
    }

    /**
     * 保证候选条实例存在，且与框架回调共用同一只。
     *
     * ⚠ 关键（真机实证）：[updateHardwareCandidates] 原先 `hwCandidateBar ?: return`，
     * 而 bar 只在 [onCreateCandidatesView] 里创建 —— 后者又由首次
     * `setCandidatesViewShown(true)` 触发。鸡生蛋：bar 永不创建、候选条永不显示，
     * 表现为拼音直接 commit、候选条全程 INVISIBLE。
     * 这里让按键后先主动建 bar，再 `setCandidatesViewShown(true)`，框架回调复用同一只。
     */
    private fun ensureHardwareCandidateBar(): HardwareCandidateBar {
        hwCandidateBar?.let { return it }
        val bar = HardwareCandidateBar(this)
        bar.setDark(appliedThemeDark ?: ThemeManager.isDark(this, prefs))
        bar.onCandidateClick = { index -> applyHardwareResult(hwCore.candidate(index)) }
        applyHardwareCandidateNavInsets(bar)
        hwCandidateBar = bar
        return bar
    }

    /**
     * 硬件候选条需要避让的系统导航栏尺寸（px，左 / 右 / 底）。
     *
     * 三键导航下 IME 窗口在当前 `ignoreSystemInsets` 模式下铺到屏幕底，
     * 候选条默认贴底会被导航图标压住：取系统 `navigationBars` insets，
     * 把候选条底色与文字抬到导航栏上方。手势导航 / 关闭该模式 / 悬浮键盘不避让（inset=0）。
     */
    private fun hardwareCandidateNavInsets(): Triple<Int, Int, Int> {
        if (!prefs.ignoreSystemInsets || floatingActive) return Triple(0, 0, 0)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val w = window?.window ?: return@runCatching Triple(0, 0, 0)
                val nav = w.windowManager.currentWindowMetrics.windowInsets
                    .getInsets(android.view.WindowInsets.Type.navigationBars())
                Triple(
                    nav.left.coerceAtLeast(0),
                    nav.right.coerceAtLeast(0),
                    nav.bottom.coerceAtLeast(0),
                )
            } else {
                @Suppress("DEPRECATION")
                val insets = window?.window?.decorView?.rootWindowInsets
                if (insets != null) {
                    @Suppress("DEPRECATION")
                    Triple(
                        insets.systemWindowInsetLeft.coerceAtLeast(0),
                        insets.systemWindowInsetRight.coerceAtLeast(0),
                        insets.systemWindowInsetBottom.coerceAtLeast(0),
                    )
                } else {
                    val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
                    Triple(
                        0,
                        0,
                        if (id != 0) resources.getDimensionPixelSize(id).coerceAtLeast(0) else 0,
                    )
                }
            }
        }.getOrDefault(Triple(0, 0, 0))
    }

    private fun applyHardwareCandidateNavInsets(bar: HardwareCandidateBar) {
        val (left, right, bottom) = hardwareCandidateNavInsets()
        bar.setNavInsets(left, right, bottom)
    }

    override fun onCreateInputView(): View {
        Diagnostics.i(TAG, "onCreateInputView: 键盘视图创建")
        // 新视图（及框架直接重建）不带任何旧视图的按键配对残留
        consumedKeys.clear()
        val perf = PerfSpan.start("建视图")
        if (Diagnostics.KEY_TRACE) viewCreateAtNanos = System.nanoTime()

        // 半透明键盘：窗口背景（主题 windowBackground）与框架容器的不透明底色会把 alpha
        // 全吃在窗口内部，这里先清窗口背景；祖先链（含框架容器/DecorView）上的背景
        // 等视图真正挂到窗口后再清（见 clearOpaqueAncestorBackgrounds）。
        // 0% 透明度时键盘面完全不透明，观感与历史一致。
        window?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        // 旧视图先留一份引用：下面的重放要读它的手选态（英文 / 大写 / 符号层），
        // 而 `pinyinKeyboard` 字段在本函数尾部就被新视图覆盖，晚一步就读不到了
        val oldKeyboard = pinyinKeyboard

        // 主题：键盘视图一律用「按 Prefs 决策后的 Context」创建，亮白 / 暗黑 / 定时模式下
        // uiMode 在这里被覆盖、色板随之锁定；「跟随系统」时该方法是恒等返回，
        // 系统深浅色变化由系统重建 IME 自动生效。
        val themeCtx = ThemeManager.themedContext(this, prefs)
        perf?.mark("主题Context")
        keyboardThemeCtx = themeCtx
        val themeDark = ThemeManager.isDark(this, prefs)
        appliedThemeDark = themeDark
        // 直接重建路径也把已存在的硬件候选条同步到当前主题
        hwCandidateBar?.setDark(themeDark)
        applyNavBarTransparency(themeCtx)

        // 语音键盘：**按需创建**（MEM-06）——
        // 语音关闭或默认拼音模式的用户根本不看这棵树，原先无条件 inflate 等于白付一份常驻内存
        // （40+ 个 View、5 个点击监听、退格长按 Runnable）。装配体见 ensureVoiceView。
        //
        // ⚠ 先把两张视图档案清空：本函数既服务首次创建、也服务 [recreateKeyboardView] 的重建
        // （`setInputView(onCreateInputView())`）。若留着旧引用，ensureVoiceView 会把已脱离容器
        // 的旧语音树交回来，而下面挂进新容器的是新树 —— 可见性操作打到旧树上，新树永远停留初值。
        // 语音子视图字段一并清：不创建语音树的会话里，它们不该继续钉着上一棵树（那是内存泄漏）。
        voiceView = null
        pinyinView = null
        micButton = null
        statusDot = null
        statusLabel = null
        hintLabel = null
        voiceBackspaceView = null
        stopVoiceBackspace = null
        val wantVoice = prefs.voiceInputEnabled &&
            prefs.defaultKeyboardMode != DefaultKeyboardMode.PINYIN_CN &&
            prefs.defaultKeyboardMode != DefaultKeyboardMode.PINYIN_EN
        val voice = if (wantVoice) ensureVoiceView(themeCtx) else null
        perf?.mark("语音树")

        // 拼音键盘（同样用决策后的 Context，见上）
        // 本次建视图用的输入方案只读一次：configure 与「首弹免重复 configure」的判据必须同源，
        // 否则设置页刚好改过方案时会被判成「已套过」而漏掉重套
        val createScheme = prefs.effectiveShuangpinScheme
        val pinyin = PinyinKeyboardView(themeCtx).apply {
            listener = object : PinyinKeyboardView.Listener {
                override fun onCommitText(text: String) = commit(text)
                override fun onCommitSpace() = commit(" ")
                override fun onEnter() = performEnter()
                override fun onBackspace() {
                    // 同 L-716：退格也改宿主文本（这里走 KeyEvent，不经过 commit）⇒ 在途译文必然作废。
                    // 连按退格也只弹一次提示：`cancelTranslate` 仅在 wasInFlight 为真时弹。
                    if (translateInFlight) cancelTranslate(notify = true)
                    if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "退格删已上屏文本")
                    guardHostCall("onBackspace(退格删除)") { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }
                }
                override fun onDeleteAll() = deleteAllText()
                override fun onCalculateExpression() = calculateExpression()
                // ── 语音键（候选栏「说话」键）= 按住说话 ──
                // 录音结果直接落回当前输入框，不切页面；`switchToVoiceKeyboard` 只剩
                // 「缺麦克风权限时退回授权页」这一条调用路径。
                //
                // 预热：语音键按下到起录只有约 500ms，首次起录若到那时才握手，
                // 状态必然还在 CONNECTING ⇒ 用户只会看到「正在连接」。
                override fun onVoicePrepare() {
                    if (!prefs.voiceInputEnabled) return
                    // 已在线 / 连接中时 connect() 也会早退，这层判断只为**不碰空闲关闭**：
                    // connect() 会 cancelIdleClose，而连打空格并不是在用语音（MEM-13）
                    val state = asr?.state
                    if (state == LinkState.ONLINE || state == LinkState.CONNECTING) return
                    runCatching { asr?.connect() }.onFailure {
                        Diagnostics.e(TAG, "onVoicePrepare: 建连失败 ${it.javaClass.simpleName} ${it.message}", it)
                    }
                    // 这条连接是**投机**的：按下可能只是一次短按（打空格）。而 `connect()` 会撤销
                    // 已排程的空闲关闭，不补回来就等于「只打空格的人」每弹一次键盘就把长连接拉活
                    // 一整个会话（20s 一次 ping，正是 MEM-13 要消掉的那份唤醒）。这里立刻按常规窗口
                    // 重排：真要用语音时 `beginTask` 会撤销它；90s 内没人用就归零。
                    asr?.scheduleIdleClose()
                }
                // 返回 true 才是「真开始录音」；其余分支都要给可见提示，不许装作在录
                override fun onVoiceHoldStart(): Boolean {
                    if (!prefs.voiceInputEnabled) return false
                    // 密码类输入框不录音（2026-11-01）：音频是**出设备**的，比译文更敏感 ——
                    // 宿主报出密码变体、或声明「不要个性化学习」时照拒。判据与翻译同一支
                    // [InputFieldPrivacy.blocksTranslation]，不复用 `suppressLearning`：
                    // 后者服务本地词频学习、把 `NO_SUGGESTIONS` / `TYPE_NULL` 也算敏感，拿它拦语音
                    // 会让浏览器搜索框这类整类宿主不能听写（翻译侧 2026-10-01 踩过同一个坑）。
                    // 按按下这一刻的 EditorInfo 现跑：会话缓存只在 onStartInputView 刷新，宿主在
                    // 键盘已显示时把焦点切到密码框未必重发该回调（口径同 `startTranslate`）。
                    val field = currentInputEditorInfo
                    if (InputFieldPrivacy.blocksTranslation(field?.inputType, field?.imeOptions ?: 0)) {
                        Diagnostics.w(
                            TAG,
                            "onVoiceHoldStart: 输入框被拒绝（inputType=0x${Integer.toHexString(field?.inputType ?: 0)}" +
                                " imeOptions=0x${Integer.toHexString(field?.imeOptions ?: 0)}）",
                        )
                        toast(TEXT_VOICE_PRIVATE_FIELD)
                        return false
                    }
                    // 无权限 ⇒ 退回原行为（语音页面有授权按钮）。返回 false = 视图不进长按态；
                    // 那次长按仍被消费（不顺手塞空格）—— 页面已经切过去，反馈足够明确。
                    if (!hasMicPermission()) {
                        Diagnostics.w(TAG, "onVoiceHoldStart: 缺少 RECORD_AUDIO 权限，退回语音页面授权")
                        toast(TEXT_VOICE_NEED_PERMISSION)
                        switchToVoiceKeyboard()
                        return false
                    }
                    if (translateInFlight) {
                        Diagnostics.w(TAG, "onVoiceHoldStart: 翻译在途，不进入长按录音")
                        toast(TEXT_TRANSLATING_PLEASE_WAIT)
                        return false
                    }
                    // 已有录音在跑（语音页连续录音的残留 / 上一段没收尾）：不叠第二段。
                    // 这一条同时是下面「返回值以 mode 为准」的判据前提 —— 没有它，
                    // 残留的 mode=HOLD 会让一次「其实没起录」的长按被误判成成功。
                    if (mode != Mode.NONE) {
                        Diagnostics.w(TAG, "onVoiceHoldStart: 已有录音在跑（mode=$mode），忽略本次长按")
                        // 候选栏外没有语音状态条时，这一支若静默就是「按住没反应」
                        toast(TEXT_VOICE_START_FAILED)
                        return false
                    }
                    // 懒连接（MEM-13）：此刻仍未 ONLINE 就是「没准备好」，不是「在录音」
                    if (asr?.state != LinkState.ONLINE) {
                        Diagnostics.i(TAG, "onVoiceHoldStart: 语音服务未就绪(state=${asr?.state})，放弃本次长按")
                        runCatching { asr?.connect() }.onFailure {
                            Diagnostics.e(TAG, "onVoiceHoldStart: 建连失败 ${it.javaClass.simpleName} ${it.message}", it)
                        }
                        toast(TEXT_VOICE_CONNECTING)
                        return false
                    }
                    startRecording(Mode.HOLD)
                    // beginTask / recorder.start 失败时 `startRecording` 只写状态条
                    // （候选栏外那份状态条不存在）⇒ 不出声就是「按住没反应」。这里补一次 toast，并如实返回 false
                    if (mode != Mode.HOLD) {
                        Diagnostics.w(TAG, "onVoiceHoldStart: startRecording 未进入 HOLD，本次长按作废")
                        toast(TEXT_VOICE_START_FAILED)
                        return false
                    }
                    return true
                }
                override fun onVoiceHoldUpdate(cancelArmed: Boolean) = setCancelArmed(cancelArmed)
                override fun onVoiceTapModeEntered() {
                    // 工具栏「说话」短按抬手：视图侧已置 speakTapMode，这里就地 HOLD -> TOGGLE。
                    // 不能走 startRecording：其开头 mode != NONE 会早退，且会重开任务丢掉已录音频。
                    if (mode != Mode.HOLD) {
                        Diagnostics.w(TAG, "onVoiceTapModeEntered: 非 HOLD（mode=$mode），忽略")
                        return
                    }
                    mode = Mode.TOGGLE
                    // 撤掉 HOLD 阶段在线后端挂的 58s，按 TOGGLE 口径重排：本地 180s / 在线 58s。
                    ui.removeCallbacks(autoStopRunnable)
                    ui.postDelayed(autoStopRunnable, autoStopDelayMs())
                    // 提示由候选栏会话承接（setHint）；语音页也走同一路径。
                    setHint(getString(R.string.hint_tap_stop))
                }
                override fun onVoiceHoldEnd(cancelled: Boolean) {
                    // stopRecording 自己会把 mode 归 NONE 并按 commit 决定「送收尾包等结果」还是「丢弃」
                    stopRecording(commit = !cancelled)
                    // cancelArmed 是 IME 自己的字段，stopRecording 只复位了麦克风按钮的武装态
                    setCancelArmed(false)
                }
                // 只读查询，不改语音链路：语音键按下前先问，不可用就不消费手势
                override fun canVoice(): Boolean = prefs.voiceInputEnabled
                override fun onOpenClipboard() {
                    // ⚠ 与 onTranslate 的拦截是**对称**的（2026-10-03，L-688）：onTranslate 拦的是
                    // 「面板开着时点翻译」（面板里任点一条历史就是 commitText 改宿主文本 ⇒ 已发出的请求
                    // 回来必然被判「输入已变化」丢弃）。反方向同样成立：翻译在途时打开面板、点任意一条，
                    // 粘贴就会改宿主文本 ⇒ 30~300s 后译文落地失败 + 提示「输入已变化」，
                    // 而用户只是点了个剪贴板历史 —— 付费、零产出、还被指责。
                    if (translateInFlight) {
                        cancelTranslate(notify = true)
                        return
                    }
                    Diagnostics.i(TAG, "功能面板: 打开剪贴板")
                    // 内嵌面板：替换 26 键字母区（候选栏/底部栏/InputConnection 保持）
                    pinyinKeyboard?.showClipboardPanel()
                }
                override fun onPasteText(text: String): Boolean {
                    Diagnostics.i(TAG, "剪贴板面板: 请求粘贴 len=${text.length}")
                    return pasteClipboardTextInternal(text)
                }
                override fun onPasteImage(item: ClipboardDb.Item): Boolean {
                    if (rejectedBySearchPanel("粘贴图片")) return false
                    // 与 onOpenClipboard / onPasteText 同一套闸：粘贴改宿主内容 ⇒ 在途译文必然作废
                    if (translateInFlight) cancelTranslate(notify = true)
                    Diagnostics.i(TAG, "剪贴板面板: 请求粘贴图片 id=${item.id}")
                    return pasteClipboardImage(item)
                }
                override fun onImageAction(item: ClipboardDb.Item, action: ClipboardImageAction): Boolean {
                    if (rejectedBySearchPanel("图片操作")) return false
                    return handleClipboardImageAction(item, action)
                }
                override fun onHint(msg: String) {
                    // 面板侧的短提示（占位行等）统一从这里出：走本类的 toast（那层包了 runCatching，
                    // 面板自己裸弹会踩 BadTokenException，见 toast 的注释）
                    toast(msg)
                }
                override fun onClipboardStateChanged(active: Boolean) {
                    Diagnostics.i(TAG, "剪贴板面板状态: active=$active")
                    if (!active) {
                        // 面板打开/关闭时清除拖选状态（IME + 键盘两侧一起清，见 clearSelectionState）
                        clearSelectionState()
                    }
                }
                override fun onDirectionAction(action: PinyinKeyboardView.DirectionAction) {
                    if (rejectedBySearchPanel("方向")) return
                    // ⚠ 改选区也会作废在途译文（2026-10-03，L-733）：落地阶段有两道都会因「只挪光标」而判否 ——
                    // `beforeNow != snapshot.before` 与「存在选区」。按「是否改文本」分类加闸时漏了这一类，
                    // 与 L-716 / L-740 修掉的是同一类缺陷。`onCopy` 只读 + 写剪贴板，不需要闸。
                    if (translateInFlight) cancelTranslate(notify = true)
                    Diagnostics.i(TAG, "方向按键: $action")
                    executeDirection(action)
                }
                override fun onSelectionModeChanged(active: Boolean) {
                    Diagnostics.i(TAG, "拖选模式变化: $active")
                    // 面板关闭/键盘重置时同步清除拖选状态，避免 anchor/focus 残留
                    if (!active) {
                        clearSelectionState()
                    } else {
                        pinyinKeyboard?.setSelectionActive(true)
                    }
                }
                override fun onPasteClipboard() {
                    if (rejectedBySearchPanel("粘贴")) return
                    Diagnostics.i(TAG, "功能面板: 粘贴剪贴板")
                    pasteClipboard()
                }
                override fun onOpenGallery() {
                    if (rejectedBySearchPanel("图库")) return
                    // 绑了目录就在键盘内展开，选图全程不跳 Activity（焦点不丢，也就没有「已切换输入框」那类提示）；
                    // 没绑定同样展开 —— 面板里会说明怎么绑，并给「文件单选」这条系统选择器退路
                    Diagnostics.i(TAG, "功能面板: 图库快贴（展开键盘内面板）")
                    pinyinKeyboard?.showGalleryPanel()
                }
                override fun onGalleryImagePicked(uri: android.net.Uri) {
                    // 只记来源维度：SAF 的路径段是 document id（形如 primary:DCIM/Camera/IMG_….jpg），
                    // 写进 i 级日志会绕过 V 级闸落盘、并随「导出诊断数据」外带（L-1036）
                    Diagnostics.i(TAG, "图库面板: 选中一张图 provider=${uri.authority}")
                    val hostKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)
                    // 复制原图上限 20MB（`GalleryInsert.MAX_BYTES`），走长活池（契约 C-1）：整份拷贝是秒级活，
                    // 投进交互短活队列会把剪贴板保存与面板首屏一起推后 —— 而这里正是用户刚复制完、要粘贴的
                    // 时刻（图库页那条同款链路一直是 `runLong`，见 GalleryPickActivity）。
                    // 顺带：缓存裁剪（trimCache）只在自己任务里跑，两条链路同在长活池后不再交叉动同一个目录。
                    BackgroundIo.runLong {
                        when (val r = GalleryInsert.copyToCache(this@JinnIme, uri)) {
                            is GalleryInsert.CopyResult.Ok -> {
                                GalleryInsert.putPending(r.file, r.mime, hostKey)
                                ui.post { flushPendingGalleryImage() }
                            }
                            GalleryInsert.CopyResult.TooLarge ->
                                ui.post { toast(GalleryInsert.tooLargeText()) }
                            GalleryInsert.CopyResult.ReadFailed ->
                                ui.post { toast(TEXT_GALLERY_READ_FAILED) }
                        }
                    }
                }
                override fun onPickFromSystemGallery() {
                    if (rejectedBySearchPanel("图库")) return
                    // 「文件单选」= 绑定目录之外：跳系统相册选一张，回来走同一套插入链路。
                    // 原先这里接的是 onOpenGallery（展开键盘内面板），等于把面板重开一遍 —— 白点（L-1026）
                    Diagnostics.i(TAG, "图库面板: 文件单选（系统选择器）")
                    openGalleryPicker()
                }
                override fun onOpenGallerySettings() {
                    Diagnostics.i(TAG, "图库面板: 去设置里绑定目录")
                    openSettings()
                }
                override fun onSelectAll() {
                    if (rejectedBySearchPanel("全选")) return
                    // 同 L-733：全选会在提交阶段被判 SELECTION_PRESENT ⇒ 已付费译文作废
                    if (translateInFlight) cancelTranslate(notify = true)
                    Diagnostics.i(TAG, "功能面板: 全选")
                    selectAllText()
                }
                override fun onCopy() {
                    if (rejectedBySearchPanel("复制")) return
                    Diagnostics.i(TAG, "功能面板: 复制")
                    copySelection()
                }
                override fun onHideKeyboard() {
                    Diagnostics.i(TAG, "功能面板: 收起键盘")
                    // 只隐藏输入面板，服务保持运行，点击输入框再次唤醒
                    runCatching { requestHideSelf(0) }
                        .onFailure { Diagnostics.w(TAG, "收起键盘失败: ${it.message}") }
                }
                // 单击与动作排共用同一段闸门（见 requestTranslate）：翻译键只此一个入口
                override fun onTranslate() = requestTranslate(AiAction.DEFAULT)
                override fun onAiAction(action: AiAction) = requestTranslate(action)
                override fun supportsAiActions(): Boolean =
                    TranslationProviderId.of(prefs.translateProvider).supportsActions
            }
            configure(
                scheme = createScheme,
                // 26键英文模式：启动时强制英文；其余模式沿用键盘英文偏好
                english = if (prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_EN) {
                    true
                } else {
                    prefs.keyboardEnglish
                },
            )
        }
        perf?.mark("拼音树")
        createConfiguredScheme = createScheme
        // 覆盖字段之前先给旧视图收尾：它的缩略图线程池与在途查询要在这里停。
        // `recreateKeyboardView` 那条路径会调 `stopPanelBackgroundWork`，框架自己调本函数时
        // 不经过它 —— 漏掉与 L-1035 同型：每次重建漏三条常驻线程，在途任务还钉住旧视图树
        // （含缩略图缓存）。顺序不能反，先覆盖字段就拿不到旧引用了。
        pinyinKeyboard?.stopPanelBackgroundWork()
        pinyinKeyboard = pinyin
        // 视图态重放：凡新建视图就重放 IME 侧持有的状态 —— 绑在「视图创建」这件事上，
        // 而不是绑在某个调用点（2026-10-03）。新视图的这两个字段一律是初值
        // （`suppressLearning=false` / `translateInFlight=false`），不重放就与 IME 侧真实状态
        // 分叉：密码框里选候选会被学进词频；在途翻译时按钮渲染成**可点的「翻译」**，
        // 点下去被 `startTranslate` 的在途闸门静默吞掉（用户视角 = 按钮没反应，日志里连
        // 这次点击都没有）。此前只在 `recreateKeyboardView` 里重放，而框架自己调
        // `onCreateInputView()`（窗口 / 配置变更后重建输入视图）时不走那条路径 ⇒ 分叉仍会发生。
        // 两处都重放是幂等的（这些 setter 只写字段 / 重绘）。
        pinyinKeyboard?.setSuppressLearning(suppressLearningForSession)
        pinyinKeyboard?.setTranslating(translateInFlight)
        pinyinKeyboard?.setHostImageCapable(hostImageCapableForSession)
        // 数字行按钮文本：配置备份导入不经过任何页面回调，而框架跨会话复用同一个键盘视图
        // （「下次创建」不会到来）⇒ 在这条唯一必经的入口上补一次。10 次赋值，代价可忽略。
        pinyinKeyboard?.applyNumberRowLabels()
        pinyinKeyboard?.applyT9SideSymbols()
        // 用户手选的视图态（英文 / 大写 / 符号层）不写 Prefs，换视图即丢 ⇒ 从旧视图读出后重放。
        // 定时换肤 / 符号分组顺序变更走 `recreateKeyboardView()`，框架自己的配置变更走本函数，
        // 两条都会把英文态静默打回中文（键面突变、后续按键出拼音），必须在这里兜住。
        //
        // ⚠ 只在**真有旧视图**时重放（BUG.md L-1465）：首次创建时 `oldKeyboard == null`，
        // 每次 fallback 落到「默认模式是不是 PINYIN_EN」上，等于用默认模式覆盖用户手选的
        // `prefs.keyboardEnglish`（关掉 26 键英文默认后，用户上次切过的英文态被静默打回中文）。
        // 首次创建的初值由上面的 `configure(...)` 给出，本来就按用户偏好。
        replayedComposingInCreate = false
        if (oldKeyboard != null) {
            pinyinKeyboard?.replayViewState(
                english = oldKeyboard.isEnglishMode(),
                caps = oldKeyboard.capsModeForReplay(),
                layer = oldKeyboard.layerForReplay(),
            )
            val savedComposing = oldKeyboard.composingForReplay()
            pinyinKeyboard?.replayComposing(oldKeyboard.composingForReplay())
            replayedComposingInCreate = savedComposing.text.isNotEmpty()
        }

        // 双模式容器：默认语音键盘，键盘模式时切到拼音键盘
        val content = FrameLayout(this)
        keyboardContainer = content
        voice?.let { v -> content.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        content.addView(pinyin, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        pinyinView = pinyin
        // 键盘视图每次创建都重新套用默认模式（InputMethodService 可能复用实例，
        // 仅靠 onCreate 设置 keyboardMode 在复用场景下不生效）
        keyboardMode = when {
            // 语音视图未创建（语音关闭 / 默认拼音模式）：只有拼音一棵树，模式不可能落语音
            voice == null -> KeyboardMode.PINYIN
            !prefs.voiceInputEnabled -> KeyboardMode.PINYIN
            prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_CN ||
                prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_EN -> KeyboardMode.PINYIN
            else -> KeyboardMode.VOICE
        }
        applyKeyboardMode()
        // 不在这里恢复剪贴板面板（见 onStartInputView 注释，恢复会诱发
        // IME 窗口反复 relayout 循环，反而导致面板抖动/空白）。
        // 半透明键盘：语音面板同一套底色参数；此刻视图还没挂到窗口上，
        // 等挂上后再清祖先的不透明底色
        applyTransparencyToVoicePanel()
        content.post { clearOpaqueAncestorBackgrounds(content) }
        // 平台反馈抑制属于「视图态」：凡新建视图就按 IME 侧当前策略重放一次。
        // 这里才是唯一可靠的落点 —— `recreateKeyboardView()` 与**框架自己**调 `onCreateInputView()`
        // 都经过此处，而键盘可见期间的换肤 / 改符号顺序同样会重建树；只在 onStartInputView 装一次的话，
        // 重建之后本会话剩余时间功能键又会回到「平台一声 + 引擎一声」。
        // 悬浮键盘的窗口根（普通形态下与历史逐像素等价：把手 GONE 不占高）
        val container = buildFloatingRoot(content)
        perf?.mark("容器")
        perf?.dump("场景=建视图")
        // ⚠ 这一行必须留在函数**末尾**（守卫「平台反馈策略要绑在视图创建上」钉着这个位置）：
        // 整棵树建完之后才装，运行期新建的键由 KeyFeedback 的树回调覆盖
        applyFeedbackSuppression()
        return container
    }

    /**
     * 造「悬浮窗口根」：把手 + 内容容器 + 四角把手。
     *
     * 为什么要多这一层：悬浮态要把键盘按窗口尺寸**真实重排**（宽度按新窗宽分键宽、
     * 行高按拉伸倍率变），而不是各向异性缩放假冒拉伸 —— 后者会把字与键面一起拉变形。
     * 把手放在重排层外面 —— 否则 62% 档的把手只剩 15dp，按不中。
     *
     * 普通形态：把手与四角全 GONE（FrameLayout 里 GONE 的子视图不参与测量），容器 MATCH_PARENT ×
     * WRAP_CONTENT ⇒ 根高度 = 内容高度，与套壳前一致。
     */
    private fun buildFloatingRoot(container: FrameLayout): View {
        val stage = FrameLayout(this)
        floatingStage = stage
        val wrapper = FloatingRootView(this)
        floatingWrapper = wrapper
        floatingTouchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val handle = buildFloatingHandle()
        floatingHandle = handle
        wrapper.addView(
            handle,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, floatingHandleHeightPx()),
        )
        wrapper.addView(
            container,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        // 四角角标加在内容之后（FrameLayout 里后加的在最上层）。它们**不接触摸**：
        // 缩放手势由 [FloatingRootView.onInterceptTouchEvent] 接管，见该类的说明。
        floatingCorners = buildFloatingCorners(wrapper)
        handle.visibility = View.GONE
        stage.addView(
            wrapper,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        // 视图重建（换肤 / 改外观 / 旋转后框架重建）后窗口形态要重放：此刻容器已就位，直接套一次
        container.post { if (floatingActive) applyFloatingWindow() }
        return stage
    }

    /** 把手高度（dp→px；触摸目标，不随 fontScale 变） */
    private fun floatingHandleHeightPx(): Int =
        (FLOATING_HANDLE_HEIGHT_DP * resources.displayMetrics.density).toInt()

    /**
     * 把手：中间一条**短小半透明横条** + 右端「回到底部」，没有整条背板。
     *
     * 2026-10-23 定为「不要整条加粗底色」，所以整条 26dp 只留两根可见元素：
     *  - 居中（相对整个面板，不是相对扣掉小字后的剩余宽）的 44×5dp 圆角短条；
     *  - 右端 11sp 的「回到底部」小字。
     *
     * 热区没有跟着变细：整条 26dp × 全宽仍挂着拖动监听（短条与「回到底部」只是叠在上面的
     * 两条墨迹，都不接触摸），视觉变细了但可拖面积与改造前逐像素一致 —— 这也是「不加视觉体量
     * 还要好拖」的解法。
     *
     * 位置刻意独立成键盘最上方的一条 —— 与按键区、长按、候选栏横滑完全不重叠，
     * 因此既有手势不需要任何「是否正在拖动」的新分支。
     */
    private fun buildFloatingHandle(): View {
        val chrome = floatingChromeColor()
        val density = resources.displayMetrics.density
        val bar = FrameLayout(this).apply { contentDescription = TEXT_FLOATING_DRAG_DESC }
        bar.addView(
            View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = (FLOATING_PILL_HEIGHT_DP / 2f) * density
                    setColor(chrome)
                    // 透明度落在 drawable 上：View.alpha 会连背板一起淡，且取 0~1 的浮点
                    alpha = FLOATING_PILL_ALPHA
                }
            },
            FrameLayout.LayoutParams(
                (FLOATING_PILL_WIDTH_DP * density).toInt(),
                (FLOATING_PILL_HEIGHT_DP * density).toInt(),
                Gravity.CENTER,
            ),
        )
        val dock = TextView(this).apply {
            text = FloatingKeyboard.TEXT_DOCK
            contentDescription = FloatingKeyboard.TEXT_DOCK_DESC
            textSize = 11f
            setTextColor(chrome)
            alpha = FLOATING_DOCK_ALPHA
            setPadding((10 * density).toInt(), 0, (12 * density).toInt(), 0)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { dockToBottom() }
        }
        bar.addView(
            dock,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ).apply {
                // 让出右上角把手的位置：把手是 16dp 见方贴在窗角，会盖住小字的右端
                marginEnd = (FLOATING_CORNER_SIZE_DP * density).toInt()
            },
        )
        // 触摸挂整条 bar：「回到底部」自己也挂同一个监听（它不再是纯 click），
        // 因为从它身上开始拖时，click 会先吃掉手势 → 一次误拖直接把浮层收回底部。
        val listener = View.OnTouchListener { view, event -> onFloatingHandleTouch(view, event) }
        bar.setOnTouchListener(listener)
        dock.setOnTouchListener(listener)
        floatingDockView = dock
        return bar
    }

    /**
     * 四角角标：每个角一个 16dp 见方的**纯装饰**视图，里面只画一个 L 形细角标（2dp、半透明）。
     *
     * 不接触摸：角本身就压在「符号 / 回车」这类键的外角上，谁先拿到 ACTION_DOWN，谁就吃掉
     * 那 16dp 的点位（实测：角视图接触摸时，点「符号」左下角毫无反应）。所以触摸交给
     * [FloatingRootView] 按「位移超过 touchSlop」判定，这里只负责画。
     *
     * 只在悬浮态 VISIBLE —— 非悬浮 GONE，一处都不多占。
     */
    private fun buildFloatingCorners(wrapper: FrameLayout): List<View> {
        val size = (FLOATING_CORNER_SIZE_DP * resources.displayMetrics.density).toInt()
        val color = floatingChromeColor()
        return FloatingKeyboard.Corner.entries.map { corner ->
            val view = FloatingCornerView(this)
            view.bind(corner, color)
            view.visibility = View.GONE
            val gravity = when (corner) {
                FloatingKeyboard.Corner.TOP_START -> Gravity.TOP or Gravity.START
                FloatingKeyboard.Corner.TOP_END -> Gravity.TOP or Gravity.END
                FloatingKeyboard.Corner.BOTTOM_START -> Gravity.BOTTOM or Gravity.START
                FloatingKeyboard.Corner.BOTTOM_END -> Gravity.BOTTOM or Gravity.END
            }
            wrapper.addView(view, FrameLayout.LayoutParams(size, size, gravity))
            view
        }
    }

    /**
     * 把手与四角共用的颜色：皮肤覆盖色优先，回落主题的次要文字色，且**不透明**。
     *
     * 不能写死灰度：14 套皮肤各有自己的浅 / 深底，硬编码的灰在某几套上就是「看不见」或
     * 「一道脏印子」。取键盘视图同源的那套令牌（[skinColor] + `text_secondary`）。
     *
     * ⚠ 皮肤令牌自带 `0x99` 前缀（它在面板里本来就是一半透明的小字色），必须先换成不透明的
     * RGB 再交出去：直接 `and 0x00FFFFFF` 会把 alpha 抹成 0（`0x001F4636` 全透明），
     * 短条与小字一起消失；不抹的话 `View.setAlpha(0x66)` 又会在 0x99 上再乘一次，只剩 24%。
     * 所以这里统一 `or 0xFF000000`，透明度只由调用点的 `FLOATING_*_ALPHA` 决定，一处说了算。
     */
    private fun floatingChromeColor(): Int {
        val ctx = keyboardThemeCtx ?: this
        val skin = ThemeManager.keyboardSkin(prefs, ThemeManager.paletteIsDark(ctx))
        return (skinColor(ctx, skin.functionHint, R.color.text_secondary) and 0x00FFFFFF) or 0xFF000000.toInt()
    }

    /**
     * 判定本次会话是否悬浮：总开关 + 白名单 + 「回到底部」豁免。
     *
     * 包名取 `EditorInfo.packageName` —— 不需要任何权限，也不需要「最近任务」接口。
     * 「回到底部」的豁免只覆盖**当前这个应用**：换到别的应用时清空，否则绑定还在、键盘却
     * 再也不浮，用户只能重启输入法才恢复（页面文案写的是「临时退出悬浮」，得对得上）。
     */
    private fun resolveFloatingState(info: EditorInfo?) {
        val pkg = info?.packageName
        if (pkg != floatingPackage) floatingDocked.clear()
        floatingPackage = pkg
        val enabled = prefs.floatingKeyboardEnabled
        val bound = if (enabled) prefs.floatingBoundPackages() else emptySet()
        floatingActive = FloatingKeyboard.shouldFloat(enabled, bound, pkg) && pkg !in floatingDocked
        if (enabled) {
            Diagnostics.i(TAG, "悬浮键盘: pkg=$pkg 绑定=${bound.size} 悬浮=$floatingActive")
        }
    }

    /**
     * 按当前 [floatingActive] 套窗口形态（幂等，反复调用安全）。
     *
     * 关闭态只回写五项窗口参数并把容器还原到自然尺寸 —— 与历史形态**逐像素一致**（实测对照：
     * 关掉开关后 IME 窗口仍是 `[0,2255]-[1440,3200]` = 945px）。
     */
    private fun applyFloatingWindow() {
        if (floatingWrapper == null) return
        val container = keyboardContainer ?: return
        val dialog = window ?: return
        val win = dialog.window ?: return
        val lp = win.attributes
        val handle = floatingHandle
        // 窗口参数被外部重置：曾套过悬浮态，但当前窗口已不是悬浮态（宽高掉了 / gravity 回落）。
        // 真机实证：第三方 APP 悬浮窗在场时把它杀掉，框架会把 IME 窗口重置成
        // `{(187,1570)(fillxwrap) gr=TOP START}` —— x/y 还是上次的，宽高参数却丢了。
        // 此时 `floatingApplied` 仍为 true，不做这一步，下一次弹键盘会直接沿用坏窗口：
        // 键盘内容按自然宽高撑开，用户看到的就是「悬浮键盘位移 / 变形」。
        // 判据必须带 `floatingApplied`：默认形态的 IME 窗口同样是 fillxwrap，
        // 不带上它会把「从未悬浮」也判成漂移，破坏「默认关闭 = 与历史逐像素一致」。
        if (floatingApplied && floatingActive && floatingWindowDrifted(lp)) {
            Diagnostics.w(
                TAG,
                "悬浮键盘: 窗口参数被外部重置（${lp.width}x${lp.height} gr=${lp.gravity}），重新套用",
            )
            floatingApplied = false
        }
        if (!floatingActive) {
            // 从未悬浮过 ⇒ 窗口参数一个字节都不动（「默认关闭 = 与历史逐像素一致」的落点）
            if (!floatingApplied) return
            handle?.visibility = View.GONE
            floatingCorners.forEach { it.visibility = View.GONE }
            // 拉伸倍率必须一起还原：它是直接改行高的，留着会让「回到底部」后的全宽键盘
            // 保留悬浮时的键高（而且再也变不回来）
            pinyinKeyboard?.setFloatingStretch(null)
            pinyinKeyboard?.setFloatingMode(false)
            floatingStretchChromePx = 0
            floatingStretchBlockPx = 0
            container.scaleX = 1f
            container.scaleY = 1f
            container.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            floatingWrapper?.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            floatingStage?.layoutParams = (floatingStage?.layoutParams ?: FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            floatingGeometry = null
            floatingWinW = 0
            floatingWinH = 0
            lp.gravity = defaultGravity
            lp.width = defaultWidth
            lp.height = defaultHeight
            lp.x = defaultX
            lp.y = defaultY
            floatingApplied = false
            if (!hwCandidateShown) {
                setCandidatesViewShown(false)
                refreshCandidatesPanelVisibility()
            }
            updateFloatingWindow(win, lp)
            // 面板开着时窗口从「固定内容高」变回 wrap_content ⇒ 面板可用高重新变成「不受限」，
            // 要收回首选高度，否则回到底部后仍是一块矮面板
            pinyinKeyboard?.refitActivePanelHeight()
            applyNavBarTransparency()
            return
        }
        if (defaultGravity == Int.MIN_VALUE && !floatingApplied) {
            // 首次改窗口前抓一份普通形态的参数：恢复时只回写这五项（颜色 / flags 由其它路径维护）。
            // 只在「窗口当前确实是普通形态」时抓 —— 否则会把浮层参数当成原值，还原路径就废了。
            defaultGravity = lp.gravity
            defaultWidth = lp.width
            defaultHeight = lp.height
            defaultX = lp.x
            defaultY = lp.y
        }
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val areaH = floatingAreaHeight()
        val handleH = floatingHandleHeightPx()
        // 方向判定**不能只看** `configuration.orientation`：真机实证（杀掉带悬浮窗的第三方 APP 后）
        // 会出现 `SurfaceOrientation=1`（系统认为横屏）而物理尺寸仍是 1440x3200 的组合 ——
        // 那时 orientation 报横、displayMetrics 报竖，两条读数来自不同时刻的配置。
        // 拿 orientation 选竖/横存档、又拿 displayMetrics 算宽高，就会把横屏的
        // `864,604` 坐标配上横屏的 `2240` 宽（=3200*70%）落到 1440 宽的竖屏上 ⇒ 越界 3104px，
        // 用户看到的就是「悬浮键盘位移到屏幕外」。
        // 改用实际宽高比判：displayMetrics 是唯一同时决定「存哪套几何」与「算多大」的读数，
        // 两边同源才不会分叉（见 [floatingIsPortrait]）。
        val portrait = floatingIsPortrait()
        // 自然尺寸：容器按屏幕宽量一次（键宽由宽度派生、高度由排数与键高派生）。
        // ⚠ 必须先把拉伸还原再量：量到的「自然高」是所有百分比的基准，带着拉伸量会一路滚雪球。
        // ⚠ 面板开着时必须先把字母区摆回去再量（[suspendPanelForMeasure]）：面板会把 contentArea
        //   撑成面板态高，此时量到的是 1533 而不是 945 —— 以它为基准换档，窗口直接涨 44% 且
        //   关面板后不回收（N2）。测量是只读操作，摆回去的布局参数量完立刻还原。
        val naturalW = screenW
        pinyinKeyboard?.setFloatingStretch(null)
        pinyinKeyboard?.setFloatingMode(true)
        val panelSuspended = pinyinKeyboard?.suspendPanelForMeasure() == true
        val naturalH = measureNaturalHeight(container, naturalW)
        if (naturalH <= 0) {
            // 量不到自然高度 ⇒ 这一轮**不悬浮**，同时把判定也退回 false：
            // 否则 onComputeInsets 会按「整屏可视 + 可触区 = 一个空窗」上报，宿主内容区不再被顶起，
            // 底部全宽键盘直接压住正在输入的框（比不悬浮更糟）。
            Diagnostics.w(TAG, "悬浮键盘: 自然高度量不到（${naturalH}px），本次不悬浮")
            if (panelSuspended) pinyinKeyboard?.resumePanelAfterMeasure()
            pinyinKeyboard?.setFloatingMode(false)
            floatingActive = false
            return
        }
        floatingNaturalW = naturalW
        floatingNaturalH = naturalH
        // 可伸缩块（字母行 + 底排）与固定块（候选栏 / 上边距）：四角拉伸只压前面的部分
        val blockPx = pinyinKeyboard?.floatingStretchBlockPx() ?: 0
        floatingStretchBlockPx = blockPx
        floatingStretchChromePx = (naturalH - blockPx).coerceAtLeast(0)
        // 存档几何可能属于**另一套屏幕**：真机实证，杀掉横屏锁定的第三方 APP 后，
        // 系统的 displayMetrics 仍停在它的 3200x1440（`dumpsys window displays` 的
        // cur= 与 mRotation=ROTATION_90 都不随进程死），而物理屏是 1440x3200。
        // 这时读出来的横屏存档（x=864、宽 2240）在竖屏上完全越界。
        // 只夹位置不够（位置夹到 0 仍是 2240 宽 ⇒ 右边缘 3104px，用户看到键盘一半在屏外），
        // 所以这里整份回落默认几何：宁可回到居中贴底的合法形态，也不要一个越界的形状。
        val rawStored = prefs.floatingGeometryRaw(portrait)
        val stored = FloatingKeyboard.parseGeometry(rawStored)?.takeIf { g ->
            val w = FloatingKeyboard.windowWidthPx(naturalW, g.widthPercent)
            val h = floatingHandleHeightPx() +
                FloatingKeyboard.contentHeightPx(naturalH, g.heightPercent)
            g.x >= 0 && g.y >= 0 && g.x + w <= screenW && g.y + h <= areaH
        }
        if (stored == null && rawStored != null) {
            Diagnostics.w(TAG, "悬浮键盘: 存档几何越界（$rawStored，屏 ${screenW}x$areaH），回落默认")
        }
        val override = floatingResizeOverride
        val source = override ?: stored ?: FloatingKeyboard.defaultGeometry(
            FloatingKeyboard.defaultScalePercent(naturalW, naturalH, screenW, areaH, portrait),
            naturalW, naturalH, screenW, areaH - handleH,
        )
        // 内容按窗口尺寸**真实重排**（不再 scaleX/scaleY）：缩放会把字与键面一起拉变形
        container.scaleX = 1f
        container.scaleY = 1f
        container.pivotX = 0f
        container.pivotY = 0f
        handle?.visibility = View.VISIBLE
        floatingCorners.forEach { it.visibility = View.VISIBLE }
        floatingApplied = true
        if (!hwCandidateShown) {
            setCandidatesViewShown(false)
            refreshCandidatesPanelVisibility()
        }
        applyNavBarTransparency()
        // 百分比 → 行高倍率 → 窗口参数：与四角拖动共用同一条落地路径（见 [applyGeometryToWindow]）
        val geometry = applyGeometryToWindow(source, FLOATING_GRAVITY)
        // 面板（若开着）按**新窗口**的可用高摆回去：这里才轮到它，因为可用高要到容器定高之后才知道
        if (panelSuspended) pinyinKeyboard?.resumePanelAfterMeasure()
        Diagnostics.i(
            TAG,
            "悬浮键盘: ${naturalW}x$naturalH → 窗口 ${floatingWinW}x${floatingWinH} @(${geometry.x},${geometry.y}) " +
                "宽 ${geometry.widthPercent}% 高 ${geometry.heightPercent}%（行高倍率 " +
                "${pinyinKeyboard?.floatingStretchFactor() ?: 1f}）方向=${if (portrait) "竖" else "横"} " +
                "可用区顶边=${floatingTopInsetPx()}px 屏=${screenW}x${metrics.heightPixels}",
        )
    }

    /**
     * 把一份几何**落到窗口**：百分比 → 真实行高（可伸缩块倍率）→ 容器宽高 → 窗口参数 → 夹取。
     *
     * 为什么要抽出来：套用存档 / 换档 / 四角拖动三条路径的算式必须逐字一致。原先这段在
     * [applyFloatingWindow] 与 [applyFloatingResize] 各写一遍，「±1% 内不改写高度百分比」这条
     * 量化 hysteresis 就有了两个写入点 —— 那种重复迟早让两条路径给出不同的几何。
     *
     * 两个口径：
     *  - 真实行高优先：倍率被 [FloatingKeyboard.MIN_STRETCH] / [FloatingKeyboard.MAX_STRETCH]
     *    夹住时，反算回百分比写进几何 —— 否则拖到底存的是够不到的百分比，下一次拖动的第一格是死区；
     *  - 夹取用真实窗宽 / 窗高（含把手），位置越界在这里一次收干净。
     *
     * @param gravity 非 null 时连窗口重力一起写（进入悬浮态要落 TOP|START；拖动 / 拉伸不必重复写）
     * @param corner 四角拖动的那个角；与 [anchorRight] / [anchorBottom] 一起给出时才把对边钉住
     * @return 实际落地的几何
     */
    private fun applyGeometryToWindow(
        source: FloatingKeyboard.Geometry,
        gravity: Int? = null,
        corner: FloatingKeyboard.Corner? = null,
        anchorRight: Int = 0,
        anchorBottom: Int = 0,
    ): FloatingKeyboard.Geometry {
        val container = keyboardContainer ?: return source
        val dialog = window ?: return source
        val win = dialog.window ?: return source
        val naturalH = floatingNaturalH
        if (naturalH <= 0 || floatingNaturalW <= 0) return source
        val handleH = floatingHandleHeightPx()
        val screenW = resources.displayMetrics.widthPixels
        val areaH = floatingAreaHeight()
        val maxWPercent = FloatingKeyboard.widthPercentOf(screenW, floatingNaturalW)
        val maxHPercent = FloatingKeyboard.heightPercentOf(
            (areaH - handleH).coerceAtLeast(1), naturalH,
        )
        // 宽高比锁定与普通底部键盘一致：整块面板等比 GPU 缩放（候选栏/字母区/底栏字体同步缩放不裁剪）
        val requestedScale = source.uniformPercent
        val safeWPercent = minOf(
            requestedScale,
            maxWPercent,
            maxHPercent,
            FloatingKeyboard.MAX_WIDTH_PERCENT,
        ).coerceAtLeast(FloatingKeyboard.MIN_PERCENT)
        val finalScale = safeWPercent
        val scale = finalScale / 100f
        val reqWinW = FloatingKeyboard.windowWidthPx(floatingNaturalW, finalScale)
        val contentH = FloatingKeyboard.contentHeightPx(naturalH, finalScale)
        val reqWinH = handleH + contentH
        // 四角拖动：位置以起点那一刻的对边为准（见 [FloatingKeyboard.pinToEdges]）——
        // 高度会过夹取与取整，按模型值补位置会让面板在上下限附近整块平移
        val positioned = if (corner != null) {
            FloatingKeyboard.pinToEdges(
                source.copy(widthPercent = finalScale, heightPercent = finalScale),
                corner, anchorRight, anchorBottom, reqWinW, reqWinH,
            )
        } else {
            source.copy(widthPercent = finalScale, heightPercent = finalScale)
        }
        val hardW = screenW
        if (reqWinW > hardW) {
            Diagnostics.w(
                TAG,
                "悬浮键盘: 窗口宽超过当前屏幕宽（请求 $reqWinW > $hardW），本次不悬浮",
            )
            floatingActive = false
            return source
        }
        val winW = reqWinW
        val winH = reqWinH
        val effective = FloatingKeyboard.clamp(
            positioned.copy(widthPercent = finalScale, heightPercent = finalScale),
            screenW,
            areaH,
            winW, winH,
        )
        floatingWinW = winW
        floatingWinH = winH
        floatingLastPortrait = floatingIsPortrait()
        floatingGeometry = effective
        container.layoutParams = FrameLayout.LayoutParams(floatingNaturalW, naturalH)
            .apply { topMargin = handleH }
        container.pivotX = 0f
        container.pivotY = 0f
        container.scaleX = scale
        container.scaleY = scale
        floatingStage?.let { st ->
            val slp = st.layoutParams ?: FrameLayout.LayoutParams(screenW, areaH)
            if (slp.width != screenW || slp.height != areaH) {
                slp.width = screenW
                slp.height = areaH
                st.layoutParams = slp
            }
        }
        floatingWrapper?.layoutParams = FrameLayout.LayoutParams(
            winW,
            winH,
            android.view.Gravity.TOP or android.view.Gravity.LEFT,
        ).apply {
            leftMargin = effective.x
            topMargin = effective.y
        }
        val lp = win.attributes
        if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            lp.height != ViewGroup.LayoutParams.MATCH_PARENT ||
            lp.x != 0 ||
            lp.y != 0
        ) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.x = 0
            lp.y = 0
            updateFloatingWindow(win, lp)
        }
        // 窗口高变了 ⇒ 面板（若开着）跟着重算高度：不重算不是被窗口裁，就是留一条空白带。
        // 高度没变时它是零副作用的一次比较（拖动每帧都会走到这里）。
        pinyinKeyboard?.refitActivePanelHeight()
        return effective
    }

    /**
     * 高度百分比 → 真实内容高（px）。
     *
     * 两个口径：
     *  - 有可伸缩块（正常态 / 方向面板在场上）⇒ 按百分比算出目标高，再反解倍率交给键盘视图改行高；
     *    倍率被 [FloatingKeyboard.MIN_STRETCH] / [FloatingKeyboard.MAX_STRETCH] 夹住时，实际高随之变化；
     *  - 量不到可伸缩块（视图未就绪）⇒ 不拉伸，按自然高。
     */
    private fun stretchContentHeightPx(heightPercent: Int, widthPercent: Int, naturalH: Int): Int {
        val block = floatingStretchBlockPx
        if (block <= 0) return naturalH
        val target = FloatingKeyboard.contentHeightPx(naturalH, heightPercent)
        val factor = FloatingKeyboard.stretchFactorFor(target, floatingStretchChromePx, block)
        val view = pinyinKeyboard
        if (view == null) {
            return FloatingKeyboard.contentHeightFor(factor, floatingStretchChromePx, block)
        }
        // 底排标签按面板宽度缩字号：宽度变窄时「符号 / 数字」这类两字标签才不会被键框裁掉
        view.setFloatingStretch(factor, FloatingKeyboard.clampWidthPercent(widthPercent) / 100f)
        // 用**取整后的真值**算窗口：行高逐行取整，模型值与实际值会差几像素（45% 档差过 80px，
        // 那 80px 会变成窗口底部一条空白带）
        return floatingStretchChromePx + view.floatingStretchBlockCurrentPx()
    }

    /** 按宿主可用区量一次高度（`measure` 只量不布局，稍后父容器会正常再量一遍） */
    private fun measureNaturalHeight(container: View, width: Int): Int {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        runCatching { container.measure(wSpec, hSpec) }
            .onFailure { Diagnostics.w(TAG, "悬浮键盘: 测量失败 ${it.javaClass.simpleName}") }
        return container.measuredHeight
    }

    /**
     * 可用高度 = 屏幕高 − 可用区顶边（状态栏）。
     *
     * IME 窗口的 `x/y` 是相对**可用区**的（实测：`lp.y=300` 的窗口落在绝对 `y=384`，
     * 差的正是 84px 状态栏）。夹取与默认位置都要按这块区域算，否则贴底时窗口会被截掉一截。
     */
    private fun floatingAreaHeight(): Int =
        (resources.displayMetrics.heightPixels - floatingTopInsetPx()).coerceAtLeast(1)


    /**
     * 当前是否为竖屏 —— 以 displayMetrics 的实际宽高为准，不看 `configuration.orientation`。
     *
     * 为什么不看 orientation：真机实证（杀掉带悬浮窗的第三方 APP 后）会出现
     * `SurfaceOrientation=1`（系统认为横屏）而物理尺寸仍是 1440x3200 的组合。
     * 那时 `orientation` 报横、`displayMetrics` 报竖，两条读数来自不同时刻的配置。
     *
     * 后果链条：拿 orientation 选竖/横存档、又拿 displayMetrics 算窗口宽高
     * ⇒ 横屏的 `864,604` 坐标配上横屏的 `2240` 宽（3200×70%）落到 1440 宽的竖屏上
     * ⇒ 窗口右边缘 3104px，远超 1440 ⇒ 用户看到「悬浮键盘位移到屏幕外」。
     *
     * 改用宽高比后，选存档与算尺寸**两边同源**，不可能再分叉。
     * 夹取仍按屏幕宽高做，所以即使方向读错也只会「用错一套几何」，不会越界到屏外。
     *
     * ⚠ 判据只看 displayMetrics，不能混入物理屏尺寸：物理尺寸不含旋转，
     * 横屏态下会判成竖屏（实测踩过）。早先试过取两者较小者，已移除 ——
     * 方向判据统一到 displayMetrics（与 [applyGeometryToWindow] 的结论一致）。
     */
    private fun floatingIsPortrait(): Boolean {
        // 必须用 displayMetrics：它是窗口尺寸计算的同源读数（naturalW / screenW /
        // floatingAreaHeight 全从它来），方向判定与尺寸计算必须同源才不会分叉。
        val m = resources.displayMetrics
        return m.widthPixels <= m.heightPixels
    }

    /**
     * 窗口参数是否已被外部重置（漂移检测）。
     *
     * 只判两项：宽高掉回框架默认值、gravity 不再是 TOP|START。
     * 不判 x/y：它们「看起来对」也可能越界，而越界由 [applyGeometryToWindow] 的夹取负责；
     * 且 x/y 恰是用户拖动的结果，判它会与「拖动后重新套用」混淆。
     *
     * 为什么要单独判而不是无条件重套：重套会重新量自然高、重新读存档，
     * 在「同一个包内连续换框」的路径上是无谓开销，还可能把用户刚拖到的位置冲掉。
     */
    private fun floatingWindowDrifted(lp: android.view.WindowManager.LayoutParams): Boolean {
        return lp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            lp.height != ViewGroup.LayoutParams.MATCH_PARENT
    }

    /** 悬浮态下确保 IME 窗口维持全屏透明舞台尺寸，位置完全由 floatingWrapper margin 决定 */
    private fun enforceFloatingWindowParams() {
        if (!floatingActive || !floatingApplied) return
        val win = window?.window ?: return
        if (!win.decorView.isAttachedToWindow) return
        val lp = win.attributes
        if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            lp.height == ViewGroup.LayoutParams.MATCH_PARENT &&
            lp.x == 0 &&
            lp.y == 0
        ) return
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT
        lp.x = 0
        lp.y = 0
        updateFloatingWindow(win, lp)
    }

    /**
     * 可用区顶边高度（px）。
     *
     * 两条读数取**较大者**：`rootWindowInsets`（IME 的 DecorView 自己 fit 了系统栏时可能为 0，
     * 本机实测恒为 0）与系统 dimen `status_bar_height`（本机 84）。
     *
     * 口径是「宁可多减」：多减只会让贴底时留一条缝（不越界），少减会把最后一排键切到屏幕外。
     * 全屏 / 沉浸模式下的代价就是这个 84px 的缝，已实测，属已知取舍（不改成 0 判据，
     * 因为 IME 窗口的根视图拿不到「系统栏是否隐藏」的可靠读数）。
     */
    private fun floatingTopInsetPx(): Int {
        val byInsets = runCatching {
            val insets = window?.window?.decorView?.rootWindowInsets ?: return@runCatching 0
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
        }.getOrDefault(0)
        // 系统没给公开的「状态栏高度」API，只能读这个 dimen；这里刻意压制两条 lint
        //（读数用途单一，且已有 insets 路径优先）。
        @Suppress("DiscouragedApi", "InternalInsetResource")
        val byDimen = runCatching {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        return maxOf(byInsets, byDimen)
    }

    /** 窗口参数落地（写 `win.attributes` / `lp.gravity`；已挂上的窗口必须 `updateViewLayout` 才会重排） */
    private fun updateFloatingWindow(win: android.view.Window, lp: android.view.WindowManager.LayoutParams) {
        win.attributes = lp
        runCatching {
            (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
                .updateViewLayout(win.decorView, lp)
        }.onFailure { Diagnostics.w(TAG, "悬浮键盘: updateViewLayout 失败 ${it.javaClass.simpleName}") }
    }

    /**
     * 长按把手的判定时长：**沿用平台阈值**（`ViewConfiguration.getLongPressTimeout()`，本机 500ms）。
     *
     * 原先写死 380ms 比系统更急：手指按住后稍作停顿再拖，定时器先于 `touchSlop` 触发 ⇒ 键盘变成
     * 「长按换档」而不是「拖动」（真机合成手势实测两次命中这个坑）。用户对「按住多久算长按」的
     * 预期来自系统，这里不另立标准。
     */
    private fun floatingLongPressMs(): Long = android.view.ViewConfiguration.getLongPressTimeout().toLong()

    /** 拖动把手 / 长按换档 */
    private fun onFloatingHandleTouch(view: View, event: MotionEvent): Boolean {
        val geometry = floatingGeometry ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                floatingDragRawX = event.rawX
                floatingDragRawY = event.rawY
                floatingDragOrigin = geometry
                floatingDragApplied = geometry
                floatingDragMoved = false
                floatingGestureStale = false
                floatingHandleDownX = event.rawX
                floatingHandleDownY = event.rawY
                ui.removeCallbacks(floatingLongPress)
                // 长按换档只属于把手本体：「回到底部」是个按钮，长按它不该改尺寸
                floatingLongPressArmed = view !== floatingDockView
                if (floatingLongPressArmed) {
                    ui.postDelayed(floatingLongPress, floatingLongPressMs())
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val origin = floatingDragOrigin ?: return false
                // 慢拖要先撤掉换档计时器：等位移越过 touchSlop 才撤就晚了半拍 ——
                // 60px / 900ms 的慢拖在 500ms 时只走了 33px，计时器先响，面板在拖动途中换档。
                // 把手横贯窗口顶边，左 / 右上角的手势也先落在它身上，那两个角的慢速拉伸同样走这条判据。
                // 换档一旦真的发生，这一手整体作废（见下面的 floatingGestureStale）。
                if (floatingLongPressArmed &&
                    FloatingKeyboard.handleDragCancelsLongPress(
                        event.rawX - floatingHandleDownX,
                        event.rawY - floatingHandleDownY,
                        floatingTouchSlop,
                    )
                ) {
                    floatingLongPressArmed = false
                    ui.removeCallbacks(floatingLongPress)
                }
                // 手势中途几何被外部改写（长按换档 / 配置变更 / 方向变更）⇒ 这一手**整体作废**。
                // 不能只换基线：换档那一刻手指常常已经落到新窗口之外，框架把局部坐标夹到窗边，
                // `raw` 也随之变成「窗边 + 窗口偏移」而不是手指位置 —— 拿它当初基线会把窗口
                // 一路甩到屏底（实测 y 1617→2288），见 FloatingKeyboard.cornerBaselineStale。
                val current = floatingGeometry
                if (current != null && current != floatingDragApplied) {
                    floatingGestureStale = true
                    floatingLongPressArmed = false
                    ui.removeCallbacks(floatingLongPress)
                    return true
                }
                if (floatingGestureStale) return true
                val dx = (event.rawX - floatingDragRawX).toInt()
                val dy = (event.rawY - floatingDragRawY).toInt()
                if (!floatingDragMoved &&
                    (kotlin.math.abs(dx) > floatingTouchSlop || kotlin.math.abs(dy) > floatingTouchSlop)
                ) {
                    floatingDragMoved = true
                    ui.removeCallbacks(floatingLongPress)
                }
                if (!floatingDragMoved) return true
                moveFloatingWindow(
                    FloatingKeyboard.dragTo(
                        origin, dx, dy,
                        resources.displayMetrics.widthPixels,
                        floatingAreaHeight(),
                        floatingWinW,
                        floatingWinH,
                    ),
                )
                floatingDragApplied = floatingGeometry
                return true
            }
            MotionEvent.ACTION_UP -> {
                ui.removeCallbacks(floatingLongPress)
                floatingLongPressArmed = false
                floatingDragOrigin = null
                floatingDragApplied = null
                val moved = floatingDragMoved
                val stale = floatingGestureStale
                floatingGestureStale = false
                if (view === floatingDockView) {
                    // 落在「回到底部」上的**位移**是拖把手，不是点它 —— 只有没动过才算点击。
                    // 不看 movable 就会「想拖一下，浮层直接收回底部」。
                    // 作废的那一手也不算点击：用户按的本意是拖 / 拉，不是退出悬浮。
                    // 动过的手势与把手本体同一待遇：抬手落盘，否则收起再弹按存档弹回原位。
                    if (!moved && !stale) dockToBottom()
                    else if (moved && !stale) persistFloatingGeometry()
                } else {
                    // 无障碍：抬手补一次 click（该视图没有常驻点击语义，与 MicButton 同一口径）
                    view.performClick()
                    if (moved && !stale) persistFloatingGeometry()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                ui.removeCallbacks(floatingLongPress)
                floatingLongPressArmed = false
                floatingDragOrigin = null
                floatingDragApplied = null
                floatingGestureStale = false
                return true
            }
        }
        return false
    }

    /** 只挪 floatingWrapper（不重量尺寸、不走 updateViewLayout IPC），规避 ROM 改写 lp.gravity */
    private fun moveFloatingWindow(geometry: FloatingKeyboard.Geometry) {
        val wrapper = floatingWrapper ?: return
        val wlp = wrapper.layoutParams as? FrameLayout.LayoutParams ?: return
        if (wlp.leftMargin == geometry.x && wlp.topMargin == geometry.y) return
        floatingGeometry = geometry
        wlp.leftMargin = geometry.x
        wlp.topMargin = geometry.y
        wrapper.layoutParams = wlp
    }

    /**
     * 悬浮窗口根：把手 + 内容 + 四角角标。
     *
     * 四角缩放为什么不挂在角视图上：16dp 的角正好压着「符号 / 回车」这类键的外角，
     * 角视图一旦吃掉 ACTION_DOWN，那 16dp 就成了按键的死区（实测：点「符号」的左下角
     * 毫无反应，而它本来就是最容易按到的地方）。所以改成在**根容器**上按手势判定：
     *
     *  - 按下的点位落在四角 16dp 内 ⇒ 只「记住」这个角，事件照旧往下发给键 / 把手；
     *  - 位移超过 `touchSlop` ⇒ 由根接管（`onInterceptTouchEvent` 返回 true，子视图收到
     *    `ACTION_CANCEL`，按下态自动复位），此后每次移动都走 [applyFloatingResize]；
     *  - 抬手时位移没过 slop ⇒ 全程没有接管过，就是一次普通点击（按键照常响应）。
     *
     * 三条口径：
     *  - 只改百分比、不改像素：像素宽高由「自然尺寸 × 百分比」现算，换密度不会失真；
     *  - 对角固定：拖左边角时右边缘不动、拖上边角时下边缘不动（见 [FloatingKeyboard.resizeTo]）；
     *  - 每帧走 [applyFloatingResize]（不重量自然尺寸），抬手才落盘。
     */
    private inner class FloatingRootView(context: android.content.Context) : FrameLayout(context) {

        /** 按下时命中的角（null = 这次手势不是从角上开始的） */
        private var armedCorner: FloatingKeyboard.Corner? = null

        /**
         * 按下那一刻的几何：手指按住期间任何人把它改掉（长按换档 / 外部重置 / 方向变更），
         * 这一手的角臂就作废（[FloatingKeyboard.cornerBaselineStale]）。
         */
        private var downGeometry: FloatingKeyboard.Geometry? = null

        /** 手势起点（相对本视图）与接管后的起点几何 */
        private var resizing = false
        private var origin: FloatingKeyboard.Geometry? = null
        /** 起点那一帧的**实际**窗宽 / 内容高：后面的每帧都从它算增量，不能用随时在变的当前值 */
        private var originWinW = 0
        private var originContentH = 0
        private var originWinH = 0
        private var rawStartX = 0f
        private var rawStartY = 0f

        /** 上一帧真正试过的百分比（-1 = 本手势还没落过一帧）：用于「同值不重排」判定 */
        private var lastRequestedW = -1
        private var lastRequestedH = -1

        /** 按下时的**屏幕**坐标：窗口外的位移只有 raw 值不被夹到窗口边界 */
        private var rawDownX = 0f
        private var rawDownY = 0f

        /** 角区边长（px）：判定用，与角标的 16dp 同源 */
        private val cornerPx: Float
            get() = FLOATING_CORNER_SIZE_DP * resources.displayMetrics.density

        private fun cornerAt(x: Float, y: Float): FloatingKeyboard.Corner? {
            if (width <= 0 || height <= 0) return null
            val w = width - cornerPx
            val h = height - cornerPx
            return when {
                x <= cornerPx && y <= cornerPx -> FloatingKeyboard.Corner.TOP_START
                x >= w && y <= cornerPx -> FloatingKeyboard.Corner.TOP_END
                x <= cornerPx && y >= h -> FloatingKeyboard.Corner.BOTTOM_START
                x >= w && y >= h -> FloatingKeyboard.Corner.BOTTOM_END
                else -> null
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!floatingActive) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    armCorner(ev)
                    return false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    abandonGesture()
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!resizing) {
                        // 几何在手指底下被换档 / 外部重置改过 ⇒ 这一手的角臂作废：
                        // 位移基准与起点几何已经分属两套坐标，续算会把「被夹在窗边」读成「往外拉」
                        if (FloatingKeyboard.cornerBaselineStale(downGeometry, floatingGeometry, resizing)) {
                            resetGesture()
                            return false
                        }
                        if (!exceedsSlop(ev) && !pinnedOutside(ev)) return false
                        if (!beginResize()) return false
                        return true
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // 没接管过 ⇒ 这次只是一次点击，交给子视图收尾
                    if (!resizing) armedCorner = null
                    return resizing
                }
            }
            return resizing
        }

        /**
         * 落在四角、但底下没有任何子视图接手（面板底边那条透明带）时，DOWN 会落到根自己身上
         * —— 实测：右下角最外侧约 16px 就是这么一段死区，从那里拖完全没反应。
         * 这里把角上的 DOWN 也接住，之后与拦截路径走同一套「过 slop 才动手」。
         */
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!floatingActive) return false
                    if (armCorner(ev) == null) return false
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    abandonGesture()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!resizing) {
                        if (FloatingKeyboard.cornerBaselineStale(downGeometry, floatingGeometry, resizing)) {
                            resetGesture()
                            return false
                        }
                        if (!exceedsSlop(ev) && !pinnedOutside(ev)) return true
                        if (!beginResize()) return false
                    }
                    applyResizeMove(ev)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val wasResizing = resizing
                    resetGesture()
                    if (wasResizing) persistFloatingGeometry()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    resetGesture()
                    return true
                }
            }
            return resizing
        }

        /** 记住按下点与命中的角 */
        private fun armCorner(ev: MotionEvent): FloatingKeyboard.Corner? {
            armedCorner = cornerAt(ev.x, ev.y)
            downGeometry = floatingGeometry
            rawDownX = ev.rawX
            rawDownY = ev.rawY
            resizing = false
            origin = null
            lastRequestedW = -1
            lastRequestedH = -1
            return armedCorner
        }

        private fun exceedsSlop(ev: MotionEvent): Boolean =
            kotlin.math.abs(ev.rawX - rawDownX) > floatingTouchSlop ||
                kotlin.math.abs(ev.rawY - rawDownY) > floatingTouchSlop

        /**
         * 手指移出窗口后，坐标会被夹在窗口边界上（实测 raw 也冻在「窗宽/窗高 − 1」），
         * 位移再也长不大 —— 右 / 下角往外拉时这条会卡死在 slop 之内，面板永远放不大。
         * 贴到窗口那条边就当作「要往外拉」：此刻开始缩放，窗口随即跟着长大，手指又回到窗内，
         * 后面的位移就正常了。
         */
        private fun pinnedOutside(ev: MotionEvent): Boolean {
            val corner = armedCorner ?: return false
            val eps = 2f
            val xEdge = if (corner.movesLeftEdge) ev.x <= eps else ev.x >= width - eps
            val yEdge = if (corner.movesTopEdge) ev.y <= eps else ev.y >= height - eps
            return xEdge || yEdge
        }

        /** 过阈值：抓一份起点快照，转入「改尺寸」状态（返回 null 表示这一帧没条件开始） */
        private fun beginResize(): Boolean {
            val corner = armedCorner ?: return false
            val geometry = floatingGeometry ?: return false
            if (floatingNaturalW <= 0 || floatingNaturalH <= 0) return false
            resizing = true
            armedCorner = corner
            origin = geometry
            originWinW = floatingWinW
            originWinH = floatingWinH
            originContentH = (floatingWinH - floatingHandleHeightPx()).coerceAtLeast(1)
            // 位移从**按下点**算：手指移出窗口后坐标被夹在边界上，从「过阈值的那个点」算永远是 0，
            // 面板就再也放不大了（实测右 / 下角往外拉完全没反应）
            rawStartX = rawDownX
            rawStartY = rawDownY
            return true
        }

        private fun resetGesture() {
            resizing = false
            armedCorner = null
            downGeometry = null
            origin = null
            lastRequestedW = -1
            lastRequestedH = -1
        }

        /**
         * 第二指落下：整手作废。
         *
         * 四角拉伸的位移基准是「第一指的 raw 起点」，而 `rawX/rawY` 取的是 index 0：
         * 第二指落下、第一指先抬之后，两者分属两根手指 —— 差值即一次跳变，抬手还会把
         * 跳变后的几何写盘。作废后 [beginResize] 因 `armedCorner == null` 恒 false，
         * 剩余 MOVE 只是被忽略。故意不处理 `ACTION_POINTER_UP`：作废时已无手可复位。
         */
        private fun abandonGesture(): Boolean {
            val was = resizing
            resetGesture()
            if (was) persistFloatingGeometry()
            return was
        }

        private fun applyResizeMove(ev: MotionEvent) {
            val start = origin ?: return
            val corner = armedCorner ?: return
            val next = FloatingKeyboard.resizeTo(
                start, corner,
                (ev.rawX - rawStartX).toInt(),
                (ev.rawY - rawStartY).toInt(),
                originWinW, originContentH,
                floatingNaturalW, floatingNaturalH,
            )
            // 百分比没变就不重排：1% 一步的量化在两帧之间常常是同一个值，白排一次会掉帧。
            // 比的是本帧算出的值 vs 上一帧算出的值，不能比 `floatingGeometry`：落地时会把
            // 被夹住的高度百分比重写成生效值，拿它比会让「夹住之后手指不动」也每帧重排一次。
            if (next.widthPercent == lastRequestedW && next.heightPercent == lastRequestedH) return
            lastRequestedW = next.widthPercent
            lastRequestedH = next.heightPercent
            // 对边按**起点**位置钉住：内容高会过倍率夹取与逐行取整，用模型值补位置会在
            // 上下限附近让整块面板平移（实测：顶边拖过下限后面板下沉 100px 而尺寸不变）
            applyFloatingResize(next, corner, start.x + originWinW, start.y + originWinH)
        }
    }

    /**
     * 四角拉伸的一帧：重算尺寸并落窗口。
     *
     * 不重量自然尺寸（拖动期间它不会变，每帧重量一次手感直接掉档），只用
     * [floatingNaturalW] / [floatingNaturalH] 与可伸缩块的缓存值；落地算式与套用存档
     * 共用 [applyGeometryToWindow]（两条路径不许各写一份）。
     *
     * [anchorRight] / [anchorBottom] 是按下那一刻窗口的右 / 下边缘（绝对坐标）：高度与宽度
     * 落地时要过夹取与取整，只有按它们反推才能保证对角真的不动。
     */
    private fun applyFloatingResize(
        geometry: FloatingKeyboard.Geometry,
        corner: FloatingKeyboard.Corner,
        anchorRight: Int,
        anchorBottom: Int,
    ) {
        applyGeometryToWindow(geometry, null, corner, anchorRight, anchorBottom)
    }

    /**
     * 长按把手：在 [FloatingKeyboard.SCALE_STOPS] 之间换档。
     *
     * 换档**保持中心点不动**（否则按一下尺寸变小，键盘会往左上跑一截，看着像被甩出去），
     * 随后按新尺寸重新夹取并落盘。
     *
     * 档位是等比的：拉成异形的面板按一次换档会回到等比（宽高都取 [FloatingKeyboard.Geometry.uniformPercent]
     * 的下一档）—— 留着一条「一键恢复正常比例」的路，比让档位在半拉伸状态上继续漂移更好理解。
     */
    private fun cycleFloatingScale() {
        val geometry = floatingGeometry ?: return
        if (floatingNaturalW <= 0 || floatingNaturalH <= 0) return
        val handleH = floatingHandleHeightPx()
        val screenW = resources.displayMetrics.widthPixels
        val areaH = floatingAreaHeight()
        val next = FloatingKeyboard.nextScaleStop(geometry.uniformPercent)
        val winW = FloatingKeyboard.windowWidthPx(floatingNaturalW, next)
        val winH = handleH + FloatingKeyboard.contentHeightPx(floatingNaturalH, next)
        val centerX = geometry.x + floatingWinW / 2
        val centerY = geometry.y + floatingWinH / 2
        val moved = FloatingKeyboard.clamp(
            FloatingKeyboard.Geometry(centerX - winW / 2, centerY - winH / 2, next),
            screenW, areaH, winW, winH,
        )
        floatingGeometry = moved
        // 尺寸变了要重排容器与窗口，走一次完整套用（随后用新几何覆盖一次位置）
        floatingResizeOverride = moved
        applyFloatingWindow()
        floatingResizeOverride = null
        persistFloatingGeometry()
        // 报**落地值**而不是请求档：可用高不足时上面会把 heightPercent 压低（L-1500）。
        val landed = floatingGeometry?.uniformPercent ?: next
        toast("键盘大小 ${FloatingKeyboard.clampPercent(landed)}%")
    }

    /**
     * 落盘：竖屏 / 横屏各写各的键。
     *
     * 方向判据必须与 [applyFloatingWindow] 的窗口尺寸计算**同源**（都用 [floatingIsPortrait]）：
     * 混用 `configuration.orientation` 与 `displayMetrics` 会在「系统认为横屏、物理尺寸仍是竖屏」
     * 的组合下把竖屏几何写进横屏键（或反过来），下次弹出即越界。
     */
    private fun persistFloatingGeometry() {
        val geometry = floatingGeometry ?: return
        val portrait = floatingIsPortrait()
        prefs.setFloatingGeometryRaw(portrait, FloatingKeyboard.serializeGeometry(geometry))
        Diagnostics.i(TAG, "悬浮键盘: 几何已存（${if (portrait) "竖" else "横"}）${FloatingKeyboard.serializeGeometry(geometry)}")
    }

    /** 「回到底部」：本次进程内不再对该包悬浮，窗口立回底部全宽 */
    private fun dockToBottom() {
        val pkg = floatingPackage
        if (pkg != null) floatingDocked.add(pkg)
        Diagnostics.i(TAG, "悬浮键盘: 回到底部（pkg=$pkg）")
        floatingActive = false
        applyFloatingWindow()
    }

    /**
     * 语音键盘视图：**按需创建**（MEM-06）。
     *
     * 类内不变量：`voiceView == null` ⟺ 语音视图未创建。三个消费方都必须按「可能为 null」处理：
     *  - [applyKeyboardMode]：voice 缺失时只让拼音树可见；
     *  - [applyTransparencyToVoicePanel]：缺失时直接返回 —— 这是原先漏掉的隐藏消费方，
     *    它用 `getChildAt(0)` 当语音视图，视图缺失时会把拼音树按语音面板的参数重刷一遍
     *    （`kb_bg` / `kb_divider` 命中即被改写，还白建 7 个 drawable）；
     *  - [switchToVoiceKeyboard]：进入语音前补建（此刻才真正需要这棵树）。
     */
    private fun ensureVoiceView(themeCtx: Context): View {
        voiceView?.let { return it }
        val voice = LayoutInflater.from(themeCtx).inflate(R.layout.keyboard, null)
        micButton = voice.findViewById(R.id.mic_button)
        statusDot = voice.findViewById(R.id.status_dot)
        statusLabel = voice.findViewById(R.id.status_label)
        hintLabel = voice.findViewById(R.id.hint_label)
        micButton?.setOnTouchListener { view, event ->
            val consumed = onMicTouch(event)
            // 无障碍：抬手时补 performClick。麦克风按钮没有 OnClickListener，
            // performClick 只向无障碍服务补发一次点击事件，不影响手势判定与录音逻辑。
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            consumed
        }
        // ⚠ 语音键盘与拼音键盘是**两套 View**（`keyboard.xml` / `keyboard_pinyin.xml`），
        // 同名 id 各自解析到自己的布局里，因此敲击反馈必须在两侧各自绑定，不能共用一次绑定。
        // ⚠ 麦克风键（mic_button）不挂钩：按下即开始录音，此刻播按键音会被 AudioRecord
        // 一并录进去、影响识别率。录音相关代码不动（2026-10-05）。
        voice.findViewById<View>(R.id.status_bar).setOnClickListener {
            KeyFeedback.fire(TapSound.G_FUNC)
            openSettings()
        }
        voice.findViewById<View>(R.id.key_comma).setOnClickListener {
            KeyFeedback.fire(TapSound.G_SYMBOL)
            commit("，")
        }
        voice.findViewById<View>(R.id.key_period).setOnClickListener {
            KeyFeedback.fire(TapSound.G_SYMBOL)
            commit("。")
        }
        voice.findViewById<View>(R.id.key_space).setOnClickListener {
            KeyFeedback.fire(TapSound.G_CONFIRM)
            commit(" ")
        }
        voice.findViewById<View>(R.id.key_enter).setOnClickListener {
            KeyFeedback.fire(TapSound.G_CONFIRM)
            performEnter()
        }
        // 语音键盘的「键盘」键：切到拼音键盘；长按仍切输入法
        voice.findViewById<View>(R.id.key_switch).setOnClickListener {
            KeyFeedback.fire(TapSound.G_FUNC)
            switchToPinyinKeyboard()
        }
        voice.findViewById<View>(R.id.key_switch).setOnLongClickListener {
            // 长按不会触发短按的 click ⇒ 短按那份反馈也不会发，这里补一次（与短按同组）
            KeyFeedback.fire(TapSound.G_FUNC)
            showImePicker()
            true
        }
        bindBackspace(voice.findViewById(R.id.key_backspace))
        voiceView = voice
        // 容器已存在（从拼音切进语音的场景）就补挂到最底层：与 onCreateInputView 里的挂载顺序一致
        keyboardContainer?.let { c ->
            if (voice.parent == null) {
                c.addView(voice, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        applyTransparencyToVoicePanel()
        return voice
    }

    /** 语音面板最小编辑键的 id（半透明键盘按档重建它们的键面背景；改 keyboard.xml 时同步） */
    private val voiceEditKeyIds = intArrayOf(
        R.id.key_switch, R.id.key_comma, R.id.key_period,
        R.id.key_space, R.id.key_backspace, R.id.key_enter,
    )

    /**
     * 按需抑制平台自带的点击音效与长按触觉。
     *
     * 那两份由 `View.performClick()` 与长按自己发出，而键盘自带引擎之后是重复的；且它只作用于
     * 有 `OnClickListener` 的键（字母键走自定义触摸，不触发），于是同一屏里功能键响两声、
     * 字母键响一声。开关没开时**必须还原**：那时平台那份是用户唯一的反馈来源。
     *
     * 覆盖两套键盘与两块面板：从 `keyboardContainer` 起整树递归（这两个标记在 `View` 上不继承），
     * 同时给每个容器挂上入树回调 —— 运行期按需建的键（候选词、面板按钮、密码数字条…）由它按
     * 当前策略补一次，只靠递归盖不住那些。
     */
    private fun applyFeedbackSuppression() {
        val container = keyboardContainer
        if (container == null) {
            // 静默跳过会让「没装上」没人知道 —— 抑制失效的表现是「平台一声 + 引擎一声」，不好归因。
            // 正常只在「设置页回调早于首次建过键盘视图」时走到，随后建树必然重放一次。
            Diagnostics.w(TAG, "平台反馈抑制未安装：keyboardContainer 为空（尚未建过键盘视图）")
            return
        }
        container.applyPlatformFeedbackPolicy(
            suppressSound = prefs.tapSoundEnabled,
            suppressHaptic = prefs.tapVibrateEnabled,
        )
    }

    /**
     * 半透明键盘：语音面板与 26 键面板同属「键盘面」，底色与键面一起跟透明度走
     * （面板底若是实心，切到语音面板就会跳色）。
     *
     *  - 纯色面（`kb_bg` 背板 / `kb_divider` 分隔线）走 plate 档，按色值识别；
     *  - 键面（6 个 `key_bg` 编辑键）与麦克风底盘（`mic_area_bg`）走 surface 档 ，
     *    它们是 drawable，色值识别扫不到，按当前档重建；
     *  - `mic_button`（MicButton）不参与（自绘）；其底盘已随 `mic_area` 一起处理。
     */
    private fun applyTransparencyToVoicePanel() {
        // 用字段而不是 `container.getChildAt(0)`（MEM-06）：语音树按需创建后，容器里第 0 个
        // 子视图在「语音缺失」时是**拼音树** —— 下标法会把语音面板的 plate/surface 参数
        // （kb_bg / kb_divider 命中即改写）与 7 个新 drawable 全糊到拼音树上，纯属白干且破坏配色。
        val voice = voiceView ?: return
        val ctx = keyboardThemeCtx ?: this
        val percent = prefs.keyTransparencyPercent
        // 值未变且视图没重建过：整树遍历与 7 个 drawable 重建都白做（MEM-31）。视图一变（换肤 /
        // 改外观会重建树）或档位一变，下面的重涂照走。
        if (voice === voiceTransparencyTarget && percent == voiceTransparencyPercent) return
        voiceTransparencyTarget = voice
        voiceTransparencyPercent = percent
        val plateAlpha = KeyTransparency.plateAlpha(percent)
        val surfaceAlpha = KeyTransparency.surfaceAlpha(percent)
        // 纯色面按档统一淡（与 26 键面板同一套识别规则）
        alphaFaces(
            voice,
            plateRgb = intArrayOf(ctx.getColor(R.color.kb_bg), ctx.getColor(R.color.kb_divider)),
            surfaceRgb = intArrayOf(),
            plateAlpha = plateAlpha,
            surfaceAlpha = surfaceAlpha,
        )
        voice.findViewById<View>(R.id.status_bar)?.setBackgroundColor(
            KeyTransparency.withAlpha(ctx.getColor(R.color.kb_bg), surfaceAlpha),
        )
        // drawable 面（颜色识别扫不到）：麦克风底盘与 6 个编辑键按档重建。
        // 底盘必须重建为同款圆角 shape（mic_area_bg 是 16dp 圆角），
        // 直接 setBackgroundColor 会丢掉圆角，0% 时也看得出来。
        voice.findViewById<View>(R.id.mic_area)?.background =
            buildRoundedFaceBackground(ctx, R.color.surface_hi, surfaceAlpha, 16f)
        for (id in voiceEditKeyIds) {
            voice.findViewById<View>(id)?.background = buildKeyFaceBackground(ctx, surfaceAlpha)
        }
    }

    /**
     * 把 [v] 及其整棵子树里所有「纯色面」按档位套 alpha
     * （与 `PinyinKeyboardView.alphaFaces` 是同一套规则的两份实现，改一处必须同步另一处）：
     *  - RGB ∈ [plateRgb]（背板类：无文字）→ [plateAlpha]；
     *  - RGB ∈ [surfaceRgb]（内容面类：带文字/内容）→ [surfaceAlpha]。
     */
    private fun alphaFaces(
        v: View,
        plateRgb: IntArray,
        surfaceRgb: IntArray,
        plateAlpha: Float,
        surfaceAlpha: Float,
    ) {
        val c = (v.background as? ColorDrawable)?.color
        if (c != null) {
            val rgb = c and 0x00FFFFFF
            val target = when {
                plateRgb.any { (it and 0x00FFFFFF) == rgb } -> plateAlpha
                surfaceRgb.any { (it and 0x00FFFFFF) == rgb } -> surfaceAlpha
                else -> -1f
            }
            if (target >= 0f) v.setBackgroundColor(KeyTransparency.withAlpha(c, target))
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                alphaFaces(v.getChildAt(i), plateRgb, surfaceRgb, plateAlpha, surfaceAlpha)
            }
        }
    }

    /**
     * 半透明键盘：把键盘视图上方（窗口内）所有祖先的不透明背景清掉，并打印诊断。
     *
     * 为什么需要：窗口或框架容器可能自带不透明底色（主题 windowBackground、框架的输入视图
     * 容器），只要它们还在，键面/背板的 alpha 就只会与这层底色混合，永远透不出后面的应用
     * （真机症状：透明度调了但毫无变化）。只清祖先，不动键盘自己的各层。
     *
     * 必须在视图真正挂到窗口之后调用（onCreateInputView 返回时还没有 parent），故走 post。
     */
    private fun clearOpaqueAncestorBackgrounds(view: View) {
        var parent: ViewGroup? = view.parent as? ViewGroup
        var depth = 0
        while (parent != null && depth++ < 8) {
            val bg = parent.background
            if (bg != null) {
                val color = (bg as? ColorDrawable)?.color
                Diagnostics.i(
                    TAG,
                    "半透明: 清掉祖先背景 ${parent.javaClass.simpleName} " +
                        (color?.let { String.format(java.util.Locale.US, "#%08X", it) } ?: bg.javaClass.simpleName),
                )
                parent.background = null
            }
            parent = parent.parent as? ViewGroup
        }
        val decorBg = window?.window?.decorView?.background
        Diagnostics.i(
            TAG,
            "半透明: 窗口 fmt=${window?.window?.attributes?.format} " +
                "decorBg=${(decorBg as? ColorDrawable)?.let { String.format(java.util.Locale.US, "#%08X", it.color) } ?: "无"}",
        )
    }

    private fun applyKeyboardMode() {
        val pinyin = pinyinView ?: return
        val voice = voiceView
        if (voice == null) {
            // 语音树不存在（语音关闭 / 默认拼音模式）：只有拼音一棵树要管。
            // 必须显式置 VISIBLE —— 上一次会话可能是语音模式（那是另一份视图，但复用同一容器语义），
            // 不许把「不可见」的状态带过来。
            pinyin.visibility = View.VISIBLE
            Diagnostics.i(TAG, "applyKeyboardMode: $keyboardMode（无语音视图，仅拼音树）")
            return
        }
        when (keyboardMode) {
            KeyboardMode.VOICE -> {
                voice.visibility = View.VISIBLE
                pinyin.visibility = View.GONE
            }
            KeyboardMode.PINYIN -> {
                voice.visibility = View.GONE
                pinyin.visibility = View.VISIBLE
                // 调试：拼音键盘刚变为可见，等一帧布局完成后输出按键坐标供自动化定位
                ui.postDelayed({
                    if (pinyinKeyboard?.width != 0) {
                        Diagnostics.i(TAG, "拼音键盘坐标: ${pinyinKeyboard?.getFunctionKeyPositions()}")
                        Diagnostics.i(TAG, "拼音键盘候选栏: ${pinyinKeyboard?.getCandidateBarPosition()}")
                    }
                }, 150L)
            }
        }
        Diagnostics.i(TAG, "applyKeyboardMode: $keyboardMode")
    }

    private fun switchToPinyinKeyboard() {
        // 从语音切走时若还在录音，直接丢弃（防止结果落到别的输入框）
        if (mode != Mode.NONE) stopRecording(commit = false)
        keyboardMode = KeyboardMode.PINYIN
        applyKeyboardMode()
        // 离开语音面板：按「收起键盘」同口径排一次空闲关闭（MEM-13）——
        // 否则用户切回拼音后长连接会一直挂着，直到下一次收键盘才排上
        asr?.scheduleIdleClose()
    }

    /**
     * 按需装配语音组件。只有「语音输入」开关为开时才真正创建。
     *
     * 幂等：已创建则直接返回。开关关闭时本方法不做任何事，
     * 于是 AsrClient / MicRecorder 始终为 null，语音完全沉寂、零内存占用。
     * 设置页保存会重启 IME 进程，所以开关变更后重新执行 onCreate 即自动生效。
     */
    private fun ensureVoiceReady() {
        if (!prefs.voiceInputEnabled) {
            Diagnostics.i(TAG, "语音输入已禁用：不创建语音组件、不连接服务端")
            return
        }
        registerNetwork()
        if (asr != null) return
        // 后端选择（设置页「语音转为文字」→ 识别服务）：各后端对外都是同一个 [SpeechClient]。
        // 分叉一律交给 [SpeechClients.create]，与「语音测试」共用同一处，新增后端只改工厂。
        val backend = prefs.voiceBackend
        asr = SpeechClients.create(
            prefs = prefs,
            onState = { state, detail -> ui.post { renderLink(state, detail) } },
            onMessage = { message -> ui.post { handleResult(message) } },
        )
        recorder = MicRecorder(
            onChunk = { chunk -> asr?.sendChunk(chunk) },
            onLevel = { level -> ui.post { micButton?.updateLevel(level) } },
            onError = { message -> ui.post { onRecorderError(message) } },
            onSilence = { ui.post { onSilenceDetected() } },
        )
        // 刻意**不在这里建连**（MEM-13 懒连接）：onCreate 时用户可能根本不用语音，
        // 提前连上等于给整台手机挂了一条每 20 秒响一次的长连接（服务端 websockets 默认 ping）。
        // 连接改由「进入语音键盘」与「语音面板可见时的弹键盘」触发（见 switchToVoiceKeyboard /
        // onStartInputView）；首次点麦克风的握手延迟由「切进面板即开始连」覆盖。
        Diagnostics.i(
            TAG,
            "语音输入已启用：语音组件已装配（backend=$backend，连接推迟到进入语音面板）",
        )
    }

    private fun switchToVoiceKeyboard() {
        // 总开关优先：语音关闭时静默拒绝（不提示、不建实例），入口彻底置空
        if (!prefs.voiceInputEnabled) {
            Diagnostics.i(TAG, "语音输入已禁用，忽略进入语音键盘的请求")
            return
        }
        val client = asr ?: run {
            Diagnostics.w(TAG, "语音输入已启用但语音组件未装配，拒绝进入语音功能")
            return
        }
        // 懒连接（MEM-13）：进入语音面板就是要用语音，此刻才建连。
        // 闸门必须同时放行 CONNECTING —— 建连是异步的，若只认 ONLINE，用户会被自己刚触发的
        // 连接挡在门外（「点进去说连不上」），而状态条其实正显示「连接中…」。
        //
        // 异常兜底：`prefs.wsUrl` 由用户填的 host 拼成，非法地址会让 Request.Builder().url() 抛
        // IllegalArgumentException。懒连接把建连搬到了「用户动作」上，抛出去就是点语音面板时崩 IME，
        // 故这里接住，落到下面的离线闸门同一套提示上。
        runCatching { client.connect() }.onFailure {
            Diagnostics.e(TAG, "语音连接建立失败: ${it.javaClass.simpleName} ${it.message}", it)
        }
        if (client.state != LinkState.ONLINE && client.state != LinkState.CONNECTING) {
            Diagnostics.i(TAG, "语音服务未连通(${client.state})，拒绝进入语音功能")
            runCatching {
                Toast.makeText(
                    this,
                    when (VoiceBackend.of(prefs.voiceBackend)) {
                        VoiceBackend.XF -> TEXT_XF_OFFLINE
                        VoiceBackend.OAI -> TEXT_OAI_OFFLINE
                        // else 是自建那条，会把 NAS 的 host:port 报给用阿里百炼的用户
                        VoiceBackend.ALI -> TEXT_ALI_OFFLINE
                        // 腾讯云 / Azure 各自一支同理：落到 else 会说「自建服务端未连接（host:port）」
                        VoiceBackend.TENCENT -> TEXT_TENCENT_OFFLINE
                        VoiceBackend.AZURE -> TEXT_AZURE_OFFLINE
                        // 百度 / Deepgram 同理：落到 else 会说「自建服务端未连接（host:port）」
                        VoiceBackend.BAIDU -> TEXT_BAIDU_OFFLINE
                        VoiceBackend.DEEPGRAM -> TEXT_DEEPGRAM_OFFLINE
                        VoiceBackend.LOCAL -> TEXT_LOCAL_OFFLINE
                        else -> getString(R.string.voice_offline_blocked, prefs.host, prefs.port)
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure { Diagnostics.w(TAG, "提示语音离线失败: ${it.message}") }
            return
        }
        // 切到语音键盘同样要作废在途翻译（2026-10-03，L-641）：它不是会话边界，代际不会自增，
        // 于是译文回调会走完提交链、`commitText` 压在语音的预编辑区间上（屏上文本抖动/错序，
        // 用户正在说话却看到一段来历不明的中文），而两笔功能同时在计费。
        // 互斥必须是**双向**的：`startTranslate` 早已拦「录音中」，这里补上反方向。
        cancelTranslate(notify = true)
        // 从拼音切走时若有未上屏内容，先提交首候选
        pinyinKeyboard?.commitComposing()
        // 搜索态必须一并退出：面板在语音键盘下不可见却仍处激活态，
        // 切回拼音后 26 键输入会被「隐形路由」进搜索框（用户以为在打字）。
        pinyinKeyboard?.hideSearchPanel()
        // 剪贴板面板同理（2026-10-02）：上面那条理由对它**逐字成立** —— 它也挂在被 GONE 的
        // 拼音视图上、`clipboardActive` 仍为 true。语音期间它既不可见、又把 `hasActiveOverlay`
        // 一直顶成真（定时换肤被无限延后），切回拼音后还会带着上一条历史原样弹出。
        // 与 `onFinishInputView` 的三行处置对齐（那三个面板一起收）。
        pinyinKeyboard?.hideClipboardPanel()
        pinyinKeyboard?.hideGalleryPanel()
        // 语音树可能还没建（MEM-06：默认拼音模式的用户从没触发过它）——此刻才真正需要：
        // 建好会顺带挂进容器第 0 位并刷一次面板透明度；已有则原样返回
        ensureVoiceView(keyboardThemeCtx ?: ThemeManager.themedContext(this, prefs))
        keyboardMode = KeyboardMode.VOICE
        applyKeyboardMode()
    }

    /**
     * 宿主改了光标/选区时（用户点了别处、宿主程序自己改了）让拖选状态失效。
     *
     * [selectionAnchor]/[selectionFocus] 是我们记下的绝对下标，只在拖选会话内有意义；
     * 宿主把光标移到别处后它们指向的区间与用户意图无关，再按方向键会以旧 Anchor 重新
     * `setSelection`，选区整个错位，接下来的复制 / 输入都作用在错误的位置上（原实现没有
     * 实现本回调，平台提供的这个同步点被完全漏掉）。
     *
     * 采用「退出拖选」而不是「把 Anchor 挪到新位置」：后者要求回调与我们的 setSelection
     * 严格配对，做不到时就会以错位的 Anchor 继续拖选；退出最坏只是用户再点一次 ◉。
     */
    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd,
        )
        // 宿主文本 / 光标变化 ⇒ 用户已在输入：展开的动作排一并收起（2026-10-09）。
        // 放在 super 之后第一行、所有早退之前 —— 英文 / 符号 / 数字层走 `onCommitText` 直出上屏，
        // 不刷新候选栏，refreshCandidateBar 的兜底判据覆盖不到这条路径。
        pinyinKeyboard?.resetActionPanel()
        // 先认领：命中任意一个在途期望值就是我们自己造的（乱序回调也能认出，见 SelectionExpectations）。
        // 认领要在 selectionActive 判断之前做 —— 不在拖选时同样要把期望消费掉，不能留着垫给外部变化。
        val ours = selectionExpectations.consumeIfOurs(newSelStart, newSelEnd)
        if (!selectionActive) return
        if (ours) return
        if (selectionAnchor >= 0 && selectionFocus >= 0) {
            val (curStart, curEnd) = TextSelection.normalizedSelection(selectionAnchor, selectionFocus)
            // 部分宿主会重复回传同一选区，此时仍在我们预期的拖选范围内，保持持续拖选
            if (newSelStart == curStart && newSelEnd == curEnd) return
        }
        Diagnostics.i(TAG, "宿主改动选区[$newSelStart,$newSelEnd]，退出拖选（Anchor/Focus 已失效）")
        clearSelectionState()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        Diagnostics.i(TAG, "onFinishInput: 会话结束 mode=$mode")
        Diagnostics.event("IME", "FinishInput", "mode=$mode")
        // 停掉可能仍在运行的录音/延时任务
        if (mode != Mode.NONE) stopRecording(commit = false)
        stopVoiceBackspace?.invoke()
        ui.removeCallbacks(autoStopRunnable)
        ui.removeCallbacks(startHoldRunnable)
        // 会话边界：在途翻译作废（2026-09-30）。onFinishInput 早于下一个输入框的
        // onStartInputView，而译文回调走 `ui.post` —— 不在**这里**作废的话，结果可能在
        // 「新框已开始、onStartInputView 尚未跑到」的窗口里，经回调闭包里的旧 connection
        // 提交进用户已经离开的那个输入框。
        // ⚠ notify 必须在这里就传 true（2026-10-03，L-603 的回归）：本回调先于
        // onStartInput / onStartInputView 执行，并且在这里就把 `translateInFlight` 复位了 ——
        // 若此处静默，后面两处 `notify = true` 取到的 `wasInFlight` 恒为 false ⇒
        // 「翻译已取消」在同 App 换输入框（最高频的边界）这条路径上永不弹。
        // 上一版正是把「去重」理解成「这里别弹、留给后面弹」，而后面已经没得弹了。
        // `wasInFlight` 快照仍保证整条链路上最多弹一次。
        cancelTranslate(notify = true)
        // 硬件候选条：会话边界清内核状态并收起候选条（避免拼音串跨输入框残留）
        if (injectedHwActive) resetInjectedHardwareMode("onFinishInput")
        clearHardwareEnglishOverride()
        consumedKeys.clear()
        hwCore.clear()
        updateHardwareCandidates()
    }

    /**
     * 硬件键盘接管是否真正生效：开关开**且**确实接入了物理键盘。
     *
     * `configuration.keyboard == KEYBOARD_NOKEYS` 时是普通手机软键盘模式，必须原样放行
     * 完整面板（软键盘零回归）。只有物理键盘在场时才禁止自动弹完整面板 ——
     * 那一场景用户输入交给 [HardwareInputCore]，弹的只是 [HardwareCandidateBar] 候选条。
     */
    private fun hwModeActive(): Boolean =
        prefs.hardwareKeyboardEnabled &&
            resources.configuration.keyboard != Configuration.KEYBOARD_NOKEYS

    /**
     * 硬件输入接管总闸：物理硬件模式，或投屏注入键激活的虚拟硬件会话。
     * 软键盘路径（两者皆否）必须零回归。
     */
    private fun hardwareKeyInputActive(): Boolean =
        hwModeActive() || (injectedHwActive && prefs.hardwareKeyboardEnabled)

    /**
     * 是否满足「投屏 SDK 注入键」启动条件：开关开启、事件来自键盘源、
     * 且是可进入拼音 / 英文内核的字母键。方向键 / 音量键 / 数字等不激活虚拟会话。
     */
    private fun canStartInjectedHardwareMode(event: KeyEvent): Boolean =
        prefs.hardwareKeyboardEnabled &&
            event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            PhysicalKeyMap.letterOf(event.keyCode, event.unicodeChar) != null

    /**
     * 激活虚拟硬件会话：先提交软键盘可能残留的组合态，再清内核并刷新窗口显示态。
     * 完整软面板若此前已显示，[updateInputViewShown] 会按 [onEvaluateInputViewShown] 收起它。
     */
    private fun activateInjectedHardwareMode() {
        if (!injectedHwActive) {
            injectedHwActive = true
            Diagnostics.i(TAG, "投屏注入键接管：激活虚拟硬件会话")
        }
        pinyinKeyboard?.commitComposing()
        hwCore.clear()
        updateInputViewShown()
        touchInjectedHwTimeout()
    }

    /** 记录一次注入键动作并重置空闲超时。 */
    private fun touchInjectedHwTimeout() {
        injectedLastActionAt = SystemClock.uptimeMillis()
        ui.removeCallbacks(injectedHwIdleTimeout)
        if (injectedHwActive) {
            ui.postDelayed(injectedHwIdleTimeout, INJECTED_HW_IDLE_TIMEOUT_MS)
        }
    }

    /**
     * 结束虚拟硬件会话并复位相关状态。
     *
     * 先清标志再刷新候选条，让候选条隐藏态回到框架默认可见性（不是注入期间的 GONE）；
     * [hideWindow] 为 true 时再收起窗口，避免在恢复软键盘的路径上误收窗口。
     */
    private fun resetInjectedHardwareMode(reason: String, hideWindow: Boolean = false) {
        if (!injectedHwActive) return
        Diagnostics.i(TAG, "投屏注入键接管：结束虚拟硬件会话（$reason）")
        injectedHwActive = false
        injectedLastActionAt = 0L
        ui.removeCallbacks(injectedHwIdleTimeout)
        consumedKeys.clear()
        hwCore.clear()
        clearHardwareEnglishOverride()
        updateHardwareCandidates()
        if (hideWindow) runCatching { requestHideSelf(0) }
    }

    /**
     * 注入会话空闲超时：仍有未上屏拼音就原样落字（与物理模式未消费键同口径），
     * 然后结束会话并收起候选窗。
     */
    private fun onInjectedHwIdleTimeout() {
        if (!injectedHwActive) return
        if (hwCore.hasComposing()) applyHardwareResult(hwCore.enter())
        resetInjectedHardwareMode("空闲超时", hideWindow = true)
    }

    /**
     * 系统每次请求显示 IME 窗口的闸门（InputMethodService 内部所有显示路径都经它判定：
     * 编辑框聚焦自动唤起 / [requestShowSelf] / 配置变化后的自动恢复显示）。
     *
     * 「自动唤起键盘」关闭时返回 false，从源头拒绝一切显示请求，窗口永不显示，
     * 系统端 mShowInputRequested 保持 false，不会形成「唤起 → 隐藏 → 系统重新唤起」循环。
     *
     * 硬件接管模式（物理键盘在场）同样返回 false —— 彻底禁止自动弹完整输入法面板。
     * 候选条走独立的 [android.inputmethodservice.InputMethodService.setCandidatesViewShown] 通道，
     * 不受本闸门约束（那条路径内部 showWindow(false)，只显示 candidates 窗口）。
     */
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        if (!prefs.autoShowKeyboard) {
            Diagnostics.i(TAG, "自动唤起键盘：关闭，禁止主动显示 IME")
            return false
        }
        // 投屏注入会话：空闲（无未上屏拼音且过了动作宽限窗、非配置变更）时结束会话并交回软键盘；
        // 仍在组合 / 刚有注入键动作时继续拒绝完整面板，避免候选条与完整面板叠出。
        if (injectedHwActive && !hwModeActive()) {
            val idle = !hwCore.hasComposing() &&
                !configChange &&
                SystemClock.uptimeMillis() - injectedLastActionAt >= INJECTED_SHOW_RESET_GRACE_MS
            if (!idle) {
                Diagnostics.i(TAG, "投屏注入键接管：软键盘显示请求暂缓（组合中或刚有注入键）")
                return false
            }
            resetInjectedHardwareMode("软键盘显示请求")
        }
        if (hwModeActive()) {
            Diagnostics.i(TAG, "硬件键盘接管：禁止弹完整面板（候选条走独立通道）")
            return false
        }
        return super.onShowInputRequested(flags, configChange)
    }

    /**
     * 与 [onShowInputRequested] 配对：系统在配置变化（键盘接入 / 拔掉、旋转）后重新评估
     * 视图该不该显示时走这里。硬件接管模式拒绝显示完整面板（候选条独立显示）。
     */
    override fun onEvaluateInputViewShown(): Boolean {
        if (hardwareKeyInputActive()) return false
        return super.onEvaluateInputViewShown()
    }

    /**
     * 候选条隐藏时的可见性：投屏注入会话内把隐藏态改成 [View.GONE]，
     * 否则框架默认 INVISIBLE 会让不可见的候选窗仍占窗口区域。
     * 退出注入会话后恢复框架默认值。
     */
    override fun getCandidatesHiddenVisibility(): Int {
        if (floatingActive) return View.GONE
        if (injectedHwActive && !hwModeActive()) return View.GONE
        return super.getCandidatesHiddenVisibility()
    }

    /**
     * 主题决策变了就用新色板重建键盘。
     *
     * 两个触发源：① 设置页改主题，同进程直接调 [notifyThemeChanged]（键盘正显示时立即换肤）；
     * ② [onStartInputView]，覆盖「定时模式在键盘收起期间跨过了切换点」。
     * 键盘视图尚未创建（appliedThemeDark 为 null）时无需处理：onCreateInputView 会读到新值。
     */
    private fun applyThemeIfNeeded() {
        val wantDark = ThemeManager.isDark(this, prefs)
        // 硬件候选条不受键盘视图重建早退影响：无论本次是否重建视图，先把配色同步到当前主题
        hwCandidateBar?.setDark(wantDark)
        if (appliedThemeDark != null && appliedThemeDark != wantDark) {
            // 录音中进行时不能重建：视图重建会整只换掉 MicButton 与其长按态，
            // 这一段录音随之丢失。记下待应用，等 stopRecording 收尾后补重建。
            if (mode != Mode.NONE) {
                pendingThemeWhileRecording = true
                Diagnostics.i(TAG, "主题变更: 录音中，延后到本段语音结束换肤")
                return
            }
            // 视图上有用户正在进行的状态（未上屏拼音/预测、剪贴板 / 搜索 / 方向面板、密码模式、
            // 手指按住的键）时不动视图：重建会把它们静默丢弃/关闭（宿主输入框毫无变化）。
            // 延后到下次弹出 ，onStartInputView 会再判一次。密码模式的复原三元组只活在旧视图上 ⇒
            // 漏掉它就是「打字期间键盘变回普通键盘且回不去」（BUG.md L-87）。
            // ⚠ 按住态（L-1442）不是视图内的状态：旧树收不到 UP、新树不知道有手指按着，
            // 这一次按键连字符都丢（不只是高亮消失），故与上面几项同列。
            if (pinyinKeyboard?.let {
                    it.hasPendingInput || it.hasActiveOverlay || it.hasPressedKey
                } == true
            ) {
                Diagnostics.i(TAG, "主题变更: 视图有未完成操作（输入 / 面板 / 按住键），延后到下次弹出换肤")
                return
            }
            Diagnostics.i(TAG, "主题变更: 重建键盘（${if (wantDark) "暗色" else "亮色"}）")
            recreateKeyboardView()
        }
    }

    /**
     * 用最新配置重建键盘视图（换肤与符号布局变更共用）。
     * 新视图创建时读取全部最新数据，所以顺手清掉「符号布局待重建」标记。
     */
    private fun recreateKeyboardView() {
        pendingSymbolLayoutRebuild = false
        pendingThemeWhileRecording = false
        // 旧视图连同它的三个面板一起被换掉：面板的后台扫描靠各自的刷新令牌判停，而重建不走
        // 面板的「打开 / 收起」入口（令牌不会自己失效）⇒ 先明确收工，否则旧面板会把任务跑完、
        // 把结果 post 到已脱离视图树的列表上，还占着单线程的 BackgroundIo（BUG.md L-17）。
        pinyinKeyboard?.stopPanelBackgroundWork()
        // 重建换新视图：旧视图的按键配对一并作废
        consumedKeys.clear()
        setInputView(onCreateInputView())
        // 换视图后重放敏感框抑制（BUG.md L-96）与「翻译中」状态：新视图这两个字段默认 false，
        // 不重放会在密码框里把候选学进词频、或在在途翻译时让按钮渲染成**可点的「翻译」**
        // 而 IME 侧闸门还关着（点击被静默吞掉）。
        // 2026-10-03 起，这两个重放已统一放进 `onCreateInputView()` 末尾
        // （凡新建视图就重放，框架自己调它时也覆盖），这里保留一份是幂等的兜底：
        // setInputView 同步更新 pinyinKeyboard，重放仍落在新视图上。
        pinyinKeyboard?.setSuppressLearning(suppressLearningForSession)
        pinyinKeyboard?.setTranslating(translateInFlight)
        pinyinKeyboard?.setHostImageCapable(hostImageCapableForSession)
    }

    /** 排序页/收藏编辑页改动符号数据后重建键盘视图（companion 的 [onSymbolLayoutChanged] 转发到这里） */
    fun rebuildInputViewForSymbolLayout() {
        val keyboard = pinyinKeyboard ?: return
        // 与换肤一致地不打断未上屏输入：重建会清空拼音串/预测词，用户以为输入被吞。
        // 该路径真实可达：在编辑页「添加符号」对话框里打了一半拼音就按 Home / 锁屏，
        // Activity.onPause 会先于 IME 提交触发（真机日志实证 2026-09-22）。
        // 这里不看面板态：编辑页场景下面板不可能正被使用，而推迟会造成「改了符号不生效」。
        // 按住态（L-1442）要看：悬浮键盘可以盖在编辑页上，一手按住字母键、一手点符号排序，
        // 重建就把那次按键连字符一起换掉 —— 与换肤同一个缺陷面，两处判据必须一致。
        if (keyboard.hasPendingInput || keyboard.hasPressedKey) {
            // 记下待重建：框架跨会话复用同一个键盘视图，「下次创建」不会自然到来 ，
            // 靠 onStartInputView 的补重建兜底，否则用户会一直看到旧符号（真机已复现）。
            pendingSymbolLayoutRebuild = true
            Diagnostics.i(TAG, "符号分组顺序/收藏变更: 视图有未上屏输入或按住键，延后到下次弹键盘重建")
            return
        }
        Diagnostics.i(TAG, "符号分组顺序/收藏变更: 重建键盘视图")
        recreateKeyboardView()
    }

    /**
     * 定时换色的准点定时器：与页面**共用同一份实现**（[ThemeManager.ScheduledThemeTicker]，`BUG.md` L-476）。
     *
     * 弹出时排下一次（[onStartInputView] 里紧挨着的 [applyThemeIfNeeded] 已经先对过表），
     * 收起时撤掉 —— 键盘不显示的那段时间到点检查交给下次弹出。
     * 到点做什么由这个 lambda 定：直接调 [applyThemeIfNeeded]，它自己会跳过「档位没变」与
     * 「视图上有未完成操作（未上屏输入 / 面板 / 密码模式 / 按住键）」两种情形（后者延后到下次弹出）。
     */
    private val themeTicker by lazy {
        ThemeManager.ScheduledThemeTicker(prefs) { applyThemeIfNeeded() }
    }

    /** 词库加载的重试上限（含 onCreate 那次预加载）：失败后不能无限重试 */
    private val MAX_PINYIN_LOAD_ATTEMPTS = 3

    /** 已发起的加载尝试次数（主线程写、后台日志线程读，故 @Volatile） */
    @Volatile
    private var pinyinLoadAttempts = 1

    /**
     * 词库加载失败后的补试（每次键盘弹出最多发起一次）。
     *
     * onCreate 的预加载失败只留一条日志，而 `PinyinEngine.load` 带守卫 —— 不补试的话，
     * 本次进程内会一直是「没有任何候选」，用户只能靠系统重建输入法进程恢复。
     *
     * 判据必须同时看 `isLoaded` 与 `isFullyLoaded`：只看前者会漏「索引段失败」（单字表已在位、
     * 索引还没好），只看后者会漏「字表零行但索引成功」（`loaded=false && fullLoaded=true`，
     * 此时 `query` 恒返回空候选；但 `PinyinKeyboardView` 里 `!PinyinEngine.isLoaded` 的分支更早命中，
     * 已显示「词库加载中…」，并非空白；闸门修复后补试可发起至多 3 次，耗尽后状态位不复位
     * ⇒ 残留只是文案口径（进行时提示）与缺终态提示）。
     * 加载正在进行时不占用重试次数（`isLoading` 守卫），冷启动那 0.5~0.7s 里用户可能反复弹键盘。
     *
     * `load` 幂等且加锁：已全量就绪时这里只做一次 volatile 读；补试走独立守护线程，
     * 绝不占用主线程（全量加载实测 6~10.7s，放主线程必定 ANR）。
     */
    private fun retryPinyinLoadIfNeeded() {
        if ((PinyinEngine.isLoaded && PinyinEngine.isFullyLoaded) || PinyinEngine.isLoading) return
        if (pinyinLoadAttempts >= MAX_PINYIN_LOAD_ATTEMPTS) return
        val attempt = ++pinyinLoadAttempts
        Thread({
            // 同上（BUG.md L-1154）：补试与预加载是同一段重活，优先级要一致
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runCatching { PinyinEngine.load(this) }
                .onSuccess { Diagnostics.i(TAG, "词库补试加载成功（第 $attempt 次尝试）") }
                .onFailure {
                    Diagnostics.e(TAG, "词库补试加载失败（第 $attempt 次尝试）: ${it.message}", it)
                    // 耗尽后闸门用 >= 封死，本分支是最后一次补试的真实终态：逐次失败日志
                    // 看不出「此后不自愈」，留一条 W 供真机 logcat 与诊断包判定。
                    if (attempt >= MAX_PINYIN_LOAD_ATTEMPTS) {
                        Diagnostics.w(TAG, "词库补试已耗尽（共 $MAX_PINYIN_LOAD_ATTEMPTS 次加载尝试），本进程不自愈，需重启输入法")
                    }
                }
        }, "jinn-pinyin-retry").apply { isDaemon = true }.start()
    }

    /**
     * 会话边界（比 [onStartInputView] **更早**，且不依赖窗口是否显示）：宿主调 `restartInput()`
     * 或同会话内换框而框架跳过 `doFinishInput` 时，上一个输入框的在途翻译必须作废
     * （2026-10-03，L-496）—— 否则结果可能落回旧框、或经旧 connection 落到别处。
     */
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        // notify：这一类边界用户最可能没预期（切框 / 旋转 / 分屏拖动），丢的又往往是
        // 已经出网、正在计费的大模型请求（2026-10-03，L-603）
        cancelTranslate(notify = true)
        // 去重指纹**跨输入框无意义**：A 框翻过的 「hello」，在 B 框输入 「hello」 后点翻译会被
        // 自己的去重挡回去，而提示让用户「改动原文」—— 在新框里改这句毫无意义（2026-10-03，L-655）。
        lastSentKey = ""
        // 结果侧指纹同理（BUG.md L-1308）：B 框里恰好有同一段文本时不该被 A 框的记录拦下
        lastCommittedText = ""
        // 新会话起点：不把旧会话的按键配对（含尚未抬起的按下）带进新输入框
        consumedKeys.clear()
        // 隐私抑制要在这里就算出来：本回调比 [onStartInputView] 更早，而框架在「同会话内换框 /
        // restartInput()」时**可能不重发** onStartInputView（`startTranslate` 的密码框判据处即实例，
        // 见本文件「焦点从普通框切到密码框可能不重发该回调」那段说明）。
        // 晚一步算的后果是：在密码框里选候选会被写进 user_freq.txt。
        // ⚠ 但不能在这里调 `configure()` / `commitComposing()` 清 composing：本回调早于宿主
        // 结束组合态，此时清 IME 侧 composing 而不经宿主，宿主会把残余拼音当纯文本补进旧框
        // （实测：收件人框打「ni」后点正文框，收件人里留下「ni」+ 后续字）。
        // composing / 面板 / 密码键盘的复位交给 onStartInputView 的 configure（那时组合态已由
        // 框架正常收尾），路径上只补「不依赖宿主」的 IME 侧标记。
        suppressLearningForSession = InputFieldPrivacy.suppressLearning(
            info?.inputType,
            info?.imeOptions ?: 0,
        )
        blocksHardwareInputForSession = InputFieldPrivacy.blocksHardwareInput(info?.inputType)
        pinyinKeyboard?.setSuppressLearning(suppressLearningForSession)
        // 图库入口显隐同样是**逐输入框**的 IME 侧标记，理由与上面 suppressLearning 相同：
        // 同会话内换框可能不重发 onStartInputView（本回调开头的注释即为此），
        // 只靠那边重判会让入口停在上一个框的答案上 —— 声明可收图的框切走后入口还在，
        // 或切到声明框时入口该出现却不出现（L-998 同型）。
        // 只算能力、不碰视图（flushPendingGalleryImage 仍留在 onStartInputView）。
        applyHostImageCapability(info)
        // 硬件键盘接管（投屏 / 扩展坞 / 蓝牙）：候选条走独立的 setCandidatesViewShown 通道，
        // 不再主动唤起完整面板（revealForHardwareKeyboard 已从硬件链路移除）。
        // 内核状态在每个输入框边界重置，避免上一个输入框的拼音串残留到下一个。
        if (injectedHwActive) resetInjectedHardwareMode("onStartInput")
        clearHardwareEnglishOverride()
        if (hwModeActive()) {
            hwCore.clear()
            updateHardwareCandidates()
        }
        hwModeActiveCached = hwModeActive()
        // 悬浮键盘：形态判定放在这个**更早**的回调里。框架在「同会话内换框 / restartInput()」时
        // 可能不重发 onStartInputView（上面 onStartInput 开头那条注释里的密码框切换即实例）；
        // 只判一次的话，分屏 / 连续换框期间形态会停在上一个输入框的答案上。
        // 只在状态真的变了时动窗口：同一个包内换框不必多一次 relayout（窗口参数本就有效）。
        val wasFloating = floatingActive
        resolveFloatingState(info)
        // 不只是「状态变了」才动窗口：窗口参数可能被外部重置（见 [floatingWindowDrifted]），
        // 那种情况状态没变但窗口已不是悬浮态。同包内换框仍不动 —— 那条路径窗口本就有效，
        // 多套一次是无谓 relayout，还可能把用户刚拖到的位置冲掉。
        // ⚠ 这里比 [onStartInputView] 早，window/decorView 未必已就绪 ⇒ 取不到就跳过漂移判定，
        // 交给紧随其后的 onStartInputView 无条件重套兜住。
        val drifted = floatingActive && runCatching {
            window?.window?.attributes?.let { floatingWindowDrifted(it) }
        }.getOrNull() == true
        // 三种情况必须重算一次：
        // - 悬浮状态变了（开↔关、换了宿主包）；
        // - 窗口参数被外部重置（[floatingWindowDrifted]，杀掉带悬浮窗的第三方 APP 后会这样）；
        // - 屏幕方向/尺寸变了 —— 真机实证：杀掉横屏锁定的第三方 APP（shso / 游戏中心）后，
        //    系统 displayMetrics 会停在它的横屏态，而物理屏是竖屏；此时 IME 窗口仍保持着
        //    2240 宽的横屏形状。等用户切回竖屏 APP，配置翻回竖屏，
        //    若不主动重算，窗口会一直停在越界的横屏形状上（用户看到「键盘一半在屏幕外」）。
        //    方向读数本身在异常态下不可信（横屏态与异常态的 metrics 完全相同），
        //    所以这里只做「与上次记下的方向不同就重算」—— 记的是**上次成功落地时**的方向。
        val orientationNow = floatingIsPortrait()
        val orientationChanged = floatingActive && orientationNow != floatingLastPortrait
        if (wasFloating != floatingActive || drifted || orientationChanged) {
            applyFloatingWindow()
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        blocksHardwareInputForSession = InputFieldPrivacy.blocksHardwareInput(info?.inputType)
        val perf = PerfSpan.start("焦点进入")
        if (Diagnostics.KEY_TRACE) startInputViewAtNanos = System.nanoTime()
        // 词库在 onCreate 预加载失败时这里补试（已就绪时开销为一次 volatile 读）
        retryPinyinLoadIfNeeded()
        // 敲击反馈：每次弹键盘重读一次「用户意愿」与「系统闸门」（静音 / 触摸提示音 / 触摸时振动）。
        // 放在这里而不是每次按键查：Settings.System 是 Binder 调用，快速打字时每秒十几次 IPC 不划算；
        // 而用户改完开关回来必然经过弹键盘，缓存足够新鲜。
        KeyFeedback.refresh(prefs)
        // 3 次跨进程读（Settings.System ×2 + AudioManager）移出首帧：放在弹键盘的关键路径上
        // 会让首帧多 1~3ms，而用户对「弹键盘跟手」比对单键更敏感。首次触摸必然晚于一次 post，
        // 所以「第一个键就用到新闸门」仍成立；会话内改静音另有 RINGER_MODE_CHANGED 广播兜底。
        ui.post { KeyFeedback.refreshSystemGates(this@JinnIme) }
        // 剪贴板开关可能在输入法进程外被改（自定义页不走「保存并重启」）：弹键盘时按偏好同步一次
        syncClipboardController()
        clipboardController?.catchUpIfMissed()
        // 防御拦截：关闭开关时键盘可能正处于显示状态（窗口可见时才回调本方法），
        // 立即收起；此后一切显示请求都被 onShowInputRequested 拒绝，不会重新唤起。
        // 不显示输入视图，不初始化输入，键盘在本输入会话内完全不可用。
        if (!prefs.autoShowKeyboard) {
            Diagnostics.i(TAG, "自动唤起键盘：关闭，收起当前显示的 IME 窗口")
            perf?.dump("场景=焦点进入（自动唤起关闭）")
            runCatching { hideWindow() }.onFailure {
                Diagnostics.w(TAG, "自动唤起关闭时收起窗口失败: ${it.javaClass.simpleName}")
            }
            return
        }
        Diagnostics.i(TAG, "onStartInputView: restarting=$restarting package=${info?.packageName} fieldId=${info?.fieldId}")
        Diagnostics.event("IME", "StartInputView", "restart=$restarting pkg=${info?.packageName}")
        // 图库快贴入口显隐（按宿主声明）+ 把选图页备好的图片落进输入框
        applyHostImageCapability(info)
        flushPendingGalleryImage()
        // 会话边界：上一个输入框的在途翻译作废（结果回来时代际不符，直接丢弃）。
        // ⚠ 必须在 applyThemeIfNeeded **之前**（2026-10-01，L-336）：换肤的延后判据里含视图侧
        // `translateInFlight`，顺序反过来时，被翻译态挡下的换肤会在同一个回调里失去补做机会，
        // 键盘继续用旧皮、要再等一次弹出。
        // notify=true 但不会与 onStartInput 重复弹（第二次进来时 translateInFlight 已复位）
        cancelTranslate(notify = true)
        // 主题变更（设置页改了模式，或定时模式跨过切换点）：用新色板重建键盘
        applyThemeIfNeeded()
        perf?.mark("前置与主题")
        // 悬浮键盘：按当前宿主与绑定列表判定形态，并套窗口参数（关闭 / 未绑定时这一步只做恢复）
        resolveFloatingState(info)
        applyFloatingWindow()
        // 系统导航栏颜色与图标深浅：放在悬浮态落定之后，悬浮时不染底栏
        applyNavBarTransparency()
        perf?.mark("悬浮")
        // 上次因「未上屏输入」被延后的符号布局重建：新会话开始，补一次
        // （真机实证：框架跨会话复用同一视图，不补则一直显示旧符号）。
        // 此刻 composing 已由 onFinishInputView 提交清空；仍以防万一看一眼未上屏态。
        if (pendingSymbolLayoutRebuild && pinyinKeyboard?.let { !it.hasPendingInput } == true) {
            Diagnostics.i(TAG, "符号分组顺序/收藏变更: 补重建（上次延后）")
            recreateKeyboardView()
        }
        // 延迟重建被跳过（仍有未上屏输入）或配置导入后复用旧视图时，轻量刷新数字行与 9 键左右符号
        pinyinKeyboard?.applyNumberRowLabels()
        pinyinKeyboard?.applyT9SideSymbols()
        // 平台自带的点击音 / 长按触觉是否抑制，随两个开关走。必须排在可能重建的两处之后 ——
        // 重建会换掉整棵树，先装的那次会被一起换走（本方法上半段的 applyThemeIfNeeded 也会重建）。
        // 每次弹键盘重读一次开关，配置导入这类不经过设置页回调的改动也能在这里收口。
        applyFeedbackSuppression()
        // 半透明键盘：语音面板底色的透明度也在这里刷新（用户可能在键盘外观页改过）
        applyTransparencyToVoicePanel()
        themeTicker.schedule() // 定时模式：键盘可见期间也准点换肤
        // 用户回来了（开始输入）：取消待触发的可选词库加载。该任务解析耗时 21~34s，
        // 砸在打字期正是本机制要避免的「后台重活抢 CPU」，兜底 180s 仍能保证最终加载。
        ui.removeCallbacks(optionalIdleCheck)
        // 语音连接生命周期（MEM-13）：只在语音面板可见时保活。
        // 原先这里无条件 connect()，等于每弹一次键盘就给长连接续一次命：拼音用户从不进语音，
        // 却一直替它付每 20 秒一次的无线电唤醒。判据含录音中与等在途结果两态 ——
        // 它们与面板可见一样属于「正在用」。
        if (keyboardMode == KeyboardMode.VOICE || mode != Mode.NONE || awaitingResult) {
            asr?.cancelIdleClose()
            asr?.connect()
        }
        renderLink(asr?.state ?: LinkState.OFFLINE, null)
        micButton?.recording = false
        micButton?.cancelArmed = false
        // 会话开始：上一次听写的**等待态**与兜底超时归零（提示、按钮态属于上一次会话）。
        // ⚠ 归属快照 [voiceResultPackage] 不能跟着清掉：松手后服务端还要 1~3 秒才回结果，
        // 而「换应用 / 换输入框」正是本回调的入口 —— 快照一空，[handleResult] 的归属校验就
        // 失去比对基准，上一段的识别正文会落进新输入框（跨应用落字，与暂存粘贴同一条隐私口径）。
        // 它由 handleResult（结果到达）与 startRecording（新一段开始）负责复位，不会滞留。
        awaitingResult = false
        ui.removeCallbacks(recognizeTimeout)
        setHint(getString(R.string.hint_idle))
        // 敏感输入框（密码框 / 声明 NO_SUGGESTIONS / imeOptions 声明不要个性化学习）
        // 不学用户词频：否则口令片段会被写进本地词频文件，之后在普通输入框里被优先推荐出来。
        // 同时记在 IME 侧：视图重建（换肤 / 符号布局变更）会换掉整个视图，标记是视图字段 ⇒ 重建后要重放（L-96）
        suppressLearningForSession = InputFieldPrivacy.suppressLearning(info?.inputType, info?.imeOptions ?: 0)
        pinyinKeyboard?.setSuppressLearning(suppressLearningForSession)
        perf?.mark("会话态")
        // 每次输入框聚焦时重新同步双拼方案（全拼/双拼、中英文）：
        // 设置页改动后无需重启输入法，下次弹键盘即生效。
        // 英文态取键盘当前状态（保留用户手动切换结果，不强制覆盖）
        // 例外（实测）：建视图那一次已经按同一套方案整树重套过（首弹必然如此，
        // onCreateInputView 紧接着就是本回调），这里就不再重复 —— 一次 configure 实测 8~22ms，
        // 占首弹端到端耗时的 5%~15%，而重复的那次不改变任何像素与状态。
        // 判据两条，缺一不可：
        //  ① 方案相同 —— 设置页改过双拼方案必须照旧重套（[createConfiguredScheme] 的说明）；
        //  ② 视图的会话态本来就是空（[PinyinKeyboardView.isSessionPristine]）—— configure 还负责
        //     收掉残留拼音 / 预测、方向面板、剪贴板面板、密码模式。视图可能在本会话内被重建
        //     （换肤 / 符号顺序），重建之后用户又开了面板而 onFinishInputView 未必来，
        //     这时跳过就等于把上一个框的面板带进下一个框（L-110 的同型）。
        val currentScheme = prefs.effectiveShuangpinScheme
        val replayed = replayedComposingInCreate
        replayedComposingInCreate = false
        val pristine = (pinyinKeyboard?.isSessionPristine() ?: false) || (restarting && replayed)
        if (createConfiguredScheme == currentScheme && pristine) {
            createConfiguredScheme = null
            perf?.mark("configure（建视图时已套）")
        } else {
            createConfiguredScheme = null
            pinyinKeyboard?.configure(
                scheme = currentScheme,
                english = pinyinKeyboard?.isEnglishMode() ?: prefs.keyboardEnglish,
            )
            perf?.mark("configure")
        }

        // 剪贴板面板粘贴时连接无效会暂存文本，编辑框重新聚焦时自动提交
        flushPendingPaste(info)
        perf?.mark("收尾")
        perf?.dump("场景=焦点进入 restarting=$restarting")
        // 不再在这里恢复剪贴板面板，恢复逻辑会触发 onPanelShown→refresh
        // （主线程 DB 查询数百毫秒）→ 诱发 IME 窗口反复 relayout（12:20 循环日志实证），
        // 反而让面板抖动/空白。INVISIBLE 方案下键盘视图实例不重建，面板状态天然保留。
    }

    /**
     * 输入框身份键：包名 + fieldId。
     *
     * 用于把暂存粘贴绑定到发起粘贴时的那个输入框，只比对 fieldId 不够
     * （不同 App 的 fieldId 会撞），必须带上包名。取不到 EditorInfo 时返回 null，
     * 表示「身份未知」，此时由时效窗口与 [onFinishInputView] 的会话边界兜底。
     */
    private fun pendingPasteFieldKey(info: EditorInfo?): String? = fieldKeyOf(info?.packageName, info?.fieldId ?: 0)

    /**
     * 会话边界统一清暂存粘贴。
     *
     * [onFinishInputView] 不是必达回调（切到别的输入法 / 宿主被遮挡只派发 [onWindowHidden]，
     * L-1445 真机实证）；漏清时 10s 内回到另一输入框、且 EditorInfo 身份取不到，
     * `flushPendingPaste` 的身份闸会短路 ⇒ 剪贴板正文被注入无关字段。两处都调，幂等。
     */
    private fun clearPendingPaste(reason: String, onlyIfText: String? = null) {
        if (pendingPasteText == null) return
        // 只清「本次直接提交成功」的那一份：功能面板「粘贴」的查库是异步回投，
        // 期间用户可能又点了一条并新建暂存，无条件清会把后一次点击静默吃掉。
        if (onlyIfText != null && pendingPasteText != onlyIfText) return
        Diagnostics.i(TAG, "$reason，丢弃暂存粘贴")
        pendingPasteText = null
        pendingPasteFieldKey = null
        cancelPasteRetry()
    }

    /** 暂存粘贴的有界重投：连接为空时不能只等框架是否重发 onStartInputView */
    private var pendingPasteRetry: Runnable? = null
    private var pendingPasteAttempts = 0

    private fun cancelPasteRetry() {
        pendingPasteRetry?.let { ui.removeCallbacks(it) }
        pendingPasteRetry = null
    }

    private fun schedulePasteRetry() {
        cancelPasteRetry()
        pendingPasteAttempts = 0
        val task = object : Runnable {
            override fun run() {
                if (pendingPasteText == null) { cancelPasteRetry(); return }
                // 不捕获文本快照：flushPendingPaste 自己「取走即置空」，三条落地路径共用同一份票据
                flushPendingPaste(getCurrentInputEditorInfo())
                if (pendingPasteText == null) { cancelPasteRetry(); return }
                if (++pendingPasteAttempts >= 3) {
                    Diagnostics.w(TAG, "暂存粘贴重投耗尽，本次未粘贴")
                    toast("未找到可输入的输入框，请点一下输入框后重试")
                    clearPendingPaste("重投耗尽")
                } else {
                    ui.postDelayed(this, 300L)
                }
            }
        }
        pendingPasteRetry = task
        ui.postDelayed(task, 100L)
    }

    /** 提交暂存的剪贴板粘贴文本（编辑框重新可用时调用；无暂存则空操作） */
    private fun flushPendingPaste(info: EditorInfo? = null) {
        // 会话边界：拖选状态必须复位。anchor/focus 是上一个输入框的坐标，
        // 跨字段残留会让后续 extendSelection 用旧下标去 setSelection（被系统钳位，
        // 表现为选区莫名跳动），且中心键图标与 IME 状态可能不一致。
        clearSelectionState()

        val text = pendingPasteText ?: return
        // 时效保护：暂存文本只在短时间窗口内有效，过期直接丢弃。
        // 否则用户换输入框、或隔很久才回到键盘，旧文本会被粘到完全无关的位置。
        val age = android.os.SystemClock.elapsedRealtime() - pendingPasteAt
        val target = pendingPasteFieldKey
        // 无参调用（onWindowShown / 重投）必须回退到当前 EditorInfo：传 null 时
        // fieldKeyOf 返回 null，身份闸两端为 null 会直接短路 ⇒ 暂存可能被注入无关输入框。
        val current = pendingPasteFieldKey(info ?: getCurrentInputEditorInfo())
        // 身份保护：换到另一个输入框（哪怕同 App 的另一个 fieldId）就不再提交。
        // 10s 的时效窗口远比「切到微信再切回来」长，没有这层比对，剪贴板正文会被
        // 静默注入到用户当前正在输入的、完全无关的位置。
        if (target != null && current != null && target != current) {
            pendingPasteText = null
            pendingPasteFieldKey = null
            Diagnostics.w(TAG, "flushPendingPaste: 目标输入框已变更($target -> $current)，丢弃 len=${text.length}")
            return
        }
        if (age > PENDING_PASTE_TTL_MS) {
            pendingPasteText = null
            pendingPasteFieldKey = null
            Diagnostics.w(TAG, "flushPendingPaste: 暂存已过期(${age}ms)，丢弃 len=${text.length}")
            return
        }
        pendingPasteText = null
        pendingPasteFieldKey = null
        val connection = currentInputConnection
        if (connection == null) {
            // 仍无有效连接：放回暂存（保留原时刻），等待下次 onStartInputView。
            // 输入框身份必须一并放回：原先只恢复了正文、把 fieldKey 留在 null，
            // 于是下一次进入时 target 为 null、上面的「目标已变更」判据直接短路，
            // 这 10 秒里的暂存正文就可能被提交到一个完全无关的输入框里。
            pendingPasteText = text
            pendingPasteFieldKey = target
            Diagnostics.w(TAG, "flushPendingPaste: 连接仍无效，继续暂存 len=${text.length}")
            return
        }
        Diagnostics.i(TAG, "flushPendingPaste: 提交暂存粘贴 len=${text.length}")
        // 暂存粘贴落地也是宿主写调用：宿主刚死时这里会抛，裸调就从主线程带走 IME 进程（L-404）
        guardHostCall("flushPendingPaste") { connection.commitText(text, 1) }
    }

    /**
     * 悬浮态报给宿主的 insets。
     *
     * 不改会怎样（真机实证）：窗口虽然已经挪到左上角 900×700，宿主仍按「底部全宽键盘」处理 ——
     * 设置页的内容区被缩到 `[0,84]-[1440,2500]`（即底部让出整整 700px），浮动键盘上面那片
     * 空白既没被键盘盖住、也不还给你。所以：
     *  - `contentTopInsets` / `visibleTopInsets` 报**整屏高** ⇒ 宿主认为「没有被遮挡」，不缩放不顶起；
     *  - 可触区收到窗口自己的矩形 ⇒ 浮层以外的手势（拖动游戏视角、点按钮）照常落到宿主。
     */
    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        val insets = outInsets ?: return
        val fullHeight = resources.displayMetrics.heightPixels
        // 硬件候选条态：候选窗口显示时完整面板并没有显示，但仍必须报整屏高，
        // 否则宿主会按「底部有键盘」缩放 / 顶起布局。可触区只圈候选条，
        // 条外触摸照常落到宿主（否则候选条会吞掉整片屏幕的触摸）。
        // 必须在下面的非悬浮早退**之前**处理 —— 硬件模式本就不是悬浮态。
        if (hwCandidateShown) {
            insets.contentTopInsets = fullHeight
            insets.visibleTopInsets = fullHeight
            val bar = hwCandidateBar
            if (bar != null && bar.width > 0 && bar.height > 0) {
                val loc = IntArray(2)
                bar.getLocationInWindow(loc)
                // 可触区只到候选条实际绘制的底色范围：底部 / 侧边让出的系统导航栏区域
                // 交给导航栏本身接收，避免三键导航按键被候选窗吞掉。
                val left = loc[0] + bar.navInsetLeftPx
                val right = loc[0] + bar.width - bar.navInsetRightPx
                val top = loc[1]
                val bottom = loc[1] + bar.height - bar.navInsetBottomPx
                insets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                if (right > left && bottom > top) {
                    insets.touchableRegion.set(left, top, right, bottom)
                } else {
                    insets.touchableRegion.setEmpty()
                }
            } else {
                // 还没测量：先不给任何可触区，等布局后本方法会被再次调用
                insets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                insets.touchableRegion.setEmpty()
            }
        } else if (injectedHwActive && !hwModeActive()) {
            // 投屏注入会话无候选条时：窗口仍短暂可见（隐藏态 GONE），不能按软键盘底栏占位；
            // 报整屏高 + 空可触区，触摸全落到宿主，等空闲超时 / 软键盘请求再收窗。
            insets.contentTopInsets = fullHeight
            insets.visibleTopInsets = fullHeight
            insets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            insets.touchableRegion.setEmpty()
        }
        if (!floatingActive) return
        insets.contentTopInsets = fullHeight
        insets.visibleTopInsets = fullHeight
        val w = floatingWrapper
        if (w != null && floatingWinW > 0 && floatingWinH > 0) {
            val loc = IntArray(2)
            w.getLocationInWindow(loc)
            insets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            insets.touchableRegion.set(loc[0], loc[1], loc[0] + floatingWinW, loc[1] + floatingWinH)
        }
    }

    /**
     * 旋转 / 改分辨率：旧坐标必须重新夹取，不能把键盘留在屏外。
     *
     * 本服务的 manifest 没有 `configChanges`，框架通常直接重建输入视图（`onCreateInputView` 里
     * 已按新方向重放一次）；这里再兜一次是给「视图未重建」的机型 —— 两条路径都幂等。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 硬件接管模式必须在 floatingActive 早退**之前**重判：键盘插拔 / 旋转会改变
        // configuration.keyboard，hwModeActive 的值随之改变；不重判会让「插上键盘后仍弹完整面板」
        // 或「拔掉键盘后候选条卡住不消」。值变化时按 InputMethodService 约定刷新输入视图显示态。
        val prevHwMode = hwModeActiveCached
        hwModeActiveCached = hwModeActive()
        // 注入会话没有物理键盘：hwModeActive() 恒 false ⇒ prevHwMode == cached，
        // 下面的硬件模式变化块不会执行。旋转 / 改分辨率必须独立复位注入会话并收候选条，
        // 否则候选条几何与触摸区停在旧朝向（部分 ROM 配置变更后不重发 onStartInput）。
        if (injectedHwActive) resetInjectedHardwareMode("配置变更")
        clearHardwareEnglishOverride()
        if (prevHwMode != hwModeActiveCached) {
            // 进入 / 退出硬件模式都收干净面板（含待揭示请求）并作废旧按键配对：
            // updateInputViewShown 只切窗口可见性，不派发 onFinishInputView / onWindowHidden
            pinyinKeyboard?.hideSearchPanel()
            pinyinKeyboard?.hideClipboardPanel()
            pinyinKeyboard?.hideGalleryPanel()
            consumedKeys.clear()
            updateInputViewShown()
            hwCore.clear()
            if (!hwModeActiveCached) {
                updateHardwareCandidates()
            }
        }
        if (!floatingActive) return
        Diagnostics.i(TAG, "悬浮键盘: 配置变更（orientation=${newConfig.orientation}），按新方向重新夹取")
        // 视图未重建的机型不会补发 ACTION_CANCEL、窗口也不隐藏（L-1442 同一口径）：
        // 先撤掉待发的长按换档，否则旋转后它会照旧换档并把几何写进当前朝向的键。
        ui.removeCallbacks(floatingLongPress)
        floatingLongPressArmed = false
        applyFloatingWindow()
    }

    /**
     * 硬件键盘接管（投屏 / 扩展坞直连 / 蓝牙键盘 / 平板磁吸键盘）。
     *
     * 本输入法原先把实体键盘的字母全部让给宿主，中文用户只能靠软键盘；而硬件键盘接入时
     * 系统默认连软键盘都不弹（闸门在 [onShowInputRequested]），于是表现为「打不了字」。
     * 开关打开后（默认开）：
     *  - 字母 → [HardwareInputCore.typeLetter]（与软键盘同一套英文 / 拼音路由，英文模式 Shift 出大写；
     *    中文模式只收小写，Shift 不污染拼音串；映射见 [PhysicalKeyMap.letterOf]）
     *  - 主数字 1..9 → 当前屏第 1..9 个候选，0 → 第 10 个（翻页后从新一屏开头数）；没有候选 / 不在字母层时交还宿主
     *  - `-` / `=`（以及 PageUp / PageDown）→ 候选栏整屏翻页，末尾继续渲染下一批；Shift 时改出 `_` / `+`
     *  - 标点 `[ ] \ ; ' , . /` → 中文模式出中文标点（引号左右交替，Shift 出 `{ } | ： “/” 《 》 ？`），
     *    英文模式出 ASCII；中文有拼音串时先上屏首候选再出标点
     *  - 小键盘（numpad）：NumLock 开按标准数字 / 运算符半角输出；关时方向 / Home / End / PgUp / PgDn / Ins / Del 导航
     *  - 空格 / 回车 / 退格 → 与软键盘同语义
     *  - 全文覆盖层打开时 BACK 只关覆盖层（第一判，先于开关与其它一切）
     *
     * 始终直通（返回 false）的情形：开关关闭、无输入连接、密码框
     * （[blocksHardwareInputForSession]）、Ctrl/Meta/Alt 组合键、剪贴板面板打开。其余键（未映射的系统键）先提交未上屏
     * 拼音串，再把按键交还宿主。NO_SUGGESTIONS、TYPE_NULL、不个性化声明只抑制学习
     * （[suppressLearningForSession]），不拦截硬件输入。
     *
     * ⚠ 视图没显示时不是「不接管」：TIM / QQ / 桌面等场景系统压根不弹完整面板，
     * 本方法经 [handleHardwareCoreKey] 委托纯 JVM 内核 [HardwareInputCore]，
     * 拼音串与候选不依赖 [PinyinKeyboardView] 是否创建 / 测量；完整面板永不主动唤起，
     * 只经 [updateHardwareCandidates] 显示独立半透明候选条。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 开关关闭即时退出虚拟会话：不接管后续键，并让候选条按软键盘口径复位
        if (injectedHwActive && !prefs.hardwareKeyboardEnabled) {
            resetInjectedHardwareMode("开关关闭")
            clearHardwareEnglishOverride()
            updateInputViewShown()
        }
        // ① 返回键：全文覆盖层 → 剪贴板面板 → 图库面板 逐层先关掉，不落到宿主（否则按键一次就退回桌面）
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (pinyinKeyboard?.closeClipboardFullText() == true) {
                consumeKeyDown(keyCode)
                event.startTracking()
                return true
            }
            if (pinyinKeyboard?.hasClipboardPanelOpen() == true) {
                pinyinKeyboard?.hideClipboardPanel()
                consumeKeyDown(keyCode)
                event.startTracking()
                return true
            }
            if (pinyinKeyboard?.hasGalleryPanelOpen() == true) {
                pinyinKeyboard?.hideGalleryPanel()
                consumeKeyDown(keyCode)
                event.startTracking()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        // ② 接管总闸（物理硬件模式 / 注入会话）或投屏 SDK 字母注入首键
        val startingInjected = !hardwareKeyInputActive()
        if (startingInjected && !canStartInjectedHardwareMode(event)) {
            return super.onKeyDown(keyCode, event)
        }
        if (currentInputConnection == null) return super.onKeyDown(keyCode, event)
        // ③ 密码框 / 组合键 / 面板打开：直通宿主
        if (blocksHardwareInputForSession) return super.onKeyDown(keyCode, event)
        // 组合键直通（Ctrl+C / Alt+Tab 一类不能被输入法吞掉）
        if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) {
            return super.onKeyDown(keyCode, event)
        }
        // 面板（含待揭示）打开时硬件键直通宿主，与剪贴板面板同策略；BACK 已在上方先关面板
        if (pinyinKeyboard?.hasOpenPanelOrPending() == true) return super.onKeyDown(keyCode, event)
        if (startingInjected) activateInjectedHardwareMode()
        // ④ 硬件内核分发：不依赖完整输入面板是否创建 / 测量（TIM / QQ / 桌面的关键）。
        //    hwMode / 注入会话下不再调 revealForHardwareKeyboard 唤起完整面板，只走候选条通道。
        configureHardwareCore()
        if (handleHardwareCoreKey(keyCode, event)) {
            consumeKeyDown(keyCode)
            if (injectedHwActive) touchInjectedHwTimeout()
            if (!hardwareKeyboardHintShown) {
                hardwareKeyboardHintShown = true
                toast(TEXT_HARDWARE_KB_HINT)
            }
            return true
        }
        // ⑤ 未接管的键：先把未上屏的原始串原样落字，再交还宿主
        //    （否则输入框切走 / 宿主处理按键时 raw 静默丢失）
        if (hwCore.hasComposing()) applyHardwareResult(hwCore.enter())
        if (injectedHwActive) touchInjectedHwTimeout()
        return super.onKeyDown(keyCode, event)
    }

    /**
     * 把通用内核的配置与当前 IME 状态对齐（每次按键前调用，便宜）。
     * 英文态取当前拼音键盘状态，没建视图（纯硬件，系统不调 onCreateInputView）时
     * 退回偏好设置或 26 键英文默认模式。
     */
    private fun configureHardwareCore() {
        hwCore.configure(
            HardwareInputCore.Config(
                shuangpin = prefs.useShuangpin,
                scheme = prefs.effectiveShuangpinScheme,
                // 没建视图（纯硬件场景）时按偏好 + 默认模式兜底：与 onCreateInputView 的
                // configure 同源，否则默认 26 键英文下纯硬件路径会退化成中文拼音。
                // 会话级 Shift+Space 覆盖态置最左：一旦翻转，优先于视图态与偏好。
                english = hwEnglishOverride ?: (pinyinKeyboard?.isEnglishMode()
                    ?: (prefs.keyboardEnglish || prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_EN)),
                suppressLearning = suppressLearningForSession,
                userPhrases = prefs.userPhraseEnabled,
            )
        )
    }

    /**
     * Shift+Space：翻转硬件路径的会话级中/英态。
     * 先把未上屏拼音串按空格语义结算（有候选取首候选，不用 enter 原样落字），
     * 再以「当前生效英文态取反」作为覆盖值，重配内核并刷新候选条。
     * 覆盖值只存在本会话字段里，不写 [Prefs.keyboardEnglish]。
     */
    private fun toggleHardwareEnglish() {
        if (hwCore.hasComposing()) applyHardwareResult(hwCore.space())
        val current = hwEnglishOverride ?: (pinyinKeyboard?.isEnglishMode()
            ?: (prefs.keyboardEnglish || prefs.defaultKeyboardMode == DefaultKeyboardMode.PINYIN_EN))
        hwEnglishOverride = !current
        configureHardwareCore()
        updateHardwareCandidates()
    }

    /** 会话边界清掉硬件中/英覆盖态，回到跟随视图/偏好的默认口径。 */
    private fun clearHardwareEnglishOverride() {
        hwEnglishOverride = null
    }

    /**
     * 应用内核产出：上屏文字 / 原样落字 / 导航键，并按显隐条件刷新候选条。
     * 所有路径都先 `applyHardwareResult` 再 `updateHardwareCandidates`，保证条与内核同步。
     */
    private fun applyHardwareResult(result: HardwareInputCore.Result) {
        result.commit?.let { commit(it) }
        result.rawCommit?.let { commit(it) }
        result.navKey?.let { key ->
            // 回车走 performEnter：尊重输入框 imeOptions / 自定义动作（与软键盘回车同口径），
            // 不能裸发 ENTER 绕过搜索 / 发送按钮。
            if (key == KeyEvent.KEYCODE_ENTER) {
                performEnter()
            } else {
                guardHostCall("硬件导航键") { sendDownUpKeyEvents(key) }
            }
        }
        updateHardwareCandidates()
    }

    /**
     * 硬件键分发（委托给纯 JVM 内核 [HardwareInputCore]，不依赖完整面板是否创建/测量）。
     * 返回 true 表示本输入法已消费该键。
     *
     * 与旧 [handleHardwareKey] 的区别：旧路径只转发给 [PinyinKeyboardView]，
     * TIM / QQ / 桌面等系统不弹完整面板的场景视图没创建，按键全部落空。
     * 新路径在内核里维护拼音串与候选，视图存在与否都能拼音输入。
     */
    private fun handleHardwareCoreKey(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                applyHardwareResult(hwCore.backspace())
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                applyHardwareResult(hwCore.enter())
                return true
            }
            KeyEvent.KEYCODE_SPACE -> {
                // Shift+Space 切硬件会话中/英（仅在硬件态内部可达；Ctrl/Meta/Alt 组合键已在
                // onKeyDown 更上游直通宿主，软键盘路径不经过本函数）。普通空格语义不变。
                if (event.isShiftPressed) toggleHardwareEnglish()
                else applyHardwareResult(hwCore.space())
                return true
            }
        }
        val numLockOn = (event.metaState and KeyEvent.META_NUM_LOCK_ON) != 0
        // 小键盘文本：NumLock 开数字 / 小数点，运算符始终出符号；与 Shift 符号并列消费。
        val numpadText = PhysicalKeyMap.numpadText(keyCode, numLockOn)
        val shiftedSymbol = if (event.isShiftPressed) PhysicalKeyMap.shiftedSymbol(keyCode) else null
        val punctuation = hwCore.punctuation(keyCode, event.isShiftPressed)
        val candidateIndex = if (!event.isShiftPressed) PhysicalKeyMap.candidateIndex(keyCode) else null
        val pageDirection = if (!event.isShiftPressed) PhysicalKeyMap.pageDirection(keyCode) else null
        val navKey = if (!numLockOn) PhysicalKeyMap.numpadNavKey(keyCode) else null
        val upperCase = event.isShiftPressed || (event.metaState and KeyEvent.META_CAPS_LOCK_ON) != 0
        val letter = PhysicalKeyMap.letterOf(keyCode, event.unicodeChar)

        return when {
            numpadText != null -> { applyHardwareResult(hwCore.text(numpadText)); true }
            shiftedSymbol != null -> { applyHardwareResult(hwCore.text(shiftedSymbol.toString())); true }
            punctuation != null -> { applyHardwareResult(punctuation); true }
            candidateIndex != null -> {
                // 没有候选时不消费数字键，交给宿主输入数字（例如搜索框 / 数字框）
                if (hwCore.candidates().isEmpty()) return false
                applyHardwareResult(hwCore.candidate(candidateIndex))
                true
            }
            pageDirection != null -> {
                // 没有候选时 `-` `=` 不消费；有候选时即使到页首 / 页尾也吞掉，不落进输入框
                if (hwCore.candidates().isEmpty()) return false
                applyHardwareResult(hwCore.page(pageDirection))
                true
            }
            navKey != null -> {
                // 只在有未上屏原始串时先落字；没有时不能调 enter() —— 那会多送一个 ENTER。
                if (hwCore.hasComposing()) applyHardwareResult(hwCore.enter())
                guardHostCall("硬件小键盘导航") { sendDownUpKeyEvents(navKey) }
                true
            }
            letter != null -> { applyHardwareResult(hwCore.typeLetter(letter, upperCase)); true }
            else -> false
        }
    }

    /**
     * 按内核状态刷新候选条显隐与内容。
     * 没有 composing 拼音就不显示、不显示预测候选（[HardwareInputCore] 已把预测排除在
     * visibleCandidates 之外），选中 / 提交 / 空拼音后内核发 hide。
     */
    private fun updateHardwareCandidates() {
        if (!hardwareKeyInputActive() || currentInputConnection == null || !hwCore.hasComposing()) {
            if (hwCandidateShown) {
                hwCandidateShown = false
                hwCandidateBar?.visibility = View.GONE
                setCandidatesViewShown(false)
                refreshCandidatesPanelVisibility()
            }
            return
        }
        // 先建 bar（onCreateCandidatesView 尚未被框架回调时）再显示，避免鸡生蛋。
        val bar = ensureHardwareCandidateBar()
        applyHardwareCandidateNavInsets(bar)
        hwCandidateShown = true
        bar.render(
            hwCore.composingHint(),
            hwCore.visibleCandidates(),
            hwCore.currentPage(),
            hwCore.pageCount(),
        )
        bar.visibility = View.VISIBLE
        setCandidatesViewShown(true)
        refreshCandidatesPanelVisibility()
    }

    /**
     * 重算框架候选区（mFullscreenArea）的可见性。
     *
     * Android 34+/17 真机：完整软面板已弹过后再收起（[updateInputViewShown] 只隐藏 mInputFrame），
     * `setCandidatesViewShown(true)` 只改 mCandidatesFrame 与 mCandidatesVisibility，
     * 不会重算包着候选帧的 mFullscreenArea（仍停在完整面板时期的 INVISIBLE）——
     * 候选条窗口存在、树内 isShown 全 true，但整块不绘制。
     * `updateExtractFrameVisibility()` 是 package-private，只能借公开的 setExtractViewShown 触发：
     * 其内部 `mExtractViewHidden == shown` 时翻转并调用重算；连调 false/true 无论原值为何都会触发，
     * 且最终恢复 mExtractViewHidden=false（本类 [onEvaluateFullscreenMode] 恒 false，无全屏副作用）。
     */
    private fun refreshCandidatesPanelVisibility() {
        setExtractViewShown(false)
        setExtractViewShown(true)
    }

    /**
     * 硬件键盘：只吞掉「已在 [onKeyDown] 消费」那个键的 KEY_UP。
     *
     * 不吞的话宿主会收到一个孤立的 KEY_UP（部分应用把它当成一次完整按键，出现重复动作）。
     */
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (consumedKeys.onKeyUp(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Diagnostics.i(TAG, "onFinishInputView: finishingInput=$finishingInput mode=$mode clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true}")
        Diagnostics.event("IME", "FinishInputView", "finish=$finishingInput clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true}")
        // 键盘收起时还在录音，直接丢弃：否则文本可能落到别的输入框里
        if (mode != Mode.NONE) stopRecording(commit = false)
        // 拼音键盘若有未上屏内容，提交首候选
        pinyinKeyboard?.commitComposing()
        // 硬件内核同会话边界：不把原始串 / 引号交替 / 词链带进下一个输入框
        if (injectedHwActive) resetInjectedHardwareMode("onFinishInputView")
        clearHardwareEnglishOverride()
        consumedKeys.clear()
        hwCore.clear()
        updateHardwareCandidates()
        // 会话边界：「建视图时已 configure 过」的凭据只对**这一次**首弹有效（见 createConfiguredScheme）
        createConfiguredScheme = null
        replayedComposingInCreate = false
        // 会话边界：搜索面板必须退出，跨输入框残留会让下一次输入被路由进搜索框
        pinyinKeyboard?.hideSearchPanel()
        // 剪贴板面板同理（BUG.md L-110）：键盘收起后再弹出，它会带着上一个输入框的历史条目
        // 一起回来，误点即把历史内容粘进新字段。上面那行是同族的既有处理，这条原先漏了。
        pinyinKeyboard?.hideClipboardPanel()
        // 图库面板同理：它记着上一次会话的目录与格子，跨会话留着重开会把图插进新输入框
        pinyinKeyboard?.hideGalleryPanel()
        // 会话边界：在途翻译作废（旧结果不得落到新输入框里）
        cancelTranslate(notify = true)
        stopVoiceBackspace?.invoke()
        // 拼音视图那份连删循环不归本服务的 ui 管：窗口隐藏时若平台没派发 ACTION_CANCEL、
        // 且 inputView 被跨会话复用（不 detach），它会继续发 DEL 并每 150ms 响一声删除音
        pinyinKeyboard?.stopBackspaceRepeat()
        pinyinKeyboard?.cancelVoiceHold()
        // 语音面板的退格同理：按下态在它自己身上（另一个实例），收起时一并复位
        voiceBackspaceView?.isPressed = false
        themeTicker.stop() // 键盘已收起：到点检查交给下次弹出
        // 会话边界：暂存的剪贴板文本属于上一个输入框，新输入框聚焦时不得自动提交
        // （配合 flushPendingPaste 的 fieldId 比对，双重拦截跨字段注入）
        clearPendingPaste("onFinishInputView: 输入会话结束")
        // 键盘收起 = 用户大概率停止输入了；再等一小段（避免只是切了个应用马上回来）后加载可选词库
        ui.removeCallbacks(optionalIdleCheck)
        ui.postDelayed(optionalIdleCheck, OPTIONAL_IDLE_DELAY_MS)
        // 收起键盘 = 语音大概率不再用：排一次延迟关闭（MEM-13），把待机唤醒降到零。
        // 不是立刻关 —— 松手后服务端 final 结果还要 1~3 秒，而窗口是 90s（>60s 兜底超时）；
        // AsrClient 侧还有「在途任务未清不关」的兜底。用户再弹键盘 / 进语音面板时自动撤销（connect）。
        asr?.scheduleIdleClose()
        super.onFinishInputView(finishingInput)
    }

    /** IME 窗口显示完成回调：用于确认面板打开后窗口状态 */
    override fun onWindowShown() {
        super.onWindowShown()
        if (floatingActive) {
            enforceFloatingWindowParams()
            ui.post { enforceFloatingWindowParams() }
        }
        Diagnostics.i(TAG, "onWindowShown: 窗口显示 clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true} keyboardMode=$keyboardMode")
        Diagnostics.event("IME", "WindowShown", "clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true} mode=$keyboardMode")
        // 面板在前台时 onStartInputView 不一定重发；窗口显示是第二个可靠的落地机会。
        // 传当前 EditorInfo，避免身份闸因 null 短路。
        flushPendingPaste(getCurrentInputEditorInfo())
        clipboardController?.catchUpIfMissed()
        if (Diagnostics.KEY_TRACE) traceWindowShownLatency()
    }

    /**
     * 端到端耗时：`onCreateInputView` 起点 / `onStartInputView` 起点 → 本回调（窗口显示完成）。
     *
     * 只在 debug 构建里调用（见 [PerfSpan] 的零成本约定）。两者相减就是「用户点输入框到键盘
     * 真的出现在屏幕上」的可复跑数字：分段日志（JinnPerf）说明时间花在哪，这一条说明还剩多少
     * 花在框架的窗口事务与首帧绘制上（那部分本进程改不了，只能作为预算的参照）。
     */
    private fun traceWindowShownLatency() {
        val now = System.nanoTime()
        val sinceCreate = if (viewCreateAtNanos != 0L) PerfSpan.ms(now - viewCreateAtNanos) + "ms" else "无"
        val sinceStart = if (startInputViewAtNanos != 0L) PerfSpan.ms(now - startInputViewAtNanos) + "ms" else "无"
        // 用后清零：同一个视图的后续显示不能继续报「建视图→显示」这个越滚越大的数（那是陈旧值，
        // 会被读成「这次弹出花了 90 秒」）。清零后复用视图的显示只报「焦点进入→显示」。
        viewCreateAtNanos = 0L
        startInputViewAtNanos = 0L
        Diagnostics.v(PerfSpan.TAG, "窗口显示 建视图→显示=$sinceCreate 焦点进入→显示=$sinceStart")
    }

    /**
     * IME 窗口隐藏回调。
     *
     * 排查用：暴露隐藏前后的面板 / 模式，曾用来定位「面板打开后约 0.5 秒窗口被收起」。
     *
     * ⚠ 这里也是**最后一个**还能提交 composing 的时机：切走输入法 / 宿主被遮挡时
     * `onFinishInputView` 不一定派发，而未上屏的拼音只存在视图里 ⇒ 静默丢失
     * （真机实证：打 `bi` 后切成别的输入法，宿主框始终为空；L-1445）。
     * `commitComposing` 内部是 `currentInputConnection?.commitText` + `runCatching`：
     * 连接已断则静默跳过，不会崩；composing 已清时空转，不会重复上屏。
     */
    override fun onWindowHidden() {
        super.onWindowHidden()
        pinyinKeyboard?.commitComposing()
        // 硬件内核同会话边界：窗口隐藏不保证派发 onFinishInputView（见 KDoc 上一段）
        if (injectedHwActive) resetInjectedHardwareMode("onWindowHidden")
        clearHardwareEnglishOverride()
        consumedKeys.clear()
        hwCore.clear()
        updateHardwareCandidates()
        // 窗口隐藏兜底收面板（含待揭示请求），不依赖 onFinishInputView 是否派发
        pinyinKeyboard?.hideSearchPanel()
        pinyinKeyboard?.hideClipboardPanel()
        pinyinKeyboard?.hideGalleryPanel()
        // 与 onFinishInputView 同款会话边界：该回调才是「切走输入法 / 宿主被遮挡」时必达的那一个
        clearPendingPaste("onWindowHidden: 窗口隐藏")
        // 窗口隐藏 = 会话结束：「建视图时已 configure 过」的凭据不再代表本视图的现状
        // （与 onFinishInputView 同一处口径，两处都清是幂等的）
        createConfiguredScheme = null
        replayedComposingInCreate = false
        // 按住态的收尾（BUG.md L-1442 的第二面）：窗口隐藏不保证派发 ACTION_CANCEL，
        // 而 `onFinishInputView` 也不一定来（本条 KDoc 上一段就是为了这件事）。
        // 这是「隐藏但视图可能被复用」的最后一道：清掉退格连删与字母键按住计数，
        // 否则换肤会一直被判定成「用户按着键」而静默延后。
        pinyinKeyboard?.stopBackspaceRepeat()
        // 语音会话收口：窗口隐藏不保证派发 onFinishInputView，录音器若仍在跑会成为孤儿会话
        // （键面态被清但音频继续出设备）。与 onFinishInputView:4487 同口径，丢弃未上屏音频。
        if (mode != Mode.NONE) stopRecording(commit = false)
        pinyinKeyboard?.cancelVoiceHold()
        // 悬浮把手的长按换档同样要撤：窗口隐藏不保证补发 ACTION_CANCEL，留着会在**键盘已经没了
        // 之后**照样回调 `cycleFloatingScale()` —— 在别的应用上弹一次「80%」，还会把已隐藏窗口的
        // 几何改掉（下次弹出时尺寸莫名变了）。与上面退格同一条口径：隐藏即收工。
        ui.removeCallbacks(floatingLongPress)
        floatingLongPressArmed = false
        Diagnostics.i(TAG, "onWindowHidden: 窗口隐藏 clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true} keyboardMode=$keyboardMode")
        Diagnostics.event("IME", "WindowHidden", "clipboard=${pinyinKeyboard?.hasClipboardPanelOpen() == true} mode=$keyboardMode")
    }

    /**
     * 系统内存回调（BUG.md L-1489）：把剪贴板缩略图缓存那份解码位图让出去。
     *
     * IME 是常驻进程，这份缓存（12MB，低档机 6MB）原先没有任何第二个释放点。
     * 只在**真紧张**的三档动手：`RUNNING_LOW` / `RUNNING_CRITICAL` / `COMPLETE`。
     * ⚠ 刻意不含 `UI_HIDDEN`(20) / `BACKGROUND`(40) / `MODERATE`(60)，理由不是「它们常来」：
     * ① `BACKGROUND` / `MODERATE` / `COMPLETE` 只发给 `curProcState >= PROCESS_STATE_HOME`(14) 的
     *    缓存 / LRU 档进程（另有 heavy-weight），而本服务活着时最差也只是 perceptible ——
     *    实测键盘弹出 `adj=0 / state=2`、收起 `adj=200 / state=7`，都 < 14 ⇒ 前两档结构性不可达
     *    （`COMPLETE` 留下只为纵深防御：真到那一档时本服务已不在）；
     * ② `UI_HIDDEN` 是本应用自己的页面（设置 / 历史页）离屏，与内存压力无关；按它清等于
     *    每次离开设置页就把键盘面板要用的图清一遍，收益为零。
     *
     * ⚠ 这里只是其中一个入口：`ClipboardThumbLoader` 自己在首次使用时也向 Application 注册了
     * 一份 ComponentCallbacks2（同一套白名单）。原因是本服务并非总在 —— `am force-stop` 之后只
     * 起历史页时 `JinnIme` 是 DEAD，那份 12MB 由活动页填充却没人让位（L-1489 记录的已知边界）。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 判据收敛在 [ClipboardThumbLoader.shouldReleaseForTrim]：同一套白名单还要给
        // 「本服务不在、只有历史页活着」那条路径用（见该文件里的进程级 ComponentCallbacks2），
        // 两处各写一份就会在下次改档位时只改一处、留下一半按旧口径释放
        if (ClipboardThumbLoader.shouldReleaseForTrim(level)) {
            ClipboardThumbLoader.releaseMemory()
            (asr as? LocalAsrClient)?.releaseIfIdle()
        }
    }

    /** 比我方进程更早的「已无回旋余地」信号：与 [onTrimMemory] 的 COMPLETE 档同款处理 */
    override fun onLowMemory() {
        super.onLowMemory()
        ClipboardThumbLoader.releaseMemory()
        (asr as? LocalAsrClient)?.releaseIfIdle()
    }

    override fun onDestroy() {
        instance = null
        // 粘贴查库是后台任务，销毁之后才 ui.post 的结果不能再用已置空的视图/连接
        pasteGeneration++
        // 用户词频：把未落盘的最后几次学习刷出去（MEM-45 订正：这是**主线程同步写** ——
        // UserFrequency.flush() 内部先判 dirty，未脏时直接返回；脏时整份重写，
        // 文件上限 3000 行约 1~3ms，故不做异步）
        runCatching { PinyinEngine.flushUserFrequency() }
        // 选择台账：把队列里最后几行追加完（正常单行 append 几十微秒；但 flush 自带
        // FLUSH_TIMEOUT_MS = 2s 上限，密钥库不可用 / 队列压着一批导入时最坏就在主线程等满 2s）。
        // ⚠ 销毁路径只等 FLUSH_ON_DESTROY_MS（BUG.md L-1451）：阻塞的是主线程，2s 等价一次 ANR 级卡顿；
        // 而写盘本身在 SelectionLedger 的单线程 writer 上跑，超时返回不影响它写完之后出队
        // （失败的行留队）。代价只在「进程紧接着被杀」时兑现：那几行随进程消失 ——
        // 正常一次追加几十微秒，300ms 覆盖得住；批量导入（上万行）才会超。
        SelectionLedger.flush(FLUSH_ON_DESTROY_MS)
        Diagnostics.i(TAG, "onDestroy: IME 服务销毁, mode=$mode")
        // 敲击反馈引擎：释放 SoundPool 与震动句柄。IME 可被反复销毁重建，
        // 不 release 会持续泄漏 native 资源（每次重建泄漏一份）
        KeyFeedback.release()
        // ⚠ 先作废在途翻译、**再**清消息队列（2026-10-03，L-633）：`removeCallbacksAndMessages(null)`
        // 只能清此刻已在队列里的消息，而紧接着的 `cancel()` 会让 OkHttp 在 IO 线程回调
        // `onFailure → onDone → ui.post{…}` —— 那条消息是在清队列之后才入队的，清不到。
        // 顺序对调能让代际先自增，把「销毁后被触碰」的窗口收到最小。
        // ⚠ 定时换肤的 ticker 自建 Handler（ThemeManager 内），`ui.removeCallbacksAndMessages(null)` 清不到它；
        // 它每 tick 自我续期 ⇒ 不撤的话，已销毁的服务会被主线程消息留到下个切换点（最长 24h），
        // 届时还会在已销毁的服务上 recreateKeyboardView()，把 onDestroy 刚置空的视图引用全部填回。
        // `by lazy` 未初始化时 stop() 是空操作，安全。
        runCatching { themeTicker.stop() }
        cancelTranslate()
        // 退格连删的**第三个**收尾点：本服务销毁时补一次。
        // 另两处是 onFinishInputView / onWindowHidden，视图侧还有 onDetachedFromWindow 兜底；
        // 但「服务销毁时视图一定会 detach」是框架细节（同一份代码在 API 26~34 上不保证），
        // 55ms 自我续排的循环一旦活过销毁，就是「用户没碰键盘，字一直被杀」。
        // `stopBackspaceRepeat` 幂等（无挂起任务时只是复位标志），多调一次零代价。
        runCatching { pinyinKeyboard?.stopBackspaceRepeat() }
        injectedHwActive = false
        injectedLastActionAt = 0L
        ui.removeCallbacksAndMessages(null)
        // 视图引用断开（与下面 screenOffReceiver 同款口径）：视图持 listener 强引用本服务、
        // 服务也持视图，不置 null 就要等整对引用一起被回收才断（2026-09-30）。
        // ⚠ 但只清 `pinyinKeyboard` 是不够的（2026-10-03，L-631）：容器仍强引用拼音视图
        // （`container.addView(pinyin, …)`），主题包装 Context 又包住本服务 —— 注释宣称的
        // 「视图引用断开」与实际不符。下面把这几个字段一并置空（顺序在 cancelTranslate 之后，
        // 因为它内部要调 `pinyinKeyboard.setTranslating`）。
        pinyinKeyboard = null
        voiceView = null
        pinyinView = null
        keyboardContainer = null
        // 悬浮键盘：窗口根与把手一并断开（它们强引用本服务，见上面同一条口径）
        floatingWrapper = null
        floatingHandle = null
        floatingDockView = null
        floatingCorners = emptyList()
        floatingActive = false
        floatingApplied = false
        floatingGeometry = null
        floatingStretchChromePx = 0
        floatingStretchBlockPx = 0
        ui.removeCallbacks(floatingLongPress)
        keyboardThemeCtx = null
        micButton = null
        statusDot = null
        statusLabel = null
        hintLabel = null
        // 语音退格键同样要断：它经 parent 链指着整棵语音键盘树（含主题包装的 Context）
        stopVoiceBackspace?.invoke()
        stopVoiceBackspace = null
        voiceBackspaceView = null
        unregisterNetwork()
        // 系统剪贴板监听挂在 ClipboardManager 上，不注销会随服务一起泄漏；
        // 这里不置 null：onStartInputView 仍可能重新 start（stop 幂等）。
        runCatching { clipboardController?.stop() }
        screenOffReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenOffReceiver = null
        ringerModeReceiver?.let { runCatching { unregisterReceiver(it) } }
        ringerModeReceiver = null
        abandonAudioFocus()
        // 采集线程的 stop 需要 join(300ms) + release；放在主线程阻塞会触发 ANR，
        // 抛到后台线程让它自己收尾，asr 的 socket close 也是异步发送 close 帧。
        // 线程名（MEM-33）：进程销毁路径的日志靠它区分是谁的收尾输出
        Thread({
            recorder?.stop()
            asr?.close()
            Diagnostics.i(TAG, "onDestroy: 录音与连接已释放")
        }, "jinn-ime-release").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    /**
     * 兜底定时器到点：键盘仍在前台就再顺延一轮（见 [optionalFallbackCheck]）。
     *
     * 为什么不损功能（这是「省电 / 流畅」改动必须交代的一条）：
     *  - 另外两条触发原样保留 —— 息屏立刻装、键盘收起 20s 后装，用户只要真的停手就立即加载；
     *  - 顺延有上限 [OPTIONAL_FALLBACK_MAX_DEFERRALS]，键盘一直开着也会在限次后照常装载，
     *    不存在「永远等不到」的路径（与 `AsrClient` 的空闲关闭同款：延后有限次就强制动手）；
     *  - 顺延只发生在「窗口正显示」时 —— 但这不是「只有好处」，两个代价要认得：
     *    ① 到限后若用户仍在打字，重活**照旧**落在前台（闸门只保证「给另两条空闲触发让路」，不保证避开）；
     *    ② 有可选包可装的机器上，「只有可选包才有的词」最长推迟 3min → 12min 才查得到。
     *    收益的准确说法：把兜底这次重活推后 ≤9 分钟，让步给「息屏 / 收起键盘 20s」这两条真空闲信号；
     *    它们先命中的话，本次兜底到点时就已被引擎闸门判为「无事可做」（`loadOptionalAsync` 返回 false）。
     *
     * 判据取窗口的 `isShowing`（`SoftInputWindow` 是 Dialog）：服务侧 `isInputViewShown`
     * 在隐藏后仍可能是 true（真机 `dumpsys input_method` 实测），按它判会把「已收起」看成「在用」。
     */
    private fun runOptionalFallback() {
        if (window?.isShowing == true && optionalFallbackDeferrals < OPTIONAL_FALLBACK_MAX_DEFERRALS) {
            optionalFallbackDeferrals++
            Diagnostics.i(TAG, "可选词库: 兜底到点但键盘仍在前台，顺延第 ${optionalFallbackDeferrals} 次")
            ui.postDelayed(optionalFallbackCheck, OPTIONAL_FALLBACK_DELAY_MS)
            return
        }
        maybeLoadOptionalDict("兜底超时")
    }

    /**
     * 触发可选词库包的后台加载（单次）。
     *
     * 不用固定延迟：实测那 1.14M 词条的解析要 21~34s，而「基础包就绪后 5 秒」
     * 恰好是用户开始打字的时刻，后台重活与前台输入抢 CPU / 内存带宽，主观感受就是
     * 「刚开机很卡」。装载时机（先到先得）：
     *  - 启动捷径：索引都已就绪（映射复用）或只差自定义词库时，基础包就绪后就装 —— 这两种
     *    都不必等空闲信号（见 `onCreate` 里的 `optionalShouldLoadNow`）；
     *  - 息屏：用户锁屏，最可靠的空闲信号；
     *  - 键盘收起后再闲置 [OPTIONAL_IDLE_DELAY_MS]：用户停止输入；
     *  - 兜底 [OPTIONAL_FALLBACK_DELAY_MS]：一直没出现上面两种情况时也必须加载。
     *
     * @param onlyPacks 只装这些包（启动捷径算出来的那一批，BUG.md L-893）；为空表示装全部
     *
     * 加载线程本身已设 [android.os.Process.THREAD_PRIORITY_BACKGROUND]（见 PinyinEngine）。
     */
    private fun maybeLoadOptionalDict(reason: String, onlyPacks: Collection<String>? = null) {
        // 这里**不再**放一次性旗标：装了包但那次没读进来（损坏 / 解压失败）时，
        // 旗标会让本进程永远没有第二次触发，而词库页写着「空闲时自动装载」——
        // 与用户看到的界面矛盾（BUG.md L-154 / L-167）。要不要真装载由引擎的闸门决定：
        // 它按包身份 + 失败次数（有界重试）判定，未变过的包在闸门处就返回 false、几乎不花时间。
        runCatching {
            val started = PinyinEngine.loadOptionalAsync(this, delayMs = 0L, onlyPacks = onlyPacks) {
                Diagnostics.i(TAG, "可选词库已在后台就绪")
            }
            // 只在**真的开始装载**时打日志：否则每次息屏 / 收键盘都会多一行噪音
            if (started) Diagnostics.i(TAG, "可选词库: 开始后台加载（触发: $reason）")
        }.onFailure {
            Diagnostics.e(TAG, "启动可选词库加载失败: ${it.message}", it)
        }
    }

    /** 横屏时不要进全屏抽取模式，这个键盘很矮，没必要遮住宿主界面 */
    override fun onEvaluateFullscreenMode(): Boolean = false

    // ── 麦克风手势 ──

    private fun onMicTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.rawY
                holdAttempted = false
                setCancelArmed(false)
                if (mode == Mode.TOGGLE) {
                    stopOnUp = true
                    Diagnostics.i(TAG, "onMicTouch: DOWN 连续录音中，抬手即停")
                } else {
                    stopOnUp = false
                    ui.postDelayed(startHoldRunnable, HOLD_THRESHOLD_MS)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.HOLD) {
                    setCancelArmed(downY - event.rawY > cancelSlidePx)
                }
            }

            MotionEvent.ACTION_UP -> {
                ui.removeCallbacks(startHoldRunnable)
                when {
                    mode == Mode.HOLD -> {
                        Diagnostics.i(TAG, "onMicTouch: UP 长按结束 cancelArmed=$cancelArmed")
                        stopRecording(commit = !cancelArmed)
                    }
                    stopOnUp -> {
                        Diagnostics.i(TAG, "onMicTouch: UP 连续录音停止")
                        stopRecording(commit = true)
                    }
                    holdAttempted -> Unit // 长按没起来（未连接 / 无权限），别再当短按重试
                    else -> {
                        Diagnostics.i(TAG, "onMicTouch: UP 判定为短按 → 连续录音")
                        startRecording(Mode.TOGGLE)
                    }
                }
                stopOnUp = false
                setCancelArmed(false)
            }

            MotionEvent.ACTION_CANCEL -> {
                Diagnostics.i(TAG, "onMicTouch: CANCEL mode=$mode")
                ui.removeCallbacks(startHoldRunnable)
                if (mode == Mode.HOLD) stopRecording(commit = false)
                stopOnUp = false
                setCancelArmed(false)
            }
        }
        return true
    }

    private fun setCancelArmed(armed: Boolean) {
        if (cancelArmed == armed) return
        cancelArmed = armed
        micButton?.cancelArmed = armed
        if (mode == Mode.HOLD) {
            setHint(
                getString(
                    if (armed) R.string.hint_release_cancel else R.string.hint_release_send
                )
            )
        }
    }

    // ── 录音控制 ──

    private fun startRecording(target: Mode) {
        // 语音输入关闭时 asr/recorder 为 null：入口直接置空，不做任何语音动作
        if (asr == null || recorder == null) {
            Diagnostics.i(TAG, "startRecording: 语音输入已禁用，忽略")
            return
        }
        if (mode != Mode.NONE) {
            Diagnostics.w(TAG, "startRecording: 已在录音中 mode=$mode，忽略")
            return
        }
        // 密码类输入框不录音：这里是所有录音入口的唯一收口（语音面板麦克风的短按 / 长按都只走这里，
        // 各入口在 onVoiceHoldStart / onMicTouch 里各自拦过）。音频出设备、正文直接落进口令框，
        // 判据与提示同那一支：[InputFieldPrivacy.blocksTranslation]，按这一刻的 EditorInfo 现跑。
        val field = currentInputEditorInfo
        if (InputFieldPrivacy.blocksTranslation(field?.inputType, field?.imeOptions ?: 0)) {
            Diagnostics.w(
                TAG,
                "startRecording: 输入框被拒绝（inputType=0x${Integer.toHexString(field?.inputType ?: 0)}" +
                    " imeOptions=0x${Integer.toHexString(field?.imeOptions ?: 0)}）",
            )
            toast(TEXT_VOICE_PRIVATE_FIELD)
            return
        }
        // 反向互斥（2026-10-03）：翻译在途时开录音，语音的非终态回显
        // （`setComposingText`）会改动光标前文本 ⇒ 翻译提交时的逐字快照校验必然失配 ⇒
        // 用户已付费的译文被丢弃，只留一句「输入已变化」—— 花钱却什么都没得到。
        if (translateInFlight) {
            Diagnostics.w(TAG, "startRecording: 翻译在途，忽略本次录音")
            toast(TEXT_TRANSLATING_PLEASE_WAIT)
            return
        }

        // 上一段的等待态到这里结束：新录音开始时它的最终结果已经拿不回来了
        // （AsrClient 会用新 taskId 覆盖归属，旧结果回来会被当过期任务丢弃），
        // 而那个 60s 兜底若留着，会在这次录音中途把状态条改成「未连接」，误导用户。
        if (awaitingResult) {
            Diagnostics.i(TAG, "startRecording: 上一段识别结果未回，本次录音开始后不再等待")
        }
        awaitingResult = false
        voiceResultPackage = null
        ui.removeCallbacks(recognizeTimeout)

        if (!hasMicPermission()) {
            Log.w(TAG, "startRecording: 缺少 RECORD_AUDIO 权限")
            Diagnostics.w(TAG, "startRecording: 缺少 RECORD_AUDIO 权限")
            setStatusText(getString(R.string.status_no_permission))
            setHint(getString(R.string.hint_grant_permission))
            return
        }

        // 请求音频焦点：被抢占时自动停止录音，避免与其他音频源冲突
        requestAudioFocus()

        if (asr?.beginTask() == null) {
            // 未连接：已请求的焦点要释放，避免占用却不录音
            // ⚠ 懒连接后要区分两种「未就绪」（MEM-13）：连接**正在进行**与确实连不上，
            // 对用户的说法不同 —— 前者让他稍后再按一次（此刻多半已连上），后者才是故障。
            // 混成一句「未连接」会让人以为功能坏了。
            val connecting = asr?.state == LinkState.CONNECTING
            Diagnostics.w(TAG, "startRecording: beginTask 返回 null（state=${asr?.state}）")
            abandonAudioFocus()
            setHint(
                getString(
                    if (connecting) R.string.status_connecting else R.string.hint_not_connected,
                ),
            )
            return
        }

        if (recorder?.start() != true) {
            Diagnostics.e(TAG, "startRecording: recorder.start 失败，取消任务")
            asr?.cancelTask()
            // 录音启动失败：同样释放焦点
            abandonAudioFocus()
            return
        }

        // 上一段还挂着预编辑文本的话先落地，避免被新结果覆盖掉
        if (prefs.useComposing) currentInputConnection?.finishComposingText()

        mode = target
        micButton?.recording = true
        Diagnostics.i(TAG, "startRecording: 开始录音 target=$target")
        setHint(
            getString(
                if (target == Mode.HOLD) R.string.hint_release_send else R.string.hint_tap_stop
            )
        )
        if (target == Mode.TOGGLE) ui.postDelayed(autoStopRunnable, autoStopDelayMs())
        // 在线后端（讯飞 / OpenAI 兼容 / 阿里百炼 / 腾讯云 / Azure / 百度 / Deepgram）HOLD 也要收尾：
        // 一律按 [XF_MAX_TASK_MS]（58s）截断，各家单次音频的时长 / 体积上限不同，取最保守一档兜底；
        // 按住不放同样会到点收尾（自建后端 HOLD 不排：服务端按连接持有缓冲，可以一直按住说）
        else if (VoiceBackend.isOnline(prefs.voiceBackend)) {
            ui.postDelayed(autoStopRunnable, XF_MAX_TASK_MS)
        }
    }

    private fun stopRecording(commit: Boolean) {
        // 键面提示跟着录音一起收：录音可能被**外部**终止（录音器报错 / 音频焦点被抢 /
        // 换输入框 / 键盘收起），那几条路径都不经过语音键的手势回调，视图侧录音态会一直挂着。
        // 幂等：手势自己收尾时这里已经是复位后的状态。
        pinyinKeyboard?.cancelVoiceHold()
        if (mode == Mode.NONE) return
        mode = Mode.NONE
        ui.removeCallbacks(autoStopRunnable)

        recorder?.stop()
        abandonAudioFocus()
        micButton?.recording = false
        micButton?.cancelArmed = false

        // 录音已停、本段语音的识别结果已交给 asr 处理：此时重建视图不再丢录音，
        // 把录音期间记下的换肤请求补上（视图可能被系统收起，仅窗口仍显示时才重建）。
        if (pendingThemeWhileRecording && window?.isShowing == true) {
            applyThemeIfNeeded()
        }

        if (commit) {
            // 收尾包没送出去（断线 / 队列满）时服务端不会给最终结果：直接提示未连接、不挂等待态。
            // 挂上就要等 60s 兜底超时才复位状态条，期间用户以为还在识别
            if (asr?.endTask() != true) {
                // endTask 的 false 有两种事实：链路断了（该说「未连接」）与一个字节都没录到
                // （批量后端在 `data.isEmpty()` 时返回 false，连接其实好好的）。后者是「按一下
                // 马上松」，报「未连接」会让用户去查网络与口令 —— 判据只能看当前连接状态。
                val disconnected = asr?.state != LinkState.ONLINE
                Diagnostics.w(TAG, "stopRecording: 收尾包未送出（state=${asr?.state}），放弃等待结果")
                awaitingResult = false
                voiceResultPackage = null
                ui.removeCallbacks(recognizeTimeout)
                setHint(
                    if (disconnected) {
                        getString(R.string.hint_not_connected)
                    } else {
                        VoiceTestVerdict.TEXT_NO_SPEECH
                    },
                )
            } else {
                Diagnostics.i(TAG, "stopRecording: 收尾发送（识别中）")
                setHint(getString(R.string.hint_recognizing))
                // 等结果期间要两样东西：兜底超时（服务端不回 final 时状态条不能被永久卡住）
                // 与归属快照（结果回来时判「输入框是否已经换了应用」）
                awaitingResult = true
                voiceResultPackage = currentInputEditorInfo?.packageName
                ui.removeCallbacks(recognizeTimeout)
                ui.postDelayed(recognizeTimeout, RECOGNIZE_TIMEOUT_MS)
            }
        } else {
            asr?.cancelTask()
            awaitingResult = false
            voiceResultPackage = null
            ui.removeCallbacks(recognizeTimeout)
            Diagnostics.i(TAG, "stopRecording: 取消（不采用结果）")
            // 取消时把已经回显的预编辑文本一起撤掉
            if (prefs.useComposing) {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            setHint(getString(R.string.hint_cancelled))
        }
    }

    private fun onRecorderError(message: String) {
        Diagnostics.e(TAG, "onRecorderError: $message")
        stopRecording(commit = false)
        setHint(message)
    }

    /**
     * 自动收尾时长（按当前后端）。TOGGLE 用它；在线后端下 HOLD 直接用 [XF_MAX_TASK_MS]。
     *
     * 在线各家单次音频上限不同（讯飞到点直接截断；OpenAI 兼容按「单次上传」语义），
     * 取最保守的 58s 收尾，留 2 秒给末帧 / 上传与最终结果。
     * 自建 CapsWriter 按连接持有缓冲、可以长跑，保持原值。
     */
    private fun autoStopDelayMs(): Long =
        if (VoiceBackend.isOnline(prefs.voiceBackend)) XF_MAX_TASK_MS else MAX_TOGGLE_MS

    // ── 音频焦点 / 网络 / VAD ──

    /** 本地 VAD：连续录音模式静音过久自动收尾出结果，长按模式只提示 */
    private fun onSilenceDetected() {
        Diagnostics.i(TAG, "onSilenceDetected: mode=$mode")
        if (mode == Mode.TOGGLE) {
            stopRecording(commit = true)
        } else {
            setHint(getString(R.string.hint_silence))
        }
    }

    private fun requestAudioFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        focusRequest = req
        val result = runCatching { audioManager.requestAudioFocus(req) }
        result.onFailure {
            Log.w(TAG, "requestAudioFocus: ${it.message}")
            Diagnostics.w(TAG, "requestAudioFocus: ${it.message}")
        }.onSuccess {
            Diagnostics.i(TAG, "requestAudioFocus: result=$it")
        }
    }

    private fun abandonAudioFocus() {
        focusRequest?.let {
            runCatching { audioManager.abandonAudioFocusRequest(it) }
                .onFailure {
                    Log.w(TAG, "abandonAudioFocus: ${it.message}")
                    Diagnostics.w(TAG, "abandonAudioFocus: ${it.message}")
                }
        }
        focusRequest = null
    }

    private fun registerNetwork() {
        if (!prefs.voiceInputEnabled) return
        if (networkCallback != null) return
        // 无需再做 SDK_INT 判断：NetworkCallback 是 API 24 引入，而本应用 minSdk = 26，
        // 原先的 `if (SDK_INT < N) return` 恒为 false（Lint ObsoleteSdkInt）。
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Diagnostics.i(TAG, "network: 网络恢复可用")
                // 网络恢复自动重连同样不是用户发起：撤销空闲关闭会让息屏后的 ping 一直响下去（见 AsrClient.connect）
        ui.post { if (asr?.state == LinkState.OFFLINE) asr?.connect(userInitiated = false) }
            }

            override fun onLost(network: Network) {
                Diagnostics.w(TAG, "network: 网络断开")
            }
        }
        networkCallback = cb
        runCatching { connectivity.registerDefaultNetworkCallback(cb) }
            .onFailure {
                networkCallback = null
                Log.w(TAG, "registerNetwork: ${it.message}")
                Diagnostics.w(TAG, "registerNetwork: ${it.message}")
            }
    }

    private fun unregisterNetwork() {
        networkCallback?.let {
            runCatching { connectivity.unregisterNetworkCallback(it) }
                .onFailure {
                    Log.w(TAG, "unregisterNetwork: ${it.message}")
                    Diagnostics.w(TAG, "unregisterNetwork: ${it.message}")
                }
        }
        networkCallback = null
    }

    // ── 识别结果 ──

    private fun handleResult(message: RecognitionMessage) {
        // 归属校验：松手后服务端还要 1~3 秒才回结果，期间用户可能已切到别的应用。
        // 跨应用落字属隐私问题（用户没打算往那个输入框写字），与暂存粘贴同一条口径。
        // 只比包名不比 fieldId：部分宿主的 fieldId 不稳定，按它比会误丢正常结果。
        val origin = voiceResultPackage
        val current = currentInputEditorInfo?.packageName
        if (origin != null && current != null && origin != current) {
            awaitingResult = false
            voiceResultPackage = null
            ui.removeCallbacks(recognizeTimeout)
            Diagnostics.w(TAG, "handleResult: 输入框已切到其他应用（$origin -> $current），丢弃本次识别结果")
            setHint(getString(R.string.hint_cancelled))
            return
        }
        // 落字前复查敏感框（口径同 appendTranslation 的 ⓪）：起录时查过一次，但结果要等 1~3 秒，
        // 同一应用里焦点可能已切到密码框（包名不变，上面的归属校验拦不住），预编辑回显同样会落进去。
        val field = currentInputEditorInfo
        if (InputFieldPrivacy.blocksTranslation(field?.inputType, field?.imeOptions ?: 0)) {
            Diagnostics.w(TAG, "handleResult: 输入框已变为敏感框，丢弃本次识别结果 final=${message.isFinal}")
            // 作废之前已排进主线程队列的几条回包还会再走到这里：只在本段仍有效时提示一次，别刷屏
            val active = mode != Mode.NONE || awaitingResult || voiceResultPackage != null
            if (mode != Mode.NONE) {
                // 还在录：停录并作废任务，音频不再继续外发（会顺带撤掉已回显的预编辑）
                stopRecording(commit = false)
            } else {
                // 已松手在等结果：关掉采纳闸门，晚到的 final 不再回来落字
                asr?.cancelTask()
                awaitingResult = false
                voiceResultPackage = null
                ui.removeCallbacks(recognizeTimeout)
                setHint(getString(R.string.hint_cancelled))
            }
            if (active) toast(TEXT_VOICE_PRIVATE_FIELD)
            return
        }
        val connection = currentInputConnection
        if (connection == null) {
            Log.w(TAG, "handleResult: InputConnection 已失效")
            Diagnostics.w(TAG, "handleResult: InputConnection 已失效 taskId=${message.taskId}")
            return
        }

        // 服务端给的是整段累积文本，直接整体覆盖，不要自己再拼
        val text = if (prefs.stripTrailingPunc) stripTrailingPunc(message.text) else message.text

        if (!message.isFinal) {
            if (prefs.useComposing) connection.setComposingText(text, 1)
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "handleResult: 预编辑回显 ${message.duration.toInt()}s \"${text.take(40)}\"")
            setHint(getString(R.string.hint_progress, message.duration.toInt()))
            return
        }

        // 结果已到：清掉等待态与兜底任务（否则 60s 后还会改一次状态条文字）
        awaitingResult = false
        voiceResultPackage = null
        ui.removeCallbacks(recognizeTimeout)
        // 只记字数不记正文：日志文件落在外部存储，且会随「导出诊断包」整体外发
        Diagnostics.i(TAG, "handleResult: 最终结果 共${message.text.length}字")
        if (prefs.useComposing) {
            connection.setComposingText(text, 1)
            connection.finishComposingText()
        } else {
            connection.commitText(text, 1)
        }
        setHint(getString(if (text.isBlank()) R.string.hint_empty else R.string.hint_done))
    }

    /** 对齐桌面端 trash_punc：句尾的逗号句号在聊天场景里更像噪音 */
    private fun stripTrailingPunc(text: String): String =
        text.trimEnd().trimEnd(*TRAILING_PUNC)

    // ── 在线翻译（BYOK） ──

    /**
     * 翻译键的唯一入口（2026-10-09）：单击 = [AiAction.DEFAULT]（翻译），
     * 动作排 = 对应动作 —— 闸门只此一份，两条路不会分叉。
     *
     * 搜索态 / 剪贴板面板打开时都拦下（原 onTranslate 的拦截逐字搬来，只多了动作维度）：
     * 前者会作用于宿主输入框；后者里任点一条历史就是 `commitText` 改宿主文本 ⇒ 这次已经发出的
     * （已计费的）请求回来必然被判「输入已变化」丢弃，而用户其实没打字。
     */
    private fun requestTranslate(action: AiAction) {
        if (rejectedBySearchPanel(action.id)) return
        if (pinyinKeyboard?.isClipboardActive() == true) {
            Diagnostics.w(TAG, "剪贴板面板打开时忽略「${action.id}」（避免请求被随后的粘贴作废）")
            toast(TEXT_TRANSLATE_CLIPBOARD_OPEN)
            return
        }
        Diagnostics.i(TAG, "功能面板: 翻译 action=${action.id}")
        startTranslate(action)
    }

    /**
     * 执行一次 AI 文本动作：处理「原文范围」设置里取到的那段文本（默认：光标所在行、
     * 光标前面的内容），结果插在光标处（通常即原文之后）另起一行，原文一个字不动。
     *
     * 取值只读、不复制：主路径 `getTextBeforeCursor`，宿主不支持时兜底 `getExtractedText`；
     * 全程不碰系统剪贴板、不改输入框内容、不动光标。失败路径一个字都不写。
     *
     * @param action 默认 [AiAction.DEFAULT]（翻译，行为与改造前逐字一致）；
     *   非翻译动作只可能来自 OpenAI 兼容（判据 [TranslationProviderId.supportsActions]）。
     */
    private fun startTranslate(action: AiAction = AiAction.DEFAULT) {
        if (translateInFlight) return
        translateTraceId = Diagnostics.traceId("TR")
        // ⚠ 闸门阶段也必须用它（2026-10-03，L-769）：L-759 只把生成点提前了，各早退出口
        // 一条都没带上 ⇒ traceId 在闸门阶段是死变量，诊断包仍只能靠时间戳把面板那条日志与后续 W 级
        // 日志拼起来。面板那条已是 i 级（会落盘），所以此处补一条 i 级即可把「他点过」与本次尝试关联。
        Diagnostics.i(TAG, "[$translateTraceId] 翻译: 面板点击进入翻译流程 action=${action.id}")
        // 与语音互斥（2026-10-03）：录音中发翻译，译文的 `commitText` 会落在
        // 语音的预编辑区间上，把正在识别的字顶掉（最终结果会整段重放、不丢字，但屏上文本会抖 /
        // 错序）。与「密码框 / 无连接 / 行内两档」同款：在发请求**之前**零成本拒绝。
        if (mode != Mode.NONE) {
            Diagnostics.w(TAG, "startTranslate: 录音中（mode=$mode），忽略本次翻译")
            toast(TEXT_RECORDING_PLEASE_WAIT)
            return
        }
        // 「录音已停、结果在途」同样要拦（2026-10-03，L-394 的具体落点）：语音键盘下拼音视图是
        // GONE、功能面板点不到，所以**唯一**可达时序是「长按麦克风松手 → 立刻点键盘键切回拼音」。
        // 那一刻 `mode` 已被 `stopRecording` 置成 NONE（与 commit 无关），所以上面那道闸拦不住；
        // 而服务端 final 还有 1~3s，回来后照样 `setComposingText` / `commitText` 改宿主文本 ——
        // 译文必然被判「输入已变化」丢弃，用户白付一次。只加这一个条件即可，不必动切键盘逻辑。
        if (awaitingResult) {
            Diagnostics.w(TAG, "startTranslate: 语音结果在途（awaitingResult），忽略本次翻译")
            toast(TEXT_RECORDING_PLEASE_WAIT)
            return
        }
        // 总开关是「关掉即不可能发请求」的闸门（2026-09-30）：功能面板只按它渲染按钮，
        // 而关开关**不是**面板重绘入口 —— 面板还带着旧的「翻译」键时，点下去照样会发起真实请求。
        if (!prefs.translateEnabled) {
            // 无声无痕是不可接受的（2026-10-03）：关掉总开关**不是**面板重绘入口，
            // 面板若还带着旧的「翻译」键，它就是亮的、可点的，点下去却毫无反应 ——
            // 用户只会以为键盘坏了，而诊断包里连这次点击都查不到。补一条 W（零成本的一半；
            // 另一半是「把总开关变更做成面板重绘入口」，属设计取舍）。
            Diagnostics.w(TAG, "翻译: 总开关已关闭，忽略本次点击")
            // 同族闸门都有用户提示（录音中 → 「请稍候」；密码框 → 「密码框不翻译」），
            // 只有这条原先只写日志（2026-10-03，L-648）：面板上的键还是亮的、可点的，
            // 点下去毫无反应，用户只能以为键盘坏了。
            toast(TEXT_TRANSLATE_DISABLED)
            return
        }
        // 密码框不翻译：不能把口令发到云端。判据在**点击这一刻**按当前 EditorInfo 现跑 —— 会话缓存
        // 只在 onStartInputView 刷新，宿主在键盘已显示时把焦点从普通框切到密码框可能不重发该回调。
        //
        // 判据是 [InputFieldPrivacy.blocksTranslation]（密码类变体 + 宿主声明「不要个性化学习」），
        // 不能复用 `suppressLearning`（2026-10-01 实测修复）：后者服务本地词频学习，
        // 把 `TYPE_NULL` / `NO_SUGGESTIONS` 也算敏感 —— 这两个标志在浏览器里是常规做法
        // （Chrome 内核的搜索框全带，WebView 输入框常报 TYPE_NULL），拿它们拦翻译会让整类宿主
        // 点了没反应。翻译是用户主动点击发起的，本身就是「同意把这段发出去」。
        //
        // ⚠ `IME_FLAG_NO_PERSONALIZED_LEARNING` 要保持拦住（2026-10-01，L-330）：设置页对用户
        //    明写承诺过「声明『不要个性化学习』的输入框不会翻译」，删掉那行判据会让承诺静默失效。
        // EditorInfo 缺失时也不拦：读得到原文就说明这个框能翻译，真读不到后面自然会报「读不到」。
        val info = currentInputEditorInfo
        if (InputFieldPrivacy.blocksTranslation(info?.inputType, info?.imeOptions ?: 0)) {
            // 带上原始标志位：将来再有宿主被拦，日志里直接能看出是哪一位命中的
            Diagnostics.w(
                TAG,
                "翻译: 输入框被拒绝（inputType=0x${Integer.toHexString(info?.inputType ?: 0)}" +
                    " imeOptions=0x${Integer.toHexString(info?.imeOptions ?: 0)}）",
            )
            toast(TEXT_TRANSLATE_PRIVATE_FIELD)
            return
        }
        // ⚠ 数字 / 日期类输入框在**发请求前**拦（2026-10-03，L-720）：这类框只接受数字，
        // 宿主的 `InputFilter`（`DigitsKeyListener` / `DateTimeKeyListener`）会把译文整段丢弃
        // 且不报错 —— 代码自己在落地复核的注释里写明了这一点（L-456 / L-567），但闸门在提交之后，
        // 于是变成「先付费、再校验、最后只得到一句『提交后未在输入框找到译文尾部』」。
        // 纯数字译文能侥幸落地，但那也是一次无价值的计费请求。
        // ⚠ 不塞进 `InputFieldPrivacy.blocksTranslation`：那个函数的 KDoc 明确只管「口令框」。
        if (info != null && InputFieldPrivacy.rejectsTranslationText(info.inputType)) {
            Diagnostics.w(
                TAG,
                "翻译: 数字/日期类输入框（inputType=0x${Integer.toHexString(info.inputType)}），不翻译",
            )
            toast(TEXT_TRANSLATE_NUMERIC_FIELD)
            return
        }
        // provider 按动作组装（2026-10-09）：id 提前到此处只求值一次（原在下面 scope/target 区）。
        // 翻译保留用户自定义提示词（行为与改造前逐字一致）；其余动作强制内置模板
        // （用户那两条提示词是为「翻译」写的，套到润色/提炼上语义错位）。
        val id = TranslationProviderId.of(prefs.translateProvider)
        val provider = if (action == AiAction.TRANSLATE) {
            prefs.translationProvider(id)
        } else {
            val preset = OpenAiTranslator.defaultPromptOf(action)
            prefs.translationProvider(
                id,
                prefs.openAiConfig.copy(systemPrompt = preset.system, userPrompt = preset.user),
            )
        }
        if (provider == null) {
            // ⚠ `null` 有**两种成因**（2026-10-03，L-815）：凭据没填 / 端点不是 https。
            // 判据收敛（`isReady`）之后 `providerOf` 不再区分它们，而两者的用户动作完全相反 ——
            // 合并提示会把 http 端点用户引去检查已经填好的 Key 与模型名（比收敛前更差）。
            val reason = prefs.translateNotReadyReason()
            val err = if (reason == Prefs.TranslateNotReady.ENDPOINT) {
                TranslationError.INSECURE
            } else {
                TranslationError.NOT_CONFIGURED
            }
            Diagnostics.w(TAG, "翻译: 不可用（成因=$reason）")
            toast(err.message)
            return
        }
        // 静默 return 是「点了没反应」的另一个来源（2026-10-01）：连接拿不到时用户无从判断
        // 是没生效还是宿主不支持，至少要说一句。
        val connection = currentInputConnection ?: run {
            Diagnostics.w(TAG, "翻译: 当前没有活动的输入连接，未发起")
            toast(TEXT_TRANSLATE_BEFORE_UNREADABLE)
            return
        }
        // 选区与光标是**两条独立的路**（2026-10-01 放宽）：
        //
        // - 有选中内容 ⇒ 翻译选中的那一段，提交时用它替换选区。`commitText` 在宿主存在选区时
        //   本就是替换语义 —— 与其拒绝，不如把它用对。这是最自然的用法（在浏览器里选一段
        //   外文再翻），此前被整体拒绝，用户只能看到「请先取消选中的内容再翻译」。
        // - 没有选中内容 ⇒ 走光标模式：原文按「翻译原文范围」取，译文追加在原文后面、一个字不动。
        //   这条路仍要求能确认「没有选区」，判据见 [canAppendTranslation]（WebView 类宿主取不到
        //   精确选区时靠 `getSelectedText` + 原文逐字比对兜底）。
        // 读一次选区、喂给下面两个判据（2026-10-01，L-315）：它们原先各自调一次
        // `currentSelectionRange`（= 一次整窗口的 `getExtractedText`，最多 10 万字符），
        // 而同一次点击里这就是同一份事实。
        val selectionRange = SelectionProbe(currentSelectionRange(connection))
        val selected = readSelectedText(connection, selectionRange)
        if (selected == null) {
            // 三态里的「读不到」：可能是宿主不支持，也可能是大文档下窗口换算失败。能不能继续由下面的
            // [canAppendTranslation] 定 —— 这里以前写「按光标模式继续」，紧接着又被它拒绝，两条日志
            // 自相矛盾（2026-10-01，L-284）。
            Diagnostics.w(TAG, "翻译: 读不到选中内容，改按「无选区」处理")
        }
        val replaceSelection = !selected.isNullOrEmpty()
        if (!replaceSelection) {
            when (canAppendTranslation(connection, selectionRange)) {
                AppendCheck.OK -> Unit
                AppendCheck.SELECTION_PRESENT -> {
                    // 读选中文本说「没有选中内容」，而精确判据说「有」—— 两者冲突时按危险处理
                    Diagnostics.w(TAG, "翻译: 选区状态不一致，拒绝发起")
                    toast(TEXT_TRANSLATE_SELECTION_ACTIVE)
                    return
                }
                AppendCheck.HOST_UNREADABLE -> {
                    // 宿主既不给精确选区、又答不出有没有选中内容 —— 与「你有选区」是两回事，
                    // 提示必须分开，否则用户会去取消一个并不存在的选中（2026-10-01，L-284）
                    Diagnostics.w(TAG, "翻译: 宿主不支持选区检测，无法确认能否安全追加，拒绝发起")
                    toast(TEXT_TRANSLATE_SELECTION_UNREADABLE)
                    return
                }
            }
        }
        // 原文范围与字节上限都按**当前 Provider**取（每家独立配置；id 已在上面 provider 构造处取好）
        val scope = TranslationScope.of(prefs.translateScopeOf(id))
        val maxBytes = prefs.translateMaxBytesOf(id)
        // 目标语言必须在**去重判据之前**取好：判据要把它算进请求指纹（2026-10-03，L-655）。
        // 原来它是在构造快照前才解析的，于是指纹只能比裸原文 —— 用户换语言后点同一段会被误拦。
        val target = TranslationLanguage.of(prefs.translateTarget)
        // 只有「整行 / 整篇」两种范围需要光标后的文本：其余范围不读，省一次 Binder 往返；
        // 选区模式整段就是选中的内容，与光标位置无关，同样不读
        val needAfter = !replaceSelection &&
            (scope == TranslationScope.LINE_FULL || scope == TranslationScope.ALL)
        // 读取窗口按范围**分档**取（2026-10-02，L-427 的过度修正）：
        //  - 需要确认区间末尾的两档（整行 / 整篇）：必须读满 [MAX_READ_CHARS]。否则 `afterTruncated`
        //    恒真、`appendOffsetExact` 恒假 ⇒ 这两档变成「上限调小就永远翻译不了」，而提示还说成
        //    「范围过大」——用户在「原文范围」页学到的规则是「超限就截断」，这两档却直接失败；
        //  - 「光标前本行」不需要确认末尾：它的内容随后就会被 `maxBytes` 截断，读满 10 万字符纯属
        //    浪费 —— 在有 10 万字符文档的输入框里，每点一次翻译都要为主线程的 Binder 回包 +
        //    `toString` 拷贝付 ≈200 KB，而默认档（阿里云上限 5000 字节）根本用不到，是 20× 的无谓放大。
        // 一个字符至少占 1 字节 ⇒ 读 maxBytes 个字符一定覆盖得住字节上限内的原文；再与 Binder
        // 安全上限取小（超大文档整篇回包会撞宿主的事务上限）。
        val limit = if (needAfter) {
            TranslationText.MAX_READ_CHARS
        } else {
            minOf(maxBytes.coerceAtLeast(TranslationText.MIN_MAX_BYTES), TranslationText.MAX_READ_CHARS)
        }
        // 读取时刻的**原始**文本（快照）与截取结果分开保存：截取会 trim + 按字节截断，
        // 拿它当快照判据会让「原文本身带首尾空白 / 超限被截」这类原样未变的情形
        // 被误判成「输入已变化」（2026-09-30 修过同类缺陷，用截取结果当判据）。
        // 读失败（null）与「光标前确实没有内容」（空串）必须分开：把前者说成后者会把
        // 「宿主读不到」报成「你没写字」（2026-10-01，L-240）
        // ⚠ `before` 是尾部对齐的：`readTextBeforeCursor` 主路径 `getTextBeforeCursor(limit, 0)`
        // 返回紧邻光标的那 limit 个字符 —— 取不满时拿到的是靠近光标的一段，不是文首那段。
        // 「这一段是不是从文首开始」由读取路径如实给出，不再靠长度反推（2026-10-01，L-286）
        // 「从文首开始」这个事实只有 BEFORE_ALL / ALL 两档会用来拒绝（见下面 `beforeFromDocStart`
        // 的唯一消费者）⇒ 其余档位不必为它多付一次整窗口 `getExtractedText`
        // （2026-10-03，L-629）：短文本框（取不满 limit）本来就必然触发取证，
        // 而默认档一次翻译会因此多 2 次同量级往返（发起 + 提交）。
        val needDocStartProbe = scope == TranslationScope.BEFORE_ALL || scope == TranslationScope.ALL
        val beforeRead = if (replaceSelection) {
            null
        } else {
            readTextBeforeCursor(connection, limit, probeDocStart = needDocStartProbe)
        }
        if (!replaceSelection && beforeRead == null) {
            Diagnostics.w(TAG, "翻译: 读不到光标前内容，拒绝发起")
            toast(TEXT_TRANSLATE_BEFORE_UNREADABLE)
            return
        }
        val before = if (replaceSelection) selected.orEmpty() else beforeRead?.text.orEmpty()
        val beforeFromDocStart = replaceSelection || beforeRead?.fromDocStart == true
        // 读失败（null）与「光标后确实没有内容」（空串）必须分开：整行 / 整篇把失败当空串会
        // 静默退化成「只翻光标前」，且 appendOffsetExact 会误判成「末尾已确认」
        // （2026-10-01 复审 L-237）
        val after = if (needAfter) readTextAfterCursor(connection, limit) else ""
        if (after == null) {
            Diagnostics.w(TAG, "翻译: 读不到光标后内容，拒绝发起（范围=${scope.id}）")
            toast(TEXT_TRANSLATE_AFTER_UNREADABLE)
            return
        }
        // 读满窗口 = 可能还有内容（分不清「恰好读完」与「被截断」⇒ 按后者处理，见 L-213）
        val afterTruncated = needAfter && after.length >= limit
        val slice = if (replaceSelection) {
            TranslationText.extractSelection(before, maxBytes)
        } else {
            TranslationText.extract(before, after, scope, maxBytes, afterTruncated)
        }
        // 重复翻译去重（2026-10-03，L-628 / L-655）：译文追加后光标停在插入文本末尾，默认档取
        // 「光标前本行」⇒ 不再输入就再点一次时，取到的正是**刚刚写入的译文** —— 二次付费 +
        // 回译污染正文，而用户完全看不出发生了什么。窗口内只提示、不发送。
        // 只对非选区生效：选区是用户明确重新框选的内容，不该被历史拦下。
        // 判据是请求指纹（服务方 + 目标语言 + 原文范围 + 原文）而不是裸原文：换了其中任何
        // 一项都是另一次合法请求，只比原文会把用户的第二次付费请求误拦成「刚刚翻译过」。
        val repeatKey = translateRepeatKey(
            id, target, prefs.openAiTargetLanguage, scope, sent = slice.text, action = action,
        )
        // 结果侧指纹（BUG.md L-1308）：落地后光标停在译文末尾，默认档再点一次取到的**就是刚写入的
        // 译文** —— 请求指纹把原文算进键里，两次的键必然不同（中 / 英这对会走同语对调的尤其真），
        // 拦不住，于是再发一次付费请求、正文里多出一段回译。这条只看「取到的片段是否逐字等于上次
        // 写进去的实发串」：是就只提示、不发。
        if (!replaceSelection && slice.text.isNotEmpty() &&
            // 记的是**实发串**（`appendText` 在原文行尾会补一个 "\n"），而默认档下次取到的是
            // `lineHead` + `trim` 之后的本行 ⇒ 逐字比 `\nHello` 与 `Hello` 永远不等，L-1308
            // 这条判据会空转。比 trim 后的可见译文，仍只在「取到的就是刚写进去那段」时命中。
            slice.text == lastCommittedText.trim() &&
            monotonicMs() - lastCommittedAtMs < repeatGuardMs
        ) {
            Diagnostics.i(TAG, "翻译: 光标前就是上次写入的结果，未再次发送（去重）")
            toast(TEXT_TRANSLATE_RESULT_REPEATED)
            return
        }
        if (!replaceSelection && slice.text.isNotEmpty() &&
            repeatKey == lastSentKey &&
            monotonicMs() - lastSentAtMs < repeatGuardMs
        ) {
            val ago = (monotonicMs() - lastSentAtMs) / 1000
            Diagnostics.i(
                TAG,
                "翻译: 同一请求（$repeatKey）${ago}s 前刚翻过，未再次发送（去重）",
            )
            toast(TEXT_TRANSLATE_REPEATED)
            return
        }
        // 失败冷却（2026-10-03，L-627）：超时 / 断连 / 落地失败 / 用户取消这几种情形里，
        // 服务端可能已经处理并计费 —— 冷却期内点击只提示、不重发，避免连点即连付。
        val sinceFail = monotonicMs() - lastFailAtMs
        if (lastFailAtMs > 0 && sinceFail < failCooldownMs) {
            Diagnostics.i(TAG, "翻译: 上次失败后 ${sinceFail}ms 内再次点击，冷却中未发送")
            toast(TEXT_TRANSLATE_FAIL_COOLDOWN)
            return
        }
        // 选区模式**不能**在被截断时替换（2026-10-01，L-261）：截断只作用于上传的那一份，
        // 服务端返回的译文也只覆盖选中的前一段，拿它替换整个选区会把后半段原文删掉，
        // 而 `commitText` 不保证可撤销。这里在发请求前就拒绝 —— 既不花钱，也能把原因说清。
        if (replaceSelection && slice.truncated) {
            Diagnostics.w(
                TAG,
                "翻译: 选中内容超单次上限（${before.length} 字 > $maxBytes 字节），拒绝替换",
            )
            toast(TEXT_TRANSLATE_SELECTION_TOO_LONG)
            return
        }
        // ② 追加位置不可确认 —— 原先排在 `appendTranslation` 里，用户要等完整一轮（大模型可能几十秒）
        //    并**为它付费**，最后才被告知「未追加译文」。同一句提示，提到发请求之前零成本（L-278）。
        if (!replaceSelection && slice.appendOffset > 0 && !slice.appendOffsetExact) {
            Diagnostics.w(
                TAG,
                "翻译: 原文范围超出读取窗口，末尾无法确认（offset=${slice.appendOffset}）",
            )
            toast(TEXT_TRANSLATE_RANGE_TOO_LONG)
            return
        }
        // ②.b 与上一条是**两回事**：这条查的是「宿主能不能给出精确选区」。
        //    放行侧（canAppendTranslation）把「读不到精确选区」当成「明确无选区」而放行，
        //    但提交侧 `moveCursorByOffset` 依赖同一能力、此时必然失败
        //    （WebView 类宿主对 getExtractedText 恒返回 null，见 [canAppendTranslation]）⇒
        //    每次点击都是「真计费 + 等一轮（大模型几十秒） + 丢译文」。
        //    在发请求前用同一事实拦下，成本为零（2026-10-02，L-482）。
        //    判据取本帧已读的探针（`selectionRange.range`，L-325/L-315 那次为此专门包的），
        //    不再裸调一次 `currentSelectionRange` —— 那是主线程上的整窗口 Binder 往返
        //    （`getExtractedText` 上限 10 万字符），而这里要的正是「同一次点击里同一份事实」
        //    （2026-10-02）。
        if (!replaceSelection && slice.appendOffset > 0 && selectionRange.range == null) {
            Diagnostics.w(
                TAG,
                "翻译: 宿主读不到精确选区，追加位置无法确认（offset=${slice.appendOffset}）",
            )
            toast(TEXT_TRANSLATE_APPEND_UNKNOWN)
            return
        }
        // ③ 光标前这段取不到**开头**时，上传的不是用户以为的那一段 —— `readTextBeforeCursor` 主路径
        //    取的是紧邻光标的那一段（L-277）。判据用读取路径给出的事实（`beforeFromDocStart`），不再用
        //    「读满窗口」反推：兜底路径返回的是「窗口起点 → 光标」，长度天然小于窗口，窗口起点非零时
        //    照样取不到开头（2026-10-01，L-286）。
        if (!replaceSelection && !beforeFromDocStart) {
            // 「从文首」与「整篇」两个范围档承诺的就是从头开始 ⇒ 内容口径已违背，拒绝发起。
            // 此前只拦 BEFORE_ALL，`ALL` 会把「光标前末段 + 光标后一段」当成全篇（2026-10-01，L-285）。
            val needsDocStart = scope == TranslationScope.BEFORE_ALL || scope == TranslationScope.ALL
            if (needsDocStart) {
                Diagnostics.w(
                    TAG,
                    "翻译: 光标前内容取不到文首（范围=${scope.id} 读得 ${before.length} 字），拒绝发起",
                )
                toast(TEXT_TRANSLATE_BEFORE_TOO_LONG)
                return
            }
            // 行内两个范围：窗口里只要出现过**行分隔符**（`\n` / `\r` / Unicode 行终止符），
            // 最后一个就是真实行首，仍可信；一个都没有时行首同样定位不到。位置仍正确、
            // 只是内容偏多，所以只记日志不拦（L-285）。
            // ⚠ 判据与文案都必须与事实一致（2026-10-03，L-499）：此前只查 `\n` ——
            // CR-only / U+2028 文档里行首其实定位得到（TranslationText 已认这些分隔符），
            // 却报「窗口内无换行，上传的是光标前末段」，两处互相矛盾且误导排障。
            if ((scope == TranslationScope.LINE_BEFORE || scope == TranslationScope.LINE_FULL) &&
                !TranslationText.hasLineBreak(before)
            ) {
                Diagnostics.w(
                    TAG,
                    "翻译: 行首不可定位（范围=${scope.id} 窗口内无行分隔符），上传的是窗口内全部上文",
                )
            }
        }
        // 用 hasVisibleContent 而不是 isBlank：零宽字符（ZWSP / BOM / NBSP）不算内容 —— 否则
        // 「光标前只有一个从网页复制来的不可见字符」也会发出一次真实请求（2026-09-30）
        if (!slice.text.hasVisibleContent()) {
            // 同函数其余每个早退都有 W + toast，这一条此前只有 toast ⇒ 用户报「弹了『没有可翻译的文字』」
            // 时诊断包里查不到这次点击（2026-10-01，L-327）
            Diagnostics.w(TAG, "翻译: 光标前没有可见内容，未发起")
            toast(TEXT_TRANSLATE_EMPTY)
            return
        }
        // ④ 原文已经是目标语言、且该语言没有对称对调（日 / 韩）⇒ **不发请求**（2026-10-10，L-1131）：
        //    再发一次只会原样返回原文 —— 用户等一轮、看到「翻译成功」而内容一字未变，并且真计费。
        //    拦在置位之前还顺带免掉后面那一串状态收拾（按钮态、看门狗、指纹此刻都还没动）。
        //    判定不出源语言（纯数字 / URL / 混写）时照发，不误拦正常请求（判据见 decideTranslateTarget）。
        val mutualTarget = when (
            // ⚠ 「原文已是目标语言 ⇒ 不发」只对**翻译**成立（BUG.md L-1310 复核顺手修）：这条闸的
            // 理由是「再发一次只会原样返回原文，白等一轮还计费」，而润色 / 扩写这些动作的产出与
            // 目标语言无关 —— 中文原文做「润色」照样有结果，按它拦下等于把用户的付费动作静默吞掉，
            // 还回一句与动作不相干的「原文已是目标语言」。
            val decision = if (id != TranslationProviderId.OPENAI && action == AiAction.TRANSLATE) {
                decideTranslateTarget(slice.text, target)
            } else {
                TranslateTarget.To(target)
            }
        ) {
            is TranslateTarget.To -> decision.language

            is TranslateTarget.AlreadyTarget -> {
                Diagnostics.i(TAG, "翻译: 原文已是目标语言（${decision.language.name}），未发起")
                toast(alreadyTargetMessage(decision.language))
                return
            }
        }
        translateInFlight = true
        val generation = ++translateGeneration
        // 看门狗**紧跟置位**挂上（2026-10-03）：它此前排在置位之后的一串调用
        // （setTranslating / 日志 / toast / TranslateSnapshot）末尾，那些调用任一抛出
        // （视图被拆、Toast 异常…）都会留下 `translateInFlight = true` 却没有看门狗，
        // 同一会话内按钮永久「翻译中」，只剩会话边界能复位。
        ui.removeCallbacks(translateWatchdog)
        ui.postDelayed(translateWatchdog, TRANSLATE_WATCHDOG_MS)
        // 本次请求的上下文（2026-10-03，L-615/L-617）：放在**挂表之后**，
        // 以免影响上面那条「置位 → 挂表之间不夹任何可能抛出的调用」的顺序约束。
        // 赋值本身不会抛，且看门狗最早 330s 后才可能触发。
        translateStartedAtMs = monotonicMs()
        translateProviderName = provider.javaClass.simpleName
        translateActionName = action.id
        // 生效目标语言（不是枚举名）：**与真实请求同源** —— 实际发出去的是对调后的 mutualTarget，
        // 而日志 / 失败归因 / 看门狗都读这个字段，写成配置值就会出现「target=中文 却输出英文」
        // 那种把排障引向反结论的行（BUG.md L-787，同语对调这一维见 L-1309）
        translateTargetName = effectiveTargetLabel(id, mutualTarget, prefs.openAiTargetLanguage)
        pinyinKeyboard?.setTranslating(true)
        // 只记 provider / 语言 / 范围 / 字数与截断：待译正文与凭据都不进日志
        Diagnostics.i(
            TAG,
            "翻译: action=$translateActionName ${provider.javaClass.simpleName} → $translateTargetName " +
                "范围=${scope.id} 共${slice.text.length}字" +
                (if (slice.truncated) "（超 $maxBytes 字节已截断）" else ""),
        )
        // 插入模式下的截断必须说出来（2026-10-02，L-485）：同一件事（原文超单次上限）此前
        // 两条路径口径相反 —— 选区模式发请求前就拒绝并说明（替换会丢掉尾部原文，不可逆），
        // 插入模式只写日志。插入模式只翻了前半段、译文追加在区间末尾（原文一个字不动），
        // 拒绝反而更糟；但不告知的话用户会以为服务端漏译，往往重试 —— 每次都真计费。
        if (slice.truncated) {
            toast(TEXT_TRANSLATE_TRUNCATED)
        }
        val snapshot = TranslateSnapshot(
            before,
            after,
            limit,
            slice.text,
            needAfter,
            slice.appendOffset,
            replaceSelection,
        )
        // 看门狗已提前到置位之后立即挂上（见上，2026-10-03）；这里只留它存在的理由：
        // OkHttp 在调用 onResponse **之前**就置了 `signalledCallback`，回调内部抛出的异常
        // 不会回落到 onFailure ⇒ 少了这道兜底，`translateInFlight` 会永久为真、按钮永远
        // 「翻译中」（2026-10-01，L-217）。预算 = 超时上限 + 余量。
        runCatching {
            // 存下请求句柄（2026-10-03，L-494）：四条入口收尾
            // 看门狗超时/回调到达/发起失败/会话边界(cancelTranslate)
            // 统一走 finishTranslate：撤看门狗、递增代际、cancel() 旧请求
            translateCall = TranslationClient.translate(
                provider,
                slice.text,
                mutualTarget,
                traceId = translateTraceId,
            ) { outcome ->
                // 回调在 OkHttp 的 IO 线程：切回主线程再碰视图与 InputConnection
                val posted = ui.post {
                    if (generation != translateGeneration) {
                        // ⚠ 代际不匹配时**绝不能**清句柄（2026-10-03 发现的竞态）：
                        // 旧请求的回调可能在新请求已在途时才到达（旧 Call 被 cancel 后 OkHttp 仍会
                        // 回调 onFailure），无条件清空会把新请求的句柄抹掉 ⇒ 之后再取消就落空、
                        // 新请求照样跑完并计费 —— 正是 L-494 要修的现象。旧句柄在 finishTranslate
                        // 里已经清过，这里什么都不用做。
                        Diagnostics.w(TAG, "翻译: 丢弃过期结果 gen=$generation 当前=$translateGeneration")
                        return@post
                    }
                    // 代际匹配 ⇒ 这个回调就属于当前请求 ⇒ 句柄作废（避免后续取消落在已完成的请求上）
                    translateCall = null
                    // ⚠ 业务分支必须整体兜住（2026-10-03，L-686）：`appendTranslation` 里有
                    // 十余道闸与两次提交，任何一处抛出都会让下面的 `finishTranslate()` **不执行** ——
                    // 而它是按钮态与 `translateInFlight` 的唯一复位路径（要等 330s 看门狗才复位）。
                    // 收尾放进 `finally`：业务失败也要复位，顺序仍在业务之后（提前作废会让分支过期）。
                    try {
                        when (outcome) {
                            is TranslationOutcome.Ok -> {
                                val landed = appendTranslation(connection, snapshot, outcome.text)
                                if (landed) {
                                    // 只在译文真正写进输入框之后才记去重（2026-10-03，L-656）：
                                    // 记账排在提交之前时，那十余条拒绝出口（宿主变敏感框 / 选区变化 /
                                    // 输入已变化 / 落点确认不了 / InputFilter 丢弃…）都会让用户
                                    // 「一个字没拿到、30s 内重试却被自己挡回去」。
                                    // ⚠ 选区模式**不记账**（2026-10-03，L-689）：选区是用户明确
                                    // 重新框选的内容，不该被去重历史拦下（拦截侧 `!replaceSelection`
                                    // 早就这么主张了，记录侧漏了）。否则「框选翻过 → 光标移到别处 →
                                    // 默认档恰好取到同一段」会被 30s 守卫拦回，而提示让用户
                                    // 「改动原文」—— 他刚才明明是自己框的。
                                    if (!snapshot.replaceSelection) {
                                        lastSentKey = repeatKey
                                        lastSentAtMs = monotonicMs()
                                    }
                                } else {
                                    // 已上传、没落地：同样可能计费，转入冷却（用户 3s 后可重试）
                                    markTranslateFailed("译文未落地（提交阶段拒绝或被宿主丢弃）")
                                }
                            }
                            is TranslationOutcome.Fail -> {
                                Diagnostics.w(TAG, "翻译失败: ${outcome.error}")
                                // ⚠ 只有**可能已出网**的失败才进冷却（2026-10-03，L-690）：
                                // `INSECURE`（Base URL 非 https）与 `CREDENTIAL`（Key 含非法 header
                                // 字符）在 `TranslationClient` 里是同步早退——一个字节都没出网，
                                // 它们的 KDoc 与文案都写明「未发送请求」。把它们算进冷却，会让用户
                                // 改完配置立刻重试被无谓拦 3 秒，而冷却文案还写着「可能已送往服务方」。
                                // 排除只按这两类（`PARAM` 兼具两侧语义：Azure 的 413 是真出网后才回的）。
                                val dispatched = outcome.error != TranslationError.INSECURE &&
                                    outcome.error != TranslationError.CREDENTIAL
                                if (dispatched) {
                                    markTranslateFailed("回调失败：${outcome.error}")
                                } else {
                                    Diagnostics.i(TAG, "翻译: 请求未发出（${outcome.error}），不进入失败冷却")
                                }
                                toast(outcome.error.message)
                            }
                        }
                    } finally {
                        // 收尾放在业务之后：本代际此刻仍是「当前」，提前作废会让上面的分支过期
                        finishTranslate()
                    }
                }
                // `ui.post` 只在主 Looper 已退出（进程正在收尾）时才返回 false（BUG.md L-1311）：
                // 视图 detach 不会让主队列停止派发，原先那句「消息进了不会再 drain 的队列」是错的
                // 模型 —— 后人照它省掉真正的兜底就会留洞。而看门狗用的是同一条队列的 postDelayed，
                // 两者同生共死：真到那一步，本进程里已没有任何代码还能跑，也就不存在「就地收尾」可做。
                // 原先这里在 OkHttp 线程上直接调 markTranslateFailed / finishTranslate（动键盘状态与
                // 视图），万一真执行就是跨线程改状态。只留一行日志作痕迹，复位交给主线程侧的正常路径。
                if (!posted) {
                    Diagnostics.w(TAG, "[$translateTraceId] 翻译: 回调未能入队（主 Looper 已退出）")
                }
            }
        }.onFailure {
            // 请求装配/入队本身抛异常（client 初始化失败、URL 非法……）绝不能把 in-flight 留在
            // true：按钮会永久置灰、再没有复位路径（2026-09-30）。
            Diagnostics.w(TAG, "翻译: 请求发起失败 ${it.javaClass.simpleName}")
            markTranslateFailed("请求发起失败：${it.javaClass.simpleName}")
            finishTranslate()
            toast(TranslationError.SERVER.message)
        }
    }

    /**
     * 会话边界（切换输入框 / 收起键盘 / 服务销毁）：作废在途翻译。
     *
     * 同时**真取消**网络请求（[finishTranslate] 里 `call.cancel()`，2026-10-03 修复 L-494），
     * 回调按代际丢弃 —— 旧请求的译文绝不会落到用户已经切换后的新输入内容上。
     *
     * @param notify 是否在确实有在途请求时提示「已取消」（2026-10-03，L-603）。
     *   默认 `false`：进程销毁、以及「同一会话里连续两级回调」（`onStartInput` →
     *   `onStartInputView`）不该重复弹窗 —— 第二次进来时 [translateInFlight] 已复位，
     *   自然不会二次提示。[wasInFlight] 就是为此取的快照。
     */
    private fun cancelTranslate(notify: Boolean = false) {
        val wasInFlight = translateInFlight
        finishTranslate()
        // 只在用户可感知的会话边界提示：60~300s 的大模型请求最容易被旋转 / 分屏 /
        // 折叠展开 / 切框丢掉，而原先「翻译中」只是悄悄变回「翻译」——用户以为键盘坏了，
        // 很可能再点一次（**又计费**）。提交阶段的每条拒绝路径都有 toast，取消不该是例外。
        if (notify && wasInFlight) toast(TEXT_TRANSLATE_CANCELLED)
        // 用户能看到「已取消」时，日志里必须也查得到（2026-10-03，L-618）——
        // 这是与「日志有、用户看不到」相反的另一半：用户报「翻译被取消了，我什么都没做」时，
        // 包里原先只有 FinishInputView/StartInputView 这类会话事件，无法确认是哪个边界、哪一次请求。
        if (wasInFlight) {
            Diagnostics.i(
                TAG,
                "[$translateTraceId] 翻译: 会话边界取消在途请求" +
                    " provider=$translateProviderName action=$translateActionName target=$translateTargetName" +
                    if (notify) "（已提示用户）" else "（静默：进程销毁或紧随其后的边界）",
            )
            // 走到这里说明请求**已经出网**（60~300s 的大模型请求最容易被旋转 / 分屏 / 切框丢掉），
            // 服务端可能已计费；不记账的话用户切回来立刻再点就是二次付费，而提示说的是
            // 「已取消」—— 两件事都成立，闸门必须一起补上（2026-10-03，L-657）。
            markTranslateFailed("会话边界取消在途请求")
        }
        // 会话边界一并收起动作排（2026-10-09）：本函数已被 onFinishInput / onStartInput /
        // onStartInputView / onFinishInputView / switchToVoiceKeyboard / onDestroy 全部调用 ——
        // 一处接线即全覆盖（键盘可能尚未创建或已销毁，判空兜住）。
        pinyinKeyboard?.resetActionPanel()
    }

    /**
     * 一次翻译请求的输入快照：提交译文前用它校验「原始文本一个字符都没变」。
     *
     * 保存的是读取时刻的原始读数（未 trim、未按字节截断）与当时的读取长度、追加偏移：
     * 截取结果只用于上传，校验必须逐字比对原始文本 —— 2026-09-30 修过「拿截取结果当判据」
     * 造成的误判（原文本身带首尾空白时永远提示「输入已变化」）。
     */
    private class TranslateSnapshot(
        val before: String,
        val after: String,
        val limit: Int,
        /** 本次**实际发出去**的那一段（`slice.text`）：识别「服务端把原文当译文回显」用（L-319） */
        val sent: String,
        /** 该范围模式是否需要光标后文本（整行 / 整篇两种需要） */
        val needAfter: Boolean,
        /** 译文追加偏移：0 = 光标处；N = 光标后第 N 个单元（原文区间末尾） */
        val appendOffset: Int,
        /**
         * 选区模式：[before] 是用户选中的那一段，提交时用它替换选区（而非追加到光标处）。
         *
         * ⚠ 快照里**没有** `appendOffsetExact`（2026-10-02 清理 L-435）：那道「末尾不可确认」
         * 的闸在发请求之前（`startTranslate` 的 ②），`false` 的情形根本走不到构造这里。
         * 留一个恒为 true 的字段只会让后来者以为提交阶段另有守卫、从而漏掉真正要判的东西
         * （`Slice.appendOffsetExact` 本身仍是活的，供发请求前的拒绝使用）。
         */
        val replaceSelection: Boolean = false,
    )

    /**
     * 把译文提交到输入框。
     *
     * @return 译文是否真的写进去了（2026-10-03，L-656）。调用方据此决定要不要记去重：
     *   返回 false 的每一条都已经**上传过原文**（服务端可能已计费），必须转入失败冷却；
     *   记成「已翻过」会让用户在 30s 内重试却被自己的去重挡回去，而译文一个字都没拿到。
     */
    private fun appendTranslation(
        connection: android.view.inputmethod.InputConnection,
        snapshot: TranslateSnapshot,
        translated: String,
    ): Boolean {
        // ⓪ 提交前复查敏感框（2026-10-02，L-337）：判据只在点翻译那一刻查过一次，而译文
        //    到达可能在几十秒后 —— 同一会话里宿主仍可能把输入框切成密码（WebView 动态改
        //    `type=password` 一类的做法很常见），此刻提交等于把译文落进敏感框。
        val info = currentInputEditorInfo
        if (info == null) {
            // 「读不到输入框属性」与「这是密码框」是两件事（2026-10-02，L-438）：
            // 前者是宿主/框架没给属性（换框或重试即可），后者换框也没用 —— 提示要分开，
            // 别把前者的锅扣在敏感框上（同文件别处已按这个口径分文案）
            Diagnostics.w(TAG, "翻译: 提交前读不到 EditorInfo，丢弃译文")
            toast(TEXT_TRANSLATE_DISCARDED_UNREADABLE)
            return false
        }
        if (InputFieldPrivacy.blocksTranslation(info.inputType, info.imeOptions)) {
            Diagnostics.w(TAG, "翻译: 提交前复查发现输入框已敏感，丢弃译文")
            toast(TEXT_TRANSLATE_PRIVATE_FIELD)
            return false
        }
        // 与发请求前（[startTranslate]）同口径补一道：宿主在请求在途时把框切成数字 / 日期类，或该框带
        // InputFilter，会把译文整段丢掉且不报错。此前只复查敏感框，替换模式又跳过了落地复核
        // ⇒ 选区被清空、一个字没写入，界面与诊断包都显示「已提交替换」。
        if (InputFieldPrivacy.rejectsTranslationText(info.inputType)) {
            Diagnostics.w(TAG, "翻译: 提交前复查发现输入框已改为数字/日期类，丢弃译文")
            toast(TEXT_TRANSLATE_NUMERIC_FIELD)
            return false
        }
        // ① 两条路分别把关：
        //
        //    选区模式 —— 校验选中的那一段没变，然后**替换**它（`commitText` 在宿主存在选区时本就是
        //    替换语义，这里正是要用它）。用户选中的内容变了说明他改过输入，丢弃。
        //
        //    光标模式 —— 仍要求能确认「没有选区」：那里 `commitText` 是插入，用户请求期间长按
        //    选中了什么，译文就会把选中的内容顶掉。判据与发起前同源（[canAppendTranslation]）：
        //    WebView 类宿主拿不到精确选区，改由 `getSelectedText` 判定；判不出时放行，此时下面的
        //    原文逐字比对是最后一道网。
        if (snapshot.replaceSelection) {
            val nowSelected = readSelectedText(connection)
            if (nowSelected == null) {
                Diagnostics.w(TAG, "翻译: 提交时读不到选中内容，丢弃结果")
                toast(TEXT_TRANSLATE_SELECTION_STALE)
                return false
            }
            if (nowSelected != snapshot.before) {
                Diagnostics.w(TAG, "翻译: 选中内容已变化，丢弃旧结果（len=${translated.length}）")
                toast(TEXT_TRANSLATE_SELECTION_STALE)
                return false
            }
        } else {
            // 两种拒绝要给不同提示（2026-10-01，L-284）：「刚出现了选区」用户取消选中即可；
            // 「宿主答不出有没有选区」与他做了什么无关 —— 此前一律说「输入已变化」，把它算到用户头上。
            when (canAppendTranslation(connection)) {
                AppendCheck.OK -> Unit
                AppendCheck.SELECTION_PRESENT -> {
                    Diagnostics.w(TAG, "翻译: 存在选区，丢弃结果以免覆盖选中文本")
                    toast(TEXT_TRANSLATE_STALE)
                    return false
                }
                AppendCheck.HOST_UNREADABLE -> {
                    Diagnostics.w(TAG, "翻译: 宿主不支持选区检测，丢弃结果以免覆盖选中文本")
                    toast(TEXT_TRANSLATE_SELECTION_UNREADABLE)
                    return false
                }
            }
        }
        // ② 输入快照校验（光标模式）：与请求时刻的原始文本逐字相等（用户续打 / 挪光标 / 宿主
        //    改动都会失配）。选区模式不走这里 —— 它的原文是选中的那一段，比对已在 ① 用
        //    `getSelectedText` 做过，再读「光标前」比的是另一段文本。
        //
        // ⚠ 判据必须是原始读数：截取结果被 trim 与字节截断加工过，拿它比对会把
        // 「原样未变」误判成「输入已变化」（2026-09-30 修过同类缺陷）。
        // 这次读回的「光标前文本」两用：① 与快照逐字比对；② 取它的末字符决定要不要补前导换行
        // （原先为那 1 个字符单独开一次 Binder 往返，2026-10-01 修复 L-315）。
        var beforeNow: String? = null
        if (!snapshot.replaceSelection) {
            // ⚠ `probeDocStart = false`（2026-10-03，L-687）：提交侧只用到 `.text` 做逐字比对，
            // `BeforeText.fromDocStart` 算出来直接丢掉 —— 而它的代价是一次 `getExtractedText(limit)`
            // 的整窗口 Binder 往返（limit 上界 10 万字符 ≈ 200 KB）。L-629 只在**发起处**按档关掉了
            // 这次取证，提交处漏了 ⇒ 每次成功落地都白付一次 200 KB 往返，且结果 100% 被丢弃。
            beforeNow = readTextBeforeCursor(connection, snapshot.limit, probeDocStart = false)?.text
            if (beforeNow == null) {
                // 「读不到」与「变了」是两回事：前者是宿主问题，别把原因指向用户（2026-10-01，L-240）
                Diagnostics.w(TAG, "翻译: 提交时读不到光标前文本，丢弃结果")
                // 这里是**提交阶段**：请求早已发出、原文早已上传，而原本文案写着「未发起翻译」
                // ⇒ 用户会以为什么都没外发（2026-10-01，L-327）
                toast(TEXT_TRANSLATE_DISCARDED_UNREADABLE)
                return false
            }
            if (beforeNow != snapshot.before) {
                Diagnostics.w(TAG, "翻译: 输入已变化，丢弃旧结果（len=${translated.length}）")
                toast(TEXT_TRANSLATE_STALE)
                return false
            }
        }
        // 光标后的文本同样要比：整行 / 整篇模式的原文含着它，请求期间改了下一行也要丢弃
        if (snapshot.needAfter) {
            val afterNow = readTextAfterCursor(connection, snapshot.limit)
            if (afterNow == null) {
                // 同上：读不到不是「用户改了输入」（2026-10-01，L-242）
                Diagnostics.w(TAG, "翻译: 提交时读不到光标后文本，丢弃结果")
                toast(TEXT_TRANSLATE_DISCARDED_UNREADABLE)
                return false
            }
            if (afterNow != snapshot.after) {
                Diagnostics.w(TAG, "翻译: 光标后文本已变化，丢弃旧结果（len=${translated.length}）")
                toast(TEXT_TRANSLATE_STALE)
                return false
            }
        }
        // ③ 「追加位置不确定」与「before 被截断」这两条已提到发请求之前（见 startTranslate 内的
        //    前置判据，L-278 / L-277）—— 它们与快照内容无关，放在这里只会让用户白等一轮并付费。
        // ④ 译文的可见性与长度**先判**（2026-10-01，L-221 / L-222）：这两道闸原先排在移动
        //    光标之后，拒绝时光标已被移走而正文一个字没加 —— 用户接着打字就打在原文区间末尾。
        // 净化在判空之前：`U+202E` 这类双向控制符既非空白也不在零宽表里，「有可见内容」成立，
        // 可它写进输入框会改变用户自己那段文字的显示顺序（2026-10-01，L-314）。
        val body = translated.sanitizedForOutput().trim()
        if (!body.hasVisibleContent()) {
            Diagnostics.w(TAG, "翻译: 译文没有可见内容，不提交")
            // 空的是**译文**，而 `TEXT_TRANSLATE_EMPTY` 讲的是「光标前没有可翻译的文字」——
            // 此刻原文早已上传、且它确实有文字。同一真因在别处已有正确文案（2026-10-01，L-327）。
            toast(TranslationError.EMPTY.message)
            return false
        }
        // 服务端把原文当译文回显（网关回显请求字段 / 提示词被改坏 / 模型照抄输入）时，写回去等于把
        // 用户的话复制一遍。**不拒绝** —— 原文本身已经是目标语言时「译文与原文相同」是完全正常的
        // 结果（单词、专有名词、数字尤其常见），按失败处理会误伤。只记一条可辨认的便于事后归因
        // （2026-10-01，L-319）。
        if (body == snapshot.sent.trim() && snapshot.sent.isNotBlank()) {
            Diagnostics.w(TAG, "翻译: 译文与所发原文逐字相同（可能是服务端回显，或原文本身已是目标语言）")
        }
        // 预留一个前导换行的余量。译文是服务端返回的内容（不可信输入），必须有与粘贴链路同款
        // 的单条上限闸 + runCatching：裸提交超长文本会撞 Binder 事务上限抛
        // TransactionTooLargeException，未捕获时直接崩掉整个 IME 进程（2026-09-16 实测过）。
        if (ClipboardStore.exceedsItemLimit(body + "\n", ClipboardPrefs.of(this).effectiveMaxItemBytes().toInt())) {
            Diagnostics.w(TAG, "翻译: 译文超单条上限，拒绝提交 len=${body.length}")
            toast(TEXT_TRANSLATE_TOO_LONG)
            return false
        }
        // ⑤ 追加位置：整行 / 整篇模式要把光标移到原文区间末尾，译文才落在整段之后。
        //    移不到位一律放弃 —— 否则译文插在光标处（原文中间），把用户的内容割开。
        if (snapshot.appendOffset > 0 && !moveCursorByOffset(connection, snapshot.appendOffset)) {
            Diagnostics.w(TAG, "翻译: 追加位置未能确认，放弃提交（避免插进原文中间）")
            // 这是**宿主问题**（不支持 getExtractedText，或忽略了光标移动），而 `TEXT_TRANSLATE_STALE`
            // 讲的是「输入已变化」—— 把宿主问题算到用户头上，而前一步的逐字比对刚证明输入没变
            // （2026-10-01，L-327）。
            toast(TEXT_TRANSLATE_APPEND_UNKNOWN)
            return false
        }
        // ⑤.b 移到「请求时的区间末尾」≠ 落点正确：宿主可能**少给** `getTextAfterCursor`
        //     （返回长度 < 请求长度、但文中仍有内容），此时 `appendOffset` 只到句子 / 文档中间，
        //     移过去也就在中间 ⇒ commitText 把译文插进原文中间（数据破坏，且不保证可撤销）。
        //     确认方式：落点之后要么没有内容，要么就是换行；读不到同样放弃（保守方向与
        //     「移不到位一律放弃」一致 —— 这类宿主已被发请求前的 ②.b 拦过一道）。
        //     （2026-10-02，L-480）
        if (snapshot.appendOffset > 0) {
            // ⚠ 三态必须分开（2026-10-03）：
            //  - `null`  = 宿主读不到 ⇒ **不能**当「已到末尾」——那会让译文插进原文中间，
            //              而 commitText 不保证可撤销（这是防「插进中间」的唯一一道网）；
            //  - `""`    = 确实是区间末尾 ⇒ 接受；
            //  - 有内容  = 再看是不是行分隔符：判据必须与 `TranslationText` 同源，
            //              只认 '\n' 会让 CR-only / U+2028 文档里的「整行 / 整篇」在已付费之后
            //              被判成「落点不对」而拒绝（L-499 扩了行分隔符，这一处当时没跟上）。
            val tail = runCatching { connection.getTextAfterCursor(1, 0) }.getOrNull()
            val atRangeEnd = tail != null && (tail.isEmpty() || TranslationText.isLineBreak(tail[0]))
            if (!atRangeEnd) {
                Diagnostics.w(
                    TAG,
                    "翻译: 追加落点不是区间末尾（" +
                        (if (tail == null) "读不到光标后内容" else "后一个字符=${tail[0]}") +
                        "），放弃提交并回滚光标",
                )
                // ⚠ 拒绝前必须把光标**移回去**（2026-10-02）：这一步排在 ⑤（移动）之后，
                // 直接 return 会把用户的光标留在「移过去但没确认」的位置，接着打字就插进句子中间 ——
                // 与 ④ 段立下的「拒绝前不得移动光标」原则相冲突（L-221 的唯一反例）。
                // 反向移回复用同一实现；移不回去也不再改文案（用户看到的仍是「未写入」，
                // 光标能否精确复位属宿主能力问题，记日志即可）。
                if (!moveCursorByOffset(connection, -snapshot.appendOffset)) {
                    Diagnostics.w(TAG, "翻译: 光标回滚失败（宿主忽略反向移动或越界），放弃继续处理")
                }
                toast(TEXT_TRANSLATE_APPEND_UNKNOWN)
                return false
            }
        }
        // ⑥ 选区模式直接替换选中内容，**不加前导换行** —— 替换是原地操作，补换行会把用户的段落
        //    切碎。光标模式走到这里光标已在最终插入点，取它的前一个字符决定要不要补前导换行。
        val submit = if (snapshot.replaceSelection) {
            body
        } else {
            // 契约是「**插入点**前一个字符」，而 `beforeNow` 取自原光标：`appendOffset > 0`
            // （整行 / 整篇）时上面刚把光标移到原文区间末尾，两者的末字符往往不是同一个 ——
            // 照旧复用会出现「译文黏在原文行尾」或「多一个空行」（2026-10-01，L-323）。
            // 因此只在光标没动过时才复用；其余情形仍读一次（L-315 的省读覆盖默认档与「光标前全部」）。
            val prev = if (snapshot.appendOffset == 0 && !beforeNow.isNullOrEmpty()) {
                beforeNow.last()
            } else {
                charBeforeCursor(connection)
            }
            TranslationText.appendText(prev, body)
        }
        // 提交**先做、日志后写**（2026-10-01，L-320）：原先「已追加译文」写在 `commitText`
        // 之前，提交失败时诊断包里会先出现一句成功、再出现一句失败，拿它排障会得到相反的结论。
        // 失败也不再静默 —— 用户端至少要说一句，否则「点了没反应」只有他自己知道。
        // `commitText` 返回 false 不抛异常（宿主连接已失效时的常见表现），只看异常会把「一个字都没
        // 写进去」记成成功（2026-10-01，L-326）—— 仓库别处（编辑键那条）早就是这么写的。
        val outcome = runCatching { connection.commitText(submit, 1) }
        if (outcome.getOrDefault(false)) {
            // 落地复核（2026-10-03，L-567）：返回 true 只代表**调用被接受** —— 宿主的 InputFilter
            // （数字框的 `DigitsKeyListener` 最常见）会把正文整段丢掉而不报错，此时字段里一个字都没有，
            // 用户只看到「点了没反应」，而诊断包里还写着「已提交追加」（排障被引向相反结论）。
            // 复核一次尾部（最多 256 字符，一次 Binder 往返）；读不到时不误报（宁可不提示也不误报）。
            // 替换模式同样复核：`commitText(submit, 1)` 之后光标就在插入串末尾，尾部判据一样适用；
            // 原先「落点在选区里所以不适用」是误判，导致选区被清空却报「已提交替换」。
            var landed: Boolean? = null
            val probeLen = minOf(submit.length, PROBE_MAX_CHARS)
            val returned = runCatching {
                connection.getTextBeforeCursor(probeLen, 0)?.toString()
            }.getOrNull()
            landed = commitProbeVerdict(returned, submit, probeLen)
            if (landed == false) {
                Diagnostics.w(
                    TAG,
                    "[$translateTraceId] 翻译: 提交后未在输入框找到译文尾部（宿主可能丢弃了写入）",
                )
                toast(TEXT_TRANSLATE_COMMIT_UNVERIFIED)
            }
            // 译文属于用户内容：日志只记字数不记正文（与语音链路同口径）。
            // ⚠ 措辞不能写「已追加译文」—— `commitText` 返回 true 只代表**调用被接受**：
            // 宿主的 InputFilter（数字框的 `DigitsKeyListener` 是最常见的一种）会把正文整段
            // 丢掉而不报错，此时字段里一个字都没有（2026-10-02，L-456）。
            // 写成「已写入」会让排障时把「没写进去」读成成功 —— 正好是这里唯一要避免的事。
            // ⚠ 补字段（2026-10-03，L-616）：用户报「译文插进句子中间 / 少一个空行 / 多发一个
            // 换行」时，原先日志里没有可判定的数字。同时统一长度口径 —— 原先成功行记
            // `translated.length`（净化前）、失败行记 `submit.length`（实发串），两条并排会得出
            // 相反结论（L-346 复核仍未修）；现在一律用实发串长度。
            Diagnostics.i(
                TAG,
                "[$translateTraceId] 翻译: " +
                    (if (snapshot.replaceSelection) "已提交替换" else "已提交追加") +
                    " append=${snapshot.appendOffset} replace=${snapshot.replaceSelection}" +
                    " landed=${landed?.let { if (it) "是" else "否" } ?: "未测"}" +
                    " len=${submit.length}",
            )
            // 提交被接受即算落地；`landed == false`（复核判否）也**不算**落地 ——
            // 那说明宿主的 InputFilter 把正文整段丢了，用户字段里一个字都没有，
            // 记成「已翻过」会让 30s 内的重试被去重挡回去（2026-10-03，L-656）。
            if (landed != false) {
                // 结果侧记账（BUG.md L-1308）：记**实发串**（逐行模式会拼装、补标点，模型返回的原文
                // 与它是两回事）与时刻，供下一次点击判「取到的是否就是刚写进去的这一串」。
                // 选区模式不记账，理由与请求指纹那侧一致：用户明确重新框选的内容不该被历史拦下。
                if (!snapshot.replaceSelection) {
                    lastCommittedText = submit
                    lastCommittedAtMs = monotonicMs()
                }
                return true
            }
            return false
        } else {
            // 失败时也带上长度：提交长度闸（256 KiB）与本机 Binder 事务上限不是同一把尺子，
            // 少了这个数字两者无法互相解释（2026-10-01，L-326）
            Diagnostics.w(
                TAG,
                "翻译: 提交未成功（${outcome.exceptionOrNull()?.javaClass?.simpleName ?: "返回 false"}）" +
                    " len=${submit.length}",
            )
            toast(TEXT_TRANSLATE_COMMIT_FAILED)
            return false
        }
    }


    /**
     * 把光标右移 [offset] 个单元（整行 / 整篇模式要把译文追加到原文区间末尾）。
     *
     * 返回是否**确认**移到位：`setSelection` 是异步提交，宿主可能忽略或压根不支持；移不到就
     * 不能提交 —— 否则译文会落在光标处的原文中间。二审失败即返回 false，调用方放弃本次提交。
     */
    private fun moveCursorByOffset(
        connection: android.view.inputmethod.InputConnection,
        offset: Int,
    ): Boolean {
        val range = currentSelectionRange(connection) ?: return false
        if (range.start != range.end) return false
        val to = range.end + offset
        // 下界校验：反向移动（回滚光标，见 ⑤.b）可能算出负下标 —— 负下标传给 setSelection
        // 属未定义行为（宿主可能抛异常或把光标丢到文首），直接拒绝（2026-10-02）。
        if (to < 0) {
            Diagnostics.w(TAG, "翻译: 目标下标为负（$to），放弃移动")
            return false
        }
        if (to > range.startOffset + range.textLength) {
            Diagnostics.w(
                TAG,
                "翻译: 追加位置越出宿主文本窗口（$to > ${range.startOffset + range.textLength}）",
            )
            return false
        }
        applySelection(connection, to, to)
        val now = currentSelectionRange(connection)
        val moved = now != null && now.start == to && now.end == to
        if (!moved) Diagnostics.w(TAG, "翻译: 宿主未接受光标移动（目标 $to）")
        return moved
    }

    /**
     * 取「插入点前面那一个字符」，供 `TranslationText.appendText` 决定要不要补前导换行。
     *
     * 三态语义（2026-10-02，L-481）：
     *  - **空串** = 光标确实在文首 ⇒ 返回 null（不补换行）✓
     *  - 抛异常 / 宿主返回 null = *读不到*，与「文首」不是一回事 ⇒ 返回替换字符 U+FFFD 占位，
     *    让 `appendText` 补前导换行。不能用 `'\n'`：它是换行符，会被 `isLineBreak` 判成
     *    「前面已是换行」而不补，译文照样黏在原文行末。
     */
    private fun charBeforeCursor(connection: android.view.inputmethod.InputConnection): Char? {
        val s = runCatching { connection.getTextBeforeCursor(1, 0) }.getOrNull()
        // 三态，占位符必须既不是 null 也不是 '\n'（2026-10-02，L-481，同日纠正）：
        //  - 空串（真文首）⇒ null ⇒ 不补前导换行；
        //  - 读不到（抛异常 / 宿主返回 null）⇒ 替换字符占位 ⇒ 让 `appendText` 走「补前导换行」。
        // ⚠ 上一版把读不到映射成 '\n'，而 `appendText` 里 `prev == null || prev == '\n'` 是**同一个
        // 分支** ⇒ 那次改动等价于没改（译文照样黏在原文行末），注释与守卫却都写成了「按需补换行」。
        // 无法区分时就按「前面有内容」处理：宁可在行间多一个换行，也不要把译文接在句尾。
        return if (s == null) '\uFFFD' else s.lastOrNull()
    }

    /**
     * 光标前的文本，外加「它是不是从文首开始的」。
     *
     * 后者**不能**由长度反推（2026-10-01，L-286）：兜底路径返回的是「窗口起点 → 光标」，
     * 长度天然小于窗口长度，窗口起点非零时它照样不是从文首开始的。
     */
    private class BeforeText(val text: String, val fromDocStart: Boolean)

    /**
     * 取证：光标前的窗口是不是**从文档起点**开始的（2026-10-03，L-565）。
     *
     * `getTextBeforeCursor` 返回长度小于请求长度有两种可能：确实到文首，或宿主自己少给
     * （框架允许宿主按窗口 / 缓存上限截断）。前者可直接采信，后者会把「上传的是什么」与
     * 「要不要拦（`TEXT_TRANSLATE_BEFORE_TOO_LONG`）」一起判错 —— 用户以为整篇被翻译，
     * 实际拿到的是残缺译文，且每轮重试都真计费。
     *
     * 所以只在取不满时才付这一次 `getExtractedText`（守约宿主的回包受 `hintMaxChars` 限制）；
     * 取证不可用（宿主不支持）时按不可确认处理 ⇒ 返回 `false`，让上层对「从文首 / 整篇」两档
     * 拒绝 —— 与 after 侧「读不到一律放弃」的保守方向一致。
     */
    private fun beforeStartsAtDocStart(
        connection: android.view.inputmethod.InputConnection,
        limit: Int,
    ): Boolean = runCatching {
        val request = android.view.inputmethod.ExtractedTextRequest().apply { hintMaxChars = limit }
        val extracted = connection.getExtractedText(request, 0) ?: return@runCatching false
        extracted.startOffset == 0
    }.getOrDefault(false)

    private fun readTextBeforeCursor(
        connection: android.view.inputmethod.InputConnection,
        limit: Int,
        /**
         * 取不满 `limit` 时是否**再取一次证**（判断是否从文首开始）。
         *
         * 取证本身是必要的（L-565：框架允许宿主少给），但只有 BEFORE_ALL / ALL 两档会用它拒绝
         * （2026-10-03，L-629）⇒ 其余档位传 false 省一次整窗口 Binder 往返。
         * 默认 true = 保持既有行为，调用方不必逐个改。
         */
        probeDocStart: Boolean = true,
    ): BeforeText? {
        // 整段包 runCatching（2026-09-30）：两个 API 都是**同步 Binder 调用**，宿主可能抛
        // TransactionTooLargeException（窗口太大）/ DeadObjectException（宿主进程已死）/ SecurityException；
        // 未捕获时异常落在主线程消息里 ⇒ IME 进程直接崩（键盘消失、用户输入丢失）。
        // 读不到就返回 null，让上层按「读不到」处理 —— 与「写」侧 commitText 同口径。
        return runCatching {
            // `getTextBeforeCursor` 返回「紧邻光标的至多 limit 个字符」：**取满**了 ⇒ 上面还有（明确不是文首）。
            // ⚠ 但「取不满」不能直接当成「到文首」（2026-10-03，L-565）：框架允许宿主按自身窗口 /
            // 缓存上限少给（长度既不为 0 也不等于请求量，而文中仍有上文）。而这个 fromDocStart 在同一次
            // 点击里同时决定上传什么与要不要拦 —— 判错会让 BEFORE_ALL / ALL 的专用拒绝闸
            // （TEXT_TRANSLATE_BEFORE_TOO_LONG）静默失效：用户以为整篇被翻译，拿去用的是残缺译文。
            // 所以取不满时再取一次证（见 beforeStartsAtDocStart），只在证据支持时才认「从文首开始」。
            connection.getTextBeforeCursor(limit, 0)?.let {
                val s = it.toString()
                if (s.length >= limit) return@runCatching BeforeText(s, false)
                // `probeDocStart = false` 时不做取证（调用方按档位决定，见形参 KDoc）：
                // 此时 fromDocStart 一律报 false = 保守（宁可让上层认为「可能还有上文」）
                return@runCatching BeforeText(s, probeDocStart && beforeStartsAtDocStart(connection, limit))
            }
            // hintMaxChars **不能留 0**：兜底路径拿到的会是整个窗口，不限长就让大文档整篇走 Binder
            // 回包 —— 正是上面那条 TransactionTooLargeException 的触发源。限制到读取上限即可
            // （取哪一段由 TranslationText.extract 按范围模式决定，多读的会被字节上限截掉）。
            val request = android.view.inputmethod.ExtractedTextRequest().apply { hintMaxChars = limit }
            val extracted = connection.getExtractedText(request, 0) ?: return@runCatching null
            val text = extracted.text?.toString().orEmpty()
            // 与 [currentSelectionRange] 同一口径：负下标 = 宿主没给出选区，按「读不到」处理。
            // 不能 `coerceAtLeast(0)` 成 0 —— 那会被读成「光标在文首」，用户看到的是
            // 「光标前没有可翻译的文字」，而真实原因是宿主不支持（2026-10-01，L-240）。
            if (extracted.selectionEnd < 0) return@runCatching null
            val startOffset = extracted.startOffset.coerceAtLeast(0)
            val endRel = TextSelection.toWindowOffset(
                extracted.selectionEnd,
                startOffset,
                text.length,
            ) ?: return@runCatching null
            // 兜底返回的是「**窗口起点** → 光标」：只有当窗口本身就始于文首时，它才是从文首开始的
            BeforeText(text.substring(0, endRel.coerceIn(0, text.length)), startOffset == 0)
        }.getOrElse {
            Diagnostics.w(TAG, "翻译: 读取光标前文本失败 ${it.javaClass.simpleName}")
            null
        }
    }

    /**
     * 只读地取「光标后」的文本（「整行 / 整篇」两种原文范围需要）。
     *
     * 与 [readTextBeforeCursor] 完全同款：主路径 `getTextAfterCursor`，宿主不支持时兜底
     * `getExtractedText` + 窗口下标换算。
     *
     * 返回 **null 表示读取失败**，与「光标后确实没有内容」（空串，光标在文末）严格区分：调用方
     * （整行 / 整篇模式）拿到 null 必须拒绝发起 —— 把失败当空串会让这两种范围静默退化成
     * 「只翻光标前」，且「末尾不可确认」那道闸不会触发（2026-10-01，L-237 与 L-242）。
     */
    private fun readTextAfterCursor(
        connection: android.view.inputmethod.InputConnection,
        limit: Int,
    ): String? {
        return runCatching {
            connection.getTextAfterCursor(limit, 0)?.let { return@runCatching it.toString() }
            val request = android.view.inputmethod.ExtractedTextRequest().apply { hintMaxChars = limit }
            val extracted = connection.getExtractedText(request, 0) ?: return@runCatching null
            val text = extracted.text?.toString().orEmpty()
            if (extracted.selectionEnd < 0) return@runCatching null
            val startRel = TextSelection.toWindowOffset(
                extracted.selectionEnd,
                extracted.startOffset.coerceAtLeast(0),
                text.length,
            ) ?: return@runCatching null
            text.substring(startRel.coerceIn(0, text.length))
        }.getOrElse {
            Diagnostics.w(TAG, "翻译: 读取光标后文本失败 ${it.javaClass.simpleName}")
            null
        }
    }

    // ── 编辑键 ──

    private fun commit(text: String) {
        // ⚠ 任何改宿主文本的动作都要先作废在途翻译（2026-10-03，L-716）。
        // 落地阶段有一道逐字比对（`beforeNow != snapshot.before`），所以**只要文本变了**，
        // 已付费的译文就必然被判「输入已变化」丢弃 —— 而提示把责任指向用户。
        // L-688 只补了剪贴板面板那一个方向，等于闸门只装半扇：打字、点候选、空格取首候选、
        // 预测词、退格、清空、粘贴这七个入口全都没有闸。
        //
        // 用 `cancelTranslate(notify = true)` 而不是拒绝：这些是用户的明确动作，先做完再告诉他
        // 「翻译被取消了」比按下去没反应要好（与 `onOpenClipboard` 同款口径）。
        // 不会重复打扰：`cancelTranslate` 只在 `wasInFlight` 为真时弹一次，第一次之后
        // `translateInFlight` 已是 false，连按退格也只弹一次。
        if (translateInFlight) cancelTranslate(notify = true)
        // 录音中不许按键上屏：语音键按住说话，录音期间键盘**不再切换**
        // （原先语音入口会切到语音页，拼音键根本按不到），此刻按字母 / 空格会与语音的非终态回显
        // 抢同一段文本 —— 识别结果整段覆盖时会把这些字悄悄吃掉。
        // ⚠ 只拦 HOLD，不能写成 `mode != Mode.NONE`：语音键盘的逗号 / 句号 / 空格也走本函数，
        // 而那一页在 TOGGLE（连续录音）时照样在录，那三个键的用途正是边说边补标点 ——
        // 一并拦掉就是「按了没反应」（且 TOGGLE 时拼音树是 GONE，这条闸要挡的键根本按不到）。
        if (mode == Mode.HOLD) {
            Diagnostics.w(TAG, "commit: 录音中（mode=$mode），丢弃按键上屏 len=${text.length}")
            return
        }
        // 诊断：记录上屏内容（键盘/语音两种来源都走这里），方便核对输入链路
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "commit: \"${text.take(40)}\" (键盘模式=$keyboardMode)")
        // 打字/语音上屏走 commitText，不写系统剪贴板，不会触发剪贴板监听。
        // 这里【不能】调用 onOwnCommit()，否则标记会残留到下一次真实复制，
        // 导致用户复制的内容被误判为「自身操作」而跳过保存。
        // 兜底：宿主连接失效时裸调 commitText 会从主线程带走 IME 进程。**必须留痕** ——
        // 打字路径失败时用户只会看到「字没上去」，日志里得留下原因（2026-10-01，L-241）
        val split = if (prefs.pairedSymbolCursorInside) PairedSymbols.centerSplitIndex(text) else null
        runCatching {
            val conn = currentInputConnection
            if (split != null && conn != null) {
                commitPairedWithCursorInside(conn, text, split)
            } else {
                conn?.commitText(text, 1)
            }
        }.onFailure { Diagnostics.w(TAG, "commit: 上屏失败 ${it.javaClass.simpleName}") }
    }

    /**
     * 成对符号上屏并把光标落在中点（`《|》`）。
     *
     * 不再把右半交给 `commitText(right, 0)`：API 26–33 的 BaseInputConnection 在插入点插入文本后
     * 会把光标推到新文本末尾（`newCursorPosition == 0` 的回退修正到 API 34 才补上），
     * 结果仍是 `《》|`。这里整对一次上屏，再把光标左移右半长度：
     * 1. 原生编辑框：经 [currentSelectionRange] 取绝对选区后 `setSelection`；
     * 2. 不提供提取文本的宿主（WebView 类）：按右半码点数发送左方向键。
     * 宿主改写上屏文本（输入过滤）时放弃挪动，保持宿主给定的光标位置。
     */
    private fun commitPairedWithCursorInside(
        conn: android.view.inputmethod.InputConnection,
        text: String,
        split: Int,
    ) {
        val right = text.substring(split)
        val rightCodePoints = right.codePointCount(0, right.length)
        if (rightCodePoints <= 0) {
            conn.commitText(text, 1)
            return
        }
        var placed = false
        conn.beginBatchEdit()
        try {
            if (!conn.commitText(text, 1)) return
            // 宿主可能过滤/替换上屏文本：只有光标前确实是我们提交的整对才继续挪
            val before = runCatching { conn.getTextBeforeCursor(text.length, 0)?.toString() }.getOrNull()
            if (before != null && before != text) return
            val range = currentSelectionRange(conn)
            if (range != null && range.start == range.end) {
                val target = PairedSymbols.cursorInsideTarget(range.start, text.length, split)
                if (target != null && runCatching { conn.setSelection(target, target) }.getOrDefault(false)) {
                    val after = runCatching { conn.getTextAfterCursor(right.length, 0)?.toString() }.getOrNull()
                    placed = after == null || after.startsWith(right)
                }
            }
        } finally {
            conn.endBatchEdit()
        }
        if (!placed) {
            repeat(rightCodePoints) {
                runCatching { sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT) }
            }
        }
    }

    /**
     * 包住**同步的宿主调用**（`InputConnection` 的写操作与 `sendDownUpKeyEvents`）。
     *
     * 宿主进程被强停 / 崩溃后这些调用会抛 `DeadObjectException`（`sendDownUpKeyEvents` 尤其要注意：
     * AOSP 内部就是裸调 `sendKeyEvent`，异常会直接冒到我们这里）。从主线程的点击回调上抛，
     * 就会被 `Diagnostics.installCrashHandler` 接手 ⇒ 整个 IME 进程终止：键盘消失，未上屏的
     * 组合串、暂存粘贴、在途翻译一起丢，用户只看到「键盘没了」。
     *
     * 项目里 `pasteClipboard` / `deleteAllText` / `appendTranslation` 早已各自兜底，本条
     * （2026-10-02，L-404）把编辑与面板路径上剩下的裸调用统一收口，拼音键盘退格也在其中。
     * 语音链路的调用点不在此列（其异常面另行记录）。
     *
     * 失败一律降级为「这次操作没生效」+ 一条 W（类名），不记正文、不再往上抛。
     */
    private inline fun guardHostCall(what: String, block: () -> Unit): Boolean =
        runCatching(block).onFailure {
            Diagnostics.w(TAG, "$what: 宿主调用失败 ${it.javaClass.simpleName}")
        }.isSuccess

    /**
     * 删除键三击（双击+长按）：删除光标**前方**的全部文本，光标后方的文本保留。
     *
     * 只量 `getTextBeforeCursor`，用 `deleteSurroundingText(before, 0)` 删光标前这一截，
     * 后一个参数恒为 0 ⇒ 光标后方一个字符都不删。不折叠光标到文首：那样光标前就空了，
     * 反而什么都删不掉。逐轮删是因为单次取文本有上限，超长文本一轮取不完。
     */
    private fun deleteAllText() {
        // 同 L-716：删除会改宿主文本 ⇒ 在途译文必然作废，先取消再删（用户动作优先）
        if (translateInFlight) cancelTranslate(notify = true)
        Diagnostics.i(TAG, "deleteAllText: 收到双击+长按退格手势")
        val connection = currentInputConnection ?: return
        // 两个同步 Binder 调用都要兜底：宿主连接失效时裸调会从主线程带走 IME 进程
        // （2026-10-01，L-241），走统一的 [guardHostCall]（2026-10-02 收口）。
        // 只删「光标前方」：量出光标前的实际长度，deleteSurroundingText(before, 0) 把这一截删掉，
        // 光标后方删 0 个字符 ⇒ 光标后方的文本一个都不碰。
        // 不折叠光标到文首：那样「光标前方」就空了，等于没删；也不再读 getTextAfterCursor。
        // ⚠ 不能图省事传 Int.MAX_VALUE：AOSP BaseInputConnection 会拿它算 end 并溢出，
        // 整段静默跳过。取实际长度再删，语义明确且不依赖实现的上界行为。
        //
        // 逐轮删：单次取文本有 [MAX_SCAN_CHARS] 上限，超长文本一轮删不完；删完最近的一截后
        // 光标左移，下一轮继续删更前面的，直到光标前取空或达到 [DELETE_ALL_MAX_ROUNDS] 上限。
        // 认 deleteSurroundingText 的返回值：宿主拒绝 / 连接失效时立刻收手，不空转跨进程调用。
        val ok = guardHostCall("deleteAllText") {
            var rounds = 0
            while (rounds < DELETE_ALL_MAX_ROUNDS) {
                val before = connection.getTextBeforeCursor(MAX_SCAN_CHARS, 0)?.length ?: 0
                if (before == 0) break
                if (!connection.deleteSurroundingText(before, 0)) break
                rounds++
            }
        }
        if (ok) {
            // 返回值只代表请求被宿主接受，不等于文本已删净；日志不做结果断言。
            Diagnostics.i(TAG, "deleteAllText: 删除流程结束（只清光标前方；宿主返回值不代表已删净）")
        }
    }

    /** 9 键数字键盘「计算」按钮：对光标前末尾四则算式求值并原地替换为结果 */
    private fun calculateExpression() {
        if (translateInFlight) cancelTranslate(notify = true)
        val connection = currentInputConnection ?: return
        guardHostCall("calculateExpression") {
            val before = connection.getTextBeforeCursor(256, 0) ?: return@guardHostCall
            val match = SimpleCalculator.evaluateTrailing(before) ?: return@guardHostCall
            // 算式触及 256 字符读取上限时可能被截断，放弃替换避免破坏前缀
            if (before.length == 256 && match.exprLength == 256) return@guardHostCall
            connection.beginBatchEdit()
            try {
                if (connection.deleteSurroundingText(match.exprLength, 0)) {
                    connection.commitText(match.result, 1)
                }
            } finally {
                connection.endBatchEdit()
            }
        }
    }

    /**
     * 全选：选中输入框全部文本（Ctrl+A）。
     * 与 [deleteAllText] 不同，本方法只选中不删除，配合「复制」使用。
     */
    private fun selectAllText() {
        Diagnostics.i(TAG, "selectAllText: 全选")
        val connection = currentInputConnection ?: return
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        // 两个同步 Binder 调用都要兜底（L-404）：宿主被杀后按「全选」是**最小复现路径**
        guardHostCall("selectAllText") {
            connection.sendKeyEvent(makeCtrlKeyEvent(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN, meta))
            connection.sendKeyEvent(makeCtrlKeyEvent(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP, meta))
        }
    }

    private fun makeCtrlKeyEvent(keyCode: Int, action: Int, meta: Int): KeyEvent =
        KeyEvent(
            SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
            action, keyCode, 0, meta,
        )

    /**
     * 语音面板的退格键（`bindBackspace` 绑定时记下）。
     *
     * 只为收起键盘时复位按下态：触摸监听只在 UP/CANCEL 里清它，而键盘隐藏不保证收到 CANCEL，
     * 留着会让键停在按下外观。拼音键盘那份由 `stopBackspaceRepeat()` 自己复位 ——
     * 两套布局各有一个 `key_backspace`，是两个实例，谁也不能替谁清。
     */
    private var voiceBackspaceView: View? = null
    private var stopVoiceBackspace: (() -> Unit)? = null

    /** 退格支持长按连删与双击+长按清空至行首，纯语音输入改错字全靠它 */
    private fun bindBackspace(key: View) {
        voiceBackspaceView = key
        stopVoiceBackspace = attachRepeatBackspaceTouch(
            view = key,
            handler = ui,
            onStep = {
                // 同 L-716：语音面板的退格也改宿主文本，它不经 commit（直接发 DEL 键）
                if (translateInFlight) cancelTranslate(notify = true)
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            },
            onClearToStart = { deleteAllText() },
        )
    }

    /**
     * 回车键：有拼音串时先按「原始按键」上屏英文，否则执行输入框声明的动作、再退化为换行。
     */
    private fun performEnter() {
        val connection = currentInputConnection ?: return
        // ⚠ 回车的三条分支都会改宿主文本（原始拼音上屏 / performEditorAction / 发 ENTER 键），
        // 所以闸门统一提到最前面一次（2026-10-03，L-740）：先前只补了第一条分支，
        // 于是「无拼音串时按回车」仍会静默作废已付费译文，而提示仍说「输入已变化」。
        if (translateInFlight) cancelTranslate(notify = true)

        // 拼音串非空说明用户已经打了字、候选栏也在显示：
        // 此时回车 = 把实际按下的键原样上屏（全拼 but→but；双拼 budv→budv，
        // 不做双拼→全拼转换），而不是选中候选、也不是换行。
        val rawComposing = pinyinKeyboard?.takeRawComposing().orEmpty()
        if (rawComposing.isNotEmpty()) {
            // ⚠ 同 L-716：回车把原始按键上屏同样改宿主文本，而这条**不走 `commit`**（它要保留
            // 「原样上屏、不做双拼转换」的语义）⇒ 漏掉闸门的话，译文回来必被逐字比对判否。
            // 闸门已提到函数开头（L-740，三条分支共用一次）。
            guardHostCall("performEnter(原始按键上屏)") { connection.commitText(rawComposing, 1) }
            return
        }

        val editorInfo = currentInputEditorInfo
        val imeOptions = editorInfo?.imeOptions ?: 0
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val actionDisabled = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        // 宿主用 `setImeActionLabel(label, customActionId)` 时会带一个**自己的**动作 id
        // （`SearchView` 与大量「搜索 / 提交」按钮的标准写法），而它的 `OnEditorActionListener`
        // 只认这个 id —— 只发标准动作码会让搜索 / 提交不触发；更糟的是下面 `hasAction` 为真，
        // 于是也不会退回发回车键，用户按回车「完全没反应」且日志里没有痕迹
        // （2026-10-02，L-455）。`IME_FLAG_NO_ENTER_ACTION` 仍然优先：宿主声明了就别动作。
        val customActionId = editorInfo?.actionId ?: 0

        val hasAction = !actionDisabled &&
            (customActionId != 0 ||
                (action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED))

        if (hasAction) {
            if (customActionId != 0) {
                // 只记事实，不写归因：宿主认哪个码我们无从得知（曾写「不是它认的码」，那是未证实的断言）
                Diagnostics.i(TAG, "performEnter: 走宿主自定义动作 id=$customActionId（imeOptions 动作位=$action）")
                guardHostCall("performEnter(输入框自定义动作)") {
                    connection.performEditorAction(customActionId)
                }
            } else {
                guardHostCall("performEnter(输入框动作)") { connection.performEditorAction(action) }
            }
        } else {
            // `sendDownUpKeyEvents` 是 InputMethodService 的方法，AOSP 内部**裸调** `sendKeyEvent`
            // ⇒ 宿主死亡时异常会原样冒到我们这里，同样要包（L-404）
            guardHostCall("performEnter(回车键)") { sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
        }
    }

    private fun showImePicker() {
        val manager = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.showInputMethodPicker()
    }

    private fun openSettings() {
        val intent = Intent(this, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
            .onFailure { Log.e(TAG, "openSettings: ${it.message}") }
    }

    // ── 状态渲染 ──

    private fun renderLink(state: LinkState, detail: String?) {
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "renderLink: state=$state detail=$detail mode=$mode")
        // 失败原因留住：聚焦重绘传的是 detail=null，丢了就只剩「未连接」
        if (state == LinkState.ONLINE || state == LinkState.CONNECTING) {
            lastLinkDetail = null
        } else if (detail != null) {
            lastLinkDetail = detail
        }
        val shownDetail = detail ?: lastLinkDetail
        val colorRes: Int
        val label: String
        when (state) {
            LinkState.ONLINE -> {
                colorRes = R.color.dot_online
                // 摘要按后端显示：caps 给真实地址（用户会拿它核对 NAS），在线后端只报名字
                label = when (VoiceBackend.of(prefs.voiceBackend)) {
                    VoiceBackend.XF -> TEXT_XF_ONLINE
                    VoiceBackend.OAI -> TEXT_OAI_ONLINE
                    // 阿里百炼必须自己一支：落到下面的 else 会拿**自建服务端的** host:port 拼成
                    // 「已连接 192.168.x.x:6016」，而此刻连的根本不是那台 NAS（2026-11-01）
                    VoiceBackend.ALI -> TEXT_ALI_ONLINE
                    VoiceBackend.TENCENT -> TEXT_TENCENT_ONLINE
                    VoiceBackend.AZURE -> TEXT_AZURE_ONLINE
                    VoiceBackend.BAIDU -> TEXT_BAIDU_ONLINE
                    VoiceBackend.DEEPGRAM -> TEXT_DEEPGRAM_ONLINE
                    VoiceBackend.LOCAL -> TEXT_LOCAL_ONLINE
                    else -> getString(R.string.status_online, prefs.host, prefs.port)
                }
            }

            LinkState.CONNECTING -> {
                colorRes = R.color.dot_connecting
                label = getString(R.string.status_connecting)
            }

            else -> {
                colorRes = R.color.dot_offline
                label = shownDetail ?: getString(R.string.status_offline)
                // 录音中突然掉线：服务端永远收不到收尾包，主动放弃本次听写
                // 避免用户白白说话等不到结果，优于让 VAD 或松手自欺「识别中…」
                if (mode != Mode.NONE) {
                    stopRecording(commit = false)
                    setHint(getString(R.string.hint_not_connected))
                } else if (awaitingResult) {
                    // 松手后在途时掉线：服务端不可能再回结果，把「识别中…」复位。
                    // 唯一的复位点原本是下次弹键盘，用户会把这条提示读成「还在识别」
                    awaitingResult = false
                    voiceResultPackage = null
                    ui.removeCallbacks(recognizeTimeout)
                    setHint(getString(R.string.hint_not_connected))
                }
            }
        }
        // 同值不重设：聚焦 / 换框时本方法每次都跑，而 tint 每次 new 一个 ColorStateList、
        // text 同值赋值也会走一遍 setText。视图重建后 statusDot 是新实例（tint 为 null）⇒ 会重设。
        if (lastStatusColor != colorRes || statusDot?.backgroundTintList == null) {
            statusDot?.backgroundTintList = ColorStateList.valueOf((keyboardThemeCtx ?: this).getColor(colorRes))
            lastStatusColor = colorRes
        }
        if (statusLabel?.text != label) statusLabel?.text = label
    }

    private fun setStatusText(text: String) {
        statusLabel?.text = text
    }

    private fun setHint(text: String) {
        hintLabel?.text = text
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val TAG = "JinnIme"

        /** 悬浮键盘把手的可听名（键面文字在 [FloatingKeyboard.TEXT_DOCK]） */
        const val TEXT_FLOATING_DRAG_DESC = "拖动把手移动悬浮键盘，长按切换大小"

        /**
         * 悬浮把手的触摸高度（dp）。
         *
         * 把手在**重排层之外**，所以任何尺寸下都是这 26dp（竖屏实测 91px / 触摸区就是这 91px）。
         * 不再调大：把手每高一 dp 都直接从键盘可用高度里扣。
         * 视觉已经缩成中间那条 5dp 短条（2026-10-23 去掉整条背板），
         * 热区不跟着缩 —— 整条 26dp × 全宽仍然可拖，这是「不加视觉体量又要好拖」的解法。
         */
        const val FLOATING_HANDLE_HEIGHT_DP = 26
        private const val FLOATING_GRAVITY = android.view.Gravity.TOP or android.view.Gravity.LEFT

        /** 把手中间那条短条：宽度 / 粗细（dp）与不透明度（0~255，约 40%） */
        const val FLOATING_PILL_WIDTH_DP = 44
        const val FLOATING_PILL_HEIGHT_DP = 5
        const val FLOATING_PILL_ALPHA = 0x66

        /** 「回到底部」小字的不透明度（0~1，约 85%）：够清楚，又不抢键盘视线 */
        const val FLOATING_DOCK_ALPHA = 0.85f

        /**
         * 四角把手的触摸区边长（dp）。
         *
         * 16dp 是「好按」与「不抢按键」的折中：再大就会把「符号 / 回车」的可用面吃出缺口，
         * 再小则拇指按不中。图形只画 L 形细角标（2dp），视觉体量远小于触摸区。
         */
        const val FLOATING_CORNER_SIZE_DP = 16

        /** 四角角标的不透明度（0~255，约 40%）：与短条同档，只做示意不做视觉主体 */
        const val FLOATING_CORNER_ALPHA = 0x66

        /** 单次读取光标前方文本的长度上限：够覆盖超长输入，又不会让一次 Binder 取回过大内容 */
        const val MAX_SCAN_CHARS = 20_000

        /** [MAX_SCAN_CHARS] 之上的长文，清空时最多补几轮（4 × 20k = 8 万字符） */
        const val DELETE_ALL_MAX_ROUNDS = 4

        /** 「到末尾」读取光标之后文本的上限：长文档下避免一次跨进程大事务卡住主线程 */
        const val DOC_JUMP_MAX_CHARS = 100_000

        /**
         * 销毁路径等待台账落盘的上限（BUG.md L-1451）。
         *
         * `SelectionLedger.flush` 默认等满 `FLUSH_TIMEOUT_MS`（2s），而 `onDestroy` 跑在主线程 ⇒
         * 密钥库不可用时用户会看到一次 ANR 级卡顿。写盘本身在台账的 writer 线程上，
         * 这里只决定「本进程还为它等多久」：超时返回不丢队（失败留队、进程未死则下次带走）。
         * 300ms 覆盖「一次按键一次追加」（几十微秒）；队列里压着上万行批量导入才会超时，
         * 而那条路径的调用方自己还有一次默认上限的 flush。
         */
        const val FLUSH_ON_DESTROY_MS = 300L

        /** 在线翻译（BYOK）的本机提示文案（文案在代码里下发，与文件内既有 Toast 写法一致） */
        const val TEXT_TRANSLATE_EMPTY = "光标前没有可处理的文字"
        const val TEXT_TRANSLATE_PRIVATE_FIELD = "密码框不处理（避免口令外发）"

        /** 选区超单条上限时的复制提示（2026-10-02，L-406，与粘贴链路同一道闸） */
        const val TEXT_COPY_TOO_LONG = "内容过大，未复制"

        /** 硬件键盘接管首次生效提示（设置页开关见「自动唤起键盘」同排） */
        const val TEXT_HARDWARE_KB_HINT = "硬件键盘接管已生效：数字键选候选，字母走拼音"

        /** 写系统剪贴板失败（2026-10-02，L-439，此前只记日志，用户按了没反应） */
        const val TEXT_COPY_FAILED = "复制失败，请重试"

        /**
         * 功能面板「粘贴」从历史取最新一条时向前扫描的行数。
         *
         * 正常情况头一行就命中；留出的余量只用于跳过解密失败的行，扫太多会让大库上多解密无谓的行。
         */
        const val HISTORY_PASTE_SCAN = 30

        /** 粘贴键的例外提示：历史与系统剪贴板两处都没内容（2026-11-10 明确不许「点了没反应」） */
        const val TEXT_PASTE_HISTORY_EMPTY = "剪贴板历史为空，没有可粘贴的内容"

        /** 粘贴键的例外提示：库里有行但一条都解不出（密钥失效 / 数据损坏），与「空」区分 */
        const val TEXT_PASTE_HISTORY_UNREADABLE = "剪贴板历史读不出内容（密钥失效或数据损坏）"

        /** 粘贴键的例外提示：历史查询本身失败（磁盘 / 数据库异常），说清原因让用户可重试 */
        const val TEXT_PASTE_HISTORY_FAILED = "读取剪贴板历史失败，请重试"

        /** 粘贴键的例外提示：查库期间切到了别的输入框，不能把上一条历史粘进错的框 */
        const val TEXT_PASTE_FIELD_CHANGED = "输入框已切换，请重新粘贴"

        /** 图库快贴：待插入图片已失效（被系统清 cache 或其后被清理）—— 落地阶段的失败要说话（L-1006） */
        const val TEXT_GALLERY_GONE = "图片已失效，未插入"

        /** 图库快贴：选图期间切换了输入框，为免插错地方丢弃这次选择 */
        const val TEXT_GALLERY_FIELD_CHANGED = "已切换输入框，图片未插入"

        /** 图库面板：面板内选图后复制进 cache 失败（选图页那条路径有自己的提示） */
        const val TEXT_GALLERY_READ_FAILED = "读取图片失败，未插入"

        // ── 剪贴板图片（2026-10-10 实施计划 §4.3；文案代码下发，不动 strings.xml） ──

        /** 图片条目读不出原图（密钥失效 / 文件缺失 / 数据损坏） */
        const val TEXT_IMAGE_UNAVAILABLE =
        "该图片读不出原图：可能已损坏，也可能已移到图库目录（相册里可看）"

        /** 回退路径：图片已写进系统剪贴板，并已替宿主尝试过粘贴（见 fallbackToClipboard） */
        const val TEXT_IMAGE_COPIED = "已复制到剪贴板（未自动上屏时请在输入框长按粘贴）"

        /** 纯复制（长按菜单的「复制」）：这里不尝试自动粘贴，提示用户自己去宿主里粘贴 */
        const val TEXT_IMAGE_COPIED_PLAIN = ClipboardImageExport.TEXT_ACTION_COPIED

        const val TEXT_IMAGE_COPY_FAILED = ClipboardImageExport.TEXT_ACTION_COPY_FAILED

        const val TEXT_IMAGE_SAVED = ClipboardImageExport.TEXT_ACTION_SAVED

        const val TEXT_IMAGE_SAVE_FAILED = ClipboardImageExport.TEXT_ACTION_SAVE_FAILED

        /** 宿主声明支持图片却拒收（返回值不可信，只能如实说「没插进去」） */
        const val TEXT_IMAGE_REJECTED = "当前输入框未接受图片"

        const val TEXT_IMAGE_MOVED = ClipboardImageExport.TEXT_ACTION_MOVED

        const val TEXT_IMAGE_MOVE_FAILED = ClipboardImageExport.TEXT_ACTION_MOVE_FAILED

        const val TEXT_IMAGE_NEED_BIND = ClipboardImageExport.TEXT_ACTION_NEED_BIND

        /** 目录只有读授权（BUG.md L-1322）：给可完成的动作（重绑目录），别让用户反复重试 */
        const val TEXT_IMAGE_MOVE_DENIED = "该目录没有写入授权，图片仍在历史中：请重新绑定图库目录"

        /** 结果回来时输入已变（续打 / 挪光标 / 有选区）：丢弃必须说话，否则用户以为「翻译坏了」 */
        const val TEXT_TRANSLATE_STALE = "输入已变化，未写入结果"

        /** 译文超单条上限（与粘贴链路同一道闸，见 ClipboardStore.MAX_ITEM_BYTES） */
        const val TEXT_TRANSLATE_TOO_LONG = "结果过大，未追加"

        /** 原文范围超出读取窗口、末尾位置无法确认（L-213）：丢弃必须说清原因 */
        const val TEXT_TRANSLATE_RANGE_TOO_LONG = "范围过大，未确认原文末尾，未写入结果"


        /** 请求发起时已有选区（2026-10-01 复审 L-236）：选中的正文会随原文上传，且提交必被拒 */
        const val TEXT_TRANSLATE_SELECTION_ACTIVE = "请先取消选中的内容再试"

        /**
         * 宿主既不提供精确选区、又答不出「有没有选中内容」（`getSelectedText` 抛异常）——
         * WebView 类宿主上常见。与上面那条是**两种不同的拒绝**，不能共用文案（2026-10-01，L-284）：
         * 用户并没有选中什么，让他「先取消选中的内容」是无解的。提交阶段也用这一条 —— 它只说
         * 「无法确认能否安全写入」，不暗示「没发起过请求」。
         */
        const val TEXT_TRANSLATE_SELECTION_UNREADABLE =
            "当前输入框不支持选区检测，无法确认能否安全写入（换一个输入框再试）"

        /** 译文没能写进输入框（宿主拒绝 / 连接已失效）；此前这条路径只落日志、用户端静默（L-320） */
        const val TEXT_TRANSLATE_COMMIT_FAILED = "结果未能写入输入框（当前输入框可能已失效）"

        /**
         * 提交阶段读不到文本、只能丢弃结果（2026-10-01，L-327）。
         *
         * 不能复用发起前那两条 —— 它们写着「**未发起**翻译」，而此刻请求早已发出、原文早已上传，
         * 会让用户误以为什么都没外发（L-264 为选区模式立下的同一判据）。
         */
        const val TEXT_TRANSLATE_DISCARDED_UNREADABLE = "当前输入框读不到内容，结果未写入"

        /** 剪贴板面板打开时不许翻译（2026-10-02）：随后的粘贴必然让这次请求作废 */
        const val TEXT_TRANSLATE_CLIPBOARD_OPEN = "剪贴板面板打开时不能处理，请先按「返回」"

        /** 追加位置无法确认（宿主不支持 getExtractedText，或忽略了光标移动）：宿主问题，别说成「输入已变化」（L-327） */
        const val TEXT_TRANSLATE_APPEND_UNKNOWN = "无法确认追加位置，结果未写入"

        /** 光标后内容读不到（2026-10-01 复审 L-237）：整行 / 整篇无法确定原文末尾，不发起 */
        const val TEXT_TRANSLATE_AFTER_UNREADABLE = "当前输入框读不到光标后内容，未发起"

        /**
         * 选区模式专用：提交阶段读不到或读不回选中的内容（2026-10-01，L-264）。
         *
         * 不能复用光标模式的两条 —— `TEXT_TRANSLATE_STALE` 说的是「未**追加**译文」（选区模式是替换），
         * `TEXT_TRANSLATE_BEFORE_UNREADABLE` 更写着「未发起翻译」，而此刻请求早已发出、原文早已上传，
         * 会让用户误以为什么都没外发。
         */
        const val TEXT_TRANSLATE_SELECTION_STALE = "选中内容已变化或读不到，未替换"

        /** 「光标前全部」在读取窗口被截断时取不到文首（2026-10-01，L-277） */
        const val TEXT_TRANSLATE_BEFORE_TOO_LONG =
            "光标前内容超出读取上限，取不到文首的全部（可改用「光标前本行」）"

        /** 选区模式专用：选中内容超上限时替换会丢掉尾部原文，宁可拒绝（2026-10-01，L-261） */
        const val TEXT_TRANSLATE_SELECTION_TOO_LONG =
            "选中内容超出单次上限，未处理（缩短选择，或在 翻译设置 → 翻译原文范围 里调大字节上限）"

        /**
         * 在途翻译被会话边界取消（2026-10-03，L-603）。
         *
         * 与各条「未写入」文案并列：那些说的是**结果**没落进正文，这条说的是请求被取消
         * —— 用户需要知道「刚才那次点击已经作废、要重来得再点一次（会重新计费）」。
         */
        const val TEXT_TRANSLATE_CANCELLED = "本次处理已取消（输入框已切换或键盘已收起）"

        /**
         * 数字 / 日期类输入框拒绝翻译（2026-10-03，L-720）。
         *
         * 这类框的宿主通常装着会**整段丢弃**内容的 `InputFilter`（`DigitsKeyListener` /
         * `DateTimeKeyListener`），而 `commitText` 不报错 —— 用户看到的是「提交后未在输入框找到
         * 译文尾部」，完全看不出「这个框根本不接受译文」。所以在发请求前就说清。
         */
        const val TEXT_TRANSLATE_NUMERIC_FIELD = "数字/日期输入框不接受处理结果，未发起"

        /**
         * 看门狗超时的提示（2026-10-03，L-660）。
         *
         * 此前 330s 后按钮**静默**从「翻译中」变回「翻译」，全程一句话没有 —— 用户等了近六分钟，
         * 看到的是「按钮自己好了、什么也没发生」，既不知道成没成，也随时可以再点（= 再计费）。
         * 文案要把「可能已计费」说出来，因为这与「取消」不同：取消是用户主动的，超时不是。
         */
        const val TEXT_TRANSLATE_TIMEOUT = "处理等待超时，已自动取消（该请求可能已送往服务方）"

        /**
         * 总开关关闭时的点击提示（2026-10-03，L-648）。
         *
         * 面板上的键还是亮的、可点的（关开关不是面板重绘入口），只写日志用户只会以为键盘坏了 ——
         * 同族闸门（录音中 / 密码框）都有提示，这条不该例外。
         */
        const val TEXT_TRANSLATE_DISABLED = "此功能已关闭（设置 → 翻译设置）"

        /**
         * 同一段文本刚翻过（2026-10-03，L-628）。
         *
         * 译文追加后光标停在插入文本末尾，默认档取「光标前本行」⇒ 用户不再输入就再点一次时，
         * 取到的正是**刚写入的译文**：既会二次付费，又会把译文再翻一遍写进正文（回译污染）。
         */
        const val TEXT_TRANSLATE_REPEATED = "这段刚刚处理过，未重复发送（如需再处理可先改动原文）"

        /**
         * 光标前就是上次写入的结果（BUG.md L-1308）。
         *
         * 与上一条是**两条不同的判据**：上一条比的是「同一请求」（服务方 / 目标 / 范围 / 原文全同），
         * 这一条比的是「取到的内容就是上次写进去的那串」—— 译文落地后光标停在它末尾，默认档再点
         * 一次时原文已经换了（变成译文），请求指纹必然不同，只有结果侧才认得出。
         */
        const val TEXT_TRANSLATE_RESULT_REPEATED =
            "光标前就是上次写入的结果，未重复发送（如需再处理可先改动原文）"

        /**
         * 上次失败后的冷却提示（2026-10-03，L-627）。
         *
         * 超时 / 断连 / 落地失败 / 用户取消这几种情形里，服务端可能已经处理并计费 ——
         * 连点即连付，而用户看不到任何账目。冷却期内只提示、不发送。
         */
        const val TEXT_TRANSLATE_FAIL_COOLDOWN = "上次操作刚失败，稍候再试（该请求可能已送往服务方）"

        /**
         * 插入模式专用：原文超单次上限、已按上限截断（2026-10-02，L-485）。
         *
         * 与选区模式两套口径是**故意的**：选区模式的替换会丢掉尾部原文（不可逆）⇒ 宁可拒绝；
         * 插入模式只翻了前半段、译文追加在区间末尾（原文一个字不动）⇒ 拒绝反而更糟。
         * 但不告知的话，用户会以为服务端漏译并反复重试 —— 每次都真计费。
         */
        const val TEXT_TRANSLATE_TRUNCATED =
            "原文超出单次上限，已按上限截断（仅处理前半段；可在 翻译设置 → 翻译原文范围 里调大字节上限）"

        /** 语译互斥：录音中不发起翻译（2026-10-03） */
        const val TEXT_RECORDING_PLEASE_WAIT = "正在录音，请先结束录音再翻译"

        /** 语译互斥：翻译在途不开录音（2026-10-03） */
        const val TEXT_TRANSLATING_PLEASE_WAIT = "正在翻译，请稍候再录音"

        /**
         * 语音录音缺少麦克风权限（2026-11-01）。
         *
         * 这条路径会**退回**语音键盘页（那里有授权按钮）：只说「没权限」而不带路，
         * 用户在拼音键盘上永远找不到授权入口。
         */
        const val TEXT_VOICE_NEED_PERMISSION = "缺少麦克风权限，已打开语音页面，请先授权"

        /**
         * 语音录音时语音服务尚未就绪（懒连接握手未完成）。
         *
         * 不写「未连接」：多数情况是 ACTION_DOWN 刚发起的握手还没完成，让用户再说一次即可；
         * 写「未连接」会让人以为功能坏了（与 `startRecording` 里 CONNECTING 的区分同一口径）。
         */
        const val TEXT_VOICE_CONNECTING = "正在连接语音服务，请再说一次"

        /**
         * 语音录音没能启动（`beginTask` / `recorder.start` 失败）。
         *
         * 这两条失败 `startRecording` 只改语音页的状态条，拼音键盘下那套视图根本不存在 ——
         * 不补一句就是「按住没反应」，用户会以为语音键坏了。
         */
        const val TEXT_VOICE_START_FAILED = "录音没能启动，请再说一次"

        /**
         * 密码类输入框不允许「按住说话」（2026-11-01）。
         *
         * 判据是 [InputFieldPrivacy.blocksTranslation]（密码变体 / 宿主声明不要个性化学习）：
         * 音频一旦开始录就会整段上传到服务端，比译文更敏感，所以按翻译同一道闸收口。
         * 不写具体是哪一位命中的 —— 用户关心的是「这里不能录」，诊断包里另有标志位日志。
         */
        const val TEXT_VOICE_PRIVATE_FIELD = "密码框不录音（避免内容外发）"

        /**
         * 落地复核判否时的提示（2026-10-03，L-681 / L-692）。
         *
         * 原先写的是「…请手动粘贴」，而判否的真实语义是「尾部逐字对不上」 —— 除了
         * 「宿主把写入整段丢掉」（数字框的 `DigitsKeyListener`），还可能是宿主**改写**了内容
         * （`InputFilter.AllCaps` 转大写、全半角归一、输入法自身的规范化）。后者译文已经在框里，
         * 用户照提示手动再贴一次 ⇒ 正文两份译文 —— 提示反过来造成损害。
         * 所以只说「未能确认」，不指示任何动作；真被过滤掉时用户自己能看出来（框里没字）。
         */
        const val TEXT_TRANSLATE_COMMIT_UNVERIFIED =
            "未能确认结果已写入（部分输入框会过滤或改写内容），请查看输入框"

        /** 光标前内容读不到（2026-10-01，L-240）：与「光标前没有文字」区分，不发起 */
        const val TEXT_TRANSLATE_BEFORE_UNREADABLE = "当前输入框读不到光标前内容，未发起"

        /**
         * 翻译看门狗的兜底时长：**派生**自网络层的最大预算（2026-10-03，L-602）。
         *
         * 此前这里是硬编码 `330_000L`，与 `Prefs.TIMEOUT_MAX_SEC`（300s）靠「330 > 300」这个
         * 隐式关系成立 —— 把上限提到 400 而忘了改这里，看门狗就会抢在 `callTimeout` 之前
         * 收尾并 `cancel()`：用户看到「翻译中」凭空消失、一句提示都没有，而编译与门禁全绿。
         * 现在改成派生式（单一真相）：改上限，看门狗自动跟随。
         */
    private const val TRANSLATE_WATCHDOG_MS = (Prefs.TIMEOUT_MAX_SEC + 30) * 1000L

    /** 投屏注入键会话空闲上限：超过后提交残留拼音并收起候选窗，放弃虚拟会话 */
    private const val INJECTED_HW_IDLE_TIMEOUT_MS = 15_000L

    /** 软键盘显示请求的宽限窗：刚有注入键动作时视为仍在该次输入节律内，不立刻抢回软键盘 */
    private const val INJECTED_SHOW_RESET_GRACE_MS = 800L

    /**
     * 落地复核的读取长度上限（字符）：一次 Binder 往返，只看尾部够不够。
     *
     * 之所以有上限，是宿主事务上限而不是「译文一般多长」—— 所以它是一次**保守读**：
     * 读不够时按「未测」处理（见 [commitProbeVerdict]），绝不据此报错。
     */
    private const val PROBE_MAX_CHARS = 256

        /**
         * 同进程的 IME 实例：设置页改主题时直接通知它换肤（设置页与 IME 同进程，无需跨进程通信）。
         *
         * 用弱引用持有：静态强引用 Service 会被 lint 判为 `StaticFieldLeak`，且语义上
         * 不需要延长其生命周期，服务存活期间系统自有强引用，`onDestroy` 亦会置空。
         */
        @Volatile
        private var instance: WeakReference<JinnIme>? = null

        /** 设置页改主题后调用（主线程）：键盘正显示时立即按新色板重建；尚未创建则等下次弹出自然读取 */
        fun notifyThemeChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.applyThemeIfNeeded() }
        }

        /**
         * 剪贴板采集开关改动后调用（主线程）：立刻按新开关启停采集器。
         *
         * 为什么不再走广播：旧实现是「自定义页 `sendBroadcast` + 本服务在 Android 13+
         * 注册接收方」。低版本没有 `RECEIVER_NOT_EXPORTED` 标志（动态注册默认导出且无权限保护），
         * 于是干脆不注册 —— 而发送方**无条件发送**，结果 Android 8~12 上这条通知整个落空：
         * 用户把「剪贴板历史」关掉并保存后，采集器仍在跑、仍把复制内容入库，直到下次弹键盘
         * （`onStartInputView` 的兜底同步）才真的停。关采集属于隐私承诺，不该等偶然时机。
         *
         * 本应用单进程，直接通知即可（与 [onKeyFeedbackChanged] 同一套弱引用 + `ui.post` 写法）；
         * 服务未创建时无事可做 —— 它启动时本来就会按当前偏好 `syncClipboardController()`。
         */
        fun onClipboardConfigChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.syncClipboardController() }
        }

        /**
         * 设置页改动悬浮键盘配置（开关 / 绑定列表 / 几何）后调用：清掉「回到底部」的进程内豁免。
         *
         * 不清的后果：用户按过「回到底部」再回设置页重新勾上同一个 APP，键盘仍然不浮 ——
         * 界面上写着「已绑定」，行为却相反。
         */
        fun clearFloatingDockOverrides() {
            instance?.get()?.floatingDocked?.clear()
        }

        /**
         * 设置页调整符号分组顺序 / 编辑收藏符号后调用（主线程）：键盘视图已创建则重建，立即生效 ，
         * 有未上屏输入时延后，由下次弹键盘（[onStartInputView]）补一次重建
         * （见 [JinnIme.rebuildInputViewForSymbolLayout]）；尚未创建（inputView == null）时不做事：
         * 下次创建自然读到新数据。
         */
        fun onSymbolLayoutChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.rebuildInputViewForSymbolLayout() }
        }

        /**
         * 符号自定义页改完「数字行按钮文本」后调用（主线程）：只就地刷新那 10 个键的
         * label，**不重建键盘视图**。
         *
         * 为什么不必像 [onSymbolLayoutChanged] 那样等「有未上屏输入」的守卫：标签不碰
         * composing / 候选 / 拼音串，改它不会打断任何在途输入。
         *
         * 为什么必须有一个独立入口：框架跨会话复用同一个键盘视图（见
         * [rebuildInputViewForSymbolLayout] 的注释），「下次弹出生效」在视图已建时不会到来
         * —— 收藏页改完必须当场推一次。配置备份导入不经过任何页面回调，那条路由由
         * [onStartInputView] 里的补调覆盖。
         */
        fun onNumberRowLabelsChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.pinyinKeyboard?.applyNumberRowLabels() }
        }

        /** 符号自定义页改了 9 键拼音左右两列符号（含右上角副符号）后调用：只刷这 9 槽，不重建键盘视图。 */
        fun onT9SideSymbolsChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.pinyinKeyboard?.applyT9SideSymbols() }
        }

        /** 外观页拖动 9 键左/右列宽松手后调用：只重算侧列像素宽，不重建候选栏、不清 composing。 */
        fun onT9ColumnsChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.pinyinKeyboard?.applyT9ColumnWidths() }
        }

        /**
         * 键盘外观页拖动松手后调用（主线程）：键盘正显示时即时套用新的透明度/圆角/间隙。
         *
         * 为什么需要：外观参数原先只在 `PinyinKeyboardView.configure()`（每次输入框聚焦 / 弹键盘）时读取，
         * 于是在本应用的页面里边拖边看时键盘毫无变化，看上去像「透明度不生效」，
         * 而切到别的应用（键盘会重新走一次会话）就见效，真机实证 2026-09-22：
         * 同一次会话内改滑杆，键盘像素完全不变；收起键盘再弹出才变。
         */
        fun onKeyAppearanceChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post {
                ime.pinyinKeyboard?.refreshAppearance()
                // 语音面板与 26 键面板同属「键盘面」：不同步刷新的话，
                // 默认语音模式下拖滑杆将毫无反应（只能重弹键盘才生效）。
                ime.applyTransparencyToVoicePanel()
                ime.applyNavBarTransparency()
            }
        }

        fun onBottomInsetPreview() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.pinyinKeyboard?.refreshBottomInset() }
        }

        fun onBottomShiftPreview() {
            val ime = instance?.get() ?: return
            ime.ui.post { ime.pinyinKeyboard?.refreshBottomShift() }
        }

        /**
         * 设置页改了敲击音效 / 震动后调用（主线程）：立刻把新配置读进 [KeyFeedback]。
         *
         * 为什么需要它：[KeyFeedback] 的配置是**内存缓存**（按键路径上不做 IO、不查 IPC），
         * 没有这个入口的话，在设置页改完要等下次弹键盘（[onStartInputView]）才生效 ——
         * 这与「键盘外观页拖滑杆要边拖边看」是同一个诉求，故沿用同一套
         * `instance?.get()` + `ui.post` 写法（IME 实例可能已不存在，`instance` 是弱引用）。
         */
        fun onKeyFeedbackChanged() {
            val ime = instance?.get() ?: return
            ime.ui.post {
                KeyFeedback.refresh(ime.prefs)
                // 抑制平台自带反馈的开关也可能刚被改过，一并落到视图上
                ime.applyFeedbackSuppression()
            }
        }

        /** 键盘收起后多久视为「用户空闲」（太短会把「切个应用马上回来」也算空闲） */
        private const val OPTIONAL_IDLE_DELAY_MS = 20_000L

        /** 兜底等待：既不息屏也不收键盘时的最晚加载时间 */
        private const val OPTIONAL_FALLBACK_DELAY_MS = 180_000L

        /**
         * 兜底定时器最多顺延几轮（每轮 [OPTIONAL_FALLBACK_DELAY_MS]）。
         *
         * 取 3 的理由：既让「连续输入十来分钟」这条路径真正避开重活，又能保证键盘一直开着时
         * 最晚约 12 分钟后仍然装载 —— 上限只影响「什么时候装」，不影响「装不装」。
         */
        private const val OPTIONAL_FALLBACK_MAX_DEFERRALS = 3

        /**
         * 暂存粘贴文本的有效期：剪贴板面板点击粘贴但 IME 无连接时暂存，
         * 编辑框重新聚焦（onStartInputView）时提交。超过该时长视为过期丢弃，
         * 防止旧内容被粘到用户当前无关的其它输入框。
         */
        const val PENDING_PASTE_TTL_MS = 10_000L

        /** 超过这个时长判定为「按住说话」 */
        const val HOLD_THRESHOLD_MS = 260L

        /** 按住时上滑超过这个距离即进入取消状态 */
        const val CANCEL_SLIDE_DP = 64f

        /** 连续录音的最长时长，3 分钟（自建 CapsWriter 服务端可长跑） */
        const val MAX_TOGGLE_MS = 180_000L

        /**
         * 在线后端的单次听写上限：各家单次音频上限不同，取最保守的 58s，留 2 秒给末帧 / 上传与最终结果。
         *
         * TOGGLE 与 HOLD 都要用：语音键按住录音同样可能按住超过 58 秒，到点被服务端截断的表现
         * 是「后半段说的话一个字都没有」——候选栏外没有状态条，用户只会以为识别不准。
         * 常量名沿用讯飞时期的 `XF_MAX_TASK_MS`（改名会动到既有守卫，收益为零）。
         */
        const val XF_MAX_TASK_MS = 58_000L

        /** 在线后端的状态条 / 提示文案（后端没有「地址」可报） */
        const val TEXT_XF_ONLINE = "讯飞在线"
        const val TEXT_XF_OFFLINE = "讯飞语音服务未连接"
        const val TEXT_OAI_ONLINE = "OpenAI 兼容"
        const val TEXT_OAI_OFFLINE = "OpenAI 兼容语音服务未连接"
        const val TEXT_ALI_ONLINE = "阿里百炼在线"
        const val TEXT_ALI_OFFLINE = "阿里云百炼语音服务未连接"
        const val TEXT_TENCENT_ONLINE = "腾讯云语音识别"
        const val TEXT_TENCENT_OFFLINE = "腾讯云语音服务未连接"
        const val TEXT_AZURE_ONLINE = "Azure 语音"
        const val TEXT_AZURE_OFFLINE = "Azure 语音服务未连接"
        const val TEXT_BAIDU_ONLINE = "百度语音识别"
        const val TEXT_BAIDU_OFFLINE = "百度语音服务未连接"
        const val TEXT_DEEPGRAM_ONLINE = "Deepgram 语音"
        const val TEXT_DEEPGRAM_OFFLINE = "Deepgram 语音服务未连接"
        const val TEXT_LOCAL_ONLINE = "本地离线语音"
        const val TEXT_LOCAL_OFFLINE = "本地离线语音未就绪，请先在设置中下载引擎与模型"

        /**
         * 松手后等最终识别结果的兜底超时。
         *
         * 取 60s：3 分钟上限的长语音，服务端识别十几秒属正常量级，留足余量再判超时；
         * 超时只复位状态条，不会影响后续听写。
         */
        const val RECOGNIZE_TIMEOUT_MS = 60_000L

        const val BACKSPACE_DELAY_MS = 400L
        const val BACKSPACE_REPEAT_MS = 55L

        /** 对齐 config_client.py 的 trash_punc */
        val TRAILING_PUNC = charArrayOf('，', '。', ',', '.')
    }
}

/**
 * 输入框身份键：包名 + `#` + fieldId（纯函数，便于单测）。
 *
 * 规则：
 *  - 包名缺失/为空时返回 null，身份未知，调用方退回「时效窗口 + 会话边界」兜底；
 *  - fieldId 必须带上包名：不同 App 的 fieldId 会撞号，只比对 fieldId 会放行跨应用粘贴。
 *
 * 本函数是「暂存粘贴只允许提交回原输入框」这条安全约束的唯一判据，
 * 改动会直接影响剪贴板正文是否会被注入到无关输入框。
 */
internal fun fieldKeyOf(packageName: String?, fieldId: Int): String? =
    if (packageName.isNullOrEmpty()) null else "$packageName#$fieldId"

/**
 * 去重指纹：把「服务方 + **生效**目标语言 + 原文范围 + 原文」拼成一个可比较的串。
 *
 * 为什么必须带那三个维度（2026-10-03，L-655）：它们都是用户可改的设置，
 * 改了之后点同一段文本是另一次合法请求。只比裸原文时，用户换语言 / 换服务方 / 把范围
 * 从「光标前本行」改成「编辑框全部」再点同一段，会被自己的去重挡回去，提示
 * 「刚刚翻译过，未重复发送」—— 而他从未翻译过这段的日文版。
 *
 * ⚠ 目标语言这一维必须用生效值而不是枚举名（2026-10-04，L-787）：OpenAI 兼容路径
 * 真正生效的是自由文本 `Prefs.openAiTargetLanguage`，在它上面改语言时枚举不变 ⇒ 指纹逐字
 * 相同，用户「翻得不对、改语言再试」的第二次付费请求仍被误拦成「刚刚翻译过」。
 *
 * 放独立纯函数而不是内联拼串：守卫能真跑（内联拼串只能源码对拍，而 L-685 记录的
 * 正是「钉字符串存在性」这类改错也不会红的假守卫）。放在文件顶层是因为 `JinnIme`
 * 是 `InputMethodService`，JVM 单测构造不了它。
 */
internal fun translateRepeatKey(
    provider: TranslationProviderId,
    target: TranslationLanguage,
    openAiTarget: String,
    scope: TranslationScope,
    sent: String,
    // 动作维度（2026-10-09）：同一段原文的「翻译」与「润色」是两次合法请求 ——
    // 指纹不含动作时，第二次会被误判「刚刚翻译过」而静默丢弃。
    // 带默认值且放**末尾**：既有调用方不必逐个改。
    action: AiAction = AiAction.DEFAULT,
): String =
    "${action.id}|${provider.id}|${effectiveTargetLabel(provider, target, openAiTarget)}|${scope.id}|$sent"

/**
 * 「生效目标语言」的规范串：去重指纹与诊断日志共用的唯一口径（BUG.md L-787）。
 *
 * 为什么不能直接用枚举 [target]：OpenAI 兼容路径真正生效的是**自由文本** `Prefs.openAiTargetLanguage`
 * （`OpenAiTranslator.buildBody` 读的就是它），枚举 `translateTarget` 在那条链路上只是不相干的字段。
 * 前缀 `openai:` 让自由文本与枚举名不可能撞车（枚举名全大写，自由文本是用户输入的语言名）。
 */
internal fun effectiveTargetLabel(
    provider: TranslationProviderId,
    target: TranslationLanguage,
    openAiTarget: String,
): String = if (provider == TranslationProviderId.OPENAI) {
    "openai:${OpenAiTranslator.effectiveTarget(openAiTarget)}"
} else {
    target.name
}

/**
 * 落地复核的判据：译文尾部是否真的在输入框里。三态（2026-10-03，L-681）：
 *  - `null` = **未测**（读不到，或宿主少给了字符）⇒ 不提示、不误报；
 *  - `true` = 尾部对得上，落地确认；
 *  - `false` = 尾部对不上（被宿主过滤或改写）⇒ 提示「未能确认已写入」，不指示动作。
 *
 * 为什么要把「少给字符」也算未测：`getTextBeforeCursor(n, 0)` 的契约是「至多 n 个字符」，
 * 宿主可以合法少给（窗口上限、厂商实现差异）。原先直接 `endsWith(submit.takeLast(probeLen))`，
 * 少给时长度不等、判据必为 false ⇒ 一条已经写进输入框的译文被报成「可能未写入」，
 * 用户照提示手动再贴一次，正文里就变成两份译文 —— 提示反过来造成损害。
 */
internal fun commitProbeVerdict(returned: String?, submit: String, probeLen: Int): Boolean? = when {
    returned == null -> null
    // 少给字符：无法比对 ⇒ 记「未测」，不误报
    returned.length < probeLen -> null
    else -> returned.endsWith(submit.takeLast(probeLen))
}


/**
 * 悬浮面板四角的缩放手柄角标：只画一个 L 形细角标，不接触摸（手势由悬浮窗口根接管）。
 *
 * 为什么自绘而不给背景 drawable：四个角的 L 要各自朝向面板**内部**（左上角的两条边往右下伸），
 * 一张固定 drawable 只能表达一种朝向；而四角若都画成同一朝向，用户会以为是装饰而不是手柄。
 *
 * 图形刻意做得极轻（2dp 描边、40% 不透明、臂长 10dp）：视觉体量此前被指过大，
 * 手柄不能变成第二块色板。颜色由 [JinnIme] 按皮肤 / 明暗主题取同一个令牌传进来（已去 alpha），
 * 透明度只在这里决定 —— `Paint.setColor` 会连 alpha 一起覆盖，别在别处再设一次。
 */
private class FloatingCornerView @JvmOverloads constructor(
    context: android.content.Context,
    attrs: android.util.AttributeSet? = null,
) : View(context, attrs) {

    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }

    /** 这个把手是哪一个角（决定 L 的朝向） */
    private var corner: FloatingKeyboard.Corner = FloatingKeyboard.Corner.BOTTOM_END

    /**
     * 绑定朝向与颜色：构造后立刻调用，避免多套构造参数（lint 要求保留 `(Context, AttributeSet)`）。
     *
     * 颜色必须是**不带 alpha** 的 RGB：`setColor` 会把 alpha 一并写进去，之后统一按
     * [JinnIme.FLOATING_CORNER_ALPHA] 落一次，透明度只有一个出处。
     */
    fun bind(corner: FloatingKeyboard.Corner, color: Int) {
        this.corner = corner
        paint.color = color
        paint.alpha = JinnIme.FLOATING_CORNER_ALPHA
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        paint.strokeWidth = 2f * d
        val inset = 4f * d
        val arm = 10f * d
        // 贴角那一端固定在内缩点，另一端朝面板内部伸
        val x = if (corner.movesLeftEdge) inset else width - inset
        val y = if (corner.movesTopEdge) inset else height - inset
        val dx = if (corner.movesLeftEdge) arm else -arm
        val dy = if (corner.movesTopEdge) arm else -arm
        canvas.drawLine(x, y, x + dx, y, paint)
        canvas.drawLine(x, y, x, y + dy, paint)
    }
}
