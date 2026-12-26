package com.jinn.inputmethod

import android.annotation.SuppressLint
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * 存量重算的进程级占位。
 *
 * 放在类外（[ClipboardController] 可以是多实例：关开关后 `stop()`、再开时新建），
 * 否则新建实例会让标记从 false 重新起跳，而上一趟 `reclassifyAll` 可能还在全库
 * 解密 ⇒ 两趟并发、CPU/IO 翻倍。
 */
private object ReclassifyGuard {
    val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 「此刻真在跑」标记（进程级）。
     *
     * 与 [started] 的分工：`started` 表示这趟迁移被发起过（抢位用），`running` 表示它还在
     * 全库解密。只有线程自己在 finally 里放 `running`；`stop()` 不许放 `started`，
     * 否则上一趟还在跑时重新启用就会再起一趟（两趟并发、CPU/IO 翻倍）。
     */
    val running = java.util.concurrent.atomic.AtomicBoolean(false)
}

/**
 * 剪贴板控制器。
 *
 * 职责：
 *  - 监听系统剪贴板变化（[addPrimaryClipChangedListener]）；
 *  - 系统剪贴板任何变化（含本 IME 功能面板的「复制选中」）→ 自动分类 → 加密保存到 [ClipboardDb]；
 *  - 依据 Android 版本约束执行「普通模式」的读取边界（API 29+ 只有前台
 *    或本 IME 为前台输入法时才能读取系统剪贴板；API 33+ 系统会弹出
 *    剪贴板访问提示并可能自动清空，本类不绕过这些系统机制）。
 *
 * 普通模式不做任何系统级拦截：读取与否完全遵循
 * Android 官方行为，本控制器只管理「本输入法自己的历史数据库」。
 *
 * 线程模型：ClipboardManager 回调在主线程，入库等 IO 操作切后台线程。
 */

class ClipboardController(context: Context) {

    private val appContext = context.applicationContext
    private val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val db = ClipboardDb.get(appContext)
    private val prefs = ClipboardPrefs.of(appContext)

    /** 空剪贴板重试的延时载体：等待走主线程 Handler，不占用共享的 IO 单线程队列 */
    private val retryHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var listenerRegistered = false

    /** 最近一次成功读到的系统剪贴板时间戳（API 26+）；用于弹出键盘补采时先比元数据、避免无谓读 primaryClip 与重复置顶 */
    @Volatile
    private var lastSeenTimestamp = 0L

    /** 是否已建立当前进程内的剪贴板基线时间戳；未建立前首次弹键盘只记录 timestamp，不读取或补录旧内容 */
    @Volatile
    private var baselineCaptured = false

    /** 监听回调两次重试仍读空（典型场景：非编辑区系统复制时 IME 不在前台），下次弹键盘允许正常置顶补采 */
    @Volatile
    private var missedClipPending = false

