package com.jinn.inputmethod

/**
 * 词库二进制索引（只读）。
 *
 * 旧的形态是「xz 文本 + 百万级 HashMap」，每次启动都要解压、逐行解析、建哈希表
 * （实测基础包 6~10.7s、进程 PSS 305MB）。改索引后解析和建表都挪到构建期
 * （`tools/dict_builder/build_dict_index.py`），运行时只解压字节、把长度数组还原成偏移，
 * 查询用二分查找按字节比较，命中才解码成 String，不再需要哈希容器。
 *
 * 格式（小端，v2：长度数组，见构建脚本）
 * ```
 * magic "JNIH" | version u16=2 | keyCount u32 | keysLen u32 | wordsLen u32 | reserved | srcDigest u64
 * keysBlob    : 全部键按字典序串联的 UTF-8 字节
 * keyLengths  : u8  × keyCount        （键都是拼音，≤255 字节）
 * wordsBlob   : 每个键的词表（`词1|词2|...`，顺序即词频序）
 * wordLengths : u16 × keyCount
 * ```
 * v1 用 u32 偏移表（两张表共 4.83MB），v2 换成长度数组（0.60MB + 1.21MB）：
 * 原始体积 17.3MB → 14.4MB、xz 5.04MB → 4.48MB，解压耗时随之下降。
 * 读取时把长度数组还原成前缀和（IntArray），运行时结构与 v1 一致。
 * 键区与词区共用同一个 `bytes` 数组，切片为绝对下标，不额外复制数据。
 *
 * 读取一律走 [java.nio.ByteBuffer]，两种承载：APK 里的索引先解 xz 再 `wrap`；
 * 设备端的 `.idx` 缓存用 [ofMapped] 直接映射（零拷贝，页可被内核回收，省下几十 MB 私有堆）。
 * 两者共用同一套偏移/二分/解码逻辑，行为一致由 `IndexMappedParityTest` 对拍。
 *
 * 线程安全：构造完成后完全不可变，可被多线程并发读取（IME 主线程查询 + 后台 merge 各读各的）。
 */
