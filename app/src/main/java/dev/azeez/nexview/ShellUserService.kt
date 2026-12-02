package dev.azeez.nexview

import android.content.Context
import android.hardware.input.InputManager
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.os.SystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/**
 * Runs inside a process that Shizuku starts with the shell UID. That UID is
 * allowed to use Android's `input` command, which is how the tablet sends
 * keys and touches to the app on the TV display.
 *
 * Shizuku instantiates this class directly; it is not an Android Service.
 */
class ShellUserService : IShellService.Stub() {

    private val commandExecutor = Executors.newSingleThreadExecutor()

    override fun destroy() {
        commandExecutor.shutdownNow()
        kotlin.system.exitProcess(0)
    }

    override fun exec(command: Array<String>) {
        if (command.isEmpty()) {
            Log.w(TAG, "Ignoring empty shell command")
            return
        }

        commandExecutor.execute {
            val process = try {
                ProcessBuilder(*command)
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                Log.w(TAG, "Shell command failed: ${command.joinToString(" ")}", e)
                return@execute
            }

            val output = StringBuilder()
            val outputReader = Thread {
                try {
                    process.inputStream.bufferedReader().use { output.append(it.readText()) }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not read shell output: ${command.joinToString(" ")}", e)
                }
            }
            outputReader.isDaemon = true
            outputReader.start()

            try {
                val finished = process.waitFor(5, TimeUnit.SECONDS)
                val exit = if (finished) process.exitValue() else -1
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor()
                }
                outputReader.join(1_000)
                if (exit == 0) {
                    Log.d(TAG, "ok(${command.firstOrNull()}): ${command.joinToString(" ")}")
                } else {
                    Log.w(TAG, "exit=$exit ${command.joinToString(" ")} output=${output.toString().trim()}")
                }
            } catch (e: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                Log.w(TAG, "Shell command interrupted: ${command.joinToString(" ")}", e)
            }
        }
    }

    override fun injectScroll(
        displayId: Int,
        x: Int,
        y: Int,
        vertical: Float,
        horizontal: Float
    ): Boolean {
        return try {
            commandExecutor.submit<Boolean> {
                val eventTime = SystemClock.uptimeMillis()
                val properties = MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                }
                val coordinates = MotionEvent.PointerCoords().apply {
                    this.x = x.toFloat()
                    this.y = y.toFloat()
                    pressure = 0f
                    size = 0f
                    setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
                    setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
                }
                val event = MotionEvent.obtain(
                    eventTime,
                    eventTime,
                    MotionEvent.ACTION_SCROLL,
                    1,
                    arrayOf(properties),
                    arrayOf(coordinates),
                    0,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                    InputDevice.SOURCE_MOUSE,
                    0
                )
                try {
                    val setDisplayId = InputEvent::class.java.getDeclaredMethod(
                        "setDisplayId",
                        Int::class.javaPrimitiveType
                    )
                    setDisplayId.isAccessible = true
                    setDisplayId.invoke(event, displayId)

                    val activityThread = Class.forName("android.app.ActivityThread")
                    val context = activityThread.getDeclaredMethod("currentApplication")
                        .invoke(null) as? Context
                    val inputManager = context?.getSystemService(InputManager::class.java)
                        ?: runCatching {
                            InputManager::class.java.getDeclaredMethod("getInstance")
                                .apply { isAccessible = true }
                                .invoke(null) as? InputManager
                        }.getOrNull()
                        ?: error("InputManager is unavailable in the shell service")
                    val injectInputEvent = InputManager::class.java.getDeclaredMethod(
                        "injectInputEvent",
                        InputEvent::class.java,
                        Int::class.javaPrimitiveType
                    )
                    injectInputEvent.isAccessible = true
                    val injected = injectInputEvent.invoke(inputManager, event, WAIT_FOR_RESULT) as Boolean
                    if (injected) {
                        Log.d(
                            TAG,
                            "Mouse wheel injected display=$displayId at=($x,$y) " +
                                "v=$vertical h=$horizontal"
                        )
                    } else {
                        Log.w(TAG, "Mouse-wheel injection rejected on display $displayId")
                    }
                    injected
                } finally {
                    event.recycle()
                }
            }.get(SCROLL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Mouse-wheel injection failed on display $displayId", e)
            false
        }
    }

    companion object {
        private const val TAG = "NexViewShell"
        private const val WAIT_FOR_RESULT = 1
        private const val SCROLL_TIMEOUT_SECONDS = 2L
    }
}