    /**
     * 存量重算「已发起」的原子标记（BUG-05）。
     *
     * 持久标记 `prefs.reclassified` 只在跑成功时置位，读它再起线程属 check-then-act：
     * 并发入口会起两条全库解密线程。这个标记先抢位，抢不到的直接返回。
     *
     * ⚠ 必须是**进程级**（[ReclassifyGuard]）：实例字段在「关开关 → `stop()` → 再开 →
     * 新建实例」后从 false 重新起跳，而上一趟 `reclassifyAll` 可能还在全库解密
     * ⇒ 两趟并发、CPU/IO 翻倍，正是 L-1088 要根除的现象。
     *
     * ⚠ 与 [ReclassifyGuard.running] 的分工：`started` 只表示「这趟被发起过」，
     * `running` 表示「此刻真在跑」。只有线程自己在 finally 里放开 `running`；
     * `stop()` 不许碰 `started` —— 那会把「上一趟还在跑」的事实抹掉，重新启用时又起一趟。
     */
    private val reclassifyStarted = ReclassifyGuard.started
    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        onClipboardChanged()
    }

    // 这里故意没有「本次变化来自自身，跳过保存」的抑制标记。
    // 本类是系统剪贴板监听这条采集路径的入库入口；IME 侧写系统剪贴板的不止一处
    // （功能面板的「复制选中」见 JinnIme.copySelection，历史页「复制」与导出图片也各写一次），
    // 都希望被记进历史。早先的 ownCommit 标记却被三处
    // 「粘贴」路径置位，它们都不写系统剪贴板，标记只会被监听侧当成「下一次变化是自身的」
    // 吞掉一次：粘贴后 3 秒内的真实复制会被静默丢弃，历史里根本查不到。

    /** 启用：注册系统剪贴板监听。幂等。 */
    fun start() {
        if (listenerRegistered) return
        clipboard.addPrimaryClipChangedListener(listener)
        listenerRegistered = true
        val desc = runCatching { clipboard.primaryClipDescription }.getOrNull()
        if (desc != null) {
            val ts = desc.timestamp
            if (ts > 0L) recordTimestampValue(ts)
            baselineCaptured = true
        }
        Diagnostics.i(TAG, "start: 剪贴板监听已注册")
        reclassifyIfNeeded()
    }

    /**
     * 存量分组标签重算（2026-09-25 分组改为多标签语义，需一次性重算）。
     *
     * 只在未标记完成时跑；要全库解密才能重算（标签由内容决定，内容只存密文）。
     * 跑完置位；失败不置位，下次启动自动重试。
     *
     * 走**独立线程**而不是共用的 [BackgroundIo]：那是单线程串行队列，面板首屏查询、
     * 首次复制入库都在队里排着，而这趟迁移是秒级任务（全库解密 + 逐页 UPDATE），
     * 排在队首会把「打开剪贴板面板」拖到它后面。数据库访问本身线程安全，
     * 只改 category 列，与面板查询互不阻塞。
     */
    private fun reclassifyIfNeeded() {
        if (prefs.reclassified) return
        // BUG-05：这是一段 check-then-act —— `prefs.reclassified` 是跨进程的持久标记，读它再起线程
        // 不原子：启动路径与配置广播同时进来就会起两条全库解密线程（同一趟迁移跑两遍，
        // 启动期 CPU 与 IO 双份）。进程内先用原子标记抢先，抢不到的直接返回。
        if (!reclassifyStarted.compareAndSet(false, true)) return
        // 运行中标记：这一趟是否真的在跑，只有它该由线程自己放开（见下方 finally）。
        // stop() 两个标记都不碰：running 只由本线程在 finally 里放开，started 只在失败时归还。
        if (!ReclassifyGuard.running.compareAndSet(false, true)) return
        Thread {
            // 启动期任务必须显式降优先级（工程约定：「不与词库加载抢 CPU」）：
            // 这趟迁移是秒级任务（全库解密 + 逐页 UPDATE），跑在 onCreate 路径上、与词库加载同时发生，
            // 不降级就会在用户等键盘弹出、准备打字的时刻抢 CPU（BUG.md L-103）。
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val result = runCatching { db.reclassifyAll() }
                .onFailure { Diagnostics.w(TAG, "分组标签重算失败: ${it.message}") }
                .getOrNull()
            try {
                if (result != null) {
                    prefs.reclassified = true
                    Diagnostics.i(TAG, "分组标签重算完成: 改动 ${result.changed} 条")
                    // 标记仍然置位：它的语义是「这次迁移跑完了」，不是「库健康」——全库解不开的行
                    // 再跑一遍也不会变好，不置位只会让每次冷启动白跑一次全库 Keystore 解密。
                    // 但「改动 0 条」必须能区分「本来不用改」与「一条都解不开」，否则事故当天看不出真因。
                    if (result.failed > 0) {
                        Diagnostics.e(
                            TAG,
                            "分组标签重算: ${result.failed} 行文本密文解不开（疑似密钥失配或密文损坏）",
                        )
                    }
                }
            } finally {
                // 运行中标记只在这里放：不论成功、失败还是抛异常，这一趟都算跑完了
                ReclassifyGuard.running.set(false)
                // 失败（runCatching 返回 null）才放开进程内标记，让下一次 start() 还能重试
                // 先放 running 再放 started：反序会留窄窗，另一实例抢到 started 后跑不动又不归还
                // 不放的话这条进程就再没有第二次机会，而 prefs 标记也没置位 —— 两边都不动 = 永久放弃
                if (result == null) reclassifyStarted.set(false)
            }
        }.apply { name = "jinn-clipboard-reclassify"; isDaemon = true }.start()
    }

    /** 停用：注销监听（幂等）并丢弃待执行的重试，避免停用后仍落库 */
    fun stop() {
        // 无条件先清队列：标志可能已为 false，但队列里仍压着上一条 retry。
        // 放在 early-return 之后会让「关→开」窗口里的旧回调继续投递。
        retryHandler.removeCallbacksAndMessages(null)
        missedClipPending = false
        baselineCaptured = false
        lastSeenTimestamp = 0L
        if (!listenerRegistered) return
        clipboard.removePrimaryClipChangedListener(listener)
        listenerRegistered = false
        // ⚠ 这里**不能**放开 started：上一趟 reclassifyAll 可能还在全库解密，放掉它
        // 再启用时 reclassifyIfNeeded 会重新抢位并起第二趟 ⇒ 两趟并发（正是该标记要根除的）。
        // 重试承诺由线程自己的 finally 保留：失败时它放 started，下次 start() 自然能再试。
        Diagnostics.i(TAG, "stop: 剪贴板监听已注销")
    }

    private fun onClipboardChanged() {
        // 已注销但回调已排进主线程队列时，仍会走到这里 ⇒ 先查标志，避免停用后落库。
        if (!listenerRegistered) return
        // 功能关闭时不入库。此前只有 copySelection 那条路径检查了 enabled，
        // 监听路径无条件保存，用户关掉剪贴板功能后系统复制仍会被记录。
        if (!ClipboardPrefs.of(appContext).enabled) return

        // Android 10+ 后台进程读 primaryClip 可能拿到 null（时序/权限边界）：
        // 监听回调触发时系统可能尚未完成写入，或本进程刚退到后台。
        // 延迟 250ms 重试一次，避免把真实复制误判为空。
        // 只读一次再判空：`primaryClip` 每次都走一趟到 system_server 的 Binder，读三次之间
        // 内容可能已被改写（连续复制），而入库用的是后读到的值 —— 历史里那条「最新记录」
        // 就不是触发这次回调的那一份，顺序与内容都对不上，日志里也看不出来。
        val clip = clipboard.primaryClip
        if (clip == null) {
            missedClipPending = true
            // 等待用主线程 Handler，不能在 BackgroundIo 里 sleep：那是单线程串行队列，
            // 一睡就把入库、面板首屏、词频落盘全部堵住（同一条单线程队列）。
            retryHandler.postDelayed({
                if (!listenerRegistered) return@postDelayed
                val retryClip = clipboard.primaryClip
                if (retryClip == null) {
                    // 第二次重试仍投在同一个 retryHandler（累计 750ms）：stop() 能一并清掉。
                    // 单次 250ms 常卡在「IME 刚回前台、剪贴板服务还没放行」的窗口里，
                    // 一次读不到就永久漏采，用户只能靠「多复制几条」碰运气。
                    retryHandler.postDelayed({
                        if (!listenerRegistered) return@postDelayed
                        val last = clipboard.primaryClip
                        if (last == null) {
                            // 两次都读不到：这是**静默失败**的常见形态（系统剪贴板访问限制：
                            // 非前台 IME 读 primaryClip 会直接给 null 而不抛异常）。
                            // 记 E 而不是 W：这条复制确实丢了，事后要能查到。
                            missedClipPending = true
                            Diagnostics.e(TAG, "剪贴板读不到（两次重试仍为空）：该次复制未记录")
                            return@postDelayed
                        }
                        recordTimestamp(last)
                        baselineCaptured = true
                        missedClipPending = false
                        BackgroundIo.run { extractAndSave(last) }
                    }, RETRY_DELAY_2_MS)
                    return@postDelayed
                }
                recordTimestamp(retryClip)
                baselineCaptured = true
                missedClipPending = false
                BackgroundIo.run { extractAndSave(retryClip) }
            }, RETRY_DELAY_MS)
            return
        }
        recordTimestamp(clip)
        baselineCaptured = true
        missedClipPending = false
        // 取文本一律放后台：URI 型条目要打开 content:// 流（**带预算**读，见
        // `ClipboardStore.itemTextResult` 与 BUG.md L-171），在主线程上就是一次文件读，
        // 输入法键盘卡顿甚至 ANR 的来源。回调里只做开销极小的 ClipData 快照读取。
        BackgroundIo.run { extractAndSave(clip) }
    }

    /**
     * 键盘弹出 / 窗口显示时的零权限补采入口：
     * 非编辑区（如聊天记录）使用系统复制时，IME 不在前台常被 Android 10+ 拦截读空。
     * 等输入法窗口重新获得焦点后再先比对 `primaryClipDescription.timestamp`（不触发 Android 13+ 读取提示），
     * 仅在出现新时间戳或上次明确漏采时才读取 `primaryClip` 并入库。
     */
    fun catchUpIfMissed() {
        if (!listenerRegistered) return
        if (!ClipboardPrefs.of(appContext).enabled) return
        val desc = runCatching { clipboard.primaryClipDescription }.getOrNull() ?: return
        val ts = desc.timestamp
        if (desc.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) {
            if (ts > 0L) recordTimestampValue(ts)
            baselineCaptured = true
            missedClipPending = false
            return
        }
        if (!baselineCaptured) {
            baselineCaptured = true
            if (ts > 0L) recordTimestampValue(ts)
            if (!missedClipPending) return
        }
        if (!missedClipPending && (ts <= 0L || ts <= lastSeenTimestamp)) return
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        val allowBump = missedClipPending
        missedClipPending = false
        retryHandler.removeCallbacksAndMessages(null)
        recordTimestamp(clip)
        BackgroundIo.run { extractAndSave(clip, skipIfExists = !allowBump) }
    }

    private fun recordTimestamp(clip: android.content.ClipData) {
        val ts = runCatching { clip.description?.timestamp ?: 0L }.getOrDefault(0L)
        if (ts > 0L) recordTimestampValue(ts)
    }

    private fun recordTimestampValue(ts: Long) {
        if (ts > lastSeenTimestamp) lastSeenTimestamp = ts
    }

    /**
     * 提取文本并入库（后台线程）。
     *
     * URI 型条目**不走** `coerceToText`：AOSP 对 URI 的实现是「打开流的 `while(read)` 追加进
     * StringBuilder」，没有任何长度上限，而单条上限在写库那一步才判 ⇒ 复制一个大文件会先把
     * 整份内容分配出来，超限才被丢，`jinn-clipboard-io` 线程 OOM、进程被杀（BUG.md L-171）。
     * 现在 URI 型统一走 [ClipboardStore.itemTextResult]（边读边判、读满即放弃），
     * 且先看 MIME：非文本类型连流都不开。文本 / Intent 型是内存拷贝，维持 `coerceToText`。
     * 正常与重试两条路径都走这里，算法一致。0 条目守卫也集中在这里（`getItemAt(0)` 越界会抛异常），
     * 总开关同样在这里再查一次 —— 重试路径可以比入口晚 250ms 才跑，其间用户可能已关掉开关。
     */
    @SuppressLint("InlinedApi") // EXTRA_IS_SENSITIVE 是内联字符串常量，旧系统上读 extras 安全（见方法内注释）
    private fun extractAndSave(clip: android.content.ClipData, skipIfExists: Boolean = false) {
        // 总开关在这条采集入口上再查一次（BUG.md L-1468）：入口 `onClipboardChanged`
        // 是采集的第一刻查的，而首次读不到时它安排了一次 250ms 重试 —— 用户在这段窗口里关掉开关，
        // 重试仍会把系统剪贴板的内容落库一条。图片路径早就在入口自查（见下 imageCaptureEnabled）。
        if (!ClipboardPrefs.of(appContext).enabled) return
        if (clip.itemCount == 0) return
        // 「密码框复制 / 安全来源」的剪贴板内容带敏感标记（BUG.md L-95）：
        // 这类内容不入库 —— 加密存储也不能例外，面板可列、搜索可命中、一键粘贴，等于把口令留在历史里。
        // 与输入框侧已实现的 InputFieldPrivacy（密码框不学词频）同一口径。
        // 不按系统版本设门：该常量是编译期内联的字符串（"android.content.extra.IS_SENSITIVE"），
        // `ClipDescription.getExtras()` 自 API 24 即有（minSdk 26）；系统 13+ 才**主动**打标，
        // 但密码管理器在各版本上都会自行写这个 extra —— 早先只在 API 33+ 才读，12 及以下照单全收。
        // extras 为空（多数来源不设）按非敏感处理。
        if (clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) {
            // 只记事件、不记正文（日志禁出正文）
            Diagnostics.i(TAG, "跳过系统标记的敏感剪贴板条目")
            return
        }
        // 图片条目走独立分支（文本链路一行不动）。判定用 item0 的 URI + getType：
        // `ClipDescription.hasMimeType("image/*")` 在「图片 + 文本」混合条目上会给假阳性，
        // 按实际类型过滤更准。只有 uri 的条目也归这个分支判：声明为文本的交回文本路径
        // （L-1550），类型取不到或取到非文本则进图片分支按字节判，判否即止、不回退。
        val first = runCatching { clip.getItemAt(0) }.getOrNull() ?: return
        // 文本优先：URI 与 text 可同时非空（文件管理器复制文件、部分笔记/网盘复制文本
        // 都给 content://）。早先是「有 URI 就当图片」，把这类条目的可用文本一起截走，
        // 非图片还会以 image/png 兜底落一条永久脏图片行。
        // 兜底口径见 [handleImageClip]：回文本路径只看**声明类型**，不看嗅探结果
        // （嗅探在后台，判否时返回值早已回传，回调里没有回退的机会）。
        val hasText = !first.text.isNullOrEmpty() || !first.htmlText.isNullOrEmpty()
        if (!hasText && handleImageClip(first, skipIfExists)) return
        // 采集与粘贴共用同一个取文入口（BUG.md L-177 / L-178），失败**按原因**分流（L-183）：
        // 超限要留一条 W（原先这条会落到入库闸，现在读入即止，那一步到不了）；其余三种内部已记日志。
        // 时间预算：URI 型条目（复制文件）要开跨进程流读 ≤256KB，而本方法跑在短活池
        // （与面板首屏 / 粘贴查询 / 入库同一条单线程队列），慢 provider 会把它们一起拖住。
        // 上限取 [COLLECT_READ_BUDGET_MS]（远宽于粘贴侧）：宁可偶尔仍慢，不可把本地大文件判丢。
        val text = when (
            val r = ClipboardStore.itemTextResult(
                clip.getItemAt(0),
                appContext,
                deadlineNanos = System.nanoTime() + ClipboardStore.COLLECT_READ_BUDGET_MS * 1_000_000L,
            )
        ) {
            is ClipboardStore.ItemText.Ok -> r.text
            ClipboardStore.ItemText.TooLarge -> {
                Diagnostics.w(TAG, "跳过超单条上限的剪贴板条目（读入即止，未整份读入）")
                return
            }
            ClipboardStore.ItemText.TimedOut -> {
                // 慢 provider 占住短活池：留痕，否则表现为「面板白屏」而无从归因
                Diagnostics.w(TAG, "跳过读入超时的剪贴板条目（${ClipboardStore.COLLECT_READ_BUDGET_MS}ms 内未读完）")
                return
            }
            else -> return
        }
        if (!text.hasVisibleContent()) {
            // 留痕（BUG.md L-1477）：用户复制了东西却什么都没发生，事后靠这条区分
            // 「真没收到回调」与「收到但无可见内容」。判据取全仓同源的 hasVisibleContent：
            // 零宽 / BOM / NBSP 等不可见字符一并在此拦下，不再落进历史当空行。
            // 用 W 而非 V（V 正式包不落盘）；只记长度，不记原文。
            Diagnostics.w(TAG, "剪贴板: 空白内容，跳过入库（长度 ${text.length}）")
            return
        }
        if (skipIfExists && db.findIdByHash(ClipboardDb.stableHash(text)) != null) {
            Diagnostics.v(TAG, "catchUp: 文本已在历史中，跳过置顶")
            return
        }
        // upsert 在库层按 content_hash 去重，不会重复写入
        ClipboardStore.save(appContext, db, text, resolveSourcePackage())
    }

    /**
     * 图片剪贴板条目的采集分支；返回 true 表示本条已按图片处理（调用方不再走文本路径）。
     *
     * 声明为文本的 URI 条目一律交回文本路径（返回 false）：文件管理器「复制」一个
     * `.txt` / `.md` / `.json` 给的是只有 `uri` 的 `ClipData`，本分支若一律吞掉，历史里
     * 一条都不进，而同一份内容用功能面板「粘贴」却读得到 —— 两个入口结论相反，用户无从自查。
     *
     * IME 作为前台输入法读 `content://` 图片流依赖系统给粘贴方授予的临时读权限：
     * 拿不到时 [saveImageFromUri] 按「流打不开」留 W 日志，不静默吞（实施计划 §3 的 Step 0 实测项）。
     * 读流 + 解码 + 压缩是秒级活，投进 `BackgroundIo.runLong` 长活池 —— 短活池（`run`）
     * 要留给面板首屏与粘贴，大图解码不能排在它们前面。
     *
     * 类型判定**不在本方法里做**（BUG.md L-1288）：本方法跑在 `BackgroundIo.run` 的短线程池
     * （`jinn-clipboard-io`，与面板首屏查询 / 粘贴查询 / 入库同一条单线程队列），
     * 而嗅探要 `openInputStream`（跨进程读流，耗时不可控）—— 判否这一步原先同步开流，
     * 会挡住同队列的面板首屏与粘贴。现在把声明类型原样传下去，由长活池在读到头部时
     * 就地判：同一次开流，短线程池零 IO。
     */
    private fun handleImageClip(item: android.content.ClipData.Item, skipIfExists: Boolean = false): Boolean {
        val uri = item.uri ?: return false
        val declared = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
        // 声明为文本 ⇒ **交回文本路径**（`uriText` 自带字节预算 + 三态判定 + looksLikeText）。
        // 必须排在「记录图片已关闭」之前：否则关掉图片记录时，连 `.txt` 这类 URI 文本条目
        // 也会被本分支顺手吞掉（复制文件是文件管理器的标准菜单项，用户看不到任何提示）。
        if (ClipboardStore.textualMime(declared) == true) return false
        if (declared == null || !declared.startsWith("image/")) {
            // 类型不可靠不直接判否（BUG.md L-1285）：有的应用写 `application/octet-stream`、
            // 有的干脆不给类型 —— 原先这两类图片被静默拒收，诊断包里查不到任何痕迹。
            // 判定与归因都挪到后台（L-1288 / L-1289）
            Diagnostics.i(TAG, "剪贴板类型不可靠（declared=${declared ?: "null"}），转后台按字节判定")
        }
        if (!ClipboardPrefs.of(appContext).imageCaptureEnabled) {
            Diagnostics.i(TAG, "跳过图片剪贴板条目（记录图片已关闭）")
            return true
        }
        BackgroundIo.runLong { saveImageFromUri(uri, declared, skipIfExists) }
        return true
    }

    /**
     * 开**一次**流完成「按需嗅探 + 带预算读全」（BUG.md L-1288 / L-1289）。
     *
     * 判否（[ImageRead.NotImage]）与读不到（[ImageRead.Failed]）必须分开：前者是该忽略的条目，
     * 后者才要排查（URI 授权失效 / 宿主没写好 / 空内容）。头部读完就能判否，此时**不再读整份**
     * —— 一个被误判进这条路径的大文件不会先被读进内存。
     */
    private sealed interface ImageRead {
        /** [sniffedMime] 非空 = 类型不可靠、由字节判出来的类型 */
        class Ok(val bytes: ByteArray, val sniffedMime: String?) : ImageRead

        /** 按字节嗅探认定不是图片（类型又不可靠） */
        object NotImage : ImageRead

        /** 超过单张字节预算 */
        object TooLarge : ImageRead

        /** 流打不开 / 读取中断 / 空内容 */
        object Failed : ImageRead
    }

    private fun readImageOnce(uri: android.net.Uri, budget: Int, sniff: Boolean): ImageRead =
        runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(SNIFF_HEAD_BYTES)
                var n = 0
                // 空读上限：`read(len>0)` 允许非阻塞流返回 0，不设闸的话一个持续返回 0 的
                // provider 会永久占住本条长活线程（长活池是单线程 FIFO，图库列目录、
                // 导出全部图片、图片落盘与 GC 会全部排队，只能重启恢复）。与同仓
                // `readBounded` / `ConfigCrypto.readFully` 同口径。
                var emptyReads = 0
                while (n < head.size) {
                    val r = input.read(head, n, head.size - n)
                    if (r < 0) break
                    if (r == 0) {
                        if (++emptyReads > MAX_EMPTY_READS) {
                            Diagnostics.w(TAG, "读图片头部: 连续空读，判定失败")
                            return@runCatching ImageRead.Failed
                        }
                        continue
                    }
                    n += r
                    // 读到字节就清零：与 readBounded / readBytesWithBudget / readFully 同口径，
                    // 闸的是「连续」空读，而非本次头部读取期间的累计空读（与上方注释一致）。
                    emptyReads = 0
                }
                if (n <= 0) return@use ImageRead.Failed
                val headBytes = head.copyOf(n)
                val sniffed = if (sniff) {
                    ClipboardImageCodec.sniffMimeOrNull(headBytes) ?: return@use ImageRead.NotImage
                } else {
                    null
                }
                when (val rest = ClipboardStore.readBytesWithBudget(input, budget - n)) {
                    is ClipboardStore.BytesResult.Ok -> ImageRead.Ok(headBytes + rest.bytes, sniffed)
                    ClipboardStore.BytesResult.TooLarge -> ImageRead.TooLarge
                    ClipboardStore.BytesResult.Failed -> ImageRead.Failed
                }
            }
        }.getOrNull() ?: ImageRead.Failed

    /**
     * 读一张剪贴板图片并入库（长活池线程）：带预算读流 → 读尺寸 → 缩略图 → 加密落盘 → 入库 → GC。
     *
     * 读流与「按需判类型」合并成同一次开流（BUG.md L-1288 / L-1289）：头部读出来就地判，
     * 判否即止（不再把整份无关文件读进内存），且判否与读不到**分开记** —— 前者是该忽略的条目，
     * 后者才要排查（授权失效 / 宿主没写好）。
     *
     * 失败一律按原因留 W 日志（超限 / 流打不开 / 解不出像素 / 入库失败），不静默吞。
     */
    private fun saveImageFromUri(uri: android.net.Uri, declared: String?, skipIfExists: Boolean = false) {
        val prefs = ClipboardPrefs.of(appContext)
        // 通配 `image/*` 不算可靠声明（BUG.md L-1302）：它恰恰是「provider 只知道是图、但不说哪种」
        // 的那一类，跳过字节判定就会把非图片内容按兜底 png 收下（永久脏记录，哈希去重还无法自愈）
        val reliable = declared != null && declared.startsWith("image/") && declared != "image/*"
        when (val read = readImageOnce(uri, prefs.imageMaxItemBytes.toInt(), sniff = !reliable)) {
            is ImageRead.Ok -> saveReadImage(prefs, read, declared, skipIfExists)
            ImageRead.NotImage -> Diagnostics.i(
                TAG,
                "跳过剪贴板条目：按字节嗅探不是图片（declared=${declared ?: "null"}）",
            )
            // 上限必须报**生效值**（受图片总量压制，BUG.md L-1463 的配套）：报原值会把
            // 「图片总量设小了」误读成「单张设小了」，与 L-1475 同型的归因错
            ImageRead.TooLarge -> Diagnostics.w(
                TAG,
                "跳过超单张上限的图片（读入即止，生效上限 ${prefs.effectiveImageMaxItemMb}MB" +
                    " / 单张设 ${prefs.imageMaxItemMb}MB）",
            )
            // 与上面那条分开（BUG.md L-1289）：这条才是要排查的（授权失效 / 宿主没写好 / 空内容），
            // 原先两者都记成「类型不是图片」，排障时会去怀疑「用户复制的本来就不是图」
            ImageRead.Failed -> Diagnostics.w(TAG, "读剪贴板图片失败（流打不开 / 读取中断 / 空内容）")
        }
    }

    /** [readImageOnce] 成功后的入库段：尺寸 → 缩略图 → 加密落盘 → 入库（拆开只为让上面的分流读得清） */
    private fun saveReadImage(
        prefs: ClipboardPrefs,
        read: ImageRead.Ok,
        declared: String?,
        skipIfExists: Boolean = false,
    ) {
        val bytes = read.bytes
        if (skipIfExists && db.findIdByHash(ClipboardDb.imageHash(bytes)) != null) {
            Diagnostics.v(TAG, "catchUp: 图片已在历史中，跳过置顶")
            return
        }
        // 尺寸读不出（HEIC / AVIF 一类）**不再整条丢弃**：与「缩略图写失败仍存原图」同一降级口径
        // （BUG.md L-1228）—— 原字节照存，网格显示灰块，复制 / 保存 / 转移到图库都还能用。
        val size = ClipboardImageCodec.bounds(bytes)
        if (size == null) Diagnostics.w(TAG, "图片解不出尺寸，按原字节入库（网格显示灰块）")
        // 类型取三者之一（BUG.md L-1302 / L-1303）：字节判出来的（声明不可靠，含通配 `image/*`）
        // → 声明类型（具体 image/*）→ 兜底。判型与出库 / 交付共用同一个入口
        val mime = read.sniffedMime ?: declared ?: "image/png"
        ClipboardStore.saveImage(
            context = appContext,
            db = db,
            bytes = bytes,
            thumb = if (size != null) ClipboardImageCodec.thumbJpeg(bytes) else null,
            width = size?.get(0) ?: 0,
            height = size?.get(1) ?: 0,
            mime = mime,
            sourcePackage = resolveSourcePackage(),
        )
    }

    /**
     * 来源 APP。
     * 理想做法是读 ClipData 项的 contentDescription（API 33+ 部分 APP 写入来源包名），
     * 但该 API 在低版本不可用且不同 APP 写法不一，普通模式下系统剪贴板本身
     * 不携带可靠来源信息。这里保守返回本包名（历史条目来源标记为「本输入法」），
     * 来源追踪留待 Root 增强模式从 ClipboardService 层获取。
     */
    private fun resolveSourcePackage(): String = appContext.packageName

    private companion object {
        const val TAG = "ClipboardController"

        /** 空剪贴板的重试延时：等系统把 primaryClip 写完 */
        const val RETRY_DELAY_MS = 250L

        /** 第二次重试的追加延时（累计 750ms），两次都投在同一个 retryHandler 上 */
        const val RETRY_DELAY_2_MS = 500L

        /** 嗅探读取的头部字节数：16 够认出全部受支持魔数（ISO-BMFF 的 brand 在偏移 8） */
        internal const val SNIFF_HEAD_BYTES = 16

        /** 头部读取允许的连续空读次数：超过即判定流不可用（与 `readBounded` 同口径） */
        private const val MAX_EMPTY_READS = 64
    }
}

