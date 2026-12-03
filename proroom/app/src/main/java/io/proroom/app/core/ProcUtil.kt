package io.proroom.app.core

import java.io.File

/** Process tree helpers. Android does not expose ProcessHandle, so parse /proc. */
object ProcUtil {

    /** Best-effort pid lookup; returns -1 when unavailable. */
    fun pidOf(process: Process): Int {
        try {
            val m = process.javaClass.getDeclaredMethod("pid")
            m.isAccessible = true
            return (m.invoke(process) as Number).toInt()
        } catch (_: Throwable) {
        }
        try {
            val f = process.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            return (f.get(process) as Number).toInt()
        } catch (_: Throwable) {
        }
        return -1
    }

    private fun childrenOf(pid: Int): List<Int> {
        val out = ArrayList<Int>()
        val taskDir = File("/proc/$pid/task")
        val tasks = taskDir.listFiles() ?: return out
        for (t in tasks) {
            try {
                val txt = File(t, "children").readText().trim()
                if (txt.isNotEmpty()) {
                    txt.split(' ').forEach { s -> s.toIntOrNull()?.let { out.add(it) } }
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun collect(pid: Int, acc: MutableSet<Int>, depth: Int = 0) {
        if (depth > 12 || !acc.add(pid)) return
        for (c in childrenOf(pid)) collect(c, acc, depth + 1)
    }

    /** Kill a process and every descendant. */
    fun killTree(process: Process) {
        val pid = pidOf(process)
        if (pid > 0) {
            val all = LinkedHashSet<Int>()
            collect(pid, all)
            // Children first so the runtime cannot re-spawn anything.
            for (p in all.reversed()) signal(p, 9)
        }
        try {
            process.destroy()
        } catch (_: Throwable) {
        }
        try {
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        } catch (_: Throwable) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
    }

    fun signal(pid: Int, sig: Int) {
        if (pid <= 1) return
        try {
            android.os.Process.sendSignal(pid, sig)
        } catch (_: Throwable) {
            try {
                Runtime.getRuntime().exec(arrayOf("/system/bin/kill", "-$sig", pid.toString())).waitFor()
            } catch (_: Throwable) {
            }
        }
    }
}
