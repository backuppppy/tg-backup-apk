package org.tgbackup.app.engine

/**
 * Thrown by a runner at a safe point when a refresh of its TDLib instances is wanted: the loop's head, with no async
 * work open and the progress saved. Never caught inside the runners; [JobManager] handles it.
 */
class RefreshPoint : RuntimeException("refresh point")

/** A runner leaves for a refresh only when one is wanted, no account has a send in flight and the cleanups are done. */
internal fun exitForRefresh(wanted: Boolean, allQuiet: Boolean, cleanupIdle: Boolean): Boolean = wanted && allQuiet && cleanupIdle