/**
 * 把一条剪贴板内容存进历史的纯逻辑（独立出来便于单测）。
 *
 * - 自动分类（URL / NUMBER / OTHER；隐私类内容绝不自动判定）
 * - 加密入库，并按数量上限裁剪
 *
 * 不做任何内容性质检测，不因内容特征跳过保存、加过期或删除；
 * 删除只来自用户主动删除、去重和容量上限裁剪最旧的非收藏记录。
 */
object ClipboardStore {

    private const val TAG = "ClipboardStore"

    /**
     * 取一条剪贴板条目正文的**结果**：失败必须能分层（BUG.md L-183）。
     *
     * 先前所有失败都返回 null ⇒ 调用方只能当成「剪贴板为空」：粘贴时连一句提示都给不出
     * （原先的「内容过大，未粘贴」也因此丢失），采集侧的日志也少了「为什么没入库」。
     */
    internal sealed interface ItemText {
        class Ok(val text: String) : ItemText

        /** MIME 明确是二进制，或未知 MIME 档解码结果像二进制（[looksLikeText] 判否） */
        object NotTextual : ItemText

        /** 超过单条上限（与入库 / 粘贴闸同源）—— 读入即止，不会整份读进来 */
        object TooLarge : ItemText

        /** 时间预算耗尽（见 [PASTE_READ_BUDGET_MS] / [COLLECT_READ_BUDGET_MS]） */
        object TimedOut : ItemText

