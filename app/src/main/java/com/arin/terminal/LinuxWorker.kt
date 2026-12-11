package com.arin.terminal

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Arin's Linux commands run in this separate process (":linux"), not inside Arin itself.
 *
 * The owner's crashes (2026-12-04): a command grew to 5.8 GB and Android closed the whole of Arin with it. Arin binds to
 * this process with BIND_NOT_PERCEPTIBLE, so Android ranks it just below Arin: if the phone runs out of memory, Android
 * closes this process (and the command in it) first — Arin itself keeps running and tells the model what happened.
 * Until then the command gets the phone's full power: no limits are set on it.
 * The output comes back through named pipes, exactly like a normal pipe (nothing is written to storage).
 */
class LinuxWorker : Service() {
    private val messenger by lazy {
        val thread = HandlerThread("linux-worker").apply { start() }
        Messenger(Handler(thread.looper) { msg -> begin(msg); true })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    /** Commands running here now, so they can be stopped if Arin goes away. */
    private val running = ConcurrentHashMap<String, Process>()

    /** Arin went away (nothing is bound any more): stop its commands, as they stopped with Arin before. */
    override fun onDestroy() {
        running.values.forEach { Linux.kill(it) }
        running.clear()
        super.onDestroy()
    }

    private fun begin(msg: Message) {
        if (msg.what != START) return
        val data = Bundle(msg.data)
        val replyTo = msg.replyTo ?: return
        val id = data.getString(K_ID) ?: return
        Thread {
            try {
                // Only ever write into Arin's pipes: if Arin gave up waiting (it then runs the command itself), they are gone,
                // and the command must not run twice.
                val pipes = listOf(data.getString(K_OUT)!!, data.getString(K_ERR)!!)
                check(pipes.all { runCatching { OsConstants.S_ISFIFO(Os.lstat(it).st_mode) }.getOrDefault(false) }) { "Arin stopped waiting" }
                val keys = data.getStringArrayList(K_ENV_KEYS).orEmpty()
                val values = data.getStringArrayList(K_ENV_VALUES).orEmpty()
                val pb = ProcessBuilder(data.getStringArrayList(K_CMD)!!)
                    .directory(File(data.getString(K_DIR)!!))
                    // Nothing is ever typed into a command: it reads an empty input. Before, its input was a pipe nobody
                    // wrote to or closed, so a command that asked a question ("Continue? [Y/n]", unzip's "replace?") waited
                    // silently until its time ran out — the chat sat there doing nothing for up to 15 minutes.
                    .redirectInput(File("/dev/null"))
                    .redirectOutput(File(data.getString(K_OUT)!!))
                    .redirectError(File(data.getString(K_ERR)!!))
                pb.environment().apply { clear(); keys.indices.forEach { put(keys[it], values.getOrNull(it).orEmpty()) } }
                val process = pb.start()
                running[id] = process
                send(replyTo, STARTED, id) { putInt(K_PID, Linux.pidOf(process) ?: -1) }
                val code = runCatching { process.waitFor() }.getOrNull()
                running.remove(id)
                send(replyTo, EXITED, id) { if (code != null) putInt(K_CODE, code) }
            } catch (e: Throwable) {
                send(replyTo, FAILED, id) { putString(K_ERROR, e.message ?: e.javaClass.simpleName) }
            }
        }.apply { isDaemon = true; name = "linux-$id" }.start()
    }

    private fun send(to: Messenger, what: Int, id: String, fill: Bundle.() -> Unit) {
        runCatching { to.send(Message.obtain(null, what).apply { data = Bundle().apply { putString(K_ID, id); fill() } }) }
    }

    /** Arin's side: connects to the Linux process and starts commands in it. */
    object Client {
        /** One command in the Linux process. */
        class Run(val id: String) {
            val started = CompletableDeferred<Int?>()
            val exited = CompletableDeferred<Int?>()
            @Volatile var pid = -1
            @Volatile var stopRequested = false
            /** Android closed the Linux process while this command ran (the phone ran out of memory). */
            @Volatile var processLost = false
            @Volatile var error: String? = null
        }

        /** A command that started: its output (named pipes, already open) and its run. */
        class Launched(val run: Run, val stdout: FileDescriptor, val stderr: FileDescriptor) {
            fun stdoutStream() = FileInputStream(stdout)
            fun stderrStream() = FileInputStream(stderr)
            fun stop() { run.stopRequested = true; if (run.pid > 0) Linux.killTree(run.pid) }
        }

        private val runs = ConcurrentHashMap<String, Run>()
        @Volatile private var service: Messenger? = null
        @Volatile private var waiting: CompletableDeferred<Messenger?>? = null
        @Volatile private var bound = false
        @Volatile private var app: Context? = null
        private val lock = Any()
        private val callbacks = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "linux-connection").apply { isDaemon = true } }

