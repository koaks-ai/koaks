package org.koaks.framework

import kotlinx.coroutines.CancellationException

/** Unwinds nested hooks on a deliberate stop without cancelling the caller's coroutine. */
internal class StopExecution(val reason: String) : RuntimeException(null, null, false, false)

/** Callbacks registered for the four stages of a single execution. */
internal class ExecutionHooks {
    val execution = HookChain()
    val turn = HookChain()
    val model = HookChain()
    val tool = HookChain()
}

internal class HookChain {
    private class Callback(val before: suspend () -> Unit, val after: suspend (HookStatus) -> Unit)
    private val callbacks = mutableListOf<Callback>()

    fun add(before: suspend () -> Unit, after: suspend (HookStatus) -> Unit) {
        callbacks += Callback(before, after)
    }

    /** Runs the stage inside nested callbacks. Only blocks reached on entry participate in cleanup. */
    suspend fun <T> around(
        statusOf: (T) -> HookStatus,
        recover: (Exception) -> T = { throw it },
        action: suspend () -> T,
    ): T {
        var entered = 0
        var status = HookStatus.Failed
        try {
            for (callback in callbacks) {
                // Count entry first so this callback still gets its exit if before throws.
                entered++
                callback.before()
            }
            val result = action()
            status = statusOf(result)
            return result
        } catch (stop: StopExecution) {
            status = HookStatus.Skipped
            return recover(stop)
        } catch (cancel: CancellationException) {
            status = HookStatus.Cancelled
            throw cancel
        } catch (error: Exception) {
            return recover(error)
        } finally {
            // Defer cancellation raised during cleanup until all entered callbacks have had a chance to exit.
            var cancellation: CancellationException? = null
            for (index in entered - 1 downTo 0) {
                try {
                    callbacks[index].after(status)
                } catch (cancel: CancellationException) {
                    if (status != HookStatus.Cancelled) cancellation = cancel
                    status = HookStatus.Cancelled
                } catch (error: Exception) {
                    System.getLogger("org.koaks.framework").log(System.Logger.Level.WARNING, "After hook failed", error)
                }
            }
            cancellation?.let { throw it }
        }
    }
}