        /** 打不开流 / 读失败 / 预算非法 */
        object Failed : ItemText
    }

    /**
     * 带预算读流，返回**带原因**的结果；[readTextWithBudget] 是它的兼容层。
     *
     * 语义与判据都没变（字节预算、连续空读上限、时间预算），只是把「为什么没拿到」带出来。
     * 超预算一律**不返回半截内容**（TooLarge 而非截断）。
     */
    internal fun readBounded(
        input: java.io.InputStream,
        budget: Int = MAX_ITEM_BYTES,
        maxEmptyReads: Int = MAX_EMPTY_READS,
        deadlineNanos: Long? = null,
    ): ItemText {
        if (budget <= 0) return ItemText.Failed
        val out = java.io.ByteArrayOutputStream(minOf(budget, 64 * 1024))
        val chunk = ByteArray(16 * 1024)
        var total = 0
        var empty = 0
        while (true) {
            // 时间预算：字节预算管不住慢 provider —— 读 256KB 也可能要几秒，
            // 那种情况必须放弃（BUG.md L-177）；两条读入预算由调用方按路径传入。
            // 局限（BUG.md L-185）：这里只在**循环顶部**检查，打断不了阻塞的单次 read()。
            if (deadlineNanos != null && System.nanoTime() >= deadlineNanos) return ItemText.TimedOut
            val n = runCatching { input.read(chunk) }.getOrNull() ?: return ItemText.Failed
            if (n < 0) break
            if (n == 0) {
                if (++empty > maxEmptyReads) return ItemText.Failed
                continue
            }
            empty = 0
            total += n
            if (total > budget) return ItemText.TooLarge
            out.write(chunk, 0, n)
        }
        return ItemText.Ok(String(out.toByteArray(), Charsets.UTF_8))
    }

