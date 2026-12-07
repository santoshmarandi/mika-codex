package com.wangzan101.mika.core.run

/** 提问从 AgentLoop 发出，由当前渠道负责送达；答案仍只从 RunInbox 回来。 */
interface Interaction {
    suspend fun publish(ask: Delivery.Ask): DeliveryState
    fun resolved(askId: String)
}

/** 今天的界面与通知由 App 状态订阅显示，发布即视作可见。 */
object LocalInteraction : Interaction {
    override suspend fun publish(ask: Delivery.Ask) = DeliveryState.Delivered
    override fun resolved(askId: String) = Unit
}

class ChannelInteraction(
    private val outbox: Outbox,
    private val channel: Channel,
    private val peer: ChannelPeer,
    /** 发问的任务([RunDeliveryIds]);带上后渠道能把提问和这件任务的其他消息对上。 */
    private val runKey: String? = null,
) : Interaction {
    override suspend fun publish(ask: Delivery.Ask): DeliveryState =
        outbox.deliver(channel, peer, if (runKey == null) ask else ask.copy(id = RunDeliveryIds.ask(runKey, ask.id))).state
    override fun resolved(askId: String) = Unit
}
