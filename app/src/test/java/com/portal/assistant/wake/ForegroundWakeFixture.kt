package com.portal.assistant.wake

import com.portal.commons.audio.CaptureLoss
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * The harness every [ForegroundWake] test class shares: a [ForegroundWake] wired to a scripted
 * [FakeWakeModelStore], recording [FakeDetector]s, a counted anchor port and hand-stepped `io`, `main` and `later`
 * executors (the test picks when the download runs, when its result lands and when a delay is due).
 */
open class ForegroundWakeFixture {

    protected val model = FakeWakeModelStore()
    protected val io = SteppedExecutor()
    protected val main = SteppedExecutor()
    protected val later = DelayedExecutor()
    protected val detectors = mutableListOf<FakeDetector>()
    protected var wakes = 0
    protected val setups = mutableListOf<ModelSetup>()
    protected val handsFree = mutableListOf<HandsFreeStatus>() // each change of the hands-free status, in order
    protected val events = mutableListOf<String>() // detector pauses and wakes, in order
    protected var micPermitted = true
    protected var online = true
    protected var pins = 0 // times foreground wake asked for the PiP anchor
    protected var unpins = 0 // times it asked for the anchor to go

    protected fun foregroundWake() = ForegroundWake(
        handsFree = true, // the Settings default
        micPermitted = { micPermitted },
        online = { online },
        model = model,
        detectors = { dir, listener -> FakeDetector(dir, listener, events).also { detectors += it } },
        io = io,
        main = main,
        later = later,
        onWake = {
            wakes++
            events += "onWake"
        },
        onSetup = { setups += it },
        onHandsFreeStatus = { handsFree += it },
        pinAnchor = { pins++ },
        unpinAnchor = { unpins++ },
    )

    /** The one detector built so far. */
    protected val detector get() = detectors.single()

    /** An in-memory [WakeModelStore]; each scripted result is used by one [install], then installs succeed. */
    protected class FakeWakeModelStore : WakeModelStore {
        var installed = false
        var installs = 0
        var deletes = 0
        private val results = ArrayDeque<Boolean>()

        override val dir = File("wake-model")

        fun failNext(times: Int) = repeat(times) { results.add(false) }

        override fun isInstalled() = installed

        override fun install(onProgress: (Float) -> Unit): Boolean {
            installs++
            onProgress(0.5f)
            val ok = results.pollFirst() ?: true
            installed = ok
            return ok
        }

        override fun delete() {
            deletes++
            installed = false
        }
    }

    /** Records what [ForegroundWake] asks of it; the test fires its wake or reports it unavailable. */
    protected class FakeDetector(
        val dir: File,
        private val listener: Detector.Listener,
        private val events: MutableList<String>,
    ) : Detector {
        var starts = 0
        var pauses = 0
        var closed = false

        override fun start() {
            starts++
        }

        override fun pause() {
            pauses++
            events += "pause"
        }

        override fun close() {
            closed = true
        }

        fun hears() = listener.onWake()

        fun reportsUnavailable() = listener.onUnavailable()

        fun loses(loss: CaptureLoss) = listener.onCaptureLost(loss)
    }

    /** Records each delay and runs the delayed tasks only when the test says so. */
    protected class DelayedExecutor : (Long, Runnable) -> Unit {
        val delays = mutableListOf<Long>()
        private val queue = ArrayDeque<Runnable>()

        override fun invoke(delayMs: Long, task: Runnable) {
            delays += delayMs
            queue.add(task)
        }

        /** Runs the tasks due so far; ones they schedule wait for the next call, as a later delay would. */
        fun runAll() = repeat(queue.size) { queue.removeFirst().run() }

        fun runNext() = queue.removeFirst().run()
    }

    /** Runs a task only when the test says so. */
    protected class SteppedExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            queue.add(command)
        }

        fun isEmpty() = queue.isEmpty()

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }
}