    /** 兼容层：只要文本，失败一律 null（既有调用方与单测的口径） */
    internal fun readTextWithBudget(
        input: java.io.InputStream,
        budget: Int = MAX_ITEM_BYTES,
        maxEmptyReads: Int = MAX_EMPTY_READS,
        deadlineNanos: Long? = null,
    ): String? = (readBounded(input, budget, maxEmptyReads, deadlineNanos) as? ItemText.Ok)?.text

    /** 字节读取的结果（图片路径：失败必须能分层，与 [ItemText] 同款理由） */
    internal sealed interface BytesResult {
        class Ok(val bytes: ByteArray) : BytesResult

        /** 超过字节预算 —— 读入即止，不返回半截内容（与文本版同一口径） */
        object TooLarge : BytesResult

        /** 打不开流 / 读失败 / 预算非法 / 空内容 */
        object Failed : BytesResult
    }

    /**
     * 带预算把流读成**字节**（图片采集的唯一读入口）。
     *
     * 为什么不复用 [readBounded]：那个把结果按 UTF-8 解码成 `String`，二进制内容会被替换字符
     * 破坏。循环语义（字节预算、连续空读上限、超限即止）与文本版**逐条对齐**，两版放在一起改，
     * 避免两份循环漂移。
     */
    internal fun readBytesWithBudget(
        input: java.io.InputStream,
        budget: Int,
        maxEmptyReads: Int = MAX_EMPTY_READS,
    ): BytesResult {
        if (budget <= 0) return BytesResult.Failed
        val out = java.io.ByteArrayOutputStream(minOf(budget, 64 * 1024))
        val chunk = ByteArray(16 * 1024)
        var total = 0
        var empty = 0
        while (true) {
            val n = runCatching { input.read(chunk) }.getOrNull() ?: return BytesResult.Failed
            if (n < 0) break
            if (n == 0) {
                if (++empty > maxEmptyReads) return BytesResult.Failed
                continue
            }
            empty = 0
            total += n
            if (total > budget) return BytesResult.TooLarge
            out.write(chunk, 0, n)
        }
        val bytes = out.toByteArray()
        return if (bytes.isEmpty()) BytesResult.Failed else BytesResult.Ok(bytes)
    }

    /** 连续空读上限（非阻塞 provider 的兜底；本类不做重试，超限即放弃） */
    internal const val MAX_EMPTY_READS = 64

    /**
     * 粘贴路径的读入**时间**预算（毫秒）。
     *
     * 粘贴必须在主线程上拿到正文（`commitText` 要用当前的 InputConnection），所以这一路径不能像采集那样
     * 丢到后台线程：字节预算只能管住「读多少」，管不住「读多久」—— 一个慢 provider 的 256KB 也能拖出 ANR。
     * 取 200ms：真机本地 provider 读满 256KB 在几十毫秒量级，这个值只拦「明显不对劲」的情况（BUG.md L-177）。
     */
    internal const val PASTE_READ_BUDGET_MS = 200L

    /**
     * 采集路径的读入**时间**预算（毫秒）。
     *
     * 与粘贴的 200ms **口径不同，别照抄**：粘贴在主线程上等（`commitText` 要用当前 InputConnection），
     * 慢一点就是 ANR，所以必须紧；采集在后台短活池（`jinn-clipboard-io`，与面板首屏 / 粘贴查询 /
     * 入库共用同一条单线程队列），慢的代价是「排在我后面的任务一起等」，不是 ANR。
     * 取 2000ms 量级：宁可偶尔仍慢，不可把本地大文件判丢 —— 本文件刚把「复制文本文件」从图片
     * 分支救回文本路径（L-1550），预算收紧等于把那条修复又收回去。
     * 预算只在循环顶部检查，阻塞在单次 `read()` 上时打断不了（L-185 已记该局限）。
     */
    internal const val COLLECT_READ_BUDGET_MS = 2000L

    /** 新代码专用日志标签：本文件里已有两个对象各自的 TAG，这里不蹭它们的可见性 */
    private const val ITEM_TAG = "ClipboardItem"

    /** 明确算文本的应用类型（不在表里的走 [textualMime] 的「未知」档，试读后由 [looksLikeText] 兜底） */
    private val TEXTUAL_APP_MIMES = setOf(
        "application/json", "application/xml", "application/javascript", "application/x-javascript",
    )

    /** 明确算二进制的应用类型：连流都不开 */
    private val BINARY_APP_MIMES = setOf(
        "application/pdf", "application/zip", "application/gzip", "application/x-gzip",
        "application/octet-stream", "application/vnd.android.package-archive",
    )

    /**
     * MIME 是否文本（**三态**纯函数）：`true`=明确文本 / `false`=明确二进制 / `null`=未知（BUG.md L-178）。
     *
     * 为什么必须分三态：provider 常报通配类型（星号斜杠星号那种）或不给类型 —— 一律判死会**静默丢掉**本来能入库的文本
     * （旧实现只看「以 `text/` 开头」就是这个毛病）；一律放行又会把二进制解码成乱码入库。
     * 「未知」档允许试读，但结果要过 [looksLikeText]。
     */
    internal fun textualMime(type: String?): Boolean? {
        val t = type?.trim()?.lowercase(java.util.Locale.ROOT)?.substringBefore(';')?.trim() ?: return null
        if (t.isEmpty() || t == "*/*") return null
        if (t.startsWith("text/")) return true
        if (t in TEXTUAL_APP_MIMES || t.endsWith("+json") || t.endsWith("+xml")) return true
        if (t.startsWith("image/") || t.startsWith("video/") || t.startsWith("audio/")) return false
        if (t in BINARY_APP_MIMES) return false
        return null
    }