        private val replies by lazy {
            val thread = HandlerThread("linux-replies").apply { start() }
            Messenger(Handler(thread.looper) { msg ->
                val run = msg.data?.getString(K_ID)?.let { runs[it] }
                if (run != null) when (msg.what) {
                    STARTED -> {
                        run.pid = msg.data.getInt(K_PID, -1)
                        if (run.stopRequested && run.pid > 0) Linux.killTree(run.pid)
                        run.started.complete(run.pid)
                    }
                    EXITED -> {
                        run.exited.complete(if (msg.data.containsKey(K_CODE)) msg.data.getInt(K_CODE) else null)
                        if (run.stopRequested) runs.remove(run.id)
                    }
                    FAILED -> {
                        run.error = msg.data.getString(K_ERROR); run.started.complete(null); run.exited.complete(null)
                        if (run.stopRequested) runs.remove(run.id)
                    }
                }
                true
            })
        }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val m = binder?.let { Messenger(it) }
                service = m
                synchronized(lock) { waiting?.complete(m); waiting = null }
            }

            override fun onServiceDisconnected(name: ComponentName?) { service = null; lost() }

            override fun onBindingDied(name: ComponentName?) {
                service = null
                lost()
                synchronized(lock) {
                    runCatching { app?.unbindService(this) }
                    bound = false
                    waiting?.complete(null); waiting = null
                }
            }

            override fun onNullBinding(name: ComponentName?) { synchronized(lock) { waiting?.complete(null); waiting = null } }
        }

        /** Android closed the Linux process: every command in it ended. Arin is fine. */
        private fun lost() {
            var ended = 0
            runs.values.forEach { r ->
                if (r.exited.isCompleted) return@forEach
                r.processLost = true
                if (r.pid > 0) Linux.killTree(r.pid) // anything it left behind
                r.started.complete(null)
                r.exited.complete(null)
                ended++
            }
            if (ended > 0) com.arin.MemoryWatch.event(app ?: return,
                "Android closed Arin's Linux process while $ended command(s) ran (the phone was out of memory) — Arin kept running")
        }

        private suspend fun connect(context: Context): Messenger? {
            if (Build.VERSION.SDK_INT < 29) return null // BIND_NOT_PERCEPTIBLE is Android 10+: run inside Arin there
            service?.let { return it }
            val wait = synchronized(lock) {
                service?.let { return it }
                waiting ?: CompletableDeferred<Messenger?>().also { d ->
                    waiting = d
                    if (!bound) {
                        val c = context.applicationContext
                        app = c
                        // Answers come on Arin's own thread, so a busy screen can never hold them up.
                        bound = runCatching {
                            c.bindService(Intent(c, LinuxWorker::class.java),
                                Context.BIND_AUTO_CREATE or Context.BIND_NOT_PERCEPTIBLE, callbacks, connection)
                        }.getOrDefault(false)
                        if (!bound) { waiting = null; d.complete(null) }
                    }
                }
            }
            val worker = withTimeoutOrNull(10_000) { wait.await() }
            if (worker == null) synchronized(lock) {
                // It didn't come: start over next time (this command runs inside Arin instead).
                if (service == null) {
                    runCatching { app?.unbindService(connection) }
                    bound = false
                    waiting = null
                }
            }
            return worker ?: service
        }

        /** Starts [cmd] in the Linux process. Null = it isn't available: run the command inside Arin instead (nothing ran). */
        suspend fun launch(context: Context, id: String, cmd: List<String>, dir: File, env: Map<String, String>): Launched? {
            val worker = connect(context) ?: return null
            val pipes = File(context.cacheDir, "linux-pipes").apply { mkdirs() }
            val outPipe = File(pipes, "$id.out")
            val errPipe = File(pipes, "$id.err")
            var out: FileDescriptor? = null
            var err: FileDescriptor? = null
            val run = Run(id)
            var sent = false
            try {
                Os.mkfifo(outPipe.path, 384) // 0600
                Os.mkfifo(errPipe.path, 384)
                // Open Arin's ends first (without waiting for the other side), then make reads wait for output as usual.
                out = openReadEnd(outPipe)
                err = openReadEnd(errPipe)
                runs[id] = run
                worker.send(Message.obtain(null, START).apply {
                    replyTo = replies
                    data = Bundle().apply {
                        putString(K_ID, id)
                        putStringArrayList(K_CMD, ArrayList(cmd))
                        putString(K_DIR, dir.absolutePath)
                        putStringArrayList(K_ENV_KEYS, ArrayList(env.keys))
                        putStringArrayList(K_ENV_VALUES, ArrayList(env.values))
                        putString(K_OUT, outPipe.path)
                        putString(K_ERR, errPipe.path)
                    }
                })
                sent = true
                val pid = withTimeoutOrNull(30_000) { run.started.await() }
                if (pid == null) throw IllegalStateException(run.error ?: "the Linux process didn't start the command")
                return Launched(run, out, err)
            } catch (e: kotlinx.coroutines.CancellationException) {
                giveUp(run, sent)
                closeQuietly(out); closeQuietly(err)
                throw e
            } catch (e: Exception) {
                giveUp(run, sent) // nothing ran: Arin runs the command itself
                closeQuietly(out); closeQuietly(err)
                return null
            } finally {
                outPipe.delete(); errPipe.delete() // the open ends keep working
            }
        }

        fun done(id: String) { runs.remove(id) }

        /** Arin stopped waiting for [run]: if the Linux process still starts it later, it is stopped at once. */
        private fun giveUp(run: Run, sent: Boolean) {
            run.stopRequested = true
            if (run.pid > 0) Linux.killTree(run.pid)
            if (!sent || run.exited.isCompleted) runs.remove(run.id)
        }

        private fun openReadEnd(pipe: File): FileDescriptor {
            val fd = Os.open(pipe.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
            val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
            Os.fcntlInt(fd, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
            return fd
        }

        private fun closeQuietly(fd: FileDescriptor?) { if (fd != null) runCatching { Os.close(fd) } }
    }

    companion object {
        const val PROCESS_SUFFIX = ":linux"
        private const val START = 1
        private const val STARTED = 2
        private const val EXITED = 3
        private const val FAILED = 4
        private const val K_ID = "id"
        private const val K_CMD = "cmd"
        private const val K_DIR = "dir"
        private const val K_ENV_KEYS = "envKeys"
        private const val K_ENV_VALUES = "envValues"
        private const val K_OUT = "out"
        private const val K_ERR = "err"
        private const val K_PID = "pid"
        private const val K_CODE = "code"
        private const val K_ERROR = "error"
    }
}
