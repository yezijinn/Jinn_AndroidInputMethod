package com.jinn.inputmethod

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 剪贴板历史加密：Android Keystore + AES-256-GCM。
 *
 * 密钥由 Keystore 生成并托管，密钥材料不离开安全硬件/系统，应用只拿得到
 * 不透明密钥句柄并通过 [Cipher] 做加解密；禁止硬编码密钥或自研算法。
 *
 * 文本密文 `base64(iv):base64(ciphertext)`，图片二进制壳 `[1B 版本][12B iv][ct]`；IV 与密文一起入库；
 * GCM 的 auth tag 已含在密文尾部（标准 128-bit），解密即校验完整性。
 *
 * 线程模型：Keystore 操作无主线程限制，但调用方按惯例在后台线程执行。
 */
object ClipboardCrypto {

    private const val TAG = "ClipboardCrypto"

    private const val KEY_ALIAS = "jinn_clipboard_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** GCM 标准 IV 长度（字节） */
    private const val GCM_IV_BYTES = 12

    /** 字节壳（[encryptBytes]/[decryptBytes]）的格式版本，占首字节 */
    private const val BYTES_FORMAT_VERSION: Byte = 1

    /**
     * KeyStore 实例（**可失效**，与 [cachedKey] 同锁同生命周期）。
     *
     * ⚠ 不能 `by lazy`：Keystore 服务端故障 / 重启后，旧实例取不到密钥。实例只在
     * `synchronized(this)` 内写（`@Volatile` 只服务无锁快路径），清字段不影响已取出的局部句柄。
     */
    @Volatile
    private var keyStore: KeyStore? = null

    /** 解密失败计数（**仅归因**，不参与任何控制流；首次与每 50 次各落一条 E，避免坏库刷屏） */
    private val decryptFails = AtomicInteger(0)

    /** 本进程内「密钥疑似失效后重建」的次数（仅归因） */
    private val keyRebuilds = AtomicInteger(0)

    /** 拒绝建钥的累计次数（仅归因不参与控制流）：取键 / 探测失败落 W（按 [REFUSAL_LOG_LIMIT] 节流），代际耗尽落 E */
    private val createRefusals = AtomicInteger(0)

    /**
     * 加密失败次数（仅归因）。拒绝建钥后**每一次复制**都会走到这里 —— 不节流会把日志刷满，
     * 而刷屏本身又会拖慢采集线程。
     */
    private val encryptFails = AtomicInteger(0)

    private const val REFUSAL_LOG_LIMIT = 3

    /**
     * 各代际密钥句柄缓存。
     *
     * 为什么需要：解密要按代际回退（旧密文可能是上一代密钥写的），而每代一次 `getKey` 约
     * 0.2~0.3ms。没有缓存时**每解一行**都要把 9 代全试一遍（正常库只有一代），开一次搜索
     * 2000 行就白烧 4 秒以上，还会把采集入库一起顶住（同一个短活线程池）。
     */
    private val genKeys = java.util.concurrent.ConcurrentHashMap<Int, SecretKey>()

    /**
     * 已确认**不存在**的代际（值为确认时刻）。
     *
     * ⚠ 只有 `getKey` **正常返回 null**（明确答「不存在」）才允许写入；抛异常一律不写 ——
     * 一次 Keystore 抖动若被记成「9 代全缺」，读路径会连 `getKey` 都不再发，整进程读不出历史。
     * 带 60s 有效期：到期重新探测，避免任何陈旧判断被固化。
     */
    private val genMissingAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** 负缓存有效期：远大于一次面板加载，小于用户手动重试间隔 */
    private const val GEN_MISSING_TTL_MS = 60_000L

    /** 读路径自愈冷却：密钥真丢失时不让每一行都重建一次 KeyStore */
    private const val READ_REPAIR_COOLDOWN_MS = 60_000L

    @Volatile
    private var lastReadRepairAt = 0L