    /**
     * 解码结果**像不像文本**（纯函数）：给「未知 MIME」档做兜底。
     *
     * 判据只有两条，都能在二进制流上稳定命中：出现 NUL（文本里不该有），或替换字符 U+FFFD 占比 >1%
     * （UTF-8 解码把非法字节各解成一个 U+FFFD）。宁可少入库一条，也不要把乱码塞进面板。
     */
    internal fun looksLikeText(s: String): Boolean {
        if (s.isEmpty()) return true
        if (s.indexOf('\u0000') >= 0) return false
        val bad = s.count { it == '\uFFFD' }
        return bad * 100 <= s.length
    }

    /**
     * 取一条剪贴板条目的正文 —— **采集与粘贴共用**的唯一入口（BUG.md L-177 / L-178）。
     *
     * 判据顺序与 AOSP `ClipData.Item.coerceToText` 对齐：`text` → `htmlText` → `uri` → 其它（Intent 等）。
     * 只有 **URI 档**会打开流，所以只有它需要预算；前三档是内存拷贝，`coerceToText` 也照用。
     * [deadlineNanos] 由调用方按各自的读入预算传入，见 [PASTE_READ_BUDGET_MS] 与 [COLLECT_READ_BUDGET_MS]。
     */
    internal fun itemTextResult(
        item: android.content.ClipData.Item,
        context: android.content.Context,
        deadlineNanos: Long? = null,
    ): ItemText {
        item.text?.let { return ItemText.Ok(it.toString()) }
        item.htmlText?.let { return ItemText.Ok(it.toString()) }
        val uri = item.uri
        if (uri != null) return uriText(uri, context, deadlineNanos)
        val other = runCatching { item.coerceToText(context)?.toString() }.getOrNull()
            ?: return ItemText.Failed
        return ItemText.Ok(other)
    }

