package com.sjz.harvest.input

import com.sjz.harvest.core.config.InputConfig
import com.sjz.harvest.core.logging.AppLogger
import com.sjz.harvest.core.logging.NoopLogger
import com.sjz.harvest.core.model.PointI
import com.sjz.harvest.core.model.SjzException
import com.sjz.harvest.service.SjzAccessibilityService
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * 通过 root shell 执行 `input tap/swipe/keyevent` 的输入后端。
 * 模拟器上通常比无障碍手势可靠。
 *
 * - 创建时执行 `su -c id`，输出包含 `uid=0` 才可用；
 * - 每条命令至少 3s 超时（长滑动自动延长），并发排空输出避免管道死锁；
 * - 每次动作前实时读取屏幕尺寸并校验前台包名（如已配置），避免横竖屏切换截断坐标；
 * - 点击坐标加 ±jitterPx 抖动并 clamp 到屏幕内（仅点击，滑动不加抖动）。
 */
class RootShellInput private constructor(
    private val boundsProvider: () -> Pair<Int, Int>,
    private val config: InputConfig,
    private val logger: AppLogger,
    rootAvailable: Boolean,
    private val serviceProvider: (() -> SjzAccessibilityService?)? = null,
    private val requiredPackage: String? = null,
) : InputController {

    @Volatile
    private var available: Boolean = rootAvailable

    @Volatile
    private var closed: Boolean = false

    override suspend fun tap(point: PointI) {
        ensureAvailable()
        ensureForeground()
        val jitter = config.jitterPx.coerceIn(0, MAX_JITTER_PX)
        val jx = if (jitter > 0) Random.nextInt(-jitter, jitter + 1) else 0
        val jy = if (jitter > 0) Random.nextInt(-jitter, jitter + 1) else 0
        val target = clamp(point.offset(jx, jy))
        execute("input tap ${target.x} ${target.y}", COMMAND_TIMEOUT_MS)
        applyActionDelay()
    }

    override suspend fun swipe(from: PointI, to: PointI, durationMs: Long) {
        ensureAvailable()
        ensureForeground()
        val start = clamp(from)
        val end = clamp(to)
        val duration = (if (durationMs > 0L) durationMs else config.swipeDurationMs)
            .coerceAtLeast(1L)
        val timeoutMs = maxOf(COMMAND_TIMEOUT_MS, duration + COMMAND_TIMEOUT_MS)
        execute("input swipe ${start.x} ${start.y} ${end.x} ${end.y} $duration", timeoutMs)
        applyActionDelay()
    }

    override suspend fun back() {
        ensureAvailable()
        ensureForeground()
        execute("input keyevent 4", COMMAND_TIMEOUT_MS)
        applyActionDelay()
    }

    override fun isAvailable(): Boolean = available && !closed

    override fun backendName(): String = "root"

    override fun close() {
        closed = true
        available = false
    }

    private fun ensureAvailable() {
        if (!isAvailable()) {
            throw SjzException.InputUnavailable("root 输入不可用（su 未授权或已关闭）")
        }
    }

    private fun ensureForeground() {
        val expected = requiredPackage ?: return
        val provider = serviceProvider ?: return
        val service = provider() ?: throw SjzException.AccessibilityServiceUnavailable()
        val foreground = service.foregroundPackage()
        if (foreground != expected) {
            throw SjzException.GameNotForeground(foreground)
        }
    }

    private suspend fun applyActionDelay() {
        val minMs = config.actionDelayMinMs.coerceAtLeast(0L)
        val maxMs = config.actionDelayMaxMs.coerceAtLeast(minMs)
        if (maxMs <= 0L) return
        val waitMs = if (minMs == maxMs) minMs else Random.nextLong(minMs, maxMs + 1L)
        if (waitMs > 0L) delay(waitMs)
    }

    private fun clamp(point: PointI): PointI {
        val (width, height) = boundsProvider()
        if (width <= 0 || height <= 0) return point
        return PointI(
            point.x.coerceIn(0, width - 1),
            point.y.coerceIn(0, height - 1),
        )
    }

    private suspend fun execute(command: String, timeoutMs: Long) {
        runInterruptible(Dispatchers.IO) {
            logger.d(TAG, "su -c $command")
            val result = runSuCommand(command, timeoutMs)
            if (result.timedOut) {
                throw SjzException.InputUnavailable("root 命令超时（${timeoutMs}ms）: $command")
            }
            if (result.exitCode != 0) {
                throw SjzException.InputUnavailable(
                    "root 命令失败（exit=${result.exitCode}）: $command ${result.output.take(200)}",
                )
            }
        }
    }

    companion object {
        private const val TAG = "RootInput"
        private const val COMMAND_TIMEOUT_MS = 3_000L
        private const val MAX_JITTER_PX = 100

        private data class CommandResult(
            val timedOut: Boolean,
            val exitCode: Int,
            val output: String,
        )

        /** 创建实例时检测 root；不可用时返回的对象 isAvailable() == false。 */
        suspend fun create(
            config: InputConfig,
            screenSize: Pair<Int, Int>,
            logger: AppLogger,
            boundsProvider: () -> Pair<Int, Int> = { screenSize },
            serviceProvider: (() -> SjzAccessibilityService?)? = null,
            requiredPackage: String? = null,
        ): RootShellInput = withContext(Dispatchers.IO) {
            val available = detectRoot(logger)
            if (available) {
                logger.i(TAG, "root 可用（su -c id = uid=0）")
            } else {
                logger.w(TAG, "root 不可用：su 未授权或设备未 root")
            }
            RootShellInput(
                boundsProvider = {
                    val live = boundsProvider()
                    if (live.first > 0 && live.second > 0) live else screenSize
                },
                config = config,
                logger = logger,
                rootAvailable = available,
                serviceProvider = serviceProvider,
                requiredPackage = requiredPackage,
            )
        }

        /** 只探测，不创建实例；供自检使用。 */
        suspend fun probe(logger: AppLogger = NoopLogger): Boolean =
            runInterruptible(Dispatchers.IO) { detectRoot(logger) }

        private fun detectRoot(logger: AppLogger): Boolean = try {
            val result = runSuCommand("id", COMMAND_TIMEOUT_MS)
            !result.timedOut && result.exitCode == 0 && result.output.contains("uid=0")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.w(TAG, "root 检测被中断")
            false
        } catch (e: Exception) {
            logger.d(TAG, "root 检测失败: ${e.message}")
            false
        }

        /**
         * 同步执行 `su -c <command>`：
         * - 立即关闭 stdin，防止 su 阻塞等待输入；
         * - 后台线程并发读取合并后的 stdout/stderr，防止输出写满管道导致 waitFor 死锁；
         * - 无论超时、中断还是异常，都在 finally 回收进程与流句柄。
         */
        private fun runSuCommand(command: String, timeoutMs: Long): CommandResult {
            var process: Process? = null
            var readerThread: Thread? = null
            val outputBuilder = StringBuilder()
            try {
                val running = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                process = running
                runCatching { running.outputStream.close() }

                val reader = Thread(
                    {
                        try {
                            running.inputStream.bufferedReader().use { br ->
                                val buf = CharArray(1024)
                                while (true) {
                                    val n = br.read(buf)
                                    if (n < 0) break
                                    if (outputBuilder.length < 4096) {
                                        outputBuilder.append(buf, 0, minOf(n, 4096 - outputBuilder.length))
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // 进程被销毁时关闭流可能抛 IOException，属正常退出。
                        }
                    },
                    "sjz-root-reader",
                ).apply {
                    isDaemon = true
                    start()
                }
                readerThread = reader

                val finished = running.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    running.destroyForcibly()
                    reader.join(200L)
                    return CommandResult(timedOut = true, exitCode = -1, output = outputBuilder.toString().trim())
                }
                reader.join(500L)
                return CommandResult(
                    timedOut = false,
                    exitCode = running.exitValue(),
                    output = outputBuilder.toString().trim(),
                )
            } catch (e: SjzException.InputUnavailable) {
                throw e
            } catch (e: InterruptedException) {
                process?.destroyForcibly()
                Thread.currentThread().interrupt()
                throw CancellationException("root 命令被取消: $command", e)
            } catch (e: Exception) {
                throw SjzException.InputUnavailable("root 命令执行失败: ${e.message}")
            } finally {
                process?.let { p ->
                    runCatching { p.outputStream.close() }
                    runCatching { p.inputStream.close() }
                    runCatching { p.errorStream.close() }
                    if (p.isAlive) p.destroyForcibly() else p.destroy()
                }
                readerThread?.join(100L)
            }
        }
    }
}
