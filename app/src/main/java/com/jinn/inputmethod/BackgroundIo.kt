package com.jinn.inputmethod

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 剪贴板统一的后台 IO 调度器：交互短活与秒级长活分在两条独立队列，主线程不阻塞。
 *
 * - 每条队列各自单线程 FIFO：短活串行执行查询 / AES-GCM 解密 / 剪贴板保存，
 *   省去零散 `Thread{}.start()` 的调度与内存开销；长活另开一条线程（见 [longExec]）
 * - 短活用默认优先级（交互要快），长活降后台优先级（不与前台输入抢 CPU）
 * - 主线程只负责提交任务，结果在回调里更新 UI 快照
 * - 任务抛出的异常一律记录（[wrapped]）：静默吞掉会让「剪贴板没保存」「搜索没结果」
 *   这类问题在日志里完全不留痕迹，事后无从查起
 *
 * 两个池各自串行：一个任务卡住只拖住所在队列。长任务别投短活池（契约 C-1，见 [runLong]）。
 */
object BackgroundIo {

    private const val TAG = "BackgroundIo"

    /** 交互短活池：单线程 FIFO、默认优先级、守护线程；只投毫秒级活，长活走 [longExec]。 */
    private val exec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jinn-clipboard-io").apply { isDaemon = true }
    }

    /**
     * 长活池（跨批契约 C-1）：图片整份拷贝 / 草稿分块 / SAF 列目录这类**秒级**任务。
     *
     * 与 [exec] 分开的理由：单线程队列是 FIFO，一个几秒的大活排在前头，后面的交互短活
     * （剪贴板保存、面板首屏查询）就要一起等 —— 用户看到的是「复制了没反应、面板白屏」。
     * 长活另开一条线程后，短活队列不再被长活推后。
     *
     * 三条约束：
     *  - **单线程**：投进来的任务仍按提交顺序串行（草稿分块靠这一点保序，不能换多线程池）；
     *  - **后台优先级**：长活不该与前台输入抢 CPU（与 [exec] 不同，[exec] 跑的是交互短活，
     *    降优先级等于把延迟推给用户）；
     *  - 守护线程：随进程退出，不需要显式 shutdown。
     */
    private val longExec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        // ⚠ 优先级必须在线程体**里**设（与 `GalleryPanelView` 的缩略图池同款）：线程工厂是在
        // **提交方线程**上被调用的，`Process.setThreadPriority` 改的又是调用线程本身 ——
        // 写成 `Thread(r).apply { setThreadPriority(...) }` 会把首次提交长活的那个线程
        // （通常是主线程）降成后台优先级，而新建线程照旧是默认优先级，两条都落空。
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "jinn-long-io").apply { isDaemon = true }
    }

    /** 交互短活入口：投默认优先级的短活池，只收毫秒级任务（长活走 [runLong]）。调度器关闭/拒绝时不抛异常，但要留痕（[rejected]）。 */
    fun run(task: () -> Unit) {
        try {
            exec.execute(wrapped(task))
        } catch (e: RejectedExecutionException) {
            rejected("short", e)
        }
    }

    /**
     * 提交一个**秒级长任务**（契约 C-1，见 [longExec] 注释）。
     *
     * 投这里的活：图片整份拷贝、草稿分块写入、SAF 列目录、凭据清理的全表解密
     * （`ClipboardDb.deleteByCleanedPlaintexts`，BUG.md L-1423）。
     *
     * 判据是**耗时**，不是「碰不碰 DB / 解不解密」：几秒级的全表逐行解密算长活，
     * 单条查询、保存、面板首屏这类毫秒级交互短活仍走 [run] —— 「哪些算长活」写错会把
     * 同一类活拆到两条队列上互相等。
     */
    fun runLong(task: () -> Unit) {
        try {
            longExec.execute(wrapped(task))
        } catch (e: RejectedExecutionException) {
            rejected("long", e)
        }
    }

    /**
     * 等两条队列把手上的活干完（[timeoutMs] 上限），返回是否都排空。
     *
     * 用途只有一处：`ImeRestart` 杀进程之前 —— `SharedPreferences.flush()` / 台账 flush
     * 只保证「已受理的写入完成」，管不到还排在这两条池里的剪贴板落库与图片压缩。
     *
     * ⚠ 两条禁忌：**不得从池内调用**（自己等自己必然等到超时）；不得在主线程调用
     * （长活池可能正压一张大图，单张上限默认 20MB、最高 50MB，最多卡满 [timeoutMs]）。
     */
    fun flush(timeoutMs: Long = 2_000L): Boolean {
        val latch = java.util.concurrent.CountDownLatch(2)
        this.run { latch.countDown() }
        this.runLong { latch.countDown() }
        return try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * 提交被拒时的统一出口（BUG.md L-1272）：池关闭后提交属正常路径，但不能无声无息 ——
     * 任务整份丢失、日志里查不到 ⇒ 表现为「这次操作像没发生过」（一次裁剪 / 一次刷新没跑），
     * 而 `loading` 一类只在回调里复位的标志还会永久卡在「进行中」，后续同类操作全被拦。
     */
    private fun rejected(pool: String, e: RejectedExecutionException) {
        Diagnostics.w(TAG, "后台任务被拒（$pool 池），已丢弃: ${e.javaClass.simpleName}")
    }

    /**
     * 统一的后台线程入口（契约 C-4）：建线程 + 命名 + 后台优先级 + 守护。
     *
     * 解决两个既有问题：裸 `Thread { }` 没有名字，诊断行头的 `[Thread-n]` 无法对应到功能；
     * `setThreadPriority` 在 19 处各写一遍两行，漏一处就变成与输入抢 CPU。
     * **不强制**迁移既有线程（按批次归属慢慢来），新线程一律走这里。
     *
     * 异常处理与 [run] 同口径：记一条 E 级日志，不让异常落到未捕获处理器。
     */
    fun backgroundThread(name: String, block: () -> Unit) {
        Thread(
            {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                wrapped(block).invoke()
            },
            name,
        ).apply { isDaemon = true }.start()
    }

    /**
     * 统一的异常兜底：只记一条 E 级日志，不外抛，也不落到未捕获处理器。
     * 静默吞掉会让问题在日志里查无实据，故异常一律记录（[Diagnostics]）。
     */
    private fun wrapped(task: () -> Unit): () -> Unit = {
        runCatching(task).onFailure {
            Diagnostics.e(TAG, "后台任务异常: ${it.javaClass.simpleName} ${it.message}", it)
        }
    }
}