    /** URI 档：先问 MIME（明确二进制直接跳过），再带预算试读，最后过 [looksLikeText]（BUG.md L-178 / L-184） */
    private fun uriText(
        uri: android.net.Uri,
        context: android.content.Context,
        deadlineNanos: Long?,
    ): ItemText {
        val type = runCatching { context.contentResolver.getType(uri) }.onFailure {
            // 只记异常类名与 scheme：日志禁出正文（BUG.md L-179：原先这条路径一条日志都没有）
            Diagnostics.w(ITEM_TAG, "读剪贴板 URI 类型失败: ${it.javaClass.simpleName} scheme=${uri.scheme}")
        }.getOrNull()
        val textual = textualMime(type)
        if (textual == false) {
            Diagnostics.i(ITEM_TAG, "跳过非文本 URI 剪贴板条目（type=$type，未读流）")
            return ItemText.NotTextual
        }
        val read = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                readBounded(input, budget = ClipboardPrefs.of(context).effectiveMaxItemBytes().toInt(), deadlineNanos = deadlineNanos)
            }
        }.onFailure {
            Diagnostics.w(
                ITEM_TAG,
                "读剪贴板 URI 失败: ${it.javaClass.simpleName} scheme=${uri.scheme} authority=${uri.authority}",
            )
        }.getOrNull() ?: ItemText.Failed
        val text = (read as? ItemText.Ok)?.text ?: return read
        // L-184：**无条件**过一遍「像不像文本」—— 明确文本档也照样检查（provider 可能谎报 text/plain）。
        // 代价写清：真的 UTF-16 / GBK 文本会被丢弃（而不是存成乱码）；正解是按 charset 解码，见台账。
        if (!looksLikeText(text)) {
            Diagnostics.i(ITEM_TAG, "跳过疑似二进制的剪贴板条目（type=${type ?: "未知"}，解码含替换字符）")
            return ItemText.NotTextual
        }
        return ItemText.Ok(text)
    }

    /**
     * 单条上限（UTF-8 明文字节）：超过直接不入库，避免一条巨文本就把库撑到失控。
     *
     * 注意：本条按明文字节算，而总量预算（[ClipboardDb.DEFAULT_MAX_TOTAL_BYTES]）
     * 按库内密文体积算，两者单位不同，不要互相换算成同一个数。
     * 另：本条只拦采集（新复制的内容）；库里既有的超限行不会被它清理，只会被总量预算按最旧非收藏淘汰。
     */
    const val MAX_ITEM_BYTES = 256 * 1024

    /**
     * 单条解密的内存放大系数（实测值 + 余量）。
     *
     * 单条解密后常驻两份数据：库内密文串（base64 ≈ 明文 4/3）+ 解出的明文串。
     * 实测（一次性微基准，256KB 明文、ASCII/CJK/base64 三种样本）：密文串 349,564 B +
     * 明文串 262,144 B，合计 ÷ 明文 262,144 B = 2.33 倍，与「4/3 + 1」吻合。
     * 明文串按 UTF-8 字节计（JVM/ART 均为紧凑字符串，早先「按 UTF-16 翻倍」的假设不成立）；
     * 取 2.5 留约 7% 余量覆盖对象头与瞬时解码缓冲。
     */
    internal const val DECRYPT_ITEM_AMPLIFICATION = 2.5

    /**
     * 一次批量解密窗口的内存预算（字节）。
     *
     * 按当前参数：窗口 50 × 单条上限 256KB × 放大 2.5 ≈ 31.25MB（最坏情形：整窗口都顶到单条上限，
     * 实测常驻约 29.8MB）；常规内容远低于此。若日后放宽单条上限或调大窗口，
     * `ClipboardLimitsTest` 的护栏会先失败（预算 ÷ 单条上限 ÷ 2.5 ≈ 76.8 条窗口）。
     */
    const val DECRYPT_WINDOW_BUDGET_BYTES = 48L * 1024 * 1024

    /**
     * 面板单页条数的**硬上限**（也是页宽定义域的上界）。
     *
     * 取 75 的依据：`75 × 256KB × 2.5 ≈ 46.9MB ≤ 48MB 预算` —— 即「页宽取最大 + 单条上限
     * 保持默认 256KB」时窗口仍不越界。[effectiveItemLimitBytes] 用本常量（而非用户当前页宽）
     * 作分母反推单条上限：库里既有行是**写入当时**的页宽写进去的，分母若跟着当前页宽走，
     * 用户把页宽调大后旧行会一并进入更大窗口 ⇒ 峰值突破预算
     * （2026-10-06，L-996）。页宽 50 写入的 393KB 行，页宽调到上限 75 ⇒ 75 × 393KB × 2.5 ≈ 72MiB，
     * 同样过界。页宽现钳在 2..75、写侧也封顶 262KB，新行不会触发，历史行留观。
     */
    const val PANEL_PAGE_ITEMS_MAX = 75

    /**
     * 批量解密窗口的最坏内存估算（字节，纯函数）。
     *
     * 算法 = 窗口条数 × 单条上限 × [DECRYPT_ITEM_AMPLIFICATION]；
     * 调用处用「≤ [DECRYPT_WINDOW_BUDGET_BYTES]」锁住参数，避免调大窗口时静默抬高内存峰值。
     */
    fun decryptWindowPeakBytes(windowItems: Int, maxItemBytes: Int = MAX_ITEM_BYTES): Long {
        if (windowItems <= 0 || maxItemBytes <= 0) return 0L
        return (windowItems.toLong() * maxItemBytes.toLong() * DECRYPT_ITEM_AMPLIFICATION).toLong()
    }

    /**
     * 生效的单条上限（字节，纯函数）：用户想要的值再与解密窗反推的天花板取小。
     *
     * `天花板 = 预算 / 放大 / [PANEL_PAGE_ITEMS_MAX]`（48MB / 2.5 / 75 = 268,435B ≈ 262KB），
     * 于是 `页宽(≤75) × 单条(≤天花板) × 2.5 ≤ 预算` 对**任意**用户参数组合成立；
     * 默认 256KB 恰好落在天花板之下，默认行为不被压缩。
     *
     * 分母取常量而不取用户当前页宽，是为了让「先按小页宽写入、后调大页宽」的历史行
     * 也在窗口预算内（详见 [PANEL_PAGE_ITEMS_MAX]）。
     */
    fun effectiveItemLimitBytes(wantedBytes: Long): Long {
        if (wantedBytes <= 0) return 0L
        val ceiling = (DECRYPT_WINDOW_BUDGET_BYTES / DECRYPT_ITEM_AMPLIFICATION / PANEL_PAGE_ITEMS_MAX).toLong()
        return minOf(wantedBytes, ceiling)
    }

    /**
     * 单次解密窗口能容纳的**明文**字节预算（纯函数）。
     *
     * 峰值估算走的是「条数 × 单条上限」，而按条数限窗口的地方（如首屏连续填页）
     * 只能按**实际明文**记账，两者必须同源 —— 于是把 [DECRYPT_WINDOW_BUDGET_BYTES] 反推回明文侧：
     * `明文 ≤ 预算 / 放大系数`（48MB / 2.5 ≈ 19.2MB）时，`峰值 = 明文 × 放大系数 ≤ 预算` 必然成立。
     * 见 `ClipboardDb.FIRST_PAGE_MAX_PLAIN_BYTES`（BUG.md L-91）。
     */
    fun decryptWindowPlainBudgetBytes(): Long =
        (DECRYPT_WINDOW_BUDGET_BYTES / DECRYPT_ITEM_AMPLIFICATION).toLong()

    /**
     * 文本的 UTF-8 字节数是否超过 [limit]（纯函数，便于单测）。
     *
     * 先按字符数快筛：UTF-8 字节数恒 ≥ 字符数，字符数都超了就不必再编码，
     * 否则一个 20MB 的串先被复制成 27MB 字节数组，检查本身就成了内存风险。
     */
    fun exceedsItemLimit(text: String, limit: Int = MAX_ITEM_BYTES): Boolean {
        if (limit <= 0) return false
        if (text.length > limit) return true
        // 第二道快筛（MEM-28③）：UTF-8 每字符最多 3 字节（BMP 之外是代理对，折算 2 字节/字符）
        // ⇒ 3×字符数 ≤ 上限时字节数必然也在上限内，连编码都不必做；
        // 只有落在 (上限/3, 上限] 区间的文本才真去编码（那一次是必须付的）。
        if (text.length.toLong() * 3L <= limit.toLong()) return false
        return text.toByteArray(Charsets.UTF_8).size > limit
    }

    /**
     * 搜索结果驻留上限（条数）。
     *
     * 搜索是「分块扫描 + 命中即累积」：`SEARCH_WINDOW_ITEMS` 只约束单次解密窗口，
     * 命中集合却跨全表增长，且每次发布还要再复制一份列表。命中「a」「的」这类
     * 高频词时集合会吃掉整库的明文字节，直接违背 [DECRYPT_WINDOW_BUDGET_BYTES]
     * 那条内存护栏。给集合本身也设上限，超了就停止累积。
     */
    const val MAX_SEARCH_RESULTS = 200

    /**
     * 搜索结果驻留的明文字节预算。
     *
     * 取 [DECRYPT_WINDOW_BUDGET_BYTES] 的一半：解密窗口是瞬时的，命中集合要一直
     * 活到用户改关键词，留一半给窗口与 UI 周转。
     */
    const val SEARCH_RETAIN_BUDGET_BYTES = DECRYPT_WINDOW_BUDGET_BYTES / 2

    /**
     * 文本的 UTF-8 字节数（纯函数）。
     *
     * 驻留/容量这类预算都按 UTF-8 字节算，而 `String.length` 是 UTF-16 字符数：
     * 中文 1 字符在 UTF-8 下占 3 字节，拿长度当字节会把预算低估到 1/3，护栏形同虚设。
     * 这里与 [exceedsItemLimit] 保持一致。
     */
    fun utf8ByteSize(text: String): Long {
        // 全 ASCII 时 UTF-8 字节数恰等于码元数，直接返回即可，省掉整条 byte[] 分配；
        // 只要出现一个非 ASCII 码元就交回原编码口径（含孤立代理的 REPLACE 行为），逐码元等价不变。
        var i = 0
        while (i < text.length) {
            if (text[i].code >= 0x80) return text.toByteArray(Charsets.UTF_8).size.toLong()
            i++
        }
        return text.length.toLong()
    }

    /** 单次粘贴允许的「最长不可断片段」（UTF-8 字节）。L-1474：32KB 是起爆点下沿，非保守余量。 */
    const val PASTE_MAX_UNBREAKABLE_RUN_BYTES = 32 * 1024

    /**
     * 该码点能否给宿主提供换行机会。只计入 medium.md:157 实测过的两类：空白、基本区 CJK 表意文字逐字可断。
     * 补充平面（0x20000+）无实测、且区间含大量未分配码位，按拒收型「宁多拦」不计可断；
     * ASCII 标点 / 全角 / emoji 同样不计 —— 把「宿主未必能断」的字符算可断会造成漏拦。
     */
    private fun isBreakOpportunity(cp: Int): Boolean {
        if (Character.isWhitespace(cp)) return true
        return cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF
    }

    /**
     * 文本里是否存在 > [limit] 字节的连续不可断片段（纯 JVM 纯函数，可单测直调）。
     * 与 [exceedsItemLimit] 同源按 UTF-8 字节算：3×码元数是字节数上界，
     * 故 3×length ≤ limit ⇒ 最长片段必 ≤ limit，O(1) 快筛；否则逐码点一趟 O(n) 早停，
     * 遇可断点清零、累计 > limit 立即 true。零分配、不复制串。
     */
    fun exceedsUnbreakableRun(text: String, limit: Int = PASTE_MAX_UNBREAKABLE_RUN_BYTES): Boolean {
        if (limit <= 0) return false
        if (text.length.toLong() * 3L <= limit.toLong()) return false
        var run = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isBreakOpportunity(cp)) {
                run = 0
            } else {
                run += when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (run > limit) return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * 搜索结果是否该停止累积（纯函数，便于单测）。
     *
     * 条数与累计明文字节任一触顶即停：只限条数挡不住 200 条 256KB 的巨文本，
     * 只限字节又会让大量短条目把 UI 列表撑爆。
     */
    fun searchRetainLimitReached(
        matches: Int,
        retainedBytes: Long,
        maxResults: Int = MAX_SEARCH_RESULTS,
        maxBytes: Long = SEARCH_RETAIN_BUDGET_BYTES,
    ): Boolean = matches >= maxResults || retainedBytes >= maxBytes

    /**
     * 保存流程。返回保存的条目 id，未保存返回 null。
     *
     * 单条入库口径：插入成功后按 [maxItems] 与体积上限裁一次（BUG.md L-1226）。
     * 文件导入不走这里 —— 它按块提交、在块外裁（[saveChunk] / BUG.md L-1536）。
     * @param sourceAppName 来源应用名（显示用，为空则按包名推断）
     */
    fun save(
        context: Context,
        db: ClipboardDb,
        text: String,
        sourcePackage: String,
        sourceAppName: String = "",
        maxItems: Int = readMaxItems(context),
    ): Long? {
        // 单条体积上限：超出即丢弃（不截断，半截内容比不记更糟）
        if (exceedsItemLimit(text, ClipboardPrefs.of(context).effectiveMaxItemBytes().toInt())) {
            Diagnostics.w(TAG, "超单条上限，不入库: len=${text.length}")
            return null
        }
        val appName = sourceAppName.ifBlank { guessAppName(context, sourcePackage) }
        // 自动分类（URL / NUMBER / OTHER）下沉到 `ClipboardDb.upsert` 的**插入分支**（MEM-28①）：
        // 这是每次复制都走的路径，而判重命中（重复复制，最常见）用不到新分类 —— 库里那一行的值
        // 就是同一段内容的分类结果（纯函数）。隐私分类绝不自动判断的口径不变。
        val id = db.upsert(
            text, "text", sourcePackage, appName, maxItems,
        )
        // 日志必须写在入库之后：upsert 返回 -1 表示加密/写库失败（`ClipboardDb.upsert`），
        // 先记「已保存」会把失败伪装成成功，排查时结论正好相反
        if (id > 0) {
            // MEM-14d：成功分支降为 V —— 这是「每次复制一条」的事件（连打测试时几十条/分钟），
            // 用 i 级会逐条落盘并随诊断包外传；失败分支保持 W（那才是要查的事）
            Diagnostics.v(TAG, "save: 已保存 #$id len=${text.length}")
        } else {
            Diagnostics.w(TAG, "save: 入库失败，内容未保存 len=${text.length}")
        }
        return id
    }

    /**
     * 成批保存（文件导入专用，BUG.md L-1536）：一块行合成**一次提交**。
     *
     * 与 [save] 的分工：单条闸（[exceedsItemLimit]）逐条先判、判据同源；判定通过的行整块交给
     * [ClipboardDb.upsertImportChunk]，加密 / 分类 / 判重 / 置顶 / 坏行自愈 / 幽灵 id 兜底
     * 全部仍在库里那条路径上逐条发生。逐条 V 日志一并省掉（导入侧只留一条汇总 I），
     * 失败分支的 W 仍然逐条打 —— 那才是要查的事。
     *
     * @return 与 [texts] **同序**的成功标记（超单条上限 / 写库失败为 false）
     */
    fun saveChunk(
        context: Context,
        db: ClipboardDb,
        texts: List<String>,
        sourcePackage: String,
        sourceAppName: String = "",
    ): BooleanArray {
        val ok = BooleanArray(texts.size)
        if (texts.isEmpty()) return ok
        // 单条体积上限：超出即丢弃（不截断，半截内容比不记更糟）。判据与 [save] 同源
        val limit = ClipboardPrefs.of(context).effectiveMaxItemBytes().toInt()
        val appName = sourceAppName.ifBlank { guessAppName(context, sourcePackage) }
        val indexes = ArrayList<Int>(texts.size)
        val accepted = ArrayList<String>(texts.size)
        for (i in texts.indices) {
            if (exceedsItemLimit(texts[i], limit)) {
                Diagnostics.w(TAG, "超单条上限，不入库: len=${texts[i].length}")
                continue
            }
            indexes.add(i)
            accepted.add(texts[i])
        }
        if (accepted.isEmpty()) return ok
        val ids = db.upsertImportChunk(accepted, sourcePackage, appName)
        for (j in accepted.indices) {
            if (j < ids.size && ids[j] > 0) {
                ok[indexes[j]] = true
            } else {
                Diagnostics.w(TAG, "saveChunk: 入库失败，内容未保存 len=${accepted[j].length}")
            }
        }
        return ok
    }

    /**
     * 图片保存流程（采集侧唯一入口，与 [save] 并列）。
     *
     * 顺序：加密原图与缩略图 → 写文件（同 hash 覆盖写 = 自愈）→ 入库 → 收尾 GC。
     * 失败清理：原图写盘 / 占位密文 / 入库任一步失败则返回 null，但只在新建行时删已写文件
     * （既有同 hash 行必须保留文件，删了会让它指向的文件失效）；缩略图写盘失败不致命，只留 W 日志、照常入库。
     * 原则是宁可这张图没入库，也不留一条指向缺失文件的行（那样的行会长期占序号与额度、点开必然失败）。
     * 异常一律不外抛（长活池线程不能崩）。
     *
     * @param thumb 缩略图 JPEG 字节；生成失败传 null（仍保存原图，网格里显示灰块）
     * @return 条目 id；未入库返回 null
     */
    fun saveImage(
        context: Context,
        db: ClipboardDb,
        bytes: ByteArray,
        thumb: ByteArray?,
        width: Int,
        height: Int,
        mime: String,
        sourcePackage: String,
        sourceAppName: String = "",
        logPerItem: Boolean = true,
    ): Long? {
        if (bytes.isEmpty()) return null
        val hash = ClipboardDb.imageHash(bytes)
        // 是否已存在同内容行：决定失败清理要不要删文件（见下面各失败分支的注释）
        val existingRow = db.findIdByHash(hash) != null
        // 在途登记（BUG.md L-1249）：从写盘到插行之间文件不在库里，回收若只按「修改时间是否落在
        // 保护窗内」判断，20MB 级图片的加密写盘一旦超过窗口，另一条入库路径触发的 gc 就会把
        // 「已写好、还没插行」的密文当孤儿删掉（rename 失败整图丢失，或行指向已删文件、点开只有灰块）。
        // 登记后 gc 的保留集直接含它，不再靠时间猜。写盘流程任何出口（成功 / 各失败分支）都注销。
        ClipboardImageFiles.beginWrite(hash)
        try {
            val enc = ClipboardCrypto.encryptBytes(bytes) ?: run {
                Diagnostics.w(TAG, "图片加密失败，未入库 ${hashTag(hash)}")
                return null
            }
            if (!ClipboardImageFiles.writeAtomic(ClipboardImageFiles.encFile(context, hash), enc)) {
                Diagnostics.w(TAG, "原图写盘失败，未入库 ${hashTag(hash)}")
                return null
            }
            if (thumb != null) {
                val encThumb = ClipboardCrypto.encryptBytes(thumb)
                val written = encThumb != null &&
                    ClipboardImageFiles.writeAtomic(ClipboardImageFiles.thumbFile(context, hash), encThumb)
                // 缩略图失败不致命（网格灰块、粘贴不受影响），但必须留痕：否则「为什么这张没有预览」无从查
                if (!written) Diagnostics.w(TAG, "缩略图写盘失败（原图不受影响）${hashTag(hash)}")
            }
            val placeholder = ClipboardCrypto.encrypt(hash) ?: run {
                // 同 upsertImage 失败分支：既有行不删文件（内容相同、文件已写好，
                // 删掉会让已入库那张图彻底失效），只有新建行才回收。
                if (!existingRow) ClipboardImageFiles.deleteFor(context, hash)
                Diagnostics.w(TAG, "占位密文加密失败，未入库 ${hashTag(hash)}")
                return null
            }
            val appName = sourceAppName.ifBlank { guessAppName(context, sourcePackage) }
            val id = db.upsertImage(
                hash = hash,
                placeholder = placeholder,
                imageBytes = bytes.size.toLong(),
                width = width,
                height = height,
                mime = mime,
                sourcePackage = sourcePackage,
                sourceAppName = appName,
            )
            if (id <= 0) {
                if (existingRow) {
                    Diagnostics.w(TAG, "图片入库失败：既有行未更新，保留原文件 ${hashTag(hash)}")
                } else {
                    Diagnostics.w(TAG, "图片入库失败：行未写入，已清理文件 ${hashTag(hash)}")
                    ClipboardImageFiles.deleteFor(context, hash)
                }
                return null
            }
            // 入库成功后再收孤儿（同线程、行已在库；在途集合与保护窗一起兜住其它线程的写入）
            ClipboardImageFiles.gc(context, db)
            if (logPerItem) {
                // 只记维度（尺寸 / 体积 / 哈希前 12 位），不记 URI、路径与内容
                Diagnostics.i(TAG, "saveImage: 已保存 #$id ${width}x$height ${bytes.size / 1024}KB ${hashTag(hash)}")
            }
            return id
        } finally {
            ClipboardImageFiles.endWrite(hash)
        }
    }

    /** 日志用的哈希标记：只取前缀（不可逆、无隐私；避免整串刷屏） */
    private fun hashTag(hash: String): String = "hash=${hash.take(12)}"

    private fun readMaxItems(context: Context): Int =
        ClipboardPrefs.of(context).maxItems

    /**
 * 来源应用名的进程内缓存（MEM-28②）。
 *
 * `getApplicationInfo` 是一次**跨进程查询**，而连续复制往往来自同一个应用（浏览器里连着复制几段链接）。
 * 标签只在应用安装 / 改名时才变，进程重启即失效，够用。容量给 8：来源包只有个位数（前台应用们），
 * 超了就不再记新的 —— 宁可不缓存，也不为 8 个字符串引入淘汰逻辑。
 */
private val appNameMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

/** [appNameMemo] 的容量上限 */
private const val APP_NAME_MEMO_MAX = 8

private fun guessAppName(context: Context, pkg: String): String {
        appNameMemo[pkg]?.let { return it }
        val name = runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString()
        }.getOrElse { pkg.substringAfterLast('.') }
        if (appNameMemo.size < APP_NAME_MEMO_MAX) appNameMemo[pkg] = name
        return name
    }
}
