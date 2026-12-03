package io.proroom.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A single command execution inside a guest system.
 * Output is streamed into a bounded buffer so a runaway build log cannot OOM the app.
 */
class Job(
    val id: String,
    val system: String,
    val command: String,
    val workdir: String,
    val startedAt: Long,
    val timeoutMs: Long
) {
    companion object {
        const val MAX_OUTPUT = 2 * 1024 * 1024
    }

    @Volatile
    var status: String = "running" // running | done | failed | killed | timeout

    @Volatile
    var exitCode: Int? = null

    @Volatile
    var finishedAt: Long? = null

    @Volatile
    var truncated: Boolean = false

    @Volatile
    var process: Process? = null

    private val sb = StringBuilder()
    private val lock = Any()

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            val room = MAX_OUTPUT - sb.length
            if (room <= 0) {
                truncated = true
                return
            }
            if (chunk.length <= room) {
                sb.append(chunk)
            } else {
                sb.append(chunk, 0, room)
                truncated = true
            }
        }
    }

    fun output(from: Int = 0): String = synchronized(lock) {
        val start = from.coerceAtLeast(0)
        if (start >= sb.length) "" else sb.substring(start)
    }

    fun outputLength(): Int = synchronized(lock) { sb.length }

    fun elapsedMs(): Long = (finishedAt ?: System.currentTimeMillis()) - startedAt

    fun finish(code: Int?, newStatus: String) {
        exitCode = code
        status = newStatus
        finishedAt = System.currentTimeMillis()
    }

    fun toJson(includeOutput: Boolean = false, from: Int = 0): JSONObject = JSONObject().apply {
        put("job_id", id)
        put("system", system)
        put("command", command)
        put("workdir", workdir)
        put("status", status)
        put("exit_code", exitCode ?: JSONObject.NULL)
        put("started_at", startedAt)
        put("finished_at", finishedAt ?: JSONObject.NULL)
        put("elapsed_ms", elapsedMs())
        put("output_length", outputLength())
        put("truncated", truncated)
        if (includeOutput) put("output", output(from))
    }
}

object JobManager {

    private const val MAX_JOBS = 80

    private val jobs = ConcurrentHashMap<String, Job>()
    private val order = ArrayDeque<String>()
    private val pool = Executors.newCachedThreadPool()
    private val watcher = Executors.newSingleThreadScheduledExecutor()

    fun start(
        ctx: Context,
        system: String,
        command: String,
        workdir: String = "/root",
        env: Map<String, String> = emptyMap(),
        timeoutMs: Long = 600_000
    ): Job {
        val proroot = Proroot(ctx.applicationContext)
        val job = Job(
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 12),
            system = system,
            command = command,
            workdir = workdir,
            startedAt = System.currentTimeMillis(),
            timeoutMs = timeoutMs
        )
        register(job)
        pool.execute {
            var p: Process? = null
            try {
                p = proroot.start(system, command, workdir, env)
                job.process = p
                // setTimeout: watchdog kills the tree so waitFor() returns.
                if (timeoutMs > 0) {
                    val proc = p
                    watcher.schedule({
                        if (job.status == "running") {
                            job.append("\n[proroom] timeout after ${timeoutMs}ms, terminating\n")
                            ProcUtil.killTree(proc)
                        }
                    }, timeoutMs, TimeUnit.MILLISECONDS)
                }
                p.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        job.append(String(buf, 0, n))
                        if (job.outputLength() >= Job.MAX_OUTPUT && job.status == "running") {
                            job.append("\n[proroom] output limit reached, terminating\n")
                            ProcUtil.killTree(p)
                            break
                        }
                    }
                }
                val code = try {
                    p.waitFor(5, TimeUnit.SECONDS)
                    p.exitValue()
                } catch (t: Throwable) {
                    -1
                }
                val timedOut = job.elapsedMs() >= job.timeoutMs && job.timeoutMs > 0
                job.finish(code, if (timedOut) "timeout" else if (code == 0) "done" else "failed")
            } catch (t: Throwable) {
                job.append("proroom: ${t.message}\n")
                AppLog.e("Job", "exec failed: $command", t)
                job.finish(-1, "failed")
            } finally {
                // Streams are closed by the reader above; Process has no close()
                // on Android, so nothing else to release here.
            }
        }
        return job
    }

    private fun register(job: Job) {
        jobs[job.id] = job
        synchronized(order) {
            order.addLast(job.id)
            while (order.size > MAX_JOBS) {
                val oldest = order.removeFirst()
                jobs.remove(oldest)
            }
        }
    }

    fun get(id: String): Job? = jobs[id]

    fun list(): List<Job> = jobs.values.sortedByDescending { it.startedAt }

    fun kill(id: String): Boolean {
        val job = jobs[id] ?: return false
        if (job.status != "running") return false
        job.process?.let { ProcUtil.killTree(it) }
        job.append("\n[proroom] killed by request\n")
        job.finish(-9, "killed")
        return true
    }

    fun killAllFor(system: String): Int {
        var n = 0
        for (j in jobs.values) {
            if (j.system == system && j.status == "running") {
                j.process?.let { ProcUtil.killTree(it) }
                j.finish(-9, "killed")
                n++
            }
        }
        return n
    }

    fun runningCount(): Int = jobs.values.count { it.status == "running" }

    fun toJsonArray(): JSONArray = JSONArray().apply {
        list().take(20).forEach { put(it.toJson(false)) }
    }
}
