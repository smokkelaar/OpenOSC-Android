package org.openosc.core.scpi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Runs the blocks given to [submit] one at a time, in the order they were given, on [scope]. A
 * launch per change can overtake an earlier one on a multi-threaded dispatcher, so "1 kHz" then
 * "square" could reach the meter as "square" first, which it may refuse at the old frequency.
 * A block's exception goes to [onError] and the next block still runs.
 */
class InOrder(private val scope: CoroutineScope, private val onError: (Exception) -> Unit = {}) {
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val worker by lazy {
        scope.launch {
            for (block in queue) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError(e)
                }
            }
        }
    }

    fun submit(block: suspend () -> Unit) {
        worker
        queue.trySend(block)
    }
}