    private fun reserveReadRepair(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastReadRepairAt < READ_REPAIR_COOLDOWN_MS) return false
        lastReadRepairAt = now
        return true
    }

    /**
     * 密钥代际上限：第 1 代沿用历史别名，之后 `_g2`…`_g9`。
     *
     * 为什么需要多代：`generateKey()` 同名会先删旧钥，而 Keystore 密钥不可导出 ⇒ 一次「取不到」
     * 若当成「不存在」去重建，全部旧密文永久失钥。改用新别名建钥后，误判的代价只是「新行用新钥」，
     * 旧别名仍在、旧密文下次仍能解。
     */
    private const val MAX_KEY_GEN = 9

    /**
     * 缓存 Keystore 里的密钥句柄（**可失效**，见 [withKey]）。
     *
     * `getKey` 只走一次 binder，**实测 0.21~0.33 ms**（慢机型更高，换机须重测），
     * 而且它**不是**单次加解密的大头：单次 1.1~1.3 ms 里 `init` 占约六成（0.63~0.76 ms，
     * 在 TEE 里建操作会话）、`doFinal` 0.51~0.62 ms，`getInstance` / base64 各只 0.004~0.006 ms；
     * `getKey` 命中缓存后为 0。缓存它值得（省一次 binder），但别把它当加速入口：
     * 曾照着旧版注释里的「5-20ms 是主要耗时」去找优化点，扑空。
     *
     * SecretKey 只是对托管密钥的不透明句柄（密钥材料不出安全硬件），缓存它不会削弱安全性。
     *
     * ⚠ **一次 `init` 只准一次 `doFinal`**：第二次 `doFinal` 抛
     * `IllegalStateException: IV has already been used`，且此时 `getIV()` 返回的仍是
     * 上一次的 IV（不会重生成）⇒ 复用就是**确定性的 nonce reuse**；平台的拒绝来自
     * keymaster 的 IV 唯一性检查（栈顶 `addAlgorithmSpecificParametersToBegin`），
     * 某个 OEM 降级这条检查就会**静默**重放 nonce ⇒ 不能把这条兜底当设计前提。
     * `doFinal` 之后**重新 `init`** 是合法的（实测连续 `init` 6/6 拿到不同 IV），
     * 但那样只省一次 `Cipher.getInstance`（0.005 ms，占单次 0.4%），不值得动状态机。
     * 结论：每条密文 = 一次 `init` + 一次 `doFinal`，想靠复用省掉 `init` 那六成走不通。
     *
     * ⚠ **不能**用 `by lazy`（BUG.md L-1095）：句柄是可失效资源，Keystore 服务异常或
     * 用户在系统设置里清除凭据后，`Cipher.init` 会恒抛，而 `by lazy` 算一次即固定
     * ⇒ 本进程内采集/解密永久失效（写入一律 null、面板变空），只能靠重启恢复。
     * 改为可清引用 + 按需重建，语义等价于「构造失败不缓存」。
     */
    @Volatile
    private var cachedKey: SecretKey? = null

    /**
     * 取密钥句柄（首次或失效后重建）。
     *
     * 密钥永不覆盖已有别名（2026-11-14）：`generateKey()` 同名 = 先删后建，而 Keystore
     * 密钥不可导出 ⇒ 一次误判就让全部旧密文永久失钥。改为按代际分配别名：第 1 代沿用历史名
     * [KEY_ALIAS]，之后每建一把新钥用 `KEY_ALIAS_g<N>`。
     *
     * 于是「取不到密钥」不再需要 fail-closed 拒绝写入（那会把用户困在「复制永远不入库」的死结）：
     *  - 假取不到（旧实例失效）：旧别名还在，旧密文下次读取时仍能解；
     *  - 真丢失：新钥写进下一代，新复制立刻恢复，旧行保持解不开（与文案一致）。
     *
     * @param allowCreate 只有写新密文才允许 true；解密路径必须 false（绝不建钥）
     */
    private fun keyOrNull(allowCreate: Boolean): SecretKey? {
        cachedKey?.let { return it }
        val existing = synchronized(this) {
            cachedKey ?: highestStoredKey()?.also { cachedKey = it }
        }
        if (existing != null) return existing
        if (!allowCreate) return null
        if (lastProbeFailed) {
            // 抛异常只能说明「此刻取不到」，不能说明「别名不存在」：这一次不建，等下次
            if (createRefusals.incrementAndGet() <= REFUSAL_LOG_LIMIT) {
                Diagnostics.w(TAG, "取密钥失败，本次不新建（抛 ≠ 别名不存在）")
            }
            return null
        }
        // ⚠ 探针在监视器**外**：要 DB 连接，而写路径是「DB 监视器 → Crypto 监视器」⇒ 锁内探测会死锁
        val hasRows = ClipboardKeyPresence.hasCiphertextRows()
        val decision = keyDecision(
            keyFound = false,
            keyReadFailed = false,
            allowCreate = true,
            hasCiphertextRows = hasRows,
        )
        if (decision != KeyDecision.Create && decision != KeyDecision.CreateNewGeneration) return null
        return synchronized(this) {
            cachedKey ?: run {
                // ⚠ 选代与建钥必须同一个监视器：拆两段时两个线程会选中同一代，后建者同名先删后建
                // ⇒ 覆盖前者刚写下的密文所用密钥（insertRestoredBatch 在 DB 锁外加密，可并发进入）。
                // 前提：pickGeneration 只碰 KeyStore、不碰库（不引入 Crypto → DB 的反向锁序）。
                val gen = pickGeneration(decision == KeyDecision.CreateNewGeneration)
                    ?: return@synchronized null
                createKey(gen).also {
                    cachedKey = it
                    activeGen = gen
                    genKeys[gen] = it
                    genMissingAt.remove(gen)
                    Diagnostics.w(TAG, "新建剪贴板密钥 gen=$gen（库内${if (hasRows) "仍有" else "无"}文本密文）")
                }
            }
        }
    }

    /** 上一次 [highestStoredKey] 是否因密钥类异常而失败（决定这一次能否新建） */
    @Volatile
    private var lastProbeFailed = false

    /** 当前使用的密钥代际（0 = 还没探测过） */
    @Volatile
    private var activeGen = 0

    /** 密钥别名：第 1 代沿用历史名（老用户密文仍可解），2 代起加后缀 */
    private fun aliasFor(gen: Int): String = if (gen <= 1) KEY_ALIAS else "${KEY_ALIAS}_g$gen"

    /** KeyStore 实例的**唯一**写入口（`@Volatile` 快路径 + 监视器内双重检查） */
    private fun keyStoreInstance(): KeyStore = keyStore ?: synchronized(this) {
        keyStore ?: KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.also { keyStore = it }
    }

    /** 按代际从高到低找第一把可用密钥；都取不到返回 null（[lastProbeFailed] 记是否因异常失败） */
    private fun highestStoredKey(): SecretKey? {
        lastProbeFailed = false
        val ks = keyStoreInstance()
        for (gen in MAX_KEY_GEN downTo 1) {
            val key = try {
                ks.getKey(aliasFor(gen), null) as? SecretKey
            } catch (e: Throwable) {
                if (!isKeyFailure(e)) throw e
                lastProbeFailed = true
                Diagnostics.w(TAG, "取密钥失败 gen=$gen: ${e.javaClass.simpleName}")
                continue
            }
            if (key != null) {
                activeGen = gen
                genKeys[gen] = key
                genMissingAt.remove(gen)
                return key
            }
            genMissingAt[gen] = System.currentTimeMillis()
        }
        return null
    }

    /**
     * 取指定代际的密钥（解密回退用；只读，不建钥）。
     *
     * 密钥类异常**向上抛**（由调用方判定是否重建 KeyStore）；只有 `getKey` 正常返回 null
     * 才写负缓存。命中即缓存句柄，避免每行重复 binder。
     */
    private fun storedKeyFor(gen: Int): SecretKey? {
        if (gen == activeGen) cachedKey?.let { return it }
        genKeys[gen]?.let { return it }
        val missAt = genMissingAt[gen]
        if (missAt != null) {
            if (System.currentTimeMillis() - missAt < GEN_MISSING_TTL_MS) return null
            genMissingAt.remove(gen)
        }
        val key = keyStoreInstance().getKey(aliasFor(gen), null) as? SecretKey
        if (key == null) {
            genMissingAt[gen] = System.currentTimeMillis()
            return null
        }
        genKeys[gen] = key
        return key
    }

    /**
     * 选一个**空闲**代际建钥；返回 null = 本次不建（探测抖动或真耗尽）。
     *
     * 库内还有文本密文时绝不复用第 1 代（那可能是「假取不到」，覆盖会让旧密文永久失钥）；
     * 全新库才用第 1 代。绝不返回已占用的代际 —— `generateKey` 同名是先删后建。
     */
    private fun pickGeneration(hasRows: Boolean): Int? {
        var probeFailed = false
        val ks = keyStoreInstance()
        for (gen in (if (hasRows) 2 else 1)..MAX_KEY_GEN) {
            val occupied = try {
                ks.containsAlias(aliasFor(gen))
            } catch (e: Throwable) {
                if (!isKeyFailure(e)) throw e
                probeFailed = true
                true // 问不到就当占用，避免覆盖
            }
            if (!occupied) return gen
        }
        if (probeFailed) {
            // 瞬态：下次还能建，不当作耗尽
            if (createRefusals.incrementAndGet() <= REFUSAL_LOG_LIMIT) {
                Diagnostics.w(TAG, "别名探测失败，本次不新建（抛 ≠ 别名不存在）")
            }
        } else {
            createRefusals.incrementAndGet()
            Diagnostics.e(TAG, "密钥代际耗尽（gen1..$MAX_KEY_GEN 全被占用），拒绝建钥：旧密文不可覆盖")
        }
        return null
    }

    /** 生成并落一个新密钥（[gen] 由 [pickGeneration] 保证空闲） */
    private fun createKey(gen: Int): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                aliasFor(gen),
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    /**
     * 丢弃密钥句柄、KeyStore 实例**与**两张代际缓存：下次 [keyOrNull] 从零重建。
     *
     * ⚠ 缓存必须一起清：只清 `cachedKey` 而留着 `genKeys`，重建后 `storedKeyFor` 仍返回旧句柄，
     * `Cipher.init` 继续抛 —— 重建「看起来跑了」，实际无效。
     */
    private fun invalidateKey() {
        synchronized(this) {
            cachedKey = null
            keyStore = null
            genKeys.clear()
            genMissingAt.clear()
        }
    }

    /**
     * 是否为「密钥本身失效」类异常（值得重建一次再试）。
     *
     * 只认这几类：句柄被系统作废 / 密钥不存在 / KeyStore 服务故障。**不含**
     * `AEADBadTagException`（密文损坏或换机）—— 那类重试必然再失败，而批量解密
     * 200 条时每次多跑一次 Keystore（本机实测单次约 1.1 ms）纯属白烧。
     */
    private fun isKeyFailure(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            if (t is java.security.UnrecoverableKeyException) return true
            if (t is java.security.KeyStoreException) return true
            if (t is android.security.keystore.KeyPermanentlyInvalidatedException) return true
            // ⚠ `android.security.KeyStoreException` 是 API 33 才公开的类：minSdk 26 上直接 `is` 会让
            // ART 现场解析不到的类抛 NoClassDefFoundError（就在 catch 分支里，等于把「密钥失效」
            // 变成崩溃）。短路与 —— 低版本连这条字节码都不执行（lint NewApi 也认这个写法）
            if (android.os.Build.VERSION.SDK_INT >= 33 && t is android.security.KeyStoreException) return true
            // 部分 OEM 在句柄被作废后只抛裸 InvalidKeyException（不带 Keystore cause）
            if (t is java.security.InvalidKeyException) return true
            t = t.cause
        }
        return false
    }

    /**
     * 带一次失效重建的加解密：密钥类异常时清句柄与 KeyStore 实例、重建后重试一次。
     *
     * 第二次仍失败则原样抛出，由各入口的 `runCatching` 记日志并返回 null。
     * [allowCreate] 语义见 [keyOrNull]：解密传 false（绝不建钥）。
     */
    private fun <T> withKey(allowCreate: Boolean, block: (SecretKey) -> T): T = try {
        block(keyOrNull(allowCreate) ?: throw IllegalStateException("Keystore 密钥不可用"))
    } catch (e: Throwable) {
        if (!isKeyFailure(e)) throw e
        Diagnostics.w(TAG, "Keystore 密钥疑似失效，重建后重试: ${e.javaClass.simpleName}")
        keyRebuilds.incrementAndGet()
        invalidateKey()
        block(keyOrNull(allowCreate) ?: throw e)
    }

    /**
     * 文本解密：当前代际优先，失败按代际向旧回退（旧密文可能是上一代密钥写的）。
     *
     * @param allowRepair 允许在「密钥类异常」时重建 KeyStore 并重试一次。读路径原先没有这条通道，
     *   只能靠写路径（复制）顺带修好 —— 表现为「打开历史一直读不出、复制几条后自己好了」。
     *   带 60s 冷却：密钥真丢失时不让每一行都重建一次实例。
     */
    private fun decryptRaw(iv: ByteArray, data: ByteArray, allowRepair: Boolean = true): String {
        var last: Throwable? = null
        var keyFailure = false
        for (gen in MAX_KEY_GEN downTo 1) {
            val key = try {
                storedKeyFor(gen)
            } catch (e: Throwable) {
                if (!isKeyFailure(e)) throw e
                keyFailure = true
                continue
            } ?: continue
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                return String(cipher.doFinal(data), Charsets.UTF_8)
            } catch (e: Throwable) {
                if (isKeyFailure(e)) {
                    // 单代句柄粘滞：不清这一代，它会一直失败到下次整体重建
                    genKeys.remove(gen)
                    keyFailure = true
                }
                last = e
            }
        }
        // 密文坏（坏 tag）不置位 keyFailure ⇒ 不重建
        if (allowRepair && (keyFailure || last?.let { isKeyFailure(it) } == true) && reserveReadRepair()) {
            Diagnostics.w(TAG, "读路径密钥疑似失效，重建 KeyStore 后重试一次")
            keyRebuilds.incrementAndGet()
            invalidateKey()
            return decryptRaw(iv, data, allowRepair = false)
        }
        throw last ?: IllegalStateException("Keystore 密钥不可用")
    }

    /** 加密明文，返回 `base64(iv):base64(ciphertext)`；失败返回 null（调用方记日志但不外抛） */
    fun encrypt(plaintext: String): String? = runCatching {
        if (plaintext.isEmpty()) return null
        withKey(allowCreate = true) { k ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, k)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val dataB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            "$ivB64:$dataB64"
        }
    }.getOrElse {
        val n = encryptFails.incrementAndGet()
        if (n == 1 || n % 50 == 0) Diagnostics.e(TAG, "加密失败累计 $n 次: ${it.message}")
        null
    }

    /**
     * 解密 [encrypt] 的产物；失败返回 null（密文被篡改 / 对应代际密钥真丢失都会导致失败）。
     *
     * IV 长度这里用字面量 12 校验，字节路径走 [GCM_IV_BYTES] —— 同值未共用，改一处要两处一起看。
     */
    fun decrypt(stored: String): String? = runCatching {
        val sep = stored.indexOf(':')
        if (sep <= 0) return null
        val iv = Base64.decode(stored.substring(0, sep), Base64.NO_WRAP)
        val data = Base64.decode(stored.substring(sep + 1), Base64.NO_WRAP)
        if (iv.size < 12) return null // GCM 标准 IV 为 12 字节
        decryptRaw(iv, data)
    }.getOrElse {
        val n = decryptFails.incrementAndGet()
        if (n == 1 || n % 50 == 0) {
            Diagnostics.e(TAG, "解密失败累计 $n 次（本进程密钥重建 ${keyRebuilds.get()} 次）: ${it.message}")
        }
        null
    }

    /**
     * 字节版加密（图片原字节 / 缩略图，落盘用）：**二进制壳** `[1B ver][12B iv][ct]`。
     *
     * 为什么不复用字符串版（`base64(iv):base64(ct)`）：base64 让文件体积 +33%，而图片是本模块
     * 体积最大的数据。两者同一密钥、同一 AES-GCM 参数，只是外层编码不同（互不兼容，
     * 由首字节版本号兜底：读到不认识的首字节即判失败，不会把字符串密文当字节壳解）。
     *
     * @return 密文；空输入或加密失败返回 null（调用方记日志但不外抛）
     */
    fun encryptBytes(plain: ByteArray): ByteArray? = runCatching {
        if (plain.isEmpty()) return null
        withKey(allowCreate = true) { k ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, k)
            val iv = cipher.iv
            // 写侧按实际长度拼壳，读侧却按 GCM_IV_BYTES 固定切分 ⇒ 长度不一致就是「写得进、读不出」
            // （解密走 AEADBadTagException ⇒ 返回 null ⇒ 图片静默丢失）。Keystore 的 GCM 恒给 12 字节，
            // 这里当场钉住：换 provider 时宁可加密失败并留日志，也不要写出解不开的壳
            require(iv.size == GCM_IV_BYTES) { "GCM IV 必须是 $GCM_IV_BYTES 字节（当前 ${iv.size}）" }
            val ct = cipher.doFinal(plain)
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = BYTES_FORMAT_VERSION
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            out
        }
    }.getOrElse {
        val n = encryptFails.incrementAndGet()
        if (n == 1 || n % 50 == 0) Diagnostics.e(TAG, "字节加密失败累计 $n 次: ${it.message}")
        null
    }

    /**
     * 解密 [encryptBytes] 的产物；失败返回 null。
     *
     * 用 `doFinal(input, offset, len)` 而不是先 `copyOfRange` 出明文副本：单张图片上限可配
     * （默认 20MB、最高 50MB），少一次整份复制就少一份峰值内存（采集侧本就跑在内存敏感的解码链路上）。
     */
    fun decryptBytes(stored: ByteArray, allowRepair: Boolean = true): ByteArray? = runCatching {
        if (stored.size <= 1 + GCM_IV_BYTES) return null
        if (stored[0] != BYTES_FORMAT_VERSION) return null
        val iv = stored.copyOfRange(1, 1 + GCM_IV_BYTES)
        var last: Throwable? = null
        var keyFailure = false
        var plain: ByteArray? = null
        for (gen in MAX_KEY_GEN downTo 1) {
            val key = try {
                storedKeyFor(gen)
            } catch (e: Throwable) {
                if (!isKeyFailure(e)) throw e
                keyFailure = true
                continue
            } ?: continue
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                plain = cipher.doFinal(stored, 1 + GCM_IV_BYTES, stored.size - 1 - GCM_IV_BYTES)
                break
            } catch (e: Throwable) {
                if (isKeyFailure(e)) {
                    genKeys.remove(gen)
                    keyFailure = true
                }
                last = e
            }
        }
        if (plain != null) return@runCatching plain
        if (allowRepair && (keyFailure || last?.let { isKeyFailure(it) } == true) && reserveReadRepair()) {
            Diagnostics.w(TAG, "读路径密钥疑似失效，重建 KeyStore 后重试一次（字节）")
            keyRebuilds.incrementAndGet()
            invalidateKey()
            return@runCatching decryptBytes(stored, allowRepair = false)
        }
        throw last ?: IllegalStateException("Keystore 密钥不可用")
    }.getOrElse {
        val n = decryptFails.incrementAndGet()
        if (n == 1 || n % 50 == 0) {
            Diagnostics.e(TAG, "字节解密失败累计 $n 次（本进程密钥重建 ${keyRebuilds.get()} 次）: ${it.message}")
        }
        null
    }
}
