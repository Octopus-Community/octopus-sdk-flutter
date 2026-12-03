package com.octopuscommunity.octopus_sdk_flutter

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.UUID

/** Each editor owns a directory until it is dismissed or its Android task disappears. */
internal object EditorImageCache {
    private const val ROOT = "octopus_editor_images"
    private const val OWNER = "task"
    private val legacyName = Regex("""octopus_prefilled_image-?\d+\.(jpg|png|webp|img)""")
    private var checkedAtStartup = false

    fun create(cache: File): File {
        val session = File(File(cache, ROOT), "${Process.myPid()}-${UUID.randomUUID()}")
        check(session.mkdirs()) { "Could not create the editor image directory" }
        return session
    }

    fun recordTask(session: File, taskId: Int) {
        if (session.parentFile?.name == ROOT) {
            File(session, OWNER).writeText(taskId.toString())
        }
    }

    fun release(session: File) {
        if (session.parentFile?.name == ROOT) {
            File(session, OWNER).delete()
            session.delete()
        }
    }

    @Synchronized
    fun checkAtStartup(context: Context) {
        if (checkedAtStartup) return
        val editor = OctopusCreatePostActivity::class.java.name
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // Only the ends of a task's stack are visible. Keep an editor that might be in
        // the middle, including a task Android has saved but has not brought back yet.
        val restorable = try {
            manager.appTasks.mapNotNull { task ->
                val info = task.taskInfo ?: return
                val base = info.baseActivity?.className
                val top = info.topActivity?.className
                if (base == editor || top == editor || base == null || top == null ||
                    info.numActivities !in 1..2) {
                    @Suppress("DEPRECATION")
                    if (Build.VERSION.SDK_INT >= 29) info.taskId else info.persistentId
                } else null
            }.toSet()
        } catch (_: RuntimeException) {
            // A task can disappear between appTasks and taskInfo. Retry on the next attach.
            return
        }
        sweep(context.cacheDir, restorable)
        checkedAtStartup = true
    }

    private fun isProcessAlive(pid: Int): Boolean = try {
        Os.kill(pid, 0) // Check existence without sending a signal.
        true
    } catch (error: ErrnoException) {
        error.errno != OsConstants.ESRCH
    }

    internal fun sweep(cache: File, restorable: Set<Int>, isAlive: (Int) -> Boolean = ::isProcessAlive) {
        File(cache, ROOT).listFiles()?.forEach { session ->
            val marker = File(session, OWNER)
            val task = try {
                if (marker.isFile) marker.readText().toIntOrNull() else null
            } catch (_: java.io.IOException) {
                null
            }
            // A background engine can attach before the foreground process even calls
            // startActivity. The directory name identifies the creator from the instant
            // mkdir succeeds, before the editor has a task id to record.
            val ownerPid = session.name.substringBefore('-').toIntOrNull()
            if (ownerPid != null && isAlive(ownerPid)) return@forEach
            val canRestore = if (task == null) restorable.isNotEmpty() else task in restorable
            if (!canRestore) session.deleteRecursively()
        }
        // Versions before per-editor directories stored these directly in cacheDir.
        if (restorable.isEmpty()) {
            cache.listFiles()?.filter { it.isFile && legacyName.matches(it.name) }?.forEach { it.delete() }
        }
    }
}