internal class PhraseIndex private constructor(
    private val buf: java.nio.ByteBuffer,
    private val keyCount: Int,
    private val keysStart: Int,
    private val wordsStart: Int,
    private val keyOffsets: IntArray,
    private val wordOffsets: IntArray,
    private val wordBaseOffsets: IntArray? = null,
    private val freqsStart: Int = -1,
) {

    /** 键数（诊断用） */
    val size: Int get() = keyCount

    /**
     * 头部记录的来源摘要（64 位）。
     *
     * · APK 内置索引：构建脚本写入的「源文本 FNV-1a」；
     * · 设备端为可选包构建的索引：写入「源文件 length:mtime 的 FNV-1a」，
     *   加载时与磁盘上源文件的实际值比对，不一致就重建（见 [stampOfFile]）。
     */
    val sourceStamp: Long get() = stampOf(buf, 22)

    /** 是否携带构建期写入的 u8 相对词频表（L-1484 / L-1485） */
    fun hasFreqs(): Boolean = freqsStart >= 0

    /** 查询 (key, word) 在词库中的 u8 相对词频（1..255）；无词频表或未命中返回 0 */
    fun freqOfWord(key: String, word: String): Int {
        if (freqsStart < 0 || wordBaseOffsets == null) return 0
        val i = indexOf(key) ?: return 0
        val wb = word.toByteArray(Charsets.UTF_8)
        val from = wordsStart + wordOffsets[i]
        val to = wordsStart + wordOffsets[i + 1]
        var segStart = from
        var ordinal = 0
        for (p in from until to) {
            if (buf.get(p) == SEP) {
                if (p - segStart == wb.size && regionEquals(buf, segStart, wb)) {
                    return buf.get(freqsStart + wordBaseOffsets[i] + ordinal).toInt() and 0xFF
                }
                segStart = p + 1
                ordinal++
            }
        }
        if (segStart < to && to - segStart == wb.size && regionEquals(buf, segStart, wb)) {
            return buf.get(freqsStart + wordBaseOffsets[i] + ordinal).toInt() and 0xFF
        }
        return 0
    }

    /**
     * 在词区区间内收集「以 [wordBytes] 开头且更长」的后缀及其 u8 词频（L-1484）。
     * 无词频表时 freq 传 0。
     */
    fun collectLongerSuffixesWithFreq(
        keyIndex: Int,
        wordsFrom: Int,
        wordsTo: Int,
        wordBytes: ByteArray,
        onMatch: (suffix: String, freq: Int) -> Unit,
    ): Int {
        var added = 0
        var segStart = wordsFrom
        var ordinal = 0
        val baseIdx = if (freqsStart >= 0 && wordBaseOffsets != null) wordBaseOffsets[keyIndex] else -1
        for (p in wordsFrom until wordsTo) {
            if (buf.get(p) == SEP) {
                val len = p - segStart
                if (len > wordBytes.size && regionEquals(buf, segStart, wordBytes)) {
                    val freq = if (baseIdx >= 0) buf.get(freqsStart + baseIdx + ordinal).toInt() and 0xFF else 0
                    onMatch(decode(segStart + wordBytes.size, len - wordBytes.size), freq)
                    added++
                }
                segStart = p + 1
                ordinal++
            }
        }
        if (segStart < wordsTo) {
            val len = wordsTo - segStart
            if (len > wordBytes.size && regionEquals(buf, segStart, wordBytes)) {
                val freq = if (baseIdx >= 0) buf.get(freqsStart + baseIdx + ordinal).toInt() and 0xFF else 0
                onMatch(decode(segStart + wordBytes.size, len - wordBytes.size), freq)
                added++
            }
        }
        return added
    }

    /** 第 [i] 个键（字典序）；越界返回 null。仅诊断/测试用，热路径不要调用 */
    fun keyAt(i: Int): String? = if (i in 0 until keyCount) {
        val from = keysStart + keyOffsets[i]
        decode(from, keyOffsets[i + 1] - keyOffsets[i])
    } else null

    /**
     * 精确查键，返回词表；键不存在返回 null。
     *
     * 词表是按需解码的：命中后逐个切词，未命中零分配（二分只比较字节）。
     */
    fun wordsFor(key: String): Array<String>? {
        val i = indexOf(key) ?: return null
        val from = wordsStart + wordOffsets[i]
        val to = wordsStart + wordOffsets[i + 1]
        val out = ArrayList<String>(4)
        var segStart = from
        for (p in from until to) {
            if (buf.get(p) == SEP) {
                out.add(decode(segStart, p - segStart))
                segStart = p + 1
            }
        }
        if (segStart < to) out.add(decode(segStart, to - segStart))
        return out.toTypedArray()
    }

    /**
     * 前缀扫描：返回以 [prefix] 开头的键（字典序）。
     *
     * 供智能预测使用（旧实现遍历 `sortedPhraseKeys`，那是一份 60 万个 String 的快照，
     * 仅这一项就占几十 MB；索引版直接在键区字节上二分 + 顺序扫，不再持有键字符串）。
     *
     * 注意它会把命中的键全部实例化：短前缀代价不小（实测 `"ni"` → 6185 个 String / 2.18ms），
     * 调用方要自带上限（见 [PinyinEngine.predict] 的提前退出）。真要无条件全量扫描，
     * 用下面那个不建 String 的区间接口。
     */
    fun keysWithPrefix(prefix: String): List<String> {
        if (prefix.isEmpty() || keyCount == 0) return emptyList()
        val p = prefix.toByteArray(Charsets.UTF_8)
        var lo = lowerBound(p)
        val out = ArrayList<String>(8)
        while (lo < keyCount) {
            val from = keysStart + keyOffsets[lo]
            val to = keysStart + keyOffsets[lo + 1]
            if (!startsWith(buf, from, to, p)) break
            out.add(decode(from, to - from))
            lo++
        }
        return out
    }

    /**
     * 前缀区间枚举（吸收 librime `Prism::ExpandSearch` 的 `Match(value, length)` 设计）：
     * 只回调 `(键字节长度, 词区起止)`，不实例化键字符串。
     *
     * 与 [keysWithPrefix] 的差别在短前缀下非常明显：实测 `"ni"` 有 6185 个键，
     * 旧写法会一次性建出 6185 个 String（2.18ms）；这里调用方可以直接用字节长度判断，
     * 只在真正需要时才解码（见 [collectLongerSuffixes]，只解码命中的后缀）。
     *
     * @param action 返回 false 表示提前结束扫描（调用方自带上限）
     */
    fun forEachRangeWithPrefix(
        prefix: String,
        action: (keyIndex: Int, keyByteLen: Int, wordsFrom: Int, wordsTo: Int) -> Boolean,
    ) {
        if (prefix.isEmpty() || keyCount == 0) return
        val p = prefix.toByteArray(Charsets.UTF_8)
        var lo = lowerBound(p)
        while (lo < keyCount) {
            val from = keysStart + keyOffsets[lo]
            val to = keysStart + keyOffsets[lo + 1]
            if (!startsWith(buf, from, to, p)) break
            val cont = action(lo, to - from, wordsStart + wordOffsets[lo], wordsStart + wordOffsets[lo + 1])
            if (!cont) return
            lo++
        }
    }

    /**
     * 在词区区间内，把「以 [wordBytes] 开头且更长」的词后缀追加进 [out]，返回新增个数。
     *
     * 前缀判断走字节级比较（`regionEquals`）：未命中零分配，命中者也只解码后缀，
     * 不做 `substring` 之前的整词解码。
     */
    fun collectLongerSuffixes(
        wordsFrom: Int,
        wordsTo: Int,
        wordBytes: ByteArray,
        out: MutableCollection<String>,
    ): Int {
        var added = 0
        var segStart = wordsFrom
        for (p in wordsFrom until wordsTo) {
            if (buf.get(p) == SEP) {
                added += addSuffixIfLonger(segStart, p - segStart, wordBytes, out)
                segStart = p + 1
            }
        }
        if (segStart < wordsTo) {
            added += addSuffixIfLonger(segStart, wordsTo - segStart, wordBytes, out)
        }
        return added
    }

    private fun addSuffixIfLonger(
        from: Int,
        len: Int,
        wordBytes: ByteArray,
        out: MutableCollection<String>,
    ): Int {
        if (len <= wordBytes.size) return 0
        if (!regionEquals(buf, from, wordBytes)) return 0
        out.add(decode(from + wordBytes.size, len - wordBytes.size))
        return 1
    }

    private fun indexOf(key: String): Int? {
        if (keyCount == 0) return null
        val p = key.toByteArray(Charsets.UTF_8)
        val i = lowerBound(p)
        if (i >= keyCount) return null
        val from = keysStart + keyOffsets[i]
        val to = keysStart + keyOffsets[i + 1]
        return if (to - from == p.size && regionEquals(buf, from, p)) i else null
    }

    /** 二分：第一个 >= [p] 的键下标 */
    private fun lowerBound(p: ByteArray): Int {
        var lo = 0
        var hi = keyCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val from = keysStart + keyOffsets[mid]
            val to = keysStart + keyOffsets[mid + 1]
            if (compare(buf, from, to, p) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /**
     * 按绝对下标解码 [len] 个字节为 String。
     *
     * 堆内承载走 `String(array, offset, len)`（零额外拷贝）；映射承载没有数组可借，
     * 退化为逐字节拷进小数组，只有命中后才会调用，未命中路径零分配。
     */
    private fun decode(from: Int, len: Int): String {
        val arr = heapArray
        if (arr != null) return String(arr, from, len, Charsets.UTF_8)
        val tmp = ByteArray(len)
        for (i in 0 until len) tmp[i] = buf.get(from + i)
        return String(tmp, Charsets.UTF_8)
    }

    /** 堆内承载时的底层数组（映射承载返回 null） */
    private val heapArray: ByteArray? = if (buf.hasArray()) buf.array() else null

    internal companion object {
        /** 从索引字节构造（堆内承载）；结构不自洽返回 null（调用方回退，不影响可用性） */
        fun of(bytes: ByteArray): PhraseIndex? = parse(java.nio.ByteBuffer.wrap(bytes))

        /**
         * 内存映射构造（吸收 librime `Prism : MappedFile`）：设备端 `.idx` 缓存首选。
         *
         * 失败（文件缺失/截断/平台不支持）返回 null → 调用方回退到 [of] + `readBytes()`。
         * 映射的生命周期与本对象一致：只要索引还在用，缓冲区就不会被回收/关闭。
         * 映射期间不要覆盖该文件（截断会让映射读到空洞，Linux 上甚至 SIGBUS），
         * 重写缓存必须「写临时文件 + 原子改名」（见 PinyinEngine.writeIndexCacheAtomically）。
         */
        fun ofMapped(file: java.io.File): PhraseIndex? = runCatching {
            if (!file.isFile) return null
            val raf = java.io.RandomAccessFile(file, "r")
            try {
                val ch = raf.channel
                val size = ch.size()
                if (size <= 0 || size > Int.MAX_VALUE) return null
                val mapped = ch.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, size)
                parse(mapped)
            } finally {
                // 关掉 fd 不影响已建立的映射（Linux/Android 语义），但必须关，避免 fd 泄漏
                raf.close()
            }
        }.getOrNull()

        /** 源文本摘要（与构建脚本 `build_dict_index.py` 的 FNV-1a 64 同算法） */
        fun stampOfText(text: String): Long = fnv1a64(text.toByteArray(Charsets.UTF_8))

        /**
     * 磁盘上的索引缓存是否**跟得上**某个源文件（判据与加载路径同一句，见 [stampOfFile]）。
     *
     * 词库页用它显示「索引已就绪 / 未就绪」：装了包但没生效，原先只有 logcat 能看出来
     * （BUG.md L-155）。任何一步不成立都算「没跟上」：缓存不在、映射失败、stamp 不相等。
     */
    internal fun cacheMatchesSource(cache: java.io.File?, src: java.io.File): Boolean =
        cache != null && mappedSourceStamp(cache) == stampOfFile(src.length(), src.lastModified())

    /**
     * 只读索引缓存**头部**的来源摘要（不解析键区 / 词区，不分配长度数组）。
     *
     * 供「索引是否跟上源文件」这类**只要 stamp** 的调用方使用：完整 [ofMapped] 会解析整份索引
     * （`expandLengths` 两次 ⇒ 各一个 `IntArray(键数 + 1)`，几十万键 ≈ 数 MB 临时垃圾），
     * 而词库页每次刷新都要为每个已安装包查一次 —— 在设置页主线程上做完整解析是白花的开销
     * （BUG.md L-167）。头部的合法性判据与 [parse] 一致（magic / version），另加长度自洽检查。
     */
    internal fun mappedSourceStamp(file: java.io.File): Long? = runCatching {
        if (!file.isFile) return@runCatching null
        java.io.RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < HEADER_SIZE) return@runCatching null
            val head = ByteArray(HEADER_SIZE)
            raf.readFully(head)
            val buf = java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            // magic 与 parse() 同一判据（逐字节比，不引入第二份常量）
            if (buf.get(0) != 'J'.code.toByte() || buf.get(1) != 'N'.code.toByte() ||
                buf.get(2) != 'I'.code.toByte() || buf.get(3) != 'H'.code.toByte()
            ) {
                return@runCatching null
            }
            if (u16(buf, 4) != 2) return@runCatching null
            val keyCount = i32(buf, 6)
            val keysLen = i32(buf, 10)
            val wordsLen = i32(buf, 14)
            if (keyCount <= 0 || keysLen <= 0 || wordsLen <= 0) return@runCatching null
            // 保守的长度下界：键区与词区必须落在文件里（挡住「只剩头部」这类明显截断）。
            // 不在这里复算长度数组的偏移：本函数只把头部读进 buf，未加载长度数组；
            // 更严的结构校验仍由装载路径的 parse() 把守 —— 本函数只回答「头部像不像跟上源文件的索引」。
            if (raf.length() < HEADER_SIZE.toLong() + keysLen + wordsLen) return@runCatching null
            stampOf(buf, 22)
        }
    }.getOrNull()

    /** 取文件指纹：对「长度:修改时间」做 FNV-1a64，与 [build] 写入头部的 stamp 同源，供复用校验 */
    fun stampOfFile(length: Long, modified: Long): Long =
            fnv1a64("$length:$modified".toByteArray(Charsets.UTF_8))

        /**
         * 单份索引的构建上限（字节）。超出即拒建并给出确切原因（调用方的失败分支会把原因带包名落盘）：
         * 宁可「这一包不装」，也不要在 `ByteArray(total)` 上撞 OOM —— 后者以 `OutOfMemoryError` 形态
         * 出现，被外层 catch 成「该包失败」，用户看到的是「装了却不生效」，排查看不到真因。
         *
         * 32MB 是「正常包（索引约 9MB）的 3 倍以上」：只挡异常输入，不挡任何一档现有词库包。
         */
        internal const val MAX_INDEX_BYTES = 32 shl 20

        /**
         * 从「键 → 词表行」构建索引字节（设备端首次加载可选包时使用）。
         *
         * 与构建脚本产出完全同格式（同一套 header/偏移布局），因此可以互相读取；
         * 已由 `IndexBuilderParityTest` 的**两层**对拍钉住（冻结产物 + 现跑脚本）。
         *
         * 峰值（L-1143）：两段大段（键区 / 词区）边解析边写临时件，堆上只留两个长度数组
         * （≤ keyCount 与 2×keyCount 字节，30 万键约 0.9MB）与最终产物一份 ⇒ 构建期堆峰值 ≈ 1× 索引体积。
         * 原先四段各留一个 `ByteArrayOutputStream`：装配时它们与产物同时在堆上 ⇒ 峰值 ≈ 2×
         * （part4 索引约 9MB 时白占 9MB，单段超 12KB 还会落进 ART 大对象空间）。
         * 绝不把百万行读成一个 List（可选包 114 万行 ≈ 150MB+，会顶爆堆）。
         *
         * @param lines 形如 `拼音<TAB>词1|词2` 的行；流水线已保证按键升序（乱序即抛错，
         *   由调用方回退到文本路径）；同键的连续多行会合并进同一个词表（与文本路径一致）。
         * @param stamp 写入头部的来源摘要（供复用校验）
         */
        fun build(lines: Sequence<String>, stamp: Long, tempDir: java.io.File? = null): ByteArray {
            // 两段大段落盘承接。原来固定走 `java.io.tmpdir`（BUG.md L-1220）：Android 上该属性
            // 不保证存在 / 可写 —— 不可写即构建抛 IOException，可选包表现为「装了却不生效」；
            // 词库明文也会短暂落在那个目录。调用方传自己的私有目录（索引目录，与缓存落盘同一处），
            // 单测传 null 仍走系统临时目录
            val keyFile = createBuildTemp(BUILD_TEMP_PREFIX + "keys", tempDir)
            val wordFile = createBuildTemp(BUILD_TEMP_PREFIX + "words", tempDir)
            try {
                return buildInto(lines, stamp, keyFile, wordFile)
            } finally {
                keyFile.delete()
                wordFile.delete()
            }
        }

        /**
         * 构建期临时件的前缀（与缓存 `.idx` / `.tmp` 区分）：调用方按此前缀清理上一个进程
         * 被杀时留下的残留（BUG.md L-1220）。
         */
        internal const val BUILD_TEMP_PREFIX = "jinn_idx_"

        /** 在 [dir] 里建构建临时件；[dir] 不可用时回落系统临时目录（单测与无目录的调用方） */
        private fun createBuildTemp(prefix: String, dir: java.io.File?): java.io.File =
            if (dir != null && dir.isDirectory) java.io.File.createTempFile(prefix, ".bin", dir)
            else java.io.File.createTempFile(prefix, ".bin")

        /** [build] 的主体：先把键区 / 词区写进两个临时件，再按已知长度一次装配成产物 */
        private fun buildInto(
            lines: Sequence<String>,
            stamp: Long,
            keyFile: java.io.File,
            wordFile: java.io.File,
        ): ByteArray {
            val keyLens = java.io.ByteArrayOutputStream(1 shl 16)
            val wordLens = java.io.ByteArrayOutputStream(1 shl 17)
            var count = 0
            var keyBytes = 0
            var wordBytes = 0
            // 逐键写出：同键的连续多行合并进同一个词表（`词1|词2` 拼接，重复词只保留首个）。
            // 语义与文本路径对齐，`loadPhrasesReader(merge=true)` 对同键是
            // `existing + kept.filter { seen.add(it) }`（去重）；旧实现按行写出，
            // 同键第二个词表会被二分查找永久跳过（静默少词，无日志无异常）。
            // [pendingWords] 用 LinkedHashSet 而非「每行重建 ByteArray」：既保序去重，
            // 又把合并期从 O(词汇量²) 的 arraycopy 降为 O(词汇量)。只缓冲单个键的词表
            // （不是整份词库，流式性质不变）；超 64KB 在写出该键时 require 抛错。
            var pendingKey: String? = null
            val pendingWords = LinkedHashSet<String>(8)
            java.io.BufferedOutputStream(keyFile.outputStream()).use { keyOut ->
                java.io.BufferedOutputStream(wordFile.outputStream()).use { wordOut ->
                    fun flushPending() {
                        val key = pendingKey ?: return
                        val kb = key.toByteArray(Charsets.UTF_8)
                        val wb = pendingWords.joinToString("|").toByteArray(Charsets.UTF_8)
                        require(kb.size <= 255) { "键过长（>255B），长度数组无法表示" }
                        require(wb.size <= 65535) { "词表过长（>64KB），长度数组无法表示（同键合并后超限）" }
                        keyOut.write(kb)
                        keyLens.write(kb.size)
                        wordOut.write(wb)
                        wordLens.write(wb.size and 0xFF)
                        wordLens.write((wb.size ushr 8) and 0xFF)
                        keyBytes += kb.size
                        wordBytes += wb.size
                        count++
                        pendingWords.clear()
                    }
                    for (line in lines) {
                        val tab = line.indexOf('\t')
                        if (tab <= 0) continue
                        val key = line.substring(0, tab)
                        // 索引靠二分查找，必须按键升序；乱序时由调用方回退到旧路径（见 PinyinEngine）
                        val prev = pendingKey
                        check(prev == null || key >= prev) { "词库键不是升序: $key < $prev" }
                        if (prev != null && key != prev) flushPending()
                        pendingKey = key
                        // 空词（`a||b`、行尾 `|` 等脏数据）直接丢弃：查询侧 wordsFor 也会解出空段，
                        // 空文本候选既无意义又占候选位。正常生成器产出的词库不会出现空词。
                        for (w in line.substring(tab + 1).split('|')) {
                            if (w.isNotEmpty()) pendingWords.add(w)
                        }
                    }
                    flushPending()
                }
            }

            // 组装（MEM-02 + L-1143）：先按**已知尺寸**一次分配产物，再把两段大段从临时件拷进来、
            // 两个长度数组直接写进去。全过程堆上只有「产物 + 两个长度数组」——
            // 产物逐字节不变：写出顺序、各段起始位置与原先完全一致（`IndexBuilderParityTest` 两层对拍）。
            val total = HEADER_SIZE + keyBytes + keyLens.size() + wordBytes + wordLens.size()
            require(total <= MAX_INDEX_BYTES) {
                "索引超出单份上限（${total / 1024}KB > ${MAX_INDEX_BYTES / 1024}KB），拒绝构建"
            }
            val out = ByteArray(total)
            out[0] = 'J'.code.toByte(); out[1] = 'N'.code.toByte()
            out[2] = 'I'.code.toByte(); out[3] = 'H'.code.toByte()
            writeU16(out, 4, 2)
            writeI32(out, 6, count)
            writeI32(out, 10, keyBytes)
            writeI32(out, 14, wordBytes)
            writeI32(out, 18, 0)
            writeI64(out, 22, stamp)
            var p = copyFileInto(keyFile, out, HEADER_SIZE)
            val sink = ByteArraySink(out, p)
            keyLens.writeTo(sink)
            p = copyFileInto(wordFile, out, sink.pos)
            sink.pos = p
            wordLens.writeTo(sink)
            return out
        }

        /** 把 [src] 整份拷进 [dst] 的 [offset] 处，返回写到的下一个位置（16KB 分片，不整份读进堆） */
        private fun copyFileInto(src: java.io.File, dst: ByteArray, offset: Int): Int {
            var p = offset
            val buf = ByteArray(1 shl 14)
            src.inputStream().use { raw ->
                while (true) {
                    val n = raw.read(buf)
                    if (n < 0) break
                    System.arraycopy(buf, 0, dst, p, n)
                    p += n
                }
            }
            return p
        }

        /**
         * 把 [java.io.ByteArrayOutputStream.writeTo] 的字节直接落进目标数组的小适配器（MEM-02）。
         *
         * 用它替掉「先 `toByteArray()` 再 `arraycopy`」：后者在组装期同时持有「段缓冲 + 段拷贝 + 最终数组」
         * 三份同量级内存，而索引（段落总和几 MB ~ 十几 MB）正是可选包构建时的峰值来源。
         *
         * 只实现 [write]：`ByteArrayOutputStream.writeTo` 在 AOSP 上就是一次 `out.write(buf, 0, count)`，
         * [write] 单字节版是 `OutputStream` 的抽象方法，留着以防上游改成逐字节写。
         */
        private class ByteArraySink(private val dest: ByteArray, start: Int) : java.io.OutputStream() {
            var pos = start

            override fun write(b: Int) {
                dest[pos++] = b.toByte()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                System.arraycopy(b, off, dest, pos, len)
                pos += len
            }
        }

        private fun stampOf(b: java.nio.ByteBuffer, off: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = v or ((b.get(off + i).toLong() and 0xFF) shl (8 * i))
            return v
        }

        fun fnv1a64(data: ByteArray): Long {
            var h = -3750763034362895579L          // 0xCBF29CE484222325
            for (b in data) {
                h = h xor (b.toLong() and 0xFF)
                h *= 1099511628211L                // 0x100000001B3
            }
            return h
        }

        private fun writeU16(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        private fun writeI32(b: ByteArray, o: Int, v: Int) {
            for (i in 0 until 4) b[o + i] = ((v ushr (8 * i)) and 0xFF).toByte()
        }

        private fun writeI64(b: ByteArray, o: Int, v: Long) {
            for (i in 0 until 8) b[o + i] = ((v ushr (8 * i)) and 0xFF).toByte()
        }

        /** 词分隔符：与文本词库一致 */
        const val SEP = '|'.code.toByte()

        /**
         * 头部长度：magic(4) + version(2) + keyCount(4) + keysLen(4) + wordsLen(4) +
         * reserved(4) + srcDigest(8)，必须与构建脚本 `build_dict_index.py` 的 struct 完全一致。
         */
        const val HEADER_SIZE = 30

        fun compare(a: java.nio.ByteBuffer, from: Int, to: Int, b: ByteArray): Int {
            var i = from
            var j = 0
            while (i < to && j < b.size) {
                val x = a.get(i).toInt() and 0xFF
                val y = b[j].toInt() and 0xFF
                if (x != y) return x - y
                i++
                j++
            }
            return (to - i) - (b.size - j)
        }

        fun regionEquals(a: java.nio.ByteBuffer, from: Int, b: ByteArray): Boolean {
            for (k in b.indices) if (a.get(from + k) != b[k]) return false
            return true
        }

        fun startsWith(a: java.nio.ByteBuffer, from: Int, to: Int, prefix: ByteArray): Boolean {
            if (to - from < prefix.size) return false
            for (k in prefix.indices) if (a.get(from + k) != prefix[k]) return false
            return true
        }

        /**
         * 解析索引字节；头部/长度/偏移不自洽时返回 null（调用方回退，不影响可用性）。
         *
         * 这里只做廉价的结构校验（magic/版本/段长/偏移单调且首尾对齐），
         * 足以挡住截断、版本错配、字节序问题这些常见故障。
         */
        fun parse(buf: java.nio.ByteBuffer): PhraseIndex? {
            if (buf.capacity() < HEADER_SIZE) return null
            if (buf.get(0) != 'J'.code.toByte() || buf.get(1) != 'N'.code.toByte() ||
                buf.get(2) != 'I'.code.toByte() || buf.get(3) != 'H'.code.toByte()
            ) {
                return null
            }
            val version = u16(buf, 4)
            if (version != 2) return null
            val keyCount = i32(buf, 6)
            val keysLen = i32(buf, 10)
            val wordsLen = i32(buf, 14)
            val freqCount = i32(buf, 18)
            if (keyCount <= 0 || keysLen <= 0 || wordsLen <= 0 || freqCount < 0) return null

            // 段长校验必须用 Long 累加：keysLen / wordsLen / keyCount 都来自外部字节，
            // 直接 Int 相加会在「超大声明值」上溢出成负数、绕过校验，随后在切片时抛数组越界
            // （本方法的行为是「结构不自洽就返回 null」，绝不抛异常，调用方靠它决定是否回退）。
            // 总长是精确可算的：header + keysLen + keyCount(u8) + wordsLen + keyCount(u16×2) + freqCount(u8)。
            val need = HEADER_SIZE.toLong() + keysLen + wordsLen + keyCount.toLong() * 3 + freqCount.toLong()
            if (need != buf.capacity().toLong()) return null

            var p = HEADER_SIZE
            val keysStart = p
            p += keysLen
            val keyOffsets = expandLengths(buf, p, keyCount, 1) ?: return null
            p += keyCount
            val wordsStart = p
            p += wordsLen
            val wordOffsets = expandLengths(buf, p, keyCount, 2) ?: return null
            p += keyCount * 2

            // 自洽性：长度数组拼出的总长必须与头部声明一致
            if (keyOffsets[keyCount] != keysLen) return null
            if (wordOffsets[keyCount] != wordsLen) return null

            if (freqCount == 0) {
                return PhraseIndex(buf, keyCount, keysStart, wordsStart, keyOffsets, wordOffsets)
            }
            val freqsStart = p
            val wordBaseOffsets = buildWordBaseOffsets(buf, wordsStart, wordOffsets, keyCount)
            if (wordBaseOffsets[keyCount] != freqCount) return null
            return PhraseIndex(
                buf, keyCount, keysStart, wordsStart, keyOffsets, wordOffsets,
                wordBaseOffsets, freqsStart,
            )
        }

        private fun buildWordBaseOffsets(
            buf: java.nio.ByteBuffer,
            wordsStart: Int,
            wordOffsets: IntArray,
            keyCount: Int,
        ): IntArray {
            val out = IntArray(keyCount + 1)
            var total = 0
            for (i in 0 until keyCount) {
                val from = wordsStart + wordOffsets[i]
                val to = wordsStart + wordOffsets[i + 1]
                var count = if (from < to) 1 else 0
                for (p in from until to) {
                    if (buf.get(p) == SEP) count++
                }
                total += count
                out[i + 1] = total
            }
            return out
        }

        fun u16(b: java.nio.ByteBuffer, o: Int): Int =
            (b.get(o).toInt() and 0xFF) or ((b.get(o + 1).toInt() and 0xFF) shl 8)

        fun i32(b: java.nio.ByteBuffer, o: Int): Int =
            (b.get(o).toInt() and 0xFF) or ((b.get(o + 1).toInt() and 0xFF) shl 8) or
                ((b.get(o + 2).toInt() and 0xFF) shl 16) or ((b.get(o + 3).toInt() and 0xFF) shl 24)

        /**
         * 把长度数组展开成前缀和偏移数组（v2）；累加越界返回 null（调用方据此拒绝该文件）。
         *
         * @param width 每项字节数：1 = u8（键长），2 = u16（词表长）
         *
         * 累加必须用 Long 判溢出。每项最大 255/65535，条目数又只被 `need == capacity`
         * 松散约束（大索引可达千万级），Int 累加会静默回绕成负数，负值随后被当成合法偏移，
         * 既可能让 `keyOffsets[keyCount] != keysLen` 的自洽校验失效，也可能在切片时越界。
         */
        fun expandLengths(b: java.nio.ByteBuffer, start: Int, count: Int, width: Int): IntArray? {
            val out = IntArray(count + 1)
            var acc = 0L
            if (width == 1) {
                for (i in 0 until count) {
                    acc += b.get(start + i).toLong() and 0xFFL
                    if (acc > Int.MAX_VALUE) return null
                    out[i + 1] = acc.toInt()
                }
            } else {
                for (i in 0 until count) {
                    acc += ((b.get(start + i * 2).toLong() and 0xFFL) or
                        ((b.get(start + i * 2 + 1).toLong() and 0xFFL) shl 8))
                    if (acc > Int.MAX_VALUE) return null
                    out[i + 1] = acc.toInt()
                }
            }
            return out
        }
    }
}
