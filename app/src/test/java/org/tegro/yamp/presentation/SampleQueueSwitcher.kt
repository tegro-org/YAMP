package org.tegro.yamp.presentation

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.presentation.queues.QueueSwitcherLauncher
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest

/** Render both queue actions with a compatible, active destination in the playlist menu screenshots. */
internal class SampleQueueSwitcher(account: AccountId) : QueueSwitcherLauncher {
    private val queue = PlayQueue(1, "Road trip", QueueKind.STATIC, account = account.value)

    override fun activeDestination(request: QueueSwitcherRequest.AddTo) =
        queue.also { check(request.fits(it.account)) }

    override fun open(request: QueueSwitcherRequest) = error("Unexpected navigation")
    override fun addToEnd(request: QueueSwitcherRequest.AddTo, expectedId: Long) = error("Unexpected edit")
}
