package org.tgbackup.app.engine

import org.tgbackup.app.data.JobMode
import org.tgbackup.app.data.Progress

/**
 * Thrown by a runner at a safe point when a refresh of its TDLib instances is wanted: the loop's head, with no async
 * work open and the progress saved. Never caught inside the runners; [JobManager] handles it.
 */
class RefreshPoint : RuntimeException("refresh point")

/** A runner leaves for a refresh only when one is wanted, no account has a send in flight and the cleanups are done. */
internal fun exitForRefresh(wanted: Boolean, allQuiet: Boolean, cleanupIdle: Boolean): Boolean = wanted && allQuiet && cleanupIdle

/**
 * Whether a run copies in fast mode: a FAST job with more than one sender, or with a saved wave still open (one sender
 * left mid-wave, e.g. after a stuck account was taken out). The ordered loop would start from lastId (the wave's
 * start) and ignore workerLast, so the wave's copied messages would be sent again; one sender finishes all the wave's
 * slices in turn.
 */
internal fun useFast(mode: JobMode, senders: Int, progress: Progress): Boolean =
    mode == JobMode.FAST && (senders > 1 || progress.waveEnd > progress.lastId)
